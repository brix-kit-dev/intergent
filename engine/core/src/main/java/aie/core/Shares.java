package aie.core;

import java.util.HashMap;
import java.util.Map;

/**
 * Something an instance has only so much of, places or bytes, which its tenants share so that a few of them cannot take all
 * of it (point 119). None may take so much that it would hold more than stays free, so the more one holds, the sooner it
 * waits, and what is given back is there for those who hold little. One that holds little takes whatever is free.
 *
 * <p>So network switches share a memory among their ports, by a dynamic threshold: NVIDIA's let a port's queue grow while
 * it is shorter than the free space, times a factor that is 1 here (section 11 of the review standard). Libraries that
 * limit concurrency, such as Netflix's, share by fixed parts, and tenants come and go, so this small class is the engine's
 * own.
 */
public final class Shares {

    private final long all;
    private final long most;
    private final long least;
    /** What each holder has; one that has nothing is not kept. */
    private final Map<String, Held> held = new HashMap<>();
    private long taken;

    /** What one holder has, changed in place, so that giving back needs no memory. */
    private static final class Held {
        private long amount;
    }

    /**
     * @param all how much there is
     * @param most how much one holder has at most, however much is free; all of it for no such limit
     * @param least how much a holder may have however little stays free
     */
    public Shares(long all, long most, long least) {
        if (least < 1 || most < least || all < least) {
            throw new IllegalArgumentException("Shares of " + all + ", from " + least + " to " + most + ", are none");
        }
        this.all = all;
        this.most = most;
        this.least = least;
    }

    /** Whether the holder could take so much more now. */
    public synchronized boolean mayTake(String holder, long more) {
        long then = held(holder) + more;
        long free = all - taken - more;
        return then <= most && free >= (then <= least ? 0 : then);
    }

    /** Takes so much more for the holder, or nothing when it may not have all of that now. */
    public synchronized boolean take(String holder, long more) {
        if (!mayTake(holder, more)) {
            return false;
        }
        // Whatever needs memory comes first: should the heap run out here, nothing is taken.
        Held has = held.computeIfAbsent(holder, who -> new Held());
        has.amount += more;
        taken += more;
        return true;
    }

    /** What the holder has now. */
    public synchronized long held(String holder) {
        Held has = held.get(holder);
        return has == null ? 0 : has.amount;
    }

    /** How many hold something, for the tests: whoever has nothing is forgotten. */
    synchronized int holders() {
        return held.size();
    }

    /** Gives back so much of what the holder took. This needs no memory, as it must not fail once the heap has run out. */
    public synchronized void giveBack(String holder, long less) {
        Held has = held.get(holder);
        has.amount -= less;
        taken -= less;
        if (has.amount == 0) {
            held.remove(holder);
        }
    }
}
