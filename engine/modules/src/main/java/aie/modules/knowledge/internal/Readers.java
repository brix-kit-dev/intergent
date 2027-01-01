package aie.modules.knowledge.internal;

import aie.core.trust.api.DataClass;
import aie.modules.knowledge.api.Documents;
import aie.ports.Row;
import aie.ports.Tx;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Who may see the text of a document that searches find, by which they narrow what they go through (ADR-0007, rule 7).
 *
 * <p>As a rule that is whom its acl names. While a newer text is still to come, it is whoever is in several lists: the acl of
 * when that text was pushed, and each that the host has written since. So nobody new ever sees a paragraph that a host took out
 * before it made the document public, however long the newer text takes, and though it may never come in. For the same reason
 * the text is of the highest class that was named since.
 */
final class Readers {

    /**
     * How many lists there are at most. There are more only when a host writes one acl after another, none of which holds
     * another, while no newer text comes in. Then nobody sees the text of before, as hardly anyone is in all of them.
     */
    static final int MAX_LISTS = 10;

    private static final String REMOVE = """
            DELETE FROM knowledge_readers WHERE tenant_id = ? AND document_id = ? AND version = ?
            """;
    private static final String ADD_ACL = """
            INSERT INTO knowledge_readers (tenant_id, application_id, knowledge_base_id, reader, document_id, version, data_class)
            SELECT d.tenant_id, d.application_id, d.knowledge_base_id, a.reader, v.document_id, v.version, v.data_class
            FROM knowledge_documents d
            JOIN knowledge_document_versions v
                ON v.tenant_id = d.tenant_id AND v.document_id = d.document_id AND v.version = d.searchable_version,
                unnest(v.acl) AS a (reader)
            WHERE d.tenant_id = ? AND d.document_id = ?
            """;
    private static final String CLASS = """
            SELECT data_class FROM knowledge_document_versions WHERE tenant_id = ? AND document_id = ? AND version = ?
            """;
    private static final String FIND = """
            SELECT reader, lists, all_lists FROM knowledge_readers WHERE tenant_id = ? AND document_id = ? AND version = ?
            """;
    /** A row for each entry of any list. It says which lists hold it, a bit for each, and which there are. */
    private static final String ADD_LISTS = """
            INSERT INTO knowledge_readers
                (tenant_id, application_id, knowledge_base_id, reader, document_id, version, data_class, lists, all_lists)
            SELECT d.tenant_id, d.application_id, d.knowledge_base_id, r.reader, d.document_id, d.searchable_version, ?, r.lists::integer, ?
            FROM knowledge_documents d, unnest(?, ?) AS r (reader, lists)
            WHERE d.tenant_id = ? AND d.document_id = ?
            """;
    private static final String RAISE = """
            UPDATE knowledge_document_versions SET data_class = ? WHERE tenant_id = ? AND document_id = ? AND version = ?
            """;

    private static final Logger LOG = LoggerFactory.getLogger(Readers.class);

    private Readers() {
    }

    /** Lets in to this version, which searches find, whom its acl names, and nobody else. The document is held. */
    static void set(Tx tx, String tenantId, String documentId, long version) {
        tx.update(REMOVE, tenantId, documentId, version);
        tx.update(ADD_ACL, tenantId, documentId);
    }

    /**
     * Of those who may see this version, which searches find while a newer one is still to come, leaves whom this acl names
     * too, and raises it to this class when that is higher. The document is held.
     */
    static void narrow(Tx tx, String tenantId, String documentId, long version, DataClass dataClass, List<String> acl) {
        DataClass before = tx.query(CLASS, row -> DataClass.fromWireName(row.string("data_class")).orElseThrow(), tenantId, documentId,
                version).getFirst();
        DataClass highest = dataClass.compareTo(before) > 0 ? dataClass : before;
        List<Set<String>> lists = lists(tx.query(FIND, Entry::of, tenantId, documentId, version));
        List<Set<String>> narrowed = narrowed(lists, Set.copyOf(acl));
        if (narrowed.equals(lists) && highest == before) {
            return;
        }
        if (narrowed.isEmpty() && !lists.isEmpty()) {
            LOG.info("Nobody sees the document {} of {} until its newer text is in: more than {} acls narrow it", documentId, tenantId,
                    MAX_LISTS);
        }
        Map<String, Integer> entries = new TreeMap<>();
        for (int list = 0; list < narrowed.size(); list++) {
            for (String reader : narrowed.get(list)) {
                entries.merge(reader, 1 << list, Integer::sum);
            }
        }
        tx.update(REMOVE, tenantId, documentId, version);
        tx.update(ADD_LISTS, highest.wireName(), (1 << narrowed.size()) - 1, List.copyOf(entries.keySet()),
                entries.values().stream().map(String::valueOf).toList(), tenantId, documentId);
        // By this one the jobs go that show the text to a model.
        tx.update(RAISE, highest.wireName(), tenantId, documentId, version);
    }

    /**
     * These lists and this acl, without any that lets in everyone whom another lets in. No list at all lets nobody in, and
     * stays so until a newer text is in.
     */
    static List<Set<String>> narrowed(List<Set<String>> lists, Set<String> acl) {
        if (lists.isEmpty() || lists.stream().anyMatch(list -> isWithin(list, acl))) {
            return lists;
        }
        List<Set<String>> narrowed = new ArrayList<>(lists.stream().filter(list -> !isWithin(acl, list)).toList());
        narrowed.add(acl);
        return narrowed.size() > MAX_LISTS ? List.of() : narrowed;
    }

    /** Whether everyone whom the first list lets in is let in by the second too. */
    private static boolean isWithin(Set<String> first, Set<String> second) {
        return second.contains(Documents.PUBLIC) || second.containsAll(first);
    }

    private static List<Set<String>> lists(List<Entry> entries) {
        int all = entries.isEmpty() ? 0 : Long.bitCount(entries.getFirst().allLists());
        return IntStream.range(0, all).mapToObj(list -> entries.stream().filter(entry -> (entry.lists() >> list & 1) == 1)
                .map(Entry::reader).collect(Collectors.toUnmodifiableSet())).toList();
    }

    private record Entry(String reader, long lists, long allLists) {

        static Entry of(Row row) {
            return new Entry(row.string("reader"), row.number("lists"), row.number("all_lists"));
        }
    }
}
