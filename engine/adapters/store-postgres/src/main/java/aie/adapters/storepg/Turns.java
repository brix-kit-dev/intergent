package aie.adapters.storepg;

import aie.ports.DatabaseBusyException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Queue;
import java.util.SequencedMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Whose transaction gets a connection of the pool next (point 112). The transactions of each tenant stand in a line of
 * their own, first come, first served, and so do the lookups of each kind, such as those of server keys, which find out
 * whose a request is. A free connection goes to the line that uses the fewest, so however many transactions a tenant sends,
 * they wait behind each other, and the other tenants' do not wait behind them. One comes free soon, as no transaction keeps
 * its own while it waits for a lock ({@link PgDatabase}). One that hangs for another reason counts as in use, so its line
 * comes after the others until the database ends it.
 *
 * <p>A request with a key begins with a lookup, whichever tenant's it is. So the lookups come before the tenants'
 * transactions until they use half of the connections: as one line among many they would get too few, and the requests of
 * all tenants would wait there. From then on they come after them, so neither a flood of false keys nor a lock on the
 * tables of the keys leaves the tenants less than the other half. Of an odd number the lookups have one more, and so the
 * whole of one connection. Lookups that hang count as well: once they are half of the connections, the others come after
 * the tenants' transactions until the database ends them.
 *
 * <p>The searches of each tenant stand in a line of their own too, which uses a fifth of the connections at most, whatever
 * is free (point 146). A search keeps the database itself at work, for half a second when the tenant has much, so many at
 * once would slow down every tenant's transactions, and the tenant's own would wait behind them.
 */
final class Turns {

    /** What the name of each line of lookups begins with. A tenant's line has the tenant's ID. */
    static final String LOOKUPS = "the lookups of ";
    /** What the name of a tenant's line of searches begins with, before the tenant's ID. */
    static final String SEARCHES = "the searches of ";

    private final int connections;
    /** Every line with a transaction that waits or runs. One goes to the end when it comes, and as a transaction of it ends. */
    private final SequencedMap<String, Line> lines = new LinkedHashMap<>();
    private int free;
    /** How many of the connections in use the lookups have. */
    private int lookingUp;
    private boolean byArrival;

    Turns(int connections) {
        this.connections = connections;
        this.free = connections;
    }

    /**
     * Runs the work once its line has a connection for it, which it waits for this long at most. An interrupted thread
     * gets one that is free, but waits for none, and stays interrupted.
     *
     * @throws DatabaseBusyException without having run it, when none came in time or before the thread was interrupted
     */
    <T> T inTurn(String of, Duration waiting, Supplier<T> work) {
        Transaction one = new Transaction(System.nanoTime(), new CountDownLatch(1));
        try {
            waitForTurn(of, one, waiting);
            return work.get();
        } finally {
            end(of, one);
        }
    }

    /** From now on whoever came first goes first, whatever line it stands in. */
    synchronized void goByArrival() {
        byArrival = true;
    }

    private void waitForTurn(String of, Transaction one, Duration waiting) {
        synchronized (this) {
            lines.computeIfAbsent(of, any -> line(of)).waiting.add(one);
            handOut();
        }
        if (one.hasItsTurn()) {
            return;
        }
        try {
            if (!one.turn.await(waiting.toNanos(), TimeUnit.NANOSECONDS)) {
                throw new DatabaseBusyException(whyNone(of), null);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DatabaseBusyException("The wait for a connection was interrupted, so nothing of the transaction was done", e);
        }
    }

    private Line line(String of) {
        return new Line(of.startsWith(LOOKUPS), of.startsWith(SEARCHES) ? Math.ceilDiv(connections, 5) : connections);
    }

    private synchronized String whyNone(String of) {
        int waiting = 0;
        for (Line line : lines.values()) {
            waiting += line.waiting.size();
        }
        Line line = lines.get(of);
        return "No connection came free in time: " + (connections - free) + " of " + connections + " in use and " + waiting
                + " waiting, " + line.using + " and " + line.waiting.size() + " of them for " + of
                + ". Nothing of the transaction was done";
    }

    /** Gives back the connection of a transaction that got one, and takes any other out of its line. */
    private synchronized void end(String of, Transaction one) {
        Line line = lines.get(of);
        if (one.hasItsTurn()) {
            uses(line, -1);
            lines.putLast(of, line);
        } else {
            line.waiting.remove(one);
        }
        if (line.using == 0 && line.waiting.isEmpty()) {
            lines.remove(of);
        }
        handOut();
    }

    /** Gives each free connection to the line that comes next, the first of several that are even. */
    private void handOut() {
        while (free > 0) {
            Line next = null;
            for (Line line : lines.values()) {
                if (!line.waiting.isEmpty() && line.using < line.most && (next == null || goesBefore(line, next))) {
                    next = line;
                }
            }
            if (next == null) {
                return;
            }
            uses(next, 1);
            next.waiting.remove().turn.countDown();
        }
    }

    private void uses(Line line, int more) {
        line.using += more;
        free -= more;
        if (line.lookups) {
            lookingUp += more;
        }
    }

    private boolean goesBefore(Line line, Line other) {
        if (byArrival) {
            return line.waiting.element().came - other.waiting.element().came < 0;
        }
        if (line.lookups != other.lookups) {
            boolean lookupsFirst = 2 * lookingUp < connections;
            return line.lookups == lookupsFirst;
        }
        return line.using < other.using;
    }

    /** For each line how many connections it uses and how many of its transactions wait, as in {ten_a=5+7}. */
    @Override
    public synchronized String toString() {
        return lines.toString();
    }

    /** When it came, by {@link System#nanoTime}, and what opens as it gets a connection. */
    private record Transaction(long came, CountDownLatch turn) {

        private boolean hasItsTurn() {
            return turn.getCount() == 0;
        }
    }

    private static final class Line {

        private final Queue<Transaction> waiting = new ArrayDeque<>();
        /** Whether it is one of lookups, and not a tenant's. */
        private final boolean lookups;
        /** How many connections it uses at most. */
        private final int most;
        private int using;

        private Line(boolean lookups, int most) {
            this.lookups = lookups;
            this.most = most;
        }

        @Override
        public String toString() {
            return using + "+" + waiting.size();
        }
    }
}
