package aie.http;

/**
 * How many slots an instance has for event streams that follow an answer again (points 40 and 86). Such a stream reads the
 * log every 200 milliseconds while nothing new comes, on the instance's pool of 10 connections, so without a limit enough
 * streams slow every request of the instance. {@link StreamSlots} says whose the slots are. The api role reads it from
 * engine.streams.max; without one, and in tests that register none, it is {@link #DEFAULT}.
 */
public record StreamLimit(int max) {

    /** A quarter of the slots is what one tenant's visitors or servers may have, so with fewer than four it has none. */
    public static final int LEAST = 4;
    /** Four times the answers an instance writes at once (Answers.MAX_RUNNING): an answer often has a few readers. */
    public static final StreamLimit DEFAULT = new StreamLimit(256);

    public StreamLimit {
        if (max < LEAST) {
            throw new IllegalArgumentException("A tenant's visitors and servers each need a slot, so at least " + LEAST
                    + ", not " + max);
        }
    }
}
