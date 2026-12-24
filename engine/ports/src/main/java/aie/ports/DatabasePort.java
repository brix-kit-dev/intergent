package aie.ports;

import java.time.Duration;
import java.util.function.Function;

/**
 * Transactions, tenant context and SQL execution. Modules write their own SQL and run it through {@link Tx}.
 *
 * <p>A transaction never nests, and it ends with the call that opened it. Make no outside calls inside one, or a
 * single streamed answer holds a database connection for its whole length (A-14). {@link #insideTx} tells whether a
 * call would be inside one.
 *
 * <p>A transaction that gets no connection within a moment, or not what another transaction holds, that runs too long, or
 * whose connection breaks off before its commit was sent, fails with {@link DatabaseBusyException} and has done nothing, so
 * that a request is turned away soon rather than keep the others waiting behind it (point 82). Work lets a statement's
 * failure through: after one the database rolls the whole transaction back, whatever the work returns.
 */
public interface DatabasePort {

    /**
     * How long the work of an answer under way goes on trying a busy database: a request that comes may be turned away,
     * but what was taken on is finished (point 82). It is as long as the answer's lease surely holds: the 30 seconds of a
     * lease, less the 5 between two renewals. After that a reader may have ended the answer already.
     */
    Duration UNDER_WAY = Duration.ofSeconds(25);
    /** How long a transaction waits for a lock once the instance stops: see {@link #stopWaiting}. */
    Duration STOPPED_LOCK_WAIT = Duration.ofMillis(50);

    /** Runs work in one transaction bound to this tenant, so row-level security shows only its rows. */
    <T> T inTenantTx(String tenantId, Function<Tx, T> work);

    /**
     * Runs work as {@link #inTenantTx(String, Function)} does, but waits for a connection for as long as {@code trying},
     * such as {@link #UNDER_WAY}, without losing its place, and tries again from its start while the database is busy. The
     * work may run more than once, but only its last run changes anything. A commit that was sent and never answered may
     * have gone through, and is not tried again.
     */
    <T> T inTenantTx(String tenantId, Duration trying, Function<Tx, T> work);

    /**
     * Runs work as {@link #inTenantTx(String, Duration, Function)} does, and goes on trying after {@link #stopWaiting} while
     * the database is busy, for as long as {@code trying}. Each try then waits {@link #STOPPED_LOCK_WAIT} at most for a lock,
     * as every other transaction does, so that it holds a connection a moment only and takes turns with the stopped answers'
     * metering, however many such writes wait on a locked table. Only for a lock, though: a try may still wait for a
     * connection, a statement or a silent database as long as any other. Only what keeps a result already got belongs here:
     * the delta the output check held until a completed model's end, and the endings of answers whose model completed, was
     * blocked or was cancelled, which would be stored as interrupted otherwise; and what an idempotency key keeps of a
     * request that has run or was refused (point 106).
     */
    <T> T inTenantTxEvenWhenStopped(String tenantId, Duration trying, Function<Tx, T> work);

    /**
     * The instance stops, so from now on a transaction waits no longer than it must (point 106). Work under way is not
     * tried again once the database is busy, and every transaction waits {@link #STOPPED_LOCK_WAIT} at most for a lock.
     * Answers whose writes hang on a lock, as on a table a migration has locked, so end after the try at hand and each
     * takes a connection only a moment after it, however many there are; their models stop and what they used is metered,
     * or logged where it cannot be, before the instance goes. A transaction still waits for its turn for a connection as
     * before, for as long as its work may try. Work that comes after still runs, once. What keeps a result already got goes
     * on trying, with the same short waits for a lock: see {@link #inTenantTxEvenWhenStopped}.
     */
    void stopWaiting();

    /** Runs work with no tenant, so business tables read as empty. Only tenancy and events may call this. */
    <T> T inSystemTx(Function<Tx, T> work);

    /**
     * Whether the calling thread is inside a transaction right now. A call that leaves the engine, such as one to a
     * model, asks this first and is refused while it is true. Work handed to another thread is not seen.
     */
    boolean insideTx();
}
