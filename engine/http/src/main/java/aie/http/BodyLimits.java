package aie.http;

import java.time.Duration;

/**
 * How much of the request bodies an instance holds at once, and how long it waits for one (point 92). A body takes
 * {@link #room()} as it comes, and gives it back once it has been read to its end, or, for a body a filter reads first,
 * once the request has read the filter's copy; one tenant, with its end users, holds at most half of it. A body read
 * before any credential is known takes none of it: its first 8 KiB take no room, and what comes past them takes room of
 * its own, an eighth of this ({@link BodyLimitFilter}). A body must have come within {@link #deadline()} of when the
 * engine first reads it, and without pausing for half that. The api role uses {@link #DEFAULT}; a test may register
 * others. Below 2 MiB of room, a body over half of it never finds room, and is refused with 429 rather than 413; below
 * 448 KiB, so does a body of 64 KiB read before any credential.
 */
public record BodyLimits(long room, Duration deadline) {

    private static final long MIB = 1024 * 1024;

    /**
     * 32 MiB, and 4 MiB for the bodies read before any credential. A body costs the heap about three times its size while
     * it is read, so these take about 110 MiB of it at most: a small part of the quarter of the machine's memory that
     * Java takes for its heap when nothing sets it. 10 seconds: the largest body, 1 MiB, takes 8 on an uplink of 1 Mbit/s.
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
