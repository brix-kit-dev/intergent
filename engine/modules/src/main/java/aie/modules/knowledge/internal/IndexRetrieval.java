package aie.modules.knowledge.internal;

import aie.core.LogContext;
import aie.core.gateway.api.Embeddings;
import aie.core.gateway.api.Gateway;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.Applications;
import aie.core.tenancy.api.EndUsers;
import aie.core.trust.api.DataClass;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.Filter;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.modules.knowledge.api.Retrieval;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import aie.ports.DocumentFilter;
import aie.ports.Row;
import aie.ports.SearchPort;
import aie.ports.SearchPort.Hit;
import aie.ports.SearchScope;
import aie.ports.VectorStorePort;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * {@link Retrieval} by the words of a question and by what it means (blueprint 11.2). Each finds pieces of its own, which are
 * merged by the places they take. A question without a vector, as while the model is down or the tenant's budget is spent, is
 * searched for by its words, and so is a document that has no vectors yet (ADR-0006).
 *
 * <p>A search goes through what the one who asks may see, and through nothing else: the documents of the named knowledge bases
 * whose acl lets them in, of a class that a model may read (ADR-0007, rules 1 and 4). Neither index takes part in a
 * transaction, so what they find is looked up in the documents once more, and only what may be seen now is returned: nothing
 * of a removed document, nor of one version beside another. When that is not all of it, another search finds what is there
 * instead.
 */
public final class IndexRetrieval implements Retrieval {

    private static final Logger LOG = LoggerFactory.getLogger(IndexRetrieval.class);

    /**
     * Each hit is looked up by its IDs, in subqueries that PostgreSQL does not turn into joins (V-8). It would go through all
     * documents of the application for some joins, as it takes them for few beside many other tenants, or when it has not
     * counted them yet.
     */
    private static final String READ = """
            SELECT found.*
            FROM (VALUES %s) AS hit (place, document_id, version, position)
            CROSS JOIN LATERAL (
                SELECT d.application_id, d.knowledge_base_id, b.external_id AS knowledge_base, d.external_id, v.title, v.url, v.locale,
                    v.version, v.data_class, c.content,
                    %s
                FROM knowledge_documents d
                JOIN knowledge_bases b
                    ON b.tenant_id = d.tenant_id AND b.knowledge_base_id = d.knowledge_base_id AND b.removed_at IS NULL
                JOIN knowledge_document_versions v
                    ON v.tenant_id = d.tenant_id AND v.document_id = d.document_id AND v.version = d.searchable_version
                JOIN knowledge_chunks c ON c.tenant_id = v.tenant_id AND c.document_id = v.document_id AND c.version = v.version
                WHERE d.tenant_id = ? AND d.document_id = hit.document_id AND d.searchable_version = hit.version
                    AND c.position = hit.position
                OFFSET 0) AS found
            WHERE found.application_id = ? AND found.knowledge_base_id = ANY (?) AND (
                SELECT bit_or(r.lists) = max(r.all_lists) FROM knowledge_readers r
                WHERE r.tenant_id = ? AND r.document_id = hit.document_id AND r.version = hit.version AND r.reader = ANY (?)
                    AND r.data_class = ANY (?))
            ORDER BY hit.place
            """;
    private static final String HIT = "(?::integer, ?, ?::integer, ?::integer)";
    /** Those of the named knowledge bases that are there, and whether any acl in each names one of these readers. */
    private static final String BASES = """
            SELECT b.external_id, b.knowledge_base_id, EXISTS (
                    SELECT FROM knowledge_readers r
                    WHERE r.tenant_id = b.tenant_id AND r.application_id = b.application_id
                        AND r.knowledge_base_id = b.knowledge_base_id AND r.reader = ANY (?) AND r.data_class = ANY (?)) AS has_any
            FROM knowledge_bases b
            WHERE b.tenant_id = ? AND b.application_id = ? AND b.external_id = ANY (?) AND b.removed_at IS NULL
            """;
    /** How many of the best pieces of each search count. */
    private static final int CANDIDATES = 50;
    /**
     * A piece in place n of a search counts 1/(2 + n), which is how reciprocal rank fusion merges searches whose scores do
     * not compare (Cormack and others, 2009), and what a question means counts twice as much as its words do. So the first
     * piece that the words alone find, such as an article's number or a document that has no vectors yet, comes fourth or
     * before. With the 60 that is usual, which is meant for lists of a thousand, it would come after all 50 that mean
     * something. Over a shop's 90 questions the right document is among the first five 90 times, and 88 times with 60 (V-5).
     */
    private static final int RANK = 2;
    private static final int OF_MEANING = 2;
    /** How long a question waits for its vector. A model takes a fraction of a second. */
    private static final Duration FOR_THE_VECTOR = Duration.ofSeconds(2);
    /** How many searches one question takes at most, and how long after the first one more may begin. */
    private static final int TRIES = 5;
    private static final Duration TRYING = Duration.ofSeconds(3);

