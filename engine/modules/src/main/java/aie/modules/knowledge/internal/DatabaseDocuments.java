package aie.modules.knowledge.internal;

import aie.core.Ids;
import aie.core.jobs.api.Jobs;
import aie.core.tenancy.api.Acl;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.Applications;
import aie.core.trust.api.DataClass;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.FileFormat;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import aie.ports.JobPort;
import aie.ports.Row;
import aie.ports.Tx;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link Documents} on the database. Row-level security keeps each tenant to its own rows, and every lookup also names the
 * caller's application and a knowledge base of it.
 *
 * <p>The job that takes a version in is started before the version is written, in two transactions of two modules. An
 * instance that stops in between leaves a job about nothing, which ends by itself, and never a version without a job. A job
 * that a newer version overtakes is canceled once that one is written; should this fail, it finds nothing to do.
 */
public final class DatabaseDocuments implements Documents {

    private static final String COLUMNS = """
            SELECT d.document_id, d.external_id, d.version, d.searchable_version, d.searchable_version IS NOT NULL AS ever_searchable,
                d.pieces, d.created_at, d.updated_at,
                v.job_id, v.title, v.url, v.locale, v.data_class, v.acl, v.content_hash, v.file_id,
                EXISTS (SELECT FROM knowledge_vector_jobs j
                    WHERE j.tenant_id = d.tenant_id AND j.document_id = d.document_id AND j.version = d.searchable_version
                        AND j.waits_for_budget) AS waits_for_budget,
                %s
            """.formatted(Attributes.COLUMNS);
    private static final String FIND = COLUMNS + """
            FROM knowledge_documents d
            JOIN knowledge_document_versions v
                ON v.tenant_id = d.tenant_id AND v.document_id = d.document_id AND v.version = d.version
            WHERE d.tenant_id = ? AND d.application_id = ? AND d.knowledge_base_id = ? AND d.external_id = ?
            """;
    /** The versions are looked up one by one, for the reason that {@link IndexRetrieval} gives. */
    private static final String LIST = COLUMNS + """
            FROM (
                SELECT * FROM knowledge_documents
                WHERE tenant_id = ? AND application_id = ? AND knowledge_base_id = ? AND external_id COLLATE "C" > ?
                ORDER BY external_id COLLATE "C" LIMIT ?) d
            CROSS JOIN LATERAL (
                SELECT * FROM knowledge_document_versions
                WHERE tenant_id = d.tenant_id AND document_id = d.document_id AND version = d.version OFFSET 0) v
            ORDER BY d.external_id COLLATE "C"
            """;
    /** How many pieces the application's documents have, in all of its knowledge bases but the removed ones. */
    private static final String PIECES = """
            SELECT coalesce(sum(d.pieces), 0) AS pieces FROM knowledge_documents d
            JOIN knowledge_bases b
                ON b.tenant_id = d.tenant_id AND b.application_id = d.application_id AND b.knowledge_base_id = d.knowledge_base_id
            WHERE d.tenant_id = ? AND d.application_id = ? AND b.removed_at IS NULL
            """;
    private static final String PIECES_OF_OTHERS = PIECES + """
                AND NOT (d.knowledge_base_id = ? AND d.external_id = ?)
            """;
    /** The text that was pushed last for the document. */
    private static final String TEXT = """
            SELECT v.content FROM knowledge_documents d
            JOIN knowledge_document_versions v
                ON v.tenant_id = d.tenant_id AND v.document_id = d.document_id AND v.version = d.version
            WHERE d.tenant_id = ? AND d.application_id = ? AND d.knowledge_base_id = ? AND d.external_id = ?
            """;
    /** Adds a document that is not there. It waits for another push that is adding the same, and then adds none. */
    private static final String ADD_DOCUMENT = """
            INSERT INTO knowledge_documents (document_id, tenant_id, application_id, knowledge_base_id, external_id, version, pieces)
            VALUES (?, ?, ?, ?, ?, 1, ?)
            ON CONFLICT (tenant_id, application_id, knowledge_base_id, external_id) DO NOTHING
            """;
    /**
     * Holds the document until the transaction ends, as its job does when it makes a version searchable. It is a statement
     * of its own, as only the next one sees what the transaction it waited for has written.
     */
    private static final String HOLD = """
            SELECT document_id FROM knowledge_documents
            WHERE tenant_id = ? AND application_id = ? AND knowledge_base_id = ? AND external_id = ? FOR UPDATE
            """;
    private static final String NEXT_VERSION = """
            UPDATE knowledge_documents SET version = version + 1, pieces = coalesce(?::integer, pieces), updated_at = now()
            WHERE document_id = ? RETURNING version
            """;
    /** The file that a document is made of: one of the application's that is whole, and that no other document has. */
    private static final String FILE = """
            SELECT f.content_hash, f.format FROM knowledge_files f
            WHERE f.tenant_id = ? AND f.application_id = ? AND f.file_id = ? AND f.stored_at IS NOT NULL
                AND ((f.taken_at IS NULL AND f.expires_at > now()) OR EXISTS (
                    SELECT FROM knowledge_document_versions v
                    JOIN knowledge_documents d ON d.tenant_id = v.tenant_id AND d.document_id = v.document_id
                    WHERE v.tenant_id = f.tenant_id AND v.file_id = f.file_id AND d.knowledge_base_id = ? AND d.external_id = ?))
            """;
    /** Gives the document the file, which it may have already. Of two that want one at once, the later waits here, and has it not. */
    private static final String TAKE_FILE = """
            UPDATE knowledge_files f SET taken_at = coalesce(f.taken_at, now())
            WHERE f.tenant_id = ? AND f.application_id = ? AND f.file_id = ? AND f.stored_at IS NOT NULL
                AND ((f.taken_at IS NULL AND f.expires_at > now()) OR EXISTS (
                    SELECT FROM knowledge_document_versions v
                    WHERE v.tenant_id = f.tenant_id AND v.file_id = f.file_id AND v.document_id = ?))
            """;
    private static final String CHANGE_FILE = """
            UPDATE knowledge_document_versions SET file_id = ? WHERE tenant_id = ? AND document_id = ? AND version = ?
            """;
    /** Takes away the version pushed before this one, unless it is the one that searches find. */
    private static final String REMOVE_OVERTAKEN = """
            DELETE FROM knowledge_document_versions v USING knowledge_documents d
            WHERE d.document_id = ? AND v.tenant_id = d.tenant_id AND v.document_id = d.document_id
                AND v.version IS DISTINCT FROM d.searchable_version
            """;
    /** Its versions and their pieces go with it, by their foreign keys. */
    private static final String REMOVE = """
            DELETE FROM knowledge_documents WHERE document_id = ?
            """;
    private static final String ADD_VERSION = """
            INSERT INTO knowledge_document_versions
                (tenant_id, application_id, document_id, version, job_id, title, url, locale, data_class, acl, content, file_id,
                    content_hash, attributes)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, %s)
            """.formatted(Attributes.OBJECT);
    private static final String CHANGE = """
            UPDATE knowledge_document_versions SET url = ?, locale = ?, data_class = ?, acl = ?, attributes = %s
            WHERE tenant_id = ? AND document_id = ? AND version = ?
            """.formatted(Attributes.OBJECT);
    private static final String CHANGED = """
            UPDATE knowledge_documents SET updated_at = now() WHERE document_id = ?
            """;
    /** Null leaves what is there. */
    private static final String CHANGE_ADDRESS = """
            UPDATE knowledge_document_versions SET url = coalesce(?, url), locale = coalesce(?, locale)
            WHERE tenant_id = ? AND document_id = ? AND version = ?
            """;
    private static final String CHANGE_ATTRIBUTES = """
            UPDATE knowledge_document_versions SET attributes = %s WHERE tenant_id = ? AND document_id = ? AND version = ?
            """.formatted(Attributes.OBJECT);

