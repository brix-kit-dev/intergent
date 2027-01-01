package aie.adapters.storepg;

import aie.ports.DatabaseException;
import aie.ports.SearchPort;
import aie.ports.SearchScope;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Searches over the terms that {@link SearchTerms} cuts (V-5), and goes more by the rare ones (point 186).
 *
 * <p>A search reads every piece of the application and ranks all that it may find, and no index of words helps it: nearly
 * every piece shares some two characters with a question, and under row-level security PostgreSQL compares words only after
 * it has read the row. With 10,000 pieces, the most an application may have (ADR-0006), it took 0.2 to 0.7 seconds, by the
 * length of the question.
 *
 * <p>The table is in parts by application, so every statement names the application, and then reads and writes its part alone.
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
     * Ranks every piece that the asker may see, and finds by the rank which share a word: comparing the words first takes as
     * long again. The rank goes after BM25, which is what search engines use: the sum over the question's words of how rare
     * each is times how much the piece says it, and a long piece counts for less, as it says more words by chance. How much it
     * says a word is PostgreSQL's ts_rank, where a word of the title counts twice, and the length divides the whole sum, which
     * favors short pieces more than BM25 does. So V-8 measured it. Words that are equally rare are ranked together, which comes
     * to the same and takes less time. Of pieces with the same rank, the shorter comes first.
     *
     * <p>How rare a word is was counted by {@link #count}. One it did not keep is in few pieces. Of an application that is yet
     * to be counted, or had no pieces then, it has nothing: then all words count alike, and a piece is long or short beside a
     * usual one.
     */
    private static final String FIND = """
            WITH counted AS MATERIALIZED (
                SELECT greatest(max(pieces), 1) AS pieces, coalesce(nullif(max(size), 0), %1$d) AS size
                FROM knowledge_word_totals WHERE tenant_id = ? AND application_id = ? AND tokenizer = ?),
            asked AS MATERIALIZED (
                SELECT string_agg(query, ' | ')::tsquery AS query,
                    count(*) * ln(1 + (pieces - among + 0.5::float8) / (among + 0.5::float8)) AS rarity
                FROM (SELECT a.query, c.pieces, coalesce(w.pieces, greatest(1, least(%2$d, c.pieces / 100) / 4)) AS among
                    FROM counted c CROSS JOIN unnest(?, ?) AS a (term, query)
                    LEFT JOIN knowledge_word_counts w
                        ON w.tenant_id = ? AND w.application_id = ? AND w.tokenizer = ? AND w.term = a.term) words
                GROUP BY pieces, among),
            ranked AS MATERIALIZED (
                SELECT document_id, version, position, size,
                    (SELECT sum(rarity * ts_rank('{0.5, 0.5, 0.5, 1}', terms, query)) FROM asked) AS score
                FROM knowledge_search_terms
                WHERE tenant_id = ? AND application_id = ? AND tokenizer = ?
                    AND %3$s)
            SELECT document_id, version, position FROM ranked WHERE score > 0
            ORDER BY score / (0.25 + 0.75 * size / (SELECT size FROM counted)) DESC, size, document_id, version, position LIMIT ?
            """;
    /** How many different words a piece has where nobody has counted them yet: about as many as one of 512 tokens has. */
    private static final int USUAL_SIZE = 250;
    /** A word in so many pieces is kept among the counts, or in fewer where there are not a hundred times as many pieces. */
    private static final int NOT_RARE = 20;

    /**
     * The tenant's applications whose words are to be counted: each that was last counted a day ago, and one whose documents
     * are others than were counted, when they have a fifth more or fewer pieces. So the words of what was deleted are gone
     * within a day too, whatever came and went during a count. An application without documents has the contents 0.
     */
    private static final String TO_COUNT = """
            SELECT coalesce(d.application_id, c.application_id) AS application_id, coalesce(d.contents, 0) AS contents
            FROM (SELECT application_id COLLATE "C" AS application_id, sum(pieces) AS pieces,
                    bit_xor(hashtextextended(document_id || ' ' || searchable_version, 0)) AS contents
                FROM knowledge_documents WHERE tenant_id = ? AND searchable_version IS NOT NULL GROUP BY 1) d
            FULL JOIN (SELECT * FROM knowledge_word_totals WHERE tenant_id = ? AND tokenizer = ?) c USING (application_id)
            WHERE c.counted_at < now() - interval '1 day' OR c.contents IS DISTINCT FROM coalesce(d.contents, 0)
                AND (c.pieces IS NULL OR 5 * abs(coalesce(d.pieces, 0) - c.pieces) >= c.pieces)
            ORDER BY 1
            """;
    /**
     * Holds the application's row first, so that of two workers one counts at a time. The second waits for a moment, and
     * then gives up: the next time does what it did not.
     */
    private static final String COUNT_PIECES = """
            INSERT INTO knowledge_word_totals AS t (tenant_id, application_id, tokenizer, pieces, size, contents)
            SELECT ?, ?, ?, count(*), coalesce(avg(size), 0), ? FROM knowledge_search_terms
            WHERE tenant_id = ? AND application_id = ? AND tokenizer = ?
            ON CONFLICT (tenant_id, application_id, tokenizer) DO UPDATE
                SET pieces = excluded.pieces, size = excluded.size, contents = excluded.contents, counted_at = now()
            """;
    private static final String FORGET_WORDS = """
            DELETE FROM knowledge_word_counts WHERE tenant_id = ? AND application_id = ? AND tokenizer = ?
            """;
    /** ts_stat reads what the query in its argument finds, as whoever calls it may. A piece may have come since the last statement. */
    private static final String COUNT_WORDS = """
            INSERT INTO knowledge_word_counts (tenant_id, application_id, tokenizer, term, pieces)
            SELECT t.tenant_id, t.application_id, t.tokenizer, s.word, least(s.ndoc, t.pieces)
            FROM knowledge_word_totals t, ts_stat(format('SELECT terms FROM knowledge_search_terms
                WHERE tenant_id = %%L AND application_id = %%L AND tokenizer = %%L', t.tenant_id, t.application_id, t.tokenizer)) s
            WHERE t.tenant_id = ? AND t.application_id = ? AND t.tokenizer = ? AND t.pieces > 0
                AND s.ndoc >= greatest(2, least(%d, t.pieces / 100))
            """.formatted(NOT_RARE);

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
        List<String> terms = SearchTerms.asked(question.text());
        if (terms.isEmpty()) {
            return List.of();
        }
        SearchScope scope = question.scope();
        List<Object> index = List.of(tenantId, scope.applicationId(), SearchTerms.TOKENIZER);
        List<Object> arguments = new ArrayList<>(index);
        arguments.addAll(List.of(terms, terms.stream().map(SearchTerms::quoted).toList()));
        arguments.addAll(index);
        arguments.addAll(index);
        arguments.addAll(Narrowing.arguments(tenantId, scope));
        arguments.add(question.limit());
        return database.inSearchTx(tenantId, tx -> tx.query(FIND.formatted(USUAL_SIZE, NOT_RARE, Narrowing.condition(scope)),
                row -> new Hit(row.string("document_id"), row.number("version"), row.number("position")), arguments.toArray()));
    }

    @Override
    public int count(String tenantId) {
        List<Uncounted> due = database.inTenantTx(tenantId, tx -> tx.query(TO_COUNT, row -> new Uncounted(row.string("application_id"),
                row.number("contents")), tenantId, tenantId, SearchTerms.TOKENIZER));
        int counted = 0;
        DatabaseException first = null;
        for (Uncounted one : due) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            try {
                count(tenantId, one);
                counted++;
            } catch (DatabaseException e) {
                first = first == null ? new DatabaseException("The words of " + one.applicationId() + " could not be counted", e) : first;
            }
        }
        if (first != null) {
            throw first;
        }
        return counted;
    }

    private void count(String tenantId, Uncounted one) {
        Object[] index = {tenantId, one.applicationId(), SearchTerms.TOKENIZER};
        database.inTenantTx(tenantId, tx -> {
            tx.update(COUNT_PIECES, tenantId, one.applicationId(), SearchTerms.TOKENIZER, one.contents(), tenantId,
                    one.applicationId(), SearchTerms.TOKENIZER);
            tx.update(FORGET_WORDS, index);
            return tx.update(COUNT_WORDS, index);
        });
    }

    /** @param contents stands for the versions of its documents */
    private record Uncounted(String applicationId, long contents) {
    }
}