    private final DatabasePort database;
    private final Applications applications;
    private final EndUsers endUsers;
    private final SearchPort index;
    private final VectorStorePort vectors;
    private final Optional<Embeddings> embeddings;
    private final List<String> dataClasses;

    /**
     * @param index finds by words
     * @param vectors finds by meaning
     * @param embeddings makes the vector of a question, or empty where the region offers none
     * @param ceiling the highest class that a model which answers may read
     */
    public IndexRetrieval(DatabasePort database, Applications applications, EndUsers endUsers, SearchPort index,
            VectorStorePort vectors, Optional<Embeddings> embeddings, DataClass ceiling) {
        this.database = database;
        this.applications = applications;
        this.endUsers = endUsers;
        this.index = index;
        this.vectors = vectors;
        this.embeddings = embeddings;
        this.dataClasses = Arrays.stream(DataClass.values()).filter(dataClass -> dataClass.compareTo(ceiling) <= 0)
                .map(DataClass::wireName).toList();
    }

    @Override
    public Result find(Owner caller, List<String> knowledgeBases, String externalUserId, List<String> groups, Filter filter,
            String question, int limit) {
        List<String> readers = readers(Optional.ofNullable(externalUserId), groups);
        List<Base> there = bases(caller, knowledgeBases, readers);
        // An application has the default one from the start, even while it has no row.
        Optional<String> missing = knowledgeBases.stream().filter(named -> !named.equals(KnowledgeBases.DEFAULT)
                && there.stream().noneMatch(base -> base.externalId().equals(named))).findFirst();
        return missing.isPresent() ? new Result.NoKnowledgeBase(missing.get())
                : new Result.Found(find(caller, there, readers, filter == null ? null : filter(filter), question, "", null, null, limit));
    }

    @Override
    public List<Passage> find(Owner caller, List<String> knowledgeBases, String endUserId, List<String> groups, Gateway.Checked question,
            String before, DataClass dataClass, int limit) {
        List<String> readers = readers(endUsers.externalId(caller, endUserId), groups);
        return find(caller, bases(caller, knowledgeBases, readers), readers, null, question.text(), before, question, dataClass, limit)
                .stream().map(IndexRetrieval::withoutAttributes).toList();
    }

    private static Passage withoutAttributes(Passage passage) {
        return new Passage(passage.knowledgeBase(), passage.externalId(), passage.title(), passage.url(), passage.locale(), Map.of(),
                passage.version(), passage.text(), passage.dataClass());
    }

    /**
     * The entries of an acl that let someone in: that for everyone, their own, and those of their groups.
     *
     * @param externalUserId the host's ID of them, or empty for one whom the host has not checked. That one is in no group
     *     either, whatever anybody says
     */
    private static List<String> readers(Optional<String> externalUserId, List<String> groups) {
        List<String> readers = new ArrayList<>(List.of(Documents.PUBLIC));
        externalUserId.ifPresent(id -> {
            readers.add(Documents.USER + id);
            groups.forEach(group -> readers.add(Documents.GROUP + group));
        });
        return readers;
    }

    /** As the indexes take it. */
    private static DocumentFilter filter(Filter filter) {
        return switch (filter) {
            case Filter.All all -> new DocumentFilter.All(all.filters().stream().map(IndexRetrieval::filter).toList());
            case Filter.Any any -> new DocumentFilter.Any(any.filters().stream().map(IndexRetrieval::filter).toList());
            case Filter.Compared compared -> switch (compared.comparison()) {
                case EQ, IN -> new DocumentFilter.In(compared.attribute(), compared.values());
                case NE, NIN -> new DocumentFilter.NotIn(compared.attribute(), compared.values());
                case GT -> ordered(compared, DocumentFilter.Order.AFTER);
                case GTE -> ordered(compared, DocumentFilter.Order.AFTER_OR_SAME);
                case LT -> ordered(compared, DocumentFilter.Order.BEFORE);
                case LTE -> ordered(compared, DocumentFilter.Order.BEFORE_OR_SAME);
            };
        };
    }

    private static DocumentFilter ordered(Filter.Compared compared, DocumentFilter.Order order) {
        return new DocumentFilter.Ordered(compared.attribute(), order, compared.values().getFirst());
    }