    private static final Logger LOG = LoggerFactory.getLogger(DatabaseDocuments.class);

    private final DatabasePort database;
    private final Jobs jobs;
    private final Applications applications;
    private final DataClass ceiling;

    /** @param ceiling the highest class that a model which answers takes */
    public DatabaseDocuments(DatabasePort database, Jobs jobs, Applications applications, DataClass ceiling) {
        this.database = database;
        this.jobs = jobs;
        this.applications = applications;
        this.ceiling = ceiling;
    }

    @Override
    public Pushed push(Owner caller, String knowledgeBase, String externalId, Content content) {
        if (!EXTERNAL_ID.matcher(externalId).matches()) {
            throw new IllegalArgumentException("A document needs an ID of the host's");
        }
        requireAcl(content.acl());
        Said said = new Said(content.url(), content.locale(),
                content.dataClass() == null ? applications.defaultDataClass(caller) : content.dataClass(), content.acl(),
                content.attributes());
        Optional<Place> there = database.inTenantTx(caller.tenantId(), tx -> place(tx, caller, knowledgeBase, externalId));
        if (there.isEmpty()) {
            return new Pushed.NoKnowledgeBase();
        }
        Place place = there.get();
        Optional<Came> came = came(place, content);
        if (came.isEmpty()) {
            return new Pushed.NoFile();
        }
        try {
            return push(place, content, said, came.get());
        } catch (NoFile taken) {
            return new Pushed.NoFile();
        }
    }

