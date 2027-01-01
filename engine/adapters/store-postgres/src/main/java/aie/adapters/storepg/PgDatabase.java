package aie.adapters.storepg;

import aie.ports.DatabaseBusyException;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import aie.ports.Tx;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link DatabasePort} on PostgreSQL.
 *
 * <p>The tenant goes in with {@code set_config(..., true)}, which lasts for the transaction only. A session-level
 * setting would stay on the pooled connection and reach the next request.
 *
 * <p>With a pool, the transactions take {@link Turns} for its connections, each for as long as it will wait (point 82): a
 * request for a moment, and work under way for much longer, without losing its place. And none keeps its connection while
 * another transaction holds what it wants: the database soon ends that wait ({@link PgTimes}), and it is tried again a
 * little later, so that a locked table does not take the connections from whoever wants something else (point 112).
 */
public final class PgDatabase implements DatabasePort {

    private static final String SET_TENANT = "SELECT set_config('app.tenant_id', ?, true)";
    /** PostgreSQL's code of a statement that waited for a lock as long as it may. */
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    /** Its code of a statement that ran as long as it may, or was cancelled. */
    private static final String QUERY_CANCELED = "57014";
    /**
     * How the codes begin of a connection that broke off, or that the database ended: lost (08), ended as the database
     * stops, restarts or starts (57P), or for a transaction that said nothing for too long (25P03).
     */
    private static final List<String> BROKEN_OFF = List.of("08", "57P", "25P03");
    /** The pause before the second try. Each later one is twice as long as the one before, up to the longest. */
    private static final Duration FIRST_PAUSE = Duration.ofMillis(100);
    private static final Duration LONGEST_PAUSE = Duration.ofSeconds(1);

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    /** Whose transaction gets a connection of the pool next, or null without a pool. */
    private final Turns turns;
    private final Duration patience;
    /** Set once the instance stops, after which a transaction waits no longer than it must (point 106). */
    private volatile boolean stopped;

    /** With a new connection for each transaction, so that none waits for another's. */
    public PgDatabase(DataSource dataSource, Duration transactionTimeout) {
        this(dataSource, transactionTimeout, 0, PgTimes.RUNTIME.patience());
    }

