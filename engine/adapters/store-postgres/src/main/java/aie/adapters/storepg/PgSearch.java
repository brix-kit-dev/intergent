package aie.adapters.storepg;

import aie.ports.SearchPort;
import aie.ports.SearchScope;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Searches with PostgreSQL's full-text ranking over the terms that {@link SearchTerms} cuts (V-5).
 *
 * <p>A search reads every piece of the application and ranks all that it may find, and no index of words helps it: nearly
 * every piece shares some two characters with a question, and under row-level security PostgreSQL compares words only after
 * it has read the row. With 10,000 pieces, the most an application may have (ADR-0006), it took 0.1 to 0.5 seconds, by the
 * length of the question.
 * The table is in parts by application, so every statement names the application, and then reads and writes its part alone.
 */
public final class PgSearch implements SearchPort {

    private static final String REMOVE = """
            DELETE FROM knowledge_search_terms WHERE tenant_id = ? AND application_id = ? AND document_id = ? AND version = ?
            """;
    private static final String ADD = """
            INSERT INTO knowledge_search_terms
                (tenant_id, application_id, document_id, version, tokenizer, position, terms) VALUES
            """;
    private static final String PIECE = "(?, ?, ?, ?, ?, ?, ?::tsvector)";
    /** Two runs of one job may come together. They add the same, so it does not matter whose stays. */
    private static final String ONCE = " ON CONFLICT DO NOTHING";
    /** How many pieces one statement adds. */
    private static final int AT_ONCE = 100;
    /**
     * Ranks each piece once, and finds by the rank which share a word: comparing the words first takes as long again. Of
     * pieces with the same rank, the shorter says more of what is asked. The question is in a SELECT of its own, which
     * PostgreSQL runs once, where it might read it anew for each piece.
     */
    private static final String FIND = """
            WITH ranked AS MATERIALIZED (
                SELECT document_id, version, position, ts_rank(terms, (SELECT ?::tsquery)) AS score, size
                FROM knowledge_search_terms
                WHERE tenant_id = ? AND application_id = ? AND tokenizer = ?
                    AND %s)
            SELECT document_id, version, position FROM ranked WHERE score > 0
            ORDER BY score DESC, size, document_id, version, position LIMIT ?
            """;

    private final PgDatabase database;

    public PgSearch(PgDatabase database) {
        this.database = database;
    }

    public PgSearch(PgPool pool) {
        this(pool.database());
    }

    @Override
    public void add(String tenantId, Version version, List<String> pieces) {
        List<String> vectors = pieces.stream().map(piece -> SearchTerms.vector(version.title(), piece)).toList();
        database.inTenantTx(tenantId, tx -> {
            tx.update(REMOVE, tenantId, version.applicationId(), version.documentId(), version.number());
            for (int from = 0; from < vectors.size(); from += AT_ONCE) {
                List<String> some = vectors.subList(from, Math.min(vectors.size(), from + AT_ONCE));
                List<Object> values = new ArrayList<>();
                for (int i = 0; i < some.size(); i++) {
                    values.addAll(List.of(tenantId, version.applicationId(), version.documentId(), version.number(),
                            SearchTerms.TOKENIZER, from + i + 1, some.get(i)));
                }
                tx.update(ADD + String.join(", ", Collections.nCopies(some.size(), PIECE)) + ONCE, values.toArray());
            }
            return null;
        });
    }

    @Override
    public List<Hit> find(String tenantId, Question question) {
        String terms = SearchTerms.query(question.text());
        if (terms.isEmpty()) {
            return List.of();
        }
        SearchScope scope = question.scope();
        List<Object> arguments = new ArrayList<>(List.of(terms, tenantId, scope.applicationId(), SearchTerms.TOKENIZER));
        arguments.addAll(Narrowing.arguments(tenantId, scope));
        arguments.add(question.limit());
        return database.inSearchTx(tenantId, tx -> tx.query(FIND.formatted(Narrowing.condition(scope)),
                row -> new Hit(row.string("document_id"), row.number("version"), row.number("position")), arguments.toArray()));
    }
}