    /** @throws NoFile when another document has taken its file meanwhile. Then nothing of the push stays */
    private Pushed push(Place place, Content content, Said said, Came came) {
        String hash = came.hash();
        Owner caller = place.caller();
        Optional<Found> before = database.inTenantTx(caller.tenantId(), tx -> find(tx, place));
        // A new one that no model may read could never be used. One that is there may be raised so high, and is used no more.
        boolean aboveCeiling = said.dataClass().compareTo(ceiling) > 0;
        if (before.isEmpty() && aboveCeiling) {
            return new Pushed.AboveCeiling(said.dataClass(), ceiling);
        }
        if (before.isPresent() && before.get().hash().equals(hash) && isTakenIn(caller, before.get().document())) {
            Document last = before.get().document();
            boolean nothingNew = said.equals(Said.of(last)) && Objects.equals(content.fileId(), before.get().fileId());
            Optional<Changed> same = nothingNew ? Optional.of(new Changed(last, last))
                    : database.inTenantTx(caller.tenantId(), tx -> held(tx, place).filter(now -> now.isVersionOf(before.get()))
                            .map(now -> sayOf(tx, place, now, content, said)));
            if (same.isPresent()) {
                return new Pushed.Taken(logged(caller, same.get()));
            }
            // Another push or a removal came in between, and so before this one.
        }
        // How many a file has shows when its job has read it.
        Integer pieces = content.text() == null ? null : Integer.valueOf(Chunks.about(content.text()));
        Optional<Pushed> over = pieces == null ? Optional.empty() : overLimit(place, pieces);
        if (over.isPresent()) {
            return over.get();
        }
        int seen = before.map(found -> found.document().version()).orElse(0);
        String jobId = jobs.start(caller, DocumentIngestion.TYPE, came.line());
        Written done;
        try {
            done = database.inTenantTx(caller.tenantId(), tx -> write(tx, place, content, said, hash, pieces, jobId, seen));
        } catch (NoFile taken) {
            cancel(caller, jobId);
            throw taken;
        }
        if (done.needless() != null) {
            cancel(caller, done.needless());
        }
        if (done.changed() != null) {
            logged(caller, done.changed());
        }
        return done.pushed();
    }

    /**
     * Writes the next version of the document, or the first.
     *
     * @param seen the version that was there when the push came, or 0
     * @throws NoFile as above
     */
    private Written write(Tx tx, Place place, Content content, Said said, String hash, Integer pieces, String jobId, int seen) {
        Owner caller = place.caller();
        boolean aboveCeiling = said.dataClass().compareTo(ceiling) > 0;
        if (!place(tx, caller, place.knowledgeBase(), place.externalId()).equals(Optional.of(place))) {
            return new Written(new Pushed.NoKnowledgeBase(), null, jobId); // The knowledge base was removed in between.
        }
        String documentId = Ids.next("doc");
        long version = 1;
        Document overtaken = null;
        while (aboveCeiling || tx.update(ADD_DOCUMENT, documentId, caller.tenantId(), caller.applicationId(), place.baseId(),
                place.externalId(), pieces == null ? 1 : pieces) == 0) {
            Optional<Found> now = held(tx, place);
            if (now.isEmpty()) {
                // It was removed in between, so there is one to add after all.
                if (aboveCeiling) {
                    return new Written(new Pushed.AboveCeiling(said.dataClass(), ceiling), null, jobId);
                }
                continue;
            }
            overtaken = now.get().document();
            if (overtaken.version() > seen && now.get().hash().equals(hash)) {
                // The same text came twice at once, and the other was first.
                Changed changed = sayOf(tx, place, now.get(), content, said);
                return new Written(new Pushed.Taken(changed.now()), changed, jobId);
            }
            documentId = now.get().id();
            version = tx.query(NEXT_VERSION, row -> row.number("version"), pieces, documentId).getFirst();
            break;
        }
        // Before the version that it overtakes goes, with which the document may have the file.
        takeFile(tx, caller, documentId, content.fileId());
        tx.update(REMOVE_OVERTAKEN, documentId);
        Attributes.Columns attributes = Attributes.columns(said.attributes());
        tx.update(ADD_VERSION, caller.tenantId(), caller.applicationId(), documentId, version, jobId, content.title(), said.url(),
                said.locale(), said.dataClass().wireName(), said.acl(), content.text(), content.fileId(), hash, attributes.names(),
                attributes.types(), attributes.values());
        if (overtaken != null && overtaken.searchableVersion() != null) {
            Readers.narrow(tx, caller.tenantId(), documentId, overtaken.searchableVersion(), said.dataClass(), said.acl());
        }
        Document now = find(tx, place).orElseThrow().document();
        return new Written(new Pushed.Taken(now), overtaken == null ? null : new Changed(overtaken, now),
                overtaken == null || overtaken.isSearchable() ? null : overtaken.jobId());
    }

