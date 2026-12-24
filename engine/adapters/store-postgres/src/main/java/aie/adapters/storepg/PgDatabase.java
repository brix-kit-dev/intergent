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
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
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
 * <p>With a pool, the transactions take turns for its connections, first come, first served, each for as long as it will
 * wait (point 82): a request for a moment, and work under way for much longer, without losing its place.
 */
public final class PgDatabase implements DatabasePort {

    private static final String SET_TENANT = "SELECT set_config('app.tenant_id', ?, true)";
    /** Once the instance stops, a lock is waited for this long at most, for the rest of the transaction (point 106). */
    private static final String STOPPED_LOCK_TIMEOUT =
            "SELECT set_config('lock_timeout', '" + DatabasePort.STOPPED_LOCK_WAIT.toMillis() + "ms', true)";
    /** PostgreSQL's code of a statement that waited for a lock as long as it may. */
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    /** Its code of a statement that ran as long as it may, or was cancelled. */
    private static final String QUERY_CANCELED = "57014";
    /**
     * How the codes begin of a connection that broke off, or that the database ended: lost (08), ended as the database
     * stops, restarts or starts (57P), or for a transaction that said nothing for too long (25P03).
     */
    private static final List<String> BROKEN_OFF = List.of("08", "57P", "25P03");
    private static final Duration PAUSE = Duration.ofMillis(100);

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final int connections;
    /** One for each connection of the pool, or null without a pool. */
    private final Semaphore turns;
    private final Duration patience;
    /** Set once the instance stops, after which a transaction waits no longer than it must (point 106). */
    private volatile boolean stopped;

    /** With a new connection for each transaction, so that none waits for another's. */
    public PgDatabase(DataSource dataSource, Duration transactionTimeout) {
        this(dataSource, transactionTimeout, 0, Duration.ZERO);
    }

    /**
     * With a pool of so many connections.
     *
     * @param patience how long a transaction waits for its turn, unless it is work under way
     */
    PgDatabase(DataSource pool, Duration transactionTimeout, int connections, Duration patience) {
        this.jdbc = JdbcClient.create(pool);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(pool));
        this.transactions.setTimeout(Math.toIntExact(transactionTimeout.toSeconds()));
        this.connections = connections;
        this.turns = connections == 0 ? null : new Semaphore(connections, true);
        this.patience = patience;
    }

    @Override
    public <T> T inTenantTx(String tenantId, Function<Tx, T> work) {
        return inTurn(patience, ofTheTenant(tenantId, waitingBrieflyOnceStopped(work)));
    }

    /**
     * Each try waits for its turn for as long as is left, and for a lock or a new connection itself, so the pause between
     * two is only for one that fails at once.
     */
    @Override
    public <T> T inTenantTx(String tenantId, Duration trying, Function<Tx, T> work) {
        return underWay(ofTheTenant(tenantId, waitingBrieflyOnceStopped(work)), trying, true);
    }

    @Override
    public <T> T inTenantTxEvenWhenStopped(String tenantId, Duration trying, Function<Tx, T> work) {
        return underWay(ofTheTenant(tenantId, waitingBrieflyOnceStopped(work)), trying, false);
    }

    /** Tries the work again while the database is busy, for as long as {@code trying}, or once only after the stop if it may stop. */
    private <T> T underWay(Function<Tx, T> work, Duration trying, boolean stops) {
        long start = System.nanoTime();
        while (true) {
            Duration left = trying.minusNanos(System.nanoTime() - start);
            try {
                return inTurn(left, work);
            } catch (DatabaseBusyException busy) {
                if ((stops && stopped) || System.nanoTime() - start >= trying.toNanos()) {
                    throw busy;
                }
                try {
                    Thread.sleep(PAUSE);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw busy;
                }
                if (stops && stopped) {
                    throw busy;
                }
            }
        }
    }

    @Override
    public void stopWaiting() {
        stopped = true;
    }

    @Override
    public <T> T inSystemTx(Function<Tx, T> work) {
        return inTurn(patience, waitingBrieflyOnceStopped(work));
    }

    /**
     * Work that waits {@link DatabasePort#STOPPED_LOCK_WAIT} at most for a lock once the instance stops, whether it goes on
     * trying or not. It is told as the transaction begins, so a try that waited for its turn across the stop waits for a
     * lock no longer either.
     */
    private <T> Function<Tx, T> waitingBrieflyOnceStopped(Function<Tx, T> work) {
        return tx -> {
            if (stopped) {
                jdbc.sql(STOPPED_LOCK_TIMEOUT).query().singleValue();
            }
            return work.apply(tx);
        };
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

    /** Runs the work in a transaction once it has a turn for a connection, which it waits for this long at most. */
    private <T> T inTurn(Duration waiting, Function<Tx, T> work) {
        if (insideTx()) {
            throw new IllegalStateException("Transactions do not nest");
        }
        if (turns == null) {
            return inTransaction(work);
        }
        takeATurn(waiting);
        try {
            return inTransaction(work);
        } finally {
            turns.release();
        }
    }

    /** A thread interrupted before still takes a turn that is free, as it would a free connection, and stays interrupted. */
    private void takeATurn(Duration waiting) {
        boolean interrupted = Thread.interrupted();
        try {
            if (!turns.tryAcquire(Math.max(0, waiting.toNanos()), TimeUnit.NANOSECONDS)) {
                throw new DatabaseBusyException("No connection came free in time: " + connections + " in use, "
                        + turns.getQueueLength() + " more waiting. Nothing of the transaction was done", null);
            }
        } catch (InterruptedException e) {
            interrupted = true;
            throw new DatabaseBusyException("The wait for a connection was interrupted, so nothing of the transaction was done", e);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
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
                throw new DatabaseException("The transaction failed", failure);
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
