package aie.adapters.storepg;

import java.time.Duration;

/**
 * How long the runtime waits for the database, and the database for the runtime (point 82).
 *
 * <p>They fit together, and with the leases of the answers under way (point 83): a connection that went silent is given
 * up, and another made, before the work under way gives up ({@link aie.ports.DatabasePort#UNDER_WAY}), and that gives up
 * before the lease of its answer runs out. So an answer outlives a database that is gone for some 20 seconds.
 *
 * @param patience how long a transaction waits in all, for its turn for a connection and for what other transactions hold,
 *     unless it is work under way. Then it fails as busy. As long at most the pool waits for a new connection
 * @param lock how long a statement waits for what another transaction holds. Locks are held for milliseconds, so one held
 *     longer is one whose holder is stuck: the transaction gives its connection to others meanwhile, and is tried again
 *     (point 112)
 * @param stuck how long a statement may run, and how long a transaction may wait for the engine's next one. Then the
 *     database ends it, and what it holds is free again, though the engine that opened it may never say another word
 * @param silence how long the database may leave a statement without any answer. A connection silent for longer is dead,
 *     and is given up and replaced. It is longer than {@code stuck}, since a database that is there answers by then
 */
record PgTimes(Duration patience, Duration lock, Duration stuck, Duration silence) {

    static final PgTimes RUNTIME = new PgTimes(Duration.ofSeconds(2), Duration.ofMillis(50), Duration.ofSeconds(10),
            Duration.ofSeconds(15));

    PgTimes {
        if (silence.compareTo(stuck) <= 0) {
            throw new IllegalArgumentException("A database that ends a statement after " + stuck + " answers by then, so it is"
                    + " silent only after longer, not after " + silence);
        }
    }

    /** The database's own limits, for the start of a session. */
    String sessionOptions() {
        return "-c lock_timeout=" + lock.toMillis() + " -c statement_timeout=" + stuck.toMillis()
                + " -c idle_in_transaction_session_timeout=" + stuck.toMillis();
    }
}