    private static void takeFile(Tx tx, Owner caller, String documentId, String fileId) {
        if (fileId != null && tx.update(TAKE_FILE, caller.tenantId(), caller.applicationId(), fileId, documentId) == 0) {
            throw new NoFile();
        }
    }

    /**
     * {@link #say}, of a push that says the same as the one before. It may have come in another file, which takes the place of
     * the one before, as the host may send that one from now on.
     */
    private static Changed sayOf(Tx tx, Place place, Found now, Content content, Said said) {
        if (!Objects.equals(content.fileId(), now.fileId())) {
            takeFile(tx, place.caller(), now.id(), content.fileId());
            tx.update(CHANGE_FILE, content.fileId(), place.caller().tenantId(), now.id(), now.document().version());
        }
        return say(tx, place, now, said);
    }

    private static void requireAcl(List<String> acl) {
        if (!Acl.isOne(acl)) {
            throw new IllegalArgumentException("A document needs an acl of 1 to " + Acl.MAX_ENTRIES + " entries, each " + Acl.ENTRY);
        }
    }

    @Override
    public Optional<Document> change(Owner caller, String knowledgeBase, String externalId, Change change) {
        if (change.acl() != null) {
            requireAcl(change.acl());
        }
        return database.inTenantTx(caller.tenantId(), tx -> place(tx, caller, knowledgeBase, externalId)
                .flatMap(place -> held(tx, place).map(now -> {
                    Document latest = now.document();
                    if (latest.searchableVersion() != null && !latest.isSearchable()) {
                        // Unlike in a push, these do not come with the newer text, and so do not wait for it.
                        tx.update(CHANGE_ADDRESS, change.url(), change.locale(), caller.tenantId(), now.id(), latest.searchableVersion());
                        if (change.attributes() != null) {
                            Attributes.Columns attributes = Attributes.columns(change.attributes());
                            tx.update(CHANGE_ATTRIBUTES, attributes.names(), attributes.types(), attributes.values(), caller.tenantId(),
                                    now.id(), latest.searchableVersion());
                        }
                    }
                    return say(tx, place, now, Said.of(latest).with(change));
                }))).map(changed -> logged(caller, changed));
    }

    /**
     * From now on the host says this of the document, which is held. That is so for the version that was pushed last, and for
     * the one that searches find while it is another, whose readers only get fewer by it.
     */
    private static Changed say(Tx tx, Place place, Found now, Said said) {
        Document latest = now.document();
        if (said.equals(Said.of(latest))) {
            return new Changed(latest, latest);
        }
        String tenantId = place.caller().tenantId();
        Attributes.Columns attributes = Attributes.columns(said.attributes());
        tx.update(CHANGE, said.url(), said.locale(), said.dataClass().wireName(), said.acl(), attributes.names(), attributes.types(),
                attributes.values(), tenantId, now.id(), latest.version());
        tx.update(CHANGED, now.id());
        if (latest.isSearchable()) {
            // Searches go by these rows, and are slower while many of them are new, as after a change of all documents.
            if (!said.isForThoseOf(latest)) {
                Readers.set(tx, tenantId, now.id(), latest.version());
            }
        } else if (latest.searchableVersion() != null) {
            Readers.narrow(tx, tenantId, now.id(), latest.searchableVersion(), said.dataClass(), said.acl());
        }
        return new Changed(latest, find(tx, place).orElseThrow().document());
    }