    private List<Base> bases(Owner caller, List<String> named, List<String> readers) {
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(BASES, row -> new Base(row.string("external_id"),
                row.string("knowledge_base_id"), row.flag("has_any")), readers, dataClasses, caller.tenantId(),
                caller.applicationId(), named));
    }

    /**
     * @param checked the gateway's receipt for the question, or null for one that nobody has checked
     * @param asked the class of the question, or null for the application's default
     */
    private List<Passage> find(Owner caller, List<Base> bases, List<String> readers, DocumentFilter filter, String text,
            String before, Gateway.Checked checked, DataClass asked, int limit) {
        // Many have nothing to see, as in an application without documents, and their questions need no model.
        if (bases.stream().noneMatch(Base::hasAny)) {
            return List.of();
        }
        DataClass floor = asked == null ? applications.defaultDataClass(caller) : asked;
        MDC.put(LogContext.DATA_CLASS, floor.wireName());
        Embeddings.Question question = new Embeddings.Question(caller.tenantId(), caller.applicationId(), floor, text, before,
                FOR_THE_VECTOR, checked);
        List<float[]> meanings = embeddings.map(made -> vectors(made, question)).orElse(List.of());
        long start = System.nanoTime();
        List<Base> there = bases;
        for (int tries = 1; ; tries++) {
            List<String> searched = there.stream().filter(Base::hasAny).map(Base::id).toList();
            SearchScope scope = new SearchScope(caller.applicationId(), searched, readers, dataClasses, filter);
            List<List<Hit>> byWords = question.texts().stream().map(words -> index.find(caller.tenantId(),
                    new SearchPort.Question(scope, words, Math.max(limit, CANDIDATES)))).toList();
            List<List<Hit>> byMeaning = List.of();
            try {
                byMeaning = meanings.stream().map(meaning -> vectors.find(caller.tenantId(), new VectorStorePort.Question(scope,
                        embeddings.orElseThrow().space(), meaning, Math.max(limit, CANDIDATES)))).toList();
            } catch (DatabaseException e) {
                LOG.warn("The vectors of {} could not be searched, so the words count alone: {}", caller.applicationId(), e.toString());
                meanings = List.of();
            }
            List<Hit> hits = merged(byWords, byMeaning, limit);
            List<Passage> passages = hits.isEmpty() ? List.of() : read(caller, searched, readers, hits);
            if (passages.size() == hits.size() || tries == TRIES || System.nanoTime() - start > TRYING.toNanos()) {
                return passages;
            }
            // Some of it has changed since it was found, such as a document that has a new version, or its knowledge base is gone.
            there = bases(caller, there.stream().map(Base::externalId).toList(), readers);
        }
    }

    /** None when none can be made now, or may be. {@link Embeddings} logs why. */
    private static List<float[]> vectors(Embeddings made, Embeddings.Question question) {
        return switch (made.ofQuestion(question)) {
            case Embeddings.Vectors of -> of.vectors();
            case Embeddings.NoVectors none -> List.of();
        };
    }

    /** The best of all searches. Of two that count as much, the one that the words found, or found first, comes first. */
    static List<Hit> merged(List<List<Hit>> byWords, List<List<Hit>> byMeaning, int limit) {
        Map<Hit, Double> counts = new LinkedHashMap<>();
        byWords.forEach(hits -> count(hits, 1, counts));
        byMeaning.forEach(hits -> count(hits, OF_MEANING, counts));
        return counts.entrySet().stream().sorted(Map.Entry.<Hit, Double>comparingByValue().reversed()).limit(limit)
                .map(Map.Entry::getKey).toList();
    }

    private static void count(List<Hit> hits, int weight, Map<Hit, Double> counts) {
        for (int place = 0; place < hits.size(); place++) {
            counts.merge(hits.get(place), (double) weight / (RANK + place + 1), Double::sum);
        }
    }

    /** What the hits say, of those that these readers may see now. */
    private List<Passage> read(Owner caller, List<String> bases, List<String> readers, List<Hit> hits) {
        List<Object> values = new ArrayList<>();
        for (int place = 0; place < hits.size(); place++) {
            Hit hit = hits.get(place);
            values.addAll(List.of(place, hit.documentId(), hit.version(), hit.position()));
        }
        values.addAll(List.of(caller.tenantId(), caller.applicationId(), bases, caller.tenantId(), readers, dataClasses));
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(
                READ.formatted(String.join(", ", Collections.nCopies(hits.size(), HIT)), Attributes.COLUMNS), IndexRetrieval::passage,
                values.toArray()));
    }

    /**
     * A knowledge base that is there.
     *
     * @param id the engine's own ID of it
     * @param hasAny whether there may be anything in it for the one who asks
     */
    private record Base(String externalId, String id, boolean hasAny) {
    }

    private static Passage passage(Row row) {
        return new Passage(row.string("knowledge_base"), row.string("external_id"), row.string("title"), row.string("url"),
                row.string("locale"), Attributes.of(row), Math.toIntExact(row.number("version")), row.string("content"),
                DataClass.fromWireName(row.string("data_class")).orElseThrow());
    }
}
