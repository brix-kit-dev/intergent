package aie.core.tenancy.internal;

import aie.core.tenancy.api.IdempotencyKeys;
import aie.core.tenancy.api.NamedAnswers;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import aie.ports.Row;
import aie.ports.Tx;
import java.util.List;

/** {@link IdempotencyKeys} on the database. A unique key decides which of two requests at the same moment wins. */
public final class DatabaseIdempotencyKeys implements IdempotencyKeys, NamedAnswers {

    /**
     * A key that names the answer's message is finished from the start (point 81): a 200 that is that message, so it keeps
     * no body. The column is named for the streamed answers that were kept so first.
     */
    private static final String TAKE = """
            INSERT INTO tenancy_idempotency_keys (tenant_id, application_id, idempotency_key, fingerprint, response_status,
                streamed_message_id)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (tenant_id, application_id, idempotency_key) DO NOTHING
            """;
    private static final String READ = """
            SELECT fingerprint,
                   response_status,
                   response_body,
                   streamed_message_id,
                   response_status IS NOT NULL AS finished,
                   expires_at <= now() AS expired,
                   locked_until <= now() AS abandoned
            FROM tenancy_idempotency_keys
            WHERE tenant_id = ? AND application_id = ? AND idempotency_key = ?
            FOR UPDATE
            """;
    private static final String TAKE_OVER = """
            UPDATE tenancy_idempotency_keys
            SET fingerprint = ?,
                response_status = ?::integer,
                response_body = NULL,
                streamed_message_id = ?,
                locked_until = now() + interval '5 minutes',
                expires_at = now() + interval '24 hours'
            WHERE tenant_id = ? AND application_id = ? AND idempotency_key = ?
            """;
    private static final String FINISH = """
            UPDATE tenancy_idempotency_keys
            SET response_status = ?, response_body = ?
            WHERE tenant_id = ? AND application_id = ? AND idempotency_key = ? AND response_status IS NULL
            """;
    private static final String REFUSE = """
            UPDATE tenancy_idempotency_keys
            SET response_status = ?, response_body = ?, streamed_message_id = NULL
            WHERE tenant_id = ? AND application_id = ? AND idempotency_key = ? AND streamed_message_id = ?
                AND locked_until > now()
            """;
    /**
     * A retry has come, so the first request holds a key that names its answer no longer: the retry may be asking for the
     * answer just now, and a refusal of the first would hide it from every later one. That may be hours after the first
     * was refused, so the key's day starts again: a retry the day after still gets this answer, and does not pay for another.
     */
    private static final String RETRIED = """
            UPDATE tenancy_idempotency_keys SET locked_until = '-infinity', expires_at = now() + interval '24 hours'
            WHERE tenant_id = ? AND application_id = ? AND idempotency_key = ?
            """;
    /** The status of an answer that is a message. */
    private static final int OK = 200;
    private static final String RELEASE = """
            DELETE FROM tenancy_idempotency_keys
            WHERE tenant_id = ? AND application_id = ? AND idempotency_key = ? AND response_status IS NULL
            """;

    private static final String NAME_ANY = """
            SELECT 1 AS found FROM tenancy_idempotency_keys
            WHERE tenant_id = ? AND streamed_message_id = ANY (string_to_array(?, ' ')) AND expires_at > now()
            LIMIT 1
            """;

    private static final String TENANTS_WITH_EXPIRED = "SELECT tenant_id FROM tenancy_find_tenants_with_expired_keys()";
    /** How many expired keys go in one transaction, so that none holds many of them locked for long. */
    private static final int BATCH = 1_000;
    /** A key that a retry is taking over just now is locked, and its day starts again, so it is passed over. */
    private static final String REMOVE_EXPIRED = """
            WITH expired AS MATERIALIZED (
                SELECT tenant_id, application_id, idempotency_key
                FROM tenancy_idempotency_keys
                WHERE tenant_id = ? AND expires_at <= now()
                LIMIT ?
                FOR UPDATE SKIP LOCKED)
            DELETE FROM tenancy_idempotency_keys k USING expired e
            WHERE k.tenant_id = e.tenant_id AND k.application_id = e.application_id AND k.idempotency_key = e.idempotency_key
            """;

    private final DatabasePort database;

    public DatabaseIdempotencyKeys(DatabasePort database) {
        this.database = database;
    }

    @Override
    public Claim claim(Key key, String fingerprint) {
        return take(key, fingerprint, null);
    }

