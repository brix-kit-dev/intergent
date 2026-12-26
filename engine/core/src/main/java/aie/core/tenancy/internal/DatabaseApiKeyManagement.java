package aie.core.tenancy.internal;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ApiKeyManagement;
import aie.ports.DatabasePort;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link ApiKeyManagement} on the database. It works in the caller's tenant transaction, so row-level security hides
 * other tenants' keys, and the statement names the caller's application, which hides the tenant's other applications.
 */
public final class DatabaseApiKeyManagement implements ApiKeyManagement {

    /** The row stays, so a revoked key can still be traced. */
    private static final String REVOKE = """
            UPDATE tenancy_api_keys SET revoked_at = now()
            WHERE application_id = ? AND key_id = ? AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at > now())
            """;

    /** An ID starts with the time its key was made at, so the IDs give the order, newest first. */
    private static final String LIST = """
            SELECT key_id, name, created_by, created_at, expires_at FROM tenancy_api_keys
            WHERE application_id = ? AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at > now())
                AND (?::text IS NULL OR key_id < ?)
            ORDER BY key_id DESC LIMIT ?
            """;
    /** The caller's key may be one of the tenant above, which only a system function sees from here (blueprint 7.6). */
    private static final String WORKS = "SELECT tenancy_api_key_works(?) AS works";
    private static final Logger LOG = LoggerFactory.getLogger(DatabaseApiKeyManagement.class);

    private final DatabasePort database;

    public DatabaseApiKeyManagement(DatabasePort database) {
        this.database = database;
    }

    /**
     * The caller's application exists, since its key just passed; an application that is gone fails loudly. A name with
     * a NUL would fail in the database, so it is refused here with the reason.
     *
     * <p>Whether the caller's key still works is asked last, and a no undoes the insert. The insert waits while admin revokes
     * all the application's keys ({@link DatabaseProvisioning#revokeKeys}), so asked before it, the question would come too
     * early.
     */
    @Override
    public CreatedKey create(Owner caller, String name, Instant expiresAt) {
        if (name != null && name.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("A key's name cannot hold a NUL character");
        }
        KeyIssuing.Issued issued = database.inTenantTx(caller.tenantId(), tx -> {
            KeyIssuing.Issued made = KeyIssuing.issue(
                            tx, caller.tenantId(), caller.applicationId(), name, expiresAt, caller.keyId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Application " + caller.applicationId() + " does not exist in tenant " + caller.tenantId()));
            if (!tx.query(WORKS, row -> row.flag("works"), caller.keyId()).getFirst()) {
                throw new KeyStoppedException(caller.keyId());
            }
            return made;
        });
        LOG.info("The key {} created the key {} of the application {} of tenant {}", caller.keyId(), issued.keyId(),
                caller.applicationId(), caller.tenantId());
        return new CreatedKey(issued.keyId(), issued.key(), name, issued.createdAt(), expiresAt);
    }

    @Override
    public List<WorkingKey> list(Owner caller, int limit, String after) {
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(LIST, row -> new WorkingKey(row.string("key_id"),
                row.string("name"), row.string("created_by"), row.time("created_at"), row.time("expires_at")),
                caller.applicationId(), after, after, limit));
    }

    @Override
    public boolean revoke(Owner caller, String keyId) {
        boolean revoked = database.inTenantTx(caller.tenantId(), tx -> tx.update(REVOKE, caller.applicationId(), keyId)) == 1;
        if (revoked) {
            LOG.info("The key {} revoked the key {} of the application {} of tenant {}", caller.keyId(), keyId,
                    caller.applicationId(), caller.tenantId());
        }
        return revoked;
    }
}
