package aie.modules.knowledge.internal;

import aie.core.Ids;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.modules.knowledge.api.UploadedFiles;
import aie.ports.BlobException;
import aie.ports.BlobPort;
import aie.ports.DatabasePort;
import aie.ports.Tx;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link UploadedFiles} with a row for each in the database and its bytes in the storage. The row is there first and goes
 * last, so whatever breaks off in between, {@link #removeUnused} finds what is left.
 */
public final class DatabaseFiles implements UploadedFiles {

    private static final String SIZE = """
            SELECT coalesce(sum(size), 0)::bigint AS size FROM knowledge_files WHERE tenant_id = ? AND application_id = ?
            """;
    private static final String ADD = """
            INSERT INTO knowledge_files (file_id, tenant_id, application_id, name, format, size, content_hash, expires_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, now() + interval '24 hours')
            """;
    private static final String STORED = """
            UPDATE knowledge_files SET stored_at = now() WHERE tenant_id = ? AND file_id = ? RETURNING expires_at
            """;
    private static final String GIVE_UP = """
            UPDATE knowledge_files SET expires_at = now() WHERE tenant_id = ? AND file_id = ?
            """;
    /**
     * Those that nothing can take any more: no version names them, and they were taken once or are past their time. A while
     * longer, as the push that took one just before may be writing still, and so may an upload that was given up. They come in
     * no order, so that one which the storage does not let go of is in the way of the others only now and then.
     */
    private static final String UNUSED = """
            SELECT f.file_id FROM knowledge_files f
            WHERE f.tenant_id = ? AND (f.taken_at IS NOT NULL OR f.expires_at <= now() - interval '10 minutes')
                AND NOT EXISTS (SELECT FROM knowledge_document_versions v WHERE v.tenant_id = f.tenant_id AND v.file_id = f.file_id)
            ORDER BY random() LIMIT ?
            """;
    private static final String REMOVE = """
            DELETE FROM knowledge_files WHERE tenant_id = ? AND file_id = ?
            """;
    /** How many one run removes of a tenant, so that the next tenant's turn comes soon. The next run does more. */
    private static final int AT_ONCE = 500;

    private static final Logger LOG = LoggerFactory.getLogger(DatabaseFiles.class);

    private final DatabasePort database;
    private final BlobPort blobs;

    public DatabaseFiles(DatabasePort database, BlobPort blobs) {
        this.database = database;
        this.blobs = blobs;
    }

    /** The limit keeps what the storage costs within bounds, and is not exact: two uploads at the same moment do not see each other. */
    @Override
    public Kept keep(Owner caller, Upload upload) {
        String id = Ids.next("file");
        long all = database.inTenantTx(caller.tenantId(), tx -> {
            long with = size(tx, caller) + upload.size();
            if (with <= MAX_IN_ALL) {
                tx.update(ADD, id, caller.tenantId(), caller.applicationId(), upload.name(), upload.format().wireName(), upload.size(),
                        upload.hash());
            }
            return with;
        });
        if (all > MAX_IN_ALL) {
            return new Kept.OverLimit(all);
        }
        try {
            blobs.put(caller.tenantId(), id, upload.content());
        } catch (BlobException e) {
            LOG.error("A file of {} could not be kept", caller.tenantId(), e);
            giveUp(caller, id);
            return new Kept.NoStorage();
        }
        return new Kept.Done(database.inTenantTx(caller.tenantId(), tx -> tx.query(STORED,
                row -> new UploadedFile(id, upload.name(), upload.size(), row.time("expires_at")), caller.tenantId(), id)).getFirst());
    }

    /** So that what was not kept takes no room for a day. */
    private void giveUp(Owner caller, String id) {
        try {
            database.inTenantTx(caller.tenantId(), tx -> tx.update(GIVE_UP, caller.tenantId(), id));
        } catch (RuntimeException e) {
            LOG.warn("The file {} of {} was not kept, and takes room until its day is over: {}", id, caller.tenantId(), e.toString());
        }
    }

    @Override
    public long size(Owner caller) {
        return database.inTenantTx(caller.tenantId(), tx -> size(tx, caller));
    }

    private static long size(Tx tx, Owner caller) {
        return tx.query(SIZE, row -> row.number("size"), caller.tenantId(), caller.applicationId()).getFirst();
    }

    /**
     * Removes a tenant's files that nothing can take any more, and returns how many. An interrupted thread stops before the
     * next one.
     *
     * @throws BlobException when the storage does not answer. What is left is for the next run
     */
    public int removeUnused(String tenantId) {
        List<String> unused = database.inTenantTx(tenantId, tx -> tx.query(UNUSED, row -> row.string("file_id"), tenantId, AT_ONCE));
        int removed = 0;
        for (String id : unused) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            blobs.remove(tenantId, id);
            removed += database.inTenantTx(tenantId, tx -> tx.update(REMOVE, tenantId, id));
        }
        return removed;
    }
}
