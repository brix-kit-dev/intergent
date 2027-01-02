package aie.modules.knowledge.internal;

import aie.ports.Tx;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The pages of a PDF that are pictures, and what the parser read in them (ADR-0007 rule 8). They belong to the file, so that a
 * document that is pushed again with the same one need not wait for them again.
 */
final class ScannedPages {

    /** How many are read in one go, which takes a minute or two, before other files have their turn. */
    static final int AT_ONCE = 20;
    /** How much one may say, in letters. A large page of a newspaper has some 15,000. */
    static final int MAX_TEXT = 20_000;

    /** Nothing is noted of a file that has gone meanwhile. */
    private static final String NOTE = """
            INSERT INTO knowledge_file_pages (tenant_id, file_id, page)
            SELECT f.tenant_id, f.file_id, p.page::integer
            FROM knowledge_files f, unnest(?) AS p (page)
            WHERE f.tenant_id = ? AND f.file_id = ?
            ON CONFLICT DO NOTHING
            """;
    private static final String FIND_UNREAD = """
            SELECT page FROM knowledge_file_pages WHERE tenant_id = ? AND file_id = ? AND content IS NULL ORDER BY page LIMIT ?
            """;
    private static final String SET = """
            UPDATE knowledge_file_pages p SET content = r.content
            FROM unnest(?, ?) AS r (page, content)
            WHERE p.tenant_id = ? AND p.file_id = ? AND p.page = r.page::integer
            """;
    private static final String FIND_READ = """
            SELECT page, content FROM knowledge_file_pages WHERE tenant_id = ? AND file_id = ? AND content IS NOT NULL
            """;

    private ScannedPages() {
    }

    static void note(Tx tx, String tenantId, String fileId, List<Integer> pages) {
        tx.update(NOTE, pages.stream().map(String::valueOf).toList(), tenantId, fileId);
    }

    /** The next ones to read. */
    static List<Integer> unread(Tx tx, String tenantId, String fileId) {
        return tx.query(FIND_UNREAD, row -> Math.toIntExact(row.number("page")), tenantId, fileId, AT_ONCE);
    }

    /** @param texts what each of these pages says, which may be nothing */
    static void set(Tx tx, String tenantId, String fileId, List<Integer> pages, List<String> texts) {
        tx.update(SET, pages.stream().map(String::valueOf).toList(), texts, tenantId, fileId);
    }

    /** What those say that have been read. */
    static Map<Integer, String> texts(Tx tx, String tenantId, String fileId) {
        return Collections.unmodifiableMap(tx.query(FIND_READ, row -> Map.entry(Math.toIntExact(row.number("page")), row.string("content")), tenantId,
                fileId).stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (a, b) -> a, TreeMap::new)));
    }
}
