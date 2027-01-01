package aie.modules.knowledge.internal;

import aie.core.Ids;
import aie.core.jobs.api.Jobs;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.Applications;
import aie.core.trust.api.DataClass;
import aie.modules.knowledge.api.Documents;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import aie.ports.Row;
import aie.ports.Tx;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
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

    private static final String FIND = """
            SELECT d.external_id, d.version, d.searchable_version, d.searchable_version IS NOT NULL AS ever_searchable, d.created_at,
                d.updated_at,
                v.job_id, v.title, v.url, v.locale, v.data_class, v.acl, v.content_hash
            FROM knowledge_documents d
            JOIN knowledge_document_versions v
                ON v.tenant_id = d.tenant_id AND v.document_id = d.document_id AND v.version = d.version
            WHERE d.tenant_id = ? AND d.application_id = ? AND d.knowledge_base_id = ? AND d.external_id = ?
            """;
    /** How many pieces the application's other documents have, in all of its knowledge bases but the removed ones. */
    private static final String PIECES = """
            SELECT coalesce(sum(d.pieces), 0) AS pieces FROM knowledge_documents d
            JOIN knowledge_bases b
                ON b.tenant_id = d.tenant_id AND b.application_id = d.application_id AND b.knowledge_base_id = d.knowledge_base_id
            WHERE d.tenant_id = ? AND d.application_id = ? AND NOT (d.knowledge_base_id = ? AND d.external_id = ?)
                AND b.removed_at IS NULL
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
            UPDATE knowledge_documents SET version = version + 1, pieces = ?, updated_at = now()
            WHERE document_id = ? RETURNING version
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
                (tenant_id, application_id, document_id, version, job_id, title, url, locale, data_class, acl, content, content_hash)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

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
        if (content.acl().isEmpty() || content.acl().size() > MAX_READERS
                || !content.acl().stream().allMatch(reader -> READER.matcher(reader).matches())) {
            throw new IllegalArgumentException("A document needs an acl of 1 to " + MAX_READERS + " entries, each " + READER);
        }
        DataClass dataClass = content.dataClass() == null ? applications.defaultDataClass(caller) : content.dataClass();
        if (dataClass.compareTo(ceiling) > 0) {
            return new Pushed.AboveCeiling(dataClass, ceiling);
        }
        String hash = hash(content, dataClass);
        Optional<Place> there = database.inTenantTx(caller.tenantId(), tx -> place(tx, caller, knowledgeBase, externalId));
        if (there.isEmpty()) {
            return new Pushed.NoKnowledgeBase();
        }
        Place place = there.get();
        Optional<Found> before = database.inTenantTx(caller.tenantId(), tx -> find(tx, place));
        if (before.isPresent() && before.get().hash().equals(hash) && isTakenIn(caller, before.get().document())) {
            return new Pushed.Taken(before.get().document());
        }
        int pieces = Chunks.about(content.text());
        Optional<Pushed> over = overLimit(place, pieces);
        if (over.isPresent()) {
            return over.get();
        }
        int seen = before.map(found -> found.document().version()).orElse(0);
        String jobId = jobs.start(caller, DocumentIngestion.TYPE);
        Optional<Written> done = database.inTenantTx(caller.tenantId(), tx -> {
            if (!place(tx, caller, knowledgeBase, externalId).equals(there)) {
                return Optional.empty(); // The knowledge base was removed in between.
            }
            String documentId = Ids.next("doc");
            long version = 1;
            Document overtaken = null;
            while (tx.update(ADD_DOCUMENT, documentId, caller.tenantId(), caller.applicationId(), place.baseId(), externalId, pieces) == 0) {
                List<String> held = hold(tx, place);
                if (held.isEmpty()) {
                    continue; // It was removed in between, so there is one to add after all.
                }
                Found now = find(tx, place).orElseThrow();
                if (now.document().version() > seen && now.hash().equals(hash)) {
                    return Optional.of(new Written(now.document(), jobId)); // The same push came twice at once, and the other was first.
                }
                documentId = held.getFirst();
                version = tx.query(NEXT_VERSION, row -> row.number("version"), pieces, documentId).getFirst();
                overtaken = now.document();
                break;
            }
            tx.update(REMOVE_OVERTAKEN, documentId);
            tx.update(ADD_VERSION, caller.tenantId(), caller.applicationId(), documentId, version, jobId, content.title(), content.url(),
                    content.locale(), dataClass.wireName(), content.acl(), content.text(), hash);
            return Optional.of(new Written(find(tx, place).orElseThrow().document(),
                    overtaken == null || overtaken.isSearchable() ? null : overtaken.jobId()));
        });
        String needless = done.isPresent() ? done.get().needless() : jobId;
        if (needless != null) {
            cancel(caller, needless);
        }
        return done.<Pushed>map(written -> new Pushed.Taken(written.document())).orElseGet(Pushed.NoKnowledgeBase::new);
    }

    /**
     * Whether a document of about so many pieces is too much for the application. One in place of another with as many is not,
     * so that what is wrong can always be put right. The limit keeps the application's searches fast, and is no matter of
     * money, so it is not exact: pushes at the same moment do not see each other, and until its job has cut it, a document
     * of nothing but codes or rare characters counts as a quarter of what it has.
     */
    private Optional<Pushed> overLimit(Place place, int pieces) {
        return database.inTenantTx(place.caller().tenantId(), tx -> {
            long all = pieces + tx.query(PIECES, row -> row.number("pieces"), place.names()).getFirst();
            if (all <= MAX_PIECES) {
                return Optional.empty();
            }
            List<String> before = tx.query(TEXT, row -> row.string("content"), place.names());
            boolean more = before.isEmpty() || pieces > Chunks.about(before.getFirst());
            return more ? Optional.of(new Pushed.OverLimit(all)) : Optional.empty();
        });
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

    /** A job that is about to make a version of it searchable holds the document too, so it is either done or finds nothing. */
    @Override
    public boolean remove(Owner caller, String knowledgeBase, String externalId) {
        Optional<Document> removed = database.inTenantTx(caller.tenantId(), tx -> {
            Optional<Place> place = place(tx, caller, knowledgeBase, externalId);
            List<String> held = place.map(there -> hold(tx, there)).orElse(List.of());
            if (held.isEmpty()) {
                return Optional.empty();
            }
            Document document = find(tx, place.get()).orElseThrow().document();
            tx.update(REMOVE, held.getFirst());
            return Optional.of(document);
        });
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

    private static List<String> hold(Tx tx, Place place) {
        return tx.query(HOLD, row -> row.string("document_id"), place.names());
    }

    private static Optional<Found> find(Tx tx, Place place) {
        return tx.query(FIND, row -> Found.of(place.knowledgeBase(), row), place.names()).stream().findFirst();
    }

    /** One hash of all that was pushed. Each part comes with its length, so that no two pushes run together to the same. */
    private static String hash(Content content, DataClass dataClass) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            List<String> parts = new ArrayList<>(Arrays.asList(content.title(), content.url(), content.locale(), dataClass.wireName()));
            parts.addAll(content.acl());
            parts.add(content.text());
            for (String part : parts) {
                byte[] bytes = part == null ? new byte[0] : part.getBytes(StandardCharsets.UTF_8);
                digest.update(((part == null ? -1 : bytes.length) + ":").getBytes(StandardCharsets.UTF_8));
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
     * @param needless a job that has nothing to do now, or null
     */
    private record Written(Document document, String needless) {
    }

    private record Found(Document document, String hash) {

        static Found of(String knowledgeBase, Row row) {
            return new Found(new Document(knowledgeBase, row.string("external_id"), row.string("title"), row.string("url"),
                    row.string("locale"), DataClass.fromWireName(row.string("data_class")).orElseThrow(),
                    row.strings("acl"), Math.toIntExact(row.number("version")), searchable(row),
                    row.string("job_id"), row.time("created_at"), row.time("updated_at")), row.string("content_hash"));
        }

        private static Integer searchable(Row row) {
            return row.flag("ever_searchable") ? Math.toIntExact(row.number("searchable_version")) : null;
        }
    }
}
