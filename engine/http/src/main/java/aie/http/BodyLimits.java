package aie.http;

import java.time.Duration;

/**
 * How much of the request bodies an instance holds at once, and how long it waits for one (point 92). A body takes
 * {@link #room()} as it comes, and gives it back once it has been read to its end, or, for a body a filter reads first,
 * once the request has read the filter's copy. Half of the room is for bodies from servers, with server keys, of which
 * one tenant's hold at most half; half is for bodies from visitors, with browsers' tokens, of which one tenant's hold at
 * most a sixteenth of the room, as the bodies read before any credential do past their first 8 KiB ({@link BodyBudget},
 * {@link BodyLimitFilter}). A body must have come within {@link #deadline()} of when the engine first reads it, and
 * without pausing for half that. The api role uses {@link #DEFAULT}; a test may register others. Below 16 MiB of room, a
 * visitor's body of 1 MiB never finds room, and is refused with 429 rather than 413; below 4 MiB, a server's; below 896
 * KiB, a body of 64 KiB read before any credential.
 */
public record BodyLimits(long room, Duration deadline) {

    private static final long MIB = 1024 * 1024;

    /**
     * 32 MiB: 16 for servers, 8 of them for one tenant's, and 16 for visitors, 2 of them for one tenant's. A body costs
     * the heap about three times its size while it is read, so these take about 100 MiB of it at most: a small part of the
     * quarter of the machine's memory that Java takes for its heap when nothing sets it. 10 seconds: the largest body, 1
     * MiB, takes 8 on an uplink of 1 Mbit/s.
     */
    public static final BodyLimits DEFAULT = new BodyLimits(32 * MIB, Duration.ofSeconds(10));

    public BodyLimits {
        if (room < 2) {
            throw new IllegalArgumentException("Bodies must have room, not " + room + " bytes");
        }
        if (deadline == null || deadline.toMillis() < 2) {
            throw new IllegalArgumentException("A body needs some time to come, not " + deadline);
        }
    }
}
