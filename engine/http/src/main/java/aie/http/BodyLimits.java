package aie.http;

import java.time.Duration;

/**
 * How much of the request bodies an instance holds at once, and how long it waits for one (point 92). A body's bytes
 * count from when they are read until its request ends: within {@link #callers()} for requests whose credential passed,
 * of which one tenant, with its end users, holds at most half, and within {@link #anonymous()} for those read before
 * any credential is known, which only the trade of a site key for a token is. A body must have come within
 * {@link #deadline()} of when the engine first reads it, and without pausing for half that. The api role uses
 * {@link #DEFAULT}; a test may register others.
 */
public record BodyLimits(long callers, long anonymous, Duration deadline) {

    private static final long MIB = 1024 * 1024;

    /**
     * 32 MiB for the callers' bodies and 4 MiB for those before any credential, 128 trades at their largest: a small part
     * of any heap the api runs with, though a body being read can cost the heap twice its size. 10 seconds: the largest
     * body, 1 MiB, takes 8 on an uplink of 1 Mbit/s.
     */
    public static final BodyLimits DEFAULT = new BodyLimits(32 * MIB, 4 * MIB, Duration.ofSeconds(10));

    public BodyLimits {
        if (callers < 2 || anonymous < 1) {
            throw new IllegalArgumentException("Bodies must have room: " + callers + " bytes for callers, " + anonymous
                    + " before any credential");
        }
        if (deadline == null || deadline.toMillis() < 2) {
            throw new IllegalArgumentException("A body needs some time to come, not " + deadline);
        }
    }
}
