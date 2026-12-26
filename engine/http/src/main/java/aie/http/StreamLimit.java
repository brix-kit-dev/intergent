package aie.http;

/**
 * How many slots an instance has for event streams that follow an answer again (points 40 and 86). Such a stream reads the
 * log every 200 milliseconds while nothing new comes, on the instance's pool of 10 connections, so without a limit enough
 * streams slow every request of the instance. {@link StreamSlots} says whose the slots are. The api role reads it from
 * engine.streams.max; without one, and in tests that register none, it is {@link #DEFAULT}.
 */
public record StreamLimit(int max) {

    /** One tenant's visitors have at most a quarter of these, so with fewer one visitor's five streams would fill that. */
    public static final int LEAST = 24;
    /** So many streams that see nothing new read the log 5,000 times a second already, on 10 connections. */
    public static final int MOST = 1_000;
    /** Four times the answers an instance writes at once (Answers.MAX_RUNNING): an answer often has a few readers. */
    public static final StreamLimit DEFAULT = new StreamLimit(256);

    public StreamLimit {
        if (max < LEAST || max > MOST) {
            throw new IllegalArgumentException("An instance has " + LEAST + " to " + MOST + " stream slots, not " + max);
        }
    }
}