    /** Nothing else tells afterwards whose key let others see it. */
    private static Document logged(Owner caller, Changed changed) {
        Document now = changed.now();
        if (!Said.of(now).isForThoseOf(changed.before())) {
            LOG.info("The acl or the data class of the document {} in {} of the application {} was changed with the key {}",
                    now.externalId(), now.knowledgeBase(), caller.applicationId(), caller.keyId());
        }
        return now;
    }

    /**
     * Whether a document of about so many pieces is too much for the application. One in place of another with as many is not,
     * so that what is wrong can always be put right. The limit keeps the application's searches fast, and is no matter of
     * money, so it is not exact: pushes at the same moment do not see each other, and until its job has cut it, a document
     * of nothing but codes or rare characters counts as a quarter of what it has.
     */
    private Optional<Pushed> overLimit(Place place, int pieces) {
        return database.inTenantTx(place.caller().tenantId(), tx -> {
            long all = pieces + tx.query(PIECES_OF_OTHERS, row -> row.number("pieces"), place.names()).getFirst();
            if (all <= MAX_PIECES) {
                return Optional.empty();
            }
            return pieces > before(tx, place) ? Optional.of(new Pushed.OverLimit(all)) : Optional.empty();
        });
    }

    /** About how many pieces the document has by what was pushed last, or 0 when there is none. */
    private static long before(Tx tx, Place place) {
        Optional<Document> document = find(tx, place).map(Found::document);
        Optional<String> text = tx.query(TEXT, row -> Optional.ofNullable(row.string("content")), place.names()).stream().findFirst()
                .flatMap(Function.identity());
        // By the same count as the newer text. What a file says is not at hand, so there it is what its job found.
        return text.map(said -> (long) Chunks.about(said)).orElseGet(() -> document.map(there -> (long) there.pieces()).orElse(0L));
    }

    /** What was asked is done by now, so it fails no more: a job that is not canceled here ends by itself. */
    private void cancel(Owner caller, String jobId) {
        try {
            jobs.cancel(caller, jobId);
        } catch (DatabaseException e) {
            LOG.warn("The job {} of {} has nothing to do now, but could not be canceled: {}", jobId, caller.tenantId(), e.toString());
        }
    }

    /** Whether the latest version is searchable, or a job is still at it. */
    private boolean isTakenIn(Owner caller, Document document) {
        return document.isSearchable()
                || jobs.find(caller, document.jobId()).filter(job -> job.status().underWay()).isPresent();
    }

    @Override
    public Optional<Document> find(Owner caller, String knowledgeBase, String externalId) {
        return database.inTenantTx(caller.tenantId(), tx -> place(tx, caller, knowledgeBase, externalId)
                .flatMap(place -> find(tx, place))).map(Found::document);
    }

    @Override
    public Optional<List<Document>> list(Owner caller, String knowledgeBase, String after, int limit) {
        return database.inTenantTx(caller.tenantId(), tx -> DatabaseKnowledgeBases.id(tx, caller, knowledgeBase).map(base ->
                tx.query(LIST, row -> Found.of(knowledgeBase, row).document(), caller.tenantId(), caller.applicationId(), base, after,
                        limit)));
    }

    @Override
    public long pieces(Owner caller) {
        return database.inTenantTx(caller.tenantId(), tx ->
                tx.query(PIECES, row -> row.number("pieces"), caller.tenantId(), caller.applicationId())).getFirst();
    }

    /** A job that is about to make a version of it searchable holds the document too, so it is either done or finds nothing. */
    @Override
    public boolean remove(Owner caller, String knowledgeBase, String externalId) {
        Optional<Document> removed = database.inTenantTx(caller.tenantId(), tx ->
                place(tx, caller, knowledgeBase, externalId).flatMap(place -> held(tx, place)).map(found -> {
                    tx.update(REMOVE, found.id());
                    return found.document();
                }));
        // Nothing else tells afterwards whose key it was.
        removed.ifPresent(document -> LOG.info("The document {} in {} of the application {} was removed with the key {}", externalId,
                knowledgeBase, caller.applicationId(), caller.keyId()));
        removed.filter(document -> !document.isSearchable()).ifPresent(document -> cancel(caller, document.jobId()));
        return removed.isPresent();
    }

    /** Empty when the application has no such knowledge base. */
    private static Optional<Place> place(Tx tx, Owner caller, String knowledgeBase, String externalId) {
        return DatabaseKnowledgeBases.id(tx, caller, knowledgeBase).map(id -> new Place(caller, id, knowledgeBase, externalId));
    }

