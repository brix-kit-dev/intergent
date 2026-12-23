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

    /** Runs work in one transaction bound to this tenant, so row-level security shows only its rows. */
    <T> T inTenantTx(String tenantId, Function<Tx, T> work);

    /**
     * Runs work as {@link #inTenantTx(String, Function)} does, but waits for a connection for as long as {@code trying},
     * such as {@link #UNDER_WAY}, without losing its place, and tries again from its start while the database is busy. The
     * work may run more than once, but only its last run changes anything. A commit that was sent and never answered may
     * have gone through, and is not tried again.
     */
    <T> T inTenantTx(String tenantId, Duration trying, Function<Tx, T> work);

    /** Runs work with no tenant, so business tables read as empty. Only tenancy and events may call this. */
    <T> T inSystemTx(Function<Tx, T> work);

    /**
     * Whether the calling thread is inside a transaction right now. A call that leaves the engine, such as one to a
     * model, asks this first and is refused while it is true. Work handed to another thread is not seen.
     */
    boolean insideTx();
}
