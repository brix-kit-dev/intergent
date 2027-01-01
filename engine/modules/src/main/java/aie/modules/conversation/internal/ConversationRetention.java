package aie.modules.conversation.internal;

import aie.core.tenancy.api.NamedAnswers;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import aie.ports.Row;
import aie.ports.Tx;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * How long conversations are kept, and their end (point 156, ADR-0006). A conversation goes, with its messages and all that
 * belongs to them, once it has had no new message for {@link #DEFAULT_DAYS}, or for the fewer days that its tenant has set.
 * One goes in one transaction, so nobody ever finds a part of it.
 */
public final class ConversationRetention {

    private static final Logger LOG = LoggerFactory.getLogger(ConversationRetention.class);

    /** The longest that conversations are kept, and how long they are kept unless their tenant wants less. */
    public static final int DEFAULT_DAYS = 365;
    /** The shortest a tenant may set. By then an answer's events are gone, and no key names it that is not tried again. */
    public static final int MIN_DAYS = 7;

    private static final String DAYS = "SELECT days FROM conversation_retention WHERE tenant_id = ?";
    private static final String SET_DAYS = """
            INSERT INTO conversation_retention (tenant_id, days) VALUES (?, ?)
            ON CONFLICT (tenant_id) DO UPDATE SET days = excluded.days, updated_at = now()
            """;
    /**
     * True for a conversation c without a new message for so long. Its last message is found by the index, however long it
     * is, and one without messages counts from its start.
     */
    private static final String IDLE = """
            coalesce((SELECT m.created_at FROM conversation_messages m WHERE m.conversation_id = c.conversation_id
                      ORDER BY m.ordinal DESC LIMIT 1), c.created_at) <= now() - ?::interval
            """;
    /** How many conversations a statement looks at, whether they stay or go, so that none looks for longer than it may. */
    private static final int PAGE = 500;
    /** From the oldest on, after the last one of the page before, so that the ones that stay are looked at once in a run. */
    private static final String OLD = """
            SELECT c.conversation_id, c.created_at, %s AS idle
            FROM conversation_conversations c
            WHERE c.tenant_id = ? AND c.created_at <= now() - ?::interval AND (c.created_at, c.conversation_id) > (?, ?)
            ORDER BY c.created_at, c.conversation_id
            LIMIT ?
            """.formatted(IDLE);
    private static final String ANSWERS = "SELECT message_id FROM conversation_messages WHERE conversation_id = ? AND role = 'assistant'";
    /** Nobody can add a message while this lock is held. Whoever is adding one now keeps the conversation. */
    private static final String HOLD = """
            SELECT conversation_id FROM conversation_conversations WHERE tenant_id = ? AND conversation_id = ? FOR UPDATE SKIP LOCKED
            """;
    /** All that is in the conversation goes with it (V16). It looks again, as a message may have come before the lock. */
    private static final String REMOVE = "DELETE FROM conversation_conversations c WHERE c.tenant_id = ? AND c.conversation_id = ? AND "
            + IDLE;

    private final DatabasePort database;
    private final NamedAnswers named;

    public ConversationRetention(DatabasePort database, NamedAnswers named) {
        this.database = database;
        this.named = named;
    }

    /** How long a tenant's conversations are kept, and whether the tenant has set that itself. */
    public record Kept(int days, boolean own) {
    }

    public Kept kept(String tenantId) {
        return database.inTenantTx(tenantId, tx -> kept(tx, tenantId));
    }

    private static Kept kept(Tx tx, String tenantId) {
        List<Integer> days = tx.query(DAYS, row -> Math.toIntExact(row.number("days")), tenantId);
        return days.isEmpty() ? new Kept(DEFAULT_DAYS, false) : new Kept(days.getFirst(), true);
    }

    private static String age(Tx tx, String tenantId) {
        return Duration.ofDays(kept(tx, tenantId).days()).toString();
    }

    /**
     * From now on the tenant's conversations are kept for so many days, for a run that is under way too. The next run removes
     * those that are older already.
     *
     * @throws IllegalArgumentException for fewer days than {@link #MIN_DAYS} or more than {@link #DEFAULT_DAYS}
     */
    public void set(String tenantId, int days) {
        if (days < MIN_DAYS || days > DEFAULT_DAYS) {
            throw new IllegalArgumentException("Conversations are kept for " + MIN_DAYS + " to " + DEFAULT_DAYS + " days, not " + days);
        }
        database.inTenantTx(tenantId, tx -> tx.update(SET_DAYS, tenantId, days));
    }

    /**
     * Removes a tenant's conversations that are older than it keeps them, and returns how many. One with an answer that an
     * idempotency key still names stays, as a retry with the key is promised that answer. One that cannot be removed stops
     * no other. An interrupted thread stops before the next one.
     *
     * @throws DatabaseException after all the others are done, if some could not be removed
     */
    public int removeOld(String tenantId) {
        int removed = 0;
        DatabaseException first = null;
        Old last = new Old("", Instant.EPOCH, false);
        List<Old> page;
        do {
            Old after = last;
            page = database.inTenantTx(tenantId, tx -> {
                String age = age(tx, tenantId);
                return tx.query(OLD, Old::of, age, tenantId, age, after.createdAt(), after.id(), PAGE);
            });
            for (Old conversation : page) {
                if (Thread.currentThread().isInterrupted()) {
                    return removed;
                }
                last = conversation;
                if (!conversation.idle()) {
                    continue;
                }
                try {
                    removed += remove(tenantId, conversation.id());
                } catch (DatabaseException e) {
                    LOG.warn("Conversation {} is to be removed and could not be: {}", conversation.id(), e.toString());
                    first = first == null ? e : first;
                }
            }
        } while (page.size() == PAGE);
        if (first != null) {
            throw first;
        }
        return removed;
    }

    /** A key that is tried again between the two transactions finds no conversation, and asks nothing. */
    private int remove(String tenantId, String conversationId) {
        List<String> answers = database.inTenantTx(tenantId, tx -> tx.query(ANSWERS, row -> row.string("message_id"), conversationId));
        if (named.any(tenantId, answers)) {
            return 0;
        }
        return database.inTenantTx(tenantId, tx -> tx.query(HOLD, row -> row.string("conversation_id"), tenantId, conversationId).isEmpty()
                ? 0 : tx.update(REMOVE, tenantId, conversationId, age(tx, tenantId)));
    }

    private record Old(String id, Instant createdAt, boolean idle) {

        static Old of(Row row) {
            return new Old(row.string("conversation_id"), row.time("created_at"), row.flag("idle"));
        }
    }
}