    /**
     * With a pool of so many connections.
     *
     * @param patience how long a transaction waits in all for its turn and for locks, unless it is work under way
     */
    PgDatabase(DataSource pool, Duration transactionTimeout, int connections, Duration patience) {
        this.jdbc = JdbcClient.create(pool);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(pool));
        this.transactions.setTimeout(Math.toIntExact(transactionTimeout.toSeconds()));
        this.turns = connections == 0 ? null : new Turns(connections);
        this.patience = patience;
    }

    @Override
    public <T> T inTenantTx(String tenantId, Function<Tx, T> work) {
        return whileBusy(tenantId, ofTheTenant(tenantId, work), patience, this::aRequestGoesOn);
    }

    /** A transaction that searches. It has its turn among the tenant's searches, and not among its other transactions ({@link Turns}). */
    <T> T inSearchTx(String tenantId, Function<Tx, T> work) {
        return whileBusy(Turns.SEARCHES + tenantId, ofTheTenant(tenantId, work), patience, this::aRequestGoesOn);
    }

    @Override
    public <T> T inTenantTx(String tenantId, Duration trying, Function<Tx, T> work) {
        return whileBusy(tenantId, ofTheTenant(tenantId, work), trying, busy -> !stopped);
    }

    @Override
    public <T> T inTenantTxEvenWhenStopped(String tenantId, Duration trying, Function<Tx, T> work) {
        return whileBusy(tenantId, ofTheTenant(tenantId, work), trying, busy -> true);
    }

    /** A request that comes goes on when what it wants was locked (point 112). For anything else it is turned away (point 82). */
    private boolean aRequestGoesOn(DatabaseBusyException busy) {
        return !stopped && databaseFailures(busy).stream().anyMatch(sql -> LOCK_NOT_AVAILABLE.equals(sql.getSQLState()));
    }

    /**
     * Tries the work again after each failure that {@code again} accepts, for as long as {@code trying} in all, which the
     * waits for its turn count towards. The pauses grow, so that a transaction whose lock is held for long has a connection
     * for a small part of that time only, and many of them leave the others their turns.
     */
    private <T> T whileBusy(String line, Function<Tx, T> work, Duration trying, Predicate<DatabaseBusyException> again) {
        long start = System.nanoTime();
        Duration pause = FIRST_PAUSE;
        DatabaseBusyException why = null;
        while (true) {
            try {
                return inTurn(line, trying.minusNanos(System.nanoTime() - start), work);
            } catch (DatabaseBusyException busy) {
                // A try that got no connection in the time left also tells what stopped the one before, such as a lock.
                why = why == null || busy.getCause() != null ? busy : new DatabaseBusyException(
                        busy.getMessage() + ". The try before: " + why.getMessage(), why.getCause());
                Duration left = trying.minusNanos(System.nanoTime() - start);
                if (!left.isPositive() || !again.test(why) || !slept(shorter(pause, left)) || !again.test(why)) {
                    throw why;
                }
                pause = shorter(pause.multipliedBy(2), LONGEST_PAUSE);
            }
        }
    }

    private static Duration shorter(Duration one, Duration other) {
        return one.compareTo(other) < 0 ? one : other;
    }

    /** Whether it slept to the end. An interrupted thread does not, and stays interrupted. */
    private static boolean slept(Duration pause) {
        try {
            Thread.sleep(pause);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void stopWaiting() {
        stopped = true;
        if (turns != null) {
            turns.goByArrival();
        }
    }

    @Override
    public <T> T inSystemTx(String what, Function<Tx, T> work) {
        return whileBusy(Turns.LOOKUPS + what, work, patience, this::aRequestGoesOn);
    }

    private <T> Function<Tx, T> ofTheTenant(String tenantId, Function<Tx, T> work) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("A tenant transaction needs a tenant");
        }
        return tx -> {
            jdbc.sql(SET_TENANT).param(tenantId).query().singleValue();
            return work.apply(tx);
        };
    }

    /** Spring keeps the transaction of each thread apart, so this answers for the calling thread alone. */
    @Override
    public boolean insideTx() {
        return TransactionSynchronizationManager.isActualTransactionActive();
    }

    /** Runs the work in a transaction once its line has a turn for a connection, which it waits for this long at most. */
    private <T> T inTurn(String line, Duration waiting, Function<Tx, T> work) {
        if (insideTx()) {
            throw new IllegalStateException("Transactions do not nest");
        }
        return turns == null ? inTransaction(work) : turns.inTurn(line, waiting, () -> inTransaction(work));
    }

    private <T> T inTransaction(Function<Tx, T> work) {
        AtomicBoolean worked = new AtomicBoolean();
        try {
            return transactions.execute(status -> {
                try (PgTx tx = new PgTx(jdbc)) {
                    T result = work.apply(tx);
                    // What fails from here on may be the commit, which may have gone through all the same.
                    worked.set(true);
                    return result;
                }
            });
        } catch (DataAccessException | TransactionException | DatabaseException e) {
            RuntimeException failure = whatFailed(e);
            String why = whyBusy(failure, !worked.get());
            if (why != null) {
                throw new DatabaseBusyException(why + ", so nothing of the transaction was done", failure);
            }
            if (failure instanceof DataAccessException || failure instanceof TransactionException) {
                throw new DatabaseException("The transaction failed" + PgTx.state(failure), failure);
            }
            throw failure;
        }
    }

    /**
     * What made the transaction fail. When its rollback failed too, as on a connection that broke off, Spring throws that
     * failure, and keeps the one the rollback was for apart. The first is what matters, and keeps the other with it, so
     * Spring's own line about the two, at ERROR and with a stack trace for each connection a restart drops, is off
     * (application.yaml).
     */
    private static RuntimeException whatFailed(RuntimeException failure) {
        if (failure instanceof TransactionSystemException rollback
                && rollback.getApplicationException() instanceof RuntimeException first) {
            first.addSuppressed(rollback);
            return first;
        }
        return failure;
    }

    /**
     * Why a transaction failed that surely changed nothing and may well go through a moment later, or null for any other: a
     * statement did not get its lock in time, or ran too long, which rolls the transaction back; or, before the commit was
     * sent, there was no connection to be had, or it broke off. It says so with the database's code, never with its words.
     */
    private static String whyBusy(Throwable failure, boolean beforeTheCommit) {
        if (beforeTheCommit && causes(failure).stream().anyMatch(TransactionTimedOutException.class::isInstance)) {
            return "The transaction ran too long";
        }
        for (SQLException sql : databaseFailures(failure)) {
            if (LOCK_NOT_AVAILABLE.equals(sql.getSQLState())) {
                return "A statement did not get its lock in time (" + LOCK_NOT_AVAILABLE + ")";
            }
            if (QUERY_CANCELED.equals(sql.getSQLState())) {
                return "A statement ran too long (" + QUERY_CANCELED + ")";
            }
            if (beforeTheCommit && sql instanceof SQLTransientConnectionException) {
                return "The database gave no connection (" + lastState(sql) + ")";
            }
            if (beforeTheCommit && sql.getSQLState() != null && BROKEN_OFF.stream().anyMatch(sql.getSQLState()::startsWith)) {
                return "The connection broke off (" + sql.getSQLState() + ")";
            }
        }
        return null;
    }

    /** The code that the failure's innermost cause with one gives, as the pool wraps what the database said. */
    private static String lastState(SQLException failure) {
        return databaseFailures(failure).stream().map(SQLException::getSQLState).filter(Objects::nonNull)
                .reduce((earlier, later) -> later).orElse("no code");
    }

    /** What went wrong at the database or on the way to it, among the failure's causes, outermost first. */
    private static List<SQLException> databaseFailures(Throwable failure) {
        return causes(failure).stream().filter(SQLException.class::isInstance).map(SQLException.class::cast).toList();
    }

    /** The failure and its causes, outermost first. */
    private static List<Throwable> causes(Throwable failure) {
        return Stream.iterate(failure, Objects::nonNull, Throwable::getCause).toList();
    }
}