    /** The document as it is once nobody else is changing it, and stays until the transaction ends. Empty when there is none. */
    private static Optional<Found> held(Tx tx, Place place) {
        return tx.query(HOLD, row -> row.string("document_id"), place.names()).isEmpty() ? Optional.empty() : find(tx, place);
    }

    private static Optional<Found> find(Tx tx, Place place) {
        return tx.query(FIND, row -> Found.of(place.knowledgeBase(), row), place.names()).stream().findFirst();
    }

    /** The hash of what the document says, or empty when it is in a file that is not there for it. */
    /** What a push brings, or empty when it names a file that this document cannot have. */
    private Optional<Came> came(Place place, Content content) {
        if (content.fileId() == null) {
            return Optional.of(new Came(hash(content.title(), content.text()), JobPort.Line.ORDINARY));
        }
        Owner caller = place.caller();
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(FILE,
                row -> new Came(hash(content.title(), "file", row.string("content_hash")),
                        FileFormat.fromWireName(row.string("format")).isParsed() ? JobPort.Line.FILES : JobPort.Line.ORDINARY),
                caller.tenantId(), caller.applicationId(), content.fileId(), place.baseId(), place.externalId())).stream().findFirst();
    }

    /**
     * What a push brings.
     *
     * @param hash of all that its job takes in
     * @param line where that job waits
     */
    private record Came(String hash, JobPort.Line line) {
    }

    /**
     * One hash of all that a job takes in: the title, which goes into the index with every piece, and the text or the file's own
     * hash. Each comes with its length, so that no two pushes run together to the same.
     */
    private static String hash(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                digest.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java has SHA-256", e);
        }
    }

    /**
     * Where a document is, or is to be.
     *
     * @param baseId the engine's ID of the knowledge base
     */
    private record Place(Owner caller, String baseId, String knowledgeBase, String externalId) {

        /** What a statement finds it by, in the order of the unique constraint. */
        Object[] names() {
            return new Object[] {caller.tenantId(), caller.applicationId(), baseId, externalId};
        }
    }

    /**
     * What a push came to.
     *
     * @param changed what it changed of a document that was there, or null
     * @param needless a job that has nothing to do now, or null
     */
    private record Written(Pushed pushed, Changed changed, String needless) {
    }

    /** Rolls back what was written of a push whose file is not there for it. It carries no stack. */
    private static final class NoFile extends RuntimeException {

        private static final long serialVersionUID = 1L;

        NoFile() {
            super("The file is not there for this document", null, false, false);
        }
    }

    /** A document as it was, read while nobody else could change it, and as it is now. */
    private record Changed(Document before, Document now) {
    }

    /** What a host says of a document beside its text. It takes effect without a job. */
    private record Said(String url, String locale, DataClass dataClass, List<String> acl, Map<String, Object> attributes) {

        static Said of(Document document) {
            return new Said(document.url(), document.locale(), document.dataClass(), document.acl(), document.attributes());
        }

        /** Whether it names the same readers and the same class. */
        boolean isForThoseOf(Document document) {
            return acl.equals(document.acl()) && dataClass == document.dataClass();
        }

        Said with(Change change) {
            return new Said(change.url() == null ? url : change.url(), change.locale() == null ? locale : change.locale(),
                    change.dataClass() == null ? dataClass : change.dataClass(), change.acl() == null ? acl : change.acl(),
                    change.attributes() == null ? attributes : change.attributes());
        }
    }

    /**
     * @param id the engine's own ID of it
     * @param fileId the file that holds what it says, or null
     */
    private record Found(String id, Document document, String hash, String fileId) {

        /** Whether it is the same push still, whatever has been said of it since. */
        boolean isVersionOf(Found before) {
            return id.equals(before.id) && document.version() == before.document.version();
        }

        static Found of(String knowledgeBase, Row row) {
            return new Found(row.string("document_id"), new Document(knowledgeBase, row.string("external_id"), row.string("title"), row.string("url"),
                    row.string("locale"), DataClass.fromWireName(row.string("data_class")).orElseThrow(),
                    row.strings("acl"), Attributes.of(row), Math.toIntExact(row.number("version")), searchable(row),
                    Math.toIntExact(row.number("pieces")), row.string("job_id"), row.time("created_at"), row.time("updated_at"), row.flag("waits_for_budget")),
                    row.string("content_hash"), row.string("file_id"));
        }

        private static Integer searchable(Row row) {
            return row.flag("ever_searchable") ? Math.toIntExact(row.number("searchable_version")) : null;
        }
    }
}
