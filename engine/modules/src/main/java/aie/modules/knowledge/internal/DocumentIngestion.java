package aie.modules.knowledge.internal;

import aie.core.jobs.api.JobHandler;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.FileFormat;
import aie.ports.BlobException;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import aie.ports.ParserPort.Parsed;
import aie.ports.Row;
import aie.ports.SearchPort;
import aie.ports.Tx;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Takes a pushed version of a document in (blueprint 11.1): cuts it into pieces, puts them into the search index, and then
 * publishes them in place of the ones before, all in one transaction. A search returns only what is published ({@link
 * IndexRetrieval}), so it finds one version whole and never two or none.
 */
public final class DocumentIngestion implements JobHandler {

    public static final String TYPE = "document_ingestion";

    private static final String READ = """
            SELECT v.document_id, v.version, v.title, v.content, v.file_id, f.format, coalesce(f.size, 0) AS size, d.application_id
            FROM knowledge_document_versions v
            LEFT JOIN knowledge_files f ON f.tenant_id = v.tenant_id AND f.file_id = v.file_id
            JOIN knowledge_documents d ON d.tenant_id = v.tenant_id AND d.document_id = v.document_id
            JOIN knowledge_bases b
                ON b.tenant_id = d.tenant_id AND b.application_id = d.application_id AND b.knowledge_base_id = d.knowledge_base_id
                    AND b.removed_at IS NULL
            WHERE v.tenant_id = ? AND v.job_id = ?
            """;
    /** Holds the document until the transaction ends, as a push does, so neither comes between the other's statements. */
    private static final String HOLD = """
            SELECT version, searchable_version IS NOT DISTINCT FROM version AS searchable
            FROM knowledge_documents WHERE tenant_id = ? AND document_id = ? FOR UPDATE
            """;
    private static final String ADD_CHUNKS = """
            INSERT INTO knowledge_chunks (tenant_id, document_id, version, position, content) VALUES
            """;
    /** How many pieces one statement adds: the largest document has thousands, and a transaction ends within seconds. */
    private static final int AT_ONCE = 200;
    /**
     * How many pieces the application's other documents have, and how many this one has that searches find, in whose place
     * the version comes.
     */
    private static final String PIECES = """
            SELECT coalesce(sum(d.pieces) FILTER (WHERE d.document_id <> ?), 0)::bigint AS others,
                (SELECT count(*) FROM knowledge_chunks c JOIN knowledge_documents own
                    ON own.tenant_id = c.tenant_id AND own.document_id = c.document_id AND own.searchable_version = c.version
                    WHERE own.tenant_id = ? AND own.document_id = ?) AS before
            FROM knowledge_documents d
            JOIN knowledge_bases b
                ON b.tenant_id = d.tenant_id AND b.application_id = d.application_id AND b.knowledge_base_id = d.knowledge_base_id
            WHERE d.tenant_id = ? AND d.application_id = ? AND b.removed_at IS NULL
            """;
    private static final String MAKE_SEARCHABLE = """
            UPDATE knowledge_documents SET searchable_version = ?, pieces = ? WHERE tenant_id = ? AND document_id = ?
            """;
    /** Its pieces go with it, and so does who might see it. */
    private static final String REMOVE_BEFORE = """
            DELETE FROM knowledge_document_versions WHERE tenant_id = ? AND document_id = ? AND version < ?
            """;

    private static final String TOO_MANY = "knowledge_limit_exceeded";

    private static final Logger LOG = LoggerFactory.getLogger(DocumentIngestion.class);

    private final DatabasePort database;
    private final SearchPort index;
    private final ToLongFunction<String> tokens;
    private final Optional<DocumentVectors> vectors;
    private final FileTexts files;
    /** One large text at a time, as the worker holds it in memory several times over while it cuts it. */
    private final Semaphore large = new Semaphore(1);

