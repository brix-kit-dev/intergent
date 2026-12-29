package aie.adapters.storepg;

import aie.ports.DatabasePort;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.postgresql.ds.PGSimpleDataSource;

/** The database of the roles that serve traffic or change data: api, worker and admin. */
public final class PgRuntime {

    private PgRuntime() {
    }

    /**
     * Connects as engine_app once it has passed the self-check of blueprint 7.6, with a new connection for each
     * transaction. That suits admin, which runs a few transactions and stops.
     */
    public static DatabasePort connect(String url, String appPassword) {
        PgSelfCheck.run(url, appPassword);
        return new PgDatabase(runtimeConnections(url, appPassword, PgTimes.RUNTIME), PgTimes.RUNTIME.stuck());
    }

    /**
     * A pool of at most {@code size} connections for a role that serves traffic. The rules of {@link #connect} hold
     * here too: the self-check comes first, and every connection is engine_app with no session options but the engine's.
     */
    public static PgPool pool(String url, String appPassword, int size) {
        return pool(url, appPassword, size, PgTimes.RUNTIME);
    }

    /** With other times, so that a test need not wait as long. */
    static PgPool pool(String url, String appPassword, int size, PgTimes times) {
        return new PgPool(connections(url, appPassword, size, PgConnections.RUNTIME_ROLE, times), times);
    }

    /** At most {@code size} connections as engine_app, once it has passed the self-check. The log calls them by this name. */
    static HikariDataSource connections(String url, String appPassword, int size, String name, PgTimes times) {
        PgSelfCheck.run(url, appPassword);
        HikariConfig config = new HikariConfig();
        config.setDataSource(runtimeConnections(url, appPassword, times));
        config.setMaximumPoolSize(size);
        config.setPoolName(name);
        config.setConnectionTimeout(times.patience().toMillis());
        // A connection that lay idle is asked whether it is alive before it is given out: half the wait is for that, so
        // that a dead one leaves time to give out another.
        config.setValidationTimeout(times.patience().toMillis() / 2);
        return new HikariDataSource(config);
    }

    /**
     * The address picks the server and nothing else. Session options would be the worst leak: a default for
     * app.tenant_id there would give every transaction without a tenant one after all. The engine's own say how long the
     * database lets a statement or a transaction be ({@link PgTimes}, point 82).
     */
    private static PGSimpleDataSource runtimeConnections(String url, String appPassword, PgTimes times) {
        PGSimpleDataSource dataSource = PgConnections.as(PgConnections.RUNTIME_ROLE, url, appPassword);
        dataSource.setOptions(times.sessionOptions());
        dataSource.setSocketTimeout(Math.toIntExact(times.silence().toSeconds()));
        dataSource.setTcpKeepAlive(true);
        return dataSource;
    }
}