    @Override
    public Claim claim(Key key, String fingerprint, String messageId) {
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("An answer needs the ID of its message");
        }
        return take(key, fingerprint, messageId);
    }

    /** @param messageId the message the request's answer is to be, or null for a request whose answer is stored */
    private Claim take(Key key, String fingerprint, String messageId) {
        return database.inTenantTx(key.tenantId(), tx -> {
            while (tx.update(TAKE, key.tenantId(), key.applicationId(), key.value(), fingerprint,
                    messageId == null ? null : OK, messageId) == 0) {
                // The row is locked here, so two retries cannot both take over an abandoned key.
                List<Held> held = tx.query(READ, Held::of, key.tenantId(), key.applicationId(), key.value());
                if (!held.isEmpty()) {
                    return decide(tx, key, fingerprint, messageId, held.getFirst());
                }
                // The request that held the key let it go between the two statements, so it is there to take.
            }
            return new Claim.Acquired();
        });
    }

    private static Claim decide(Tx tx, Key key, String fingerprint, String messageId, Held held) {
        if (held.expired()) {
            return takeOver(tx, key, fingerprint, messageId);
        }
        if (!held.fingerprint().equals(fingerprint)) {
            return new Claim.Reused();
        }
        if (held.finished()) {
            if (held.message() == null) {
                return new Claim.Finished(held.status(), held.body());
            }
            tx.update(RETRIED, key.tenantId(), key.applicationId(), key.value());
            return new Claim.Answer(held.message());
        }
        return held.abandoned() ? takeOver(tx, key, fingerprint, messageId) : new Claim.InUse();
    }

    private static Claim takeOver(Tx tx, Key key, String fingerprint, String messageId) {
        tx.update(TAKE_OVER, fingerprint, messageId == null ? null : OK, messageId, key.tenantId(), key.applicationId(), key.value());
        return new Claim.Acquired();
    }

    /**
     * Keeps what the request did, even as the instance stops, as it keeps the result of a request that has run (point 106):
     * a key left without it would be refused for a while, and the request then run again. So does refusing.
     */
    @Override
    public void finish(Key key, int status, String body) {
        database.inTenantTxEvenWhenStopped(key.tenantId(), DatabasePort.UNDER_WAY,
                tx -> tx.update(FINISH, status, body, key.tenantId(), key.applicationId(), key.value()));
    }

    @Override
    public void refuse(Key key, String messageId, int status, String body) {
        database.inTenantTxEvenWhenStopped(key.tenantId(), DatabasePort.UNDER_WAY,
                tx -> tx.update(REFUSE, status, body, key.tenantId(), key.applicationId(), key.value(), messageId));
    }

    @Override
    public void release(Key key) {
        // Keeps no result: a key not released once the instance stops stays claimed until its lock runs out, as when the
        // database stays busy, and the request did nothing, so a retry after that runs it once (point 106).
        database.inTenantTx(key.tenantId(), DatabasePort.UNDER_WAY,
                tx -> tx.update(RELEASE, key.tenantId(), key.applicationId(), key.value()));
    }

    @Override
    public boolean any(String tenantId, List<String> messageIds) {
        return !messageIds.isEmpty() && !database.inTenantTx(tenantId,
                tx -> tx.query(NAME_ANY, row -> row.number("found"), tenantId, String.join(" ", messageIds))).isEmpty();
    }

    /**
     * Removes the keys whose day is over, tenant by tenant, and returns how many (point 20). Such a key counts no longer: a
     * request that brings it again starts over, whether it is still there or not. An interrupted thread stops between two
     * batches, and the next run goes on from there. A tenant whose keys cannot be removed stops no other's.
     *
     * @throws DatabaseException after all the others are done, if some tenant's keys could not be removed
     */
    public int removeExpired() {
        int removed = 0;
        int failed = 0;
        DatabaseException first = null;
        for (String tenantId : database.inSystemTx("expired keys", tx -> tx.query(TENANTS_WITH_EXPIRED, row -> row.string("tenant_id")))) {
            try {
                int batch = BATCH;
                while (batch == BATCH && !Thread.currentThread().isInterrupted()) {
                    batch = database.inTenantTx(tenantId, tx -> tx.update(REMOVE_EXPIRED, tenantId, BATCH));
                    removed += batch;
                }
            } catch (DatabaseException e) {
                failed++;
                first = first == null ? e : first;
            }
        }
        if (first != null) {
            throw new DatabaseException("The expired keys of " + failed + " tenant(s) could not be removed; " + removed
                    + " keys of others were", first);
        }
        return removed;
    }

    /** What a key holds. An answer that is a message has its ID, and no body. */
    private record Held(String fingerprint, boolean finished, int status, String body, String message, boolean expired,
            boolean abandoned) {

        static Held of(Row row) {
            boolean finished = row.flag("finished");
            return new Held(
                    row.string("fingerprint"),
                    finished,
                    finished ? Math.toIntExact(row.number("response_status")) : 0,
                    row.string("response_body"),
                    row.string("streamed_message_id"),
                    row.flag("expired"),
                    row.flag("abandoned"));
        }
    }
}