    /**
     * @param tokens counts the tokens of a text
     * @param vectors makes the vectors of what is published, or empty where the region offers none
     * @param files reads the documents that come as files
     */
    public DocumentIngestion(DatabasePort database, SearchPort index, ToLongFunction<String> tokens,
            Optional<DocumentVectors> vectors, FileTexts files) {
        this.database = database;
        this.index = index;
        this.tokens = tokens;
        this.vectors = vectors;
        this.files = files;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Outcome run(String tenantId, String jobId) {
        List<Version> pushed = read(tenantId, jobId);
        if (pushed.isEmpty()) {
            return Outcome.MISSING;
        }
        Version version = pushed.getFirst();
        try {
            if (version.fileId() == null) {
                return takeIn(tenantId, jobId, version, Chunks.of(version.text(), tokens));
            }
            return version.format().isParsed() ? parse(tenantId, jobId, version) : read(tenantId, jobId, version);
        } catch (BlobException e) {
            LOG.warn("The document {} of {} waits for its file", version.documentId(), tenantId, e);
            return Outcome.LATER;
        }
    }

    /** A file of plain text. A large one leaves its thread to others until it is its turn. */
    private Outcome read(String tenantId, String jobId, Version version) {
        if (!FileFormat.isLarge(version.size())) {
            return takeIn(tenantId, jobId, version, cut(tenantId, version, files.ofText(tenantId, version.fileId())));
        }
        if (!large.tryAcquire()) {
            return Outcome.BUSY;
        }
        try {
            return takeIn(tenantId, jobId, version, cut(tenantId, version, files.ofText(tenantId, version.fileId())));
        } finally {
            large.release();
        }
    }

    /**
     * A file that the parser reads. The line for files has its own threads, so this may wait for that, and for its turn after.
     * The pages of a PDF that are pictures take much longer than the others. So they are read first, some in each run, and the
     * files that wait have their turn in between.
     */
    private Outcome parse(String tenantId, String jobId, Version version) {
        String fileId = version.fileId();
        List<Integer> unread = database.inTenantTx(tenantId, tx -> ScannedPages.unread(tx, tenantId, fileId));
        if (!unread.isEmpty()) {
            return of(files.recognize(tenantId, fileId, version.size(), unread), tenantId, version, read -> {
                List<String> texts = files.ofPictures(read.html());
                database.inTenantTx(tenantId, tx -> {
                    ScannedPages.set(tx, tenantId, fileId, unread.subList(0, texts.size()), texts);
                    return null;
                });
                return Outcome.MORE;
            });
        }
        return of(files.parse(tenantId, fileId, version.format(), version.size()), tenantId, version, read -> {
            Map<Integer, String> pictures = read.pictures().isEmpty() ? Map.of()
                    : database.inTenantTx(tenantId, tx -> ScannedPages.texts(tx, tenantId, fileId));
            if (!pictures.keySet().containsAll(read.pictures())) {
                database.inTenantTx(tenantId, tx -> {
                    ScannedPages.note(tx, tenantId, fileId, read.pictures());
                    return null;
                });
                return Outcome.MORE;
            }
            if (!FileFormat.isLarge(FileTexts.length(read.html(), pictures))) {
                return takeIn(tenantId, jobId, version, cut(tenantId, version, files.ofPages(read.html(), pictures)));
            }
            large.acquireUninterruptibly();
            try {
                return takeIn(tenantId, jobId, version, cut(tenantId, version, files.ofPages(read.html(), pictures)));
            } finally {
                large.release();
            }
        });
    }

    /** What is to be done with what the parser read, or what comes of it that it did not read. */
    private static Outcome of(Parsed parsed, String tenantId, Version version, Function<Parsed.Pages, Outcome> then) {
        return switch (parsed) {
            case Parsed.Pages read -> then.apply(read);
            case Parsed.Refused refused -> throw new Failed(switch (refused.reason()) {
                case ENCRYPTED -> "file_encrypted";
                case UNREADABLE -> "file_unreadable";
                case TOO_LARGE -> "file_too_large";
            });
            case Parsed.Busy busy -> Outcome.BUSY;
            case Parsed.Absent absent -> {
                // It starts anew within seconds when a file made it stop, so its files look again as soon as for their turn.
                LOG.warn("The document {} of {} waits, as no parser of files answers", version.documentId(), tenantId);
                yield Outcome.BUSY;
            }
        };
    }

    private Outcome takeIn(String tenantId, String jobId, Version version, List<String> chunks) {
        try {
            index.add(tenantId, version.source(), chunks);
        } catch (DatabaseException e) {
            if (read(tenantId, jobId).isEmpty()) {
                return Outcome.MISSING; // It was removed or pushed again meanwhile, and then the index refuses it.
            }
            throw e;
        }
        Outcome published = database.inTenantTx(tenantId, tx -> publish(tx, tenantId, version, chunks));
        if (published == Outcome.DONE) {
            // Should this fail, the job runs again, finds the version published, and comes here once more.
            vectors.ifPresent(made -> made.startFor(tenantId, version.source().applicationId(), version.documentId(), version.number()));
        }
        return published;
    }

    /**
     * The push looked already whether a text that came with it is too much, by about how many pieces that has. What a file holds
     * shows only now, and may be fifty times as much, so here they are counted.
     */
    private List<String> cut(String tenantId, Version version, String text) {
        List<String> chunks = Chunks.of(text, tokens, Documents.MAX_PIECES).orElseThrow(() -> new Failed(TOO_MANY));
        boolean fits = database.inTenantTx(tenantId, tx -> tx.query(PIECES,
                row -> chunks.size() + row.number("others") <= Documents.MAX_PIECES || chunks.size() <= row.number("before"),
                version.documentId(), tenantId, version.documentId(), tenantId, version.source().applicationId())).getFirst();
        if (!fits) {
            throw new Failed(TOO_MANY);
        }
        return chunks;
    }

    private List<Version> read(String tenantId, String jobId) {
        return database.inTenantTx(tenantId, tx -> tx.query(READ, Version::of, tenantId, jobId));
    }

    /** Nothing changes when the document was removed or pushed again meanwhile, or when another run was first. */
    private static Outcome publish(Tx tx, String tenantId, Version version, List<String> chunks) {
        List<Held> held = tx.query(HOLD, Held::of, tenantId, version.documentId());
        if (held.isEmpty() || held.getFirst().version() != version.number()) {
            return Outcome.MISSING;
        }
        if (!held.getFirst().searchable()) {
            for (int from = 0; from < chunks.size(); from += AT_ONCE) {
                add(tx, tenantId, version, chunks.subList(from, Math.min(chunks.size(), from + AT_ONCE)), from + 1);
            }
            tx.update(MAKE_SEARCHABLE, version.number(), chunks.size(), tenantId, version.documentId());
            Readers.set(tx, tenantId, version.documentId(), version.number());
            tx.update(REMOVE_BEFORE, tenantId, version.documentId(), version.number());
        }
        return Outcome.DONE;
    }

    /** @param first the position of the first of these pieces */
    private static void add(Tx tx, String tenantId, Version version, List<String> chunks, int first) {
        List<Object> values = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            values.addAll(List.of(tenantId, version.documentId(), version.number(), first + i, chunks.get(i)));
        }
        tx.update(ADD_CHUNKS + String.join(", ", Collections.nCopies(chunks.size(), "(?, ?, ?, ?, ?)")), values.toArray());
    }

    /**
     * @param source what the index is told of it
     * @param text or null, when it is in the file
     * @param size of the file, or 0
     */
    private record Version(SearchPort.Version source, String text, String fileId, FileFormat format, long size) {

        static Version of(Row row) {
            return new Version(new SearchPort.Version(row.string("application_id"), row.string("document_id"), row.number("version"),
                    row.string("title")), row.string("content"), row.string("file_id"),
                    row.string("format") == null ? null : FileFormat.fromWireName(row.string("format")), row.number("size"));
        }

        String documentId() {
            return source.documentId();
        }

        long number() {
            return source.number();
        }
    }

    private record Held(long version, boolean searchable) {

        static Held of(Row row) {
            return new Held(row.number("version"), row.flag("searchable"));
        }
    }
}
