package aie.adapters.storepg;

import org.postgresql.ds.PGSimpleDataSource;

/**
 * Connections for one fixed role. The address only picks the server, so a wrong setting cannot change who connects. An
 * error of the server tells what it refused, never the values it refused (S-6).
 */
final class PgConnections {

    /** api, worker and admin all run as this role (blueprint 7.6). */
    static final String RUNTIME_ROLE = "engine_app";

    private PgConnections() {
    }

    static PGSimpleDataSource as(String role, String url, String password) {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        try {
            dataSource.setUrl(url);
        } catch (IllegalArgumentException e) {
            // The driver's message repeats the address, and an address can carry a password.
            throw new IllegalArgumentException("The database address is not a PostgreSQL JDBC URL");
        }
        dataSource.setUser(role);
        dataSource.setPassword(password);
        // S-6, M3-7-1: a server error's detail repeats the values of the failing row or the conflicting key, which can be
        // what someone said, and the driver would put it into the exception's text, which goes to the log. The message
        // still names the constraint.
        dataSource.setLogServerErrorDetail(false);
        return dataSource;
    }
}
