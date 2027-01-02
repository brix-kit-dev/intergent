package aie.http;

import java.time.Duration;

/**
 * How much of the request bodies an instance holds at once, and how long it waits for one (point 92). A body takes
 * {@link #room()} as it comes, past its first 8 KiB, and gives it back once it has been read to its end, or, for a body
 * a filter reads first, once the request has read the last filter's copy. Half of the room is for bodies from servers,
 * with server keys, of which one tenant's hold at most half; half is for bodies from visitors, with browsers' tokens,
 * of which one tenant's hold at most a sixteenth of the room, as the bodies read before any credential do
 * ({@link Room}, {@link BodyLimitFilter}). A body must have come within {@link #deadline()} of when the engine
 * first reads it, and without pausing for half that. The api role uses {@link #DEFAULT}; a test may register others. A
 * body whose part past its first 8 KiB is more than its share never finds room, and is refused with 429 rather than
 * 413: one of 1 MiB from a visitor, with less room than 16 MiB less 128 KiB; from a server, with less than a quarter of
 * that; one of 64 KiB read before any credential, with less than 896 KiB.
 *
 * <p>An uploaded file goes to the disk as it comes (point 170, {@link UploadFilter}). So it takes {@link #disk()} instead,
 * which is shared out the same way, until its request ends, and has {@link #fileDeadline()} to come, with no longer pauses than
 * any body.
 */
public record BodyLimits(long room, Duration deadline, long disk, Duration fileDeadline) {

    private static final long MIB = 1024 * 1024;

    /**
     * 32 MiB: 16 for servers, 8 of them for one tenant's, and 16 for visitors, 2 of them for one tenant's. A body costs
     * the heap about three times its size while it is read, so these take about 100 MiB of it at most: a small part of
     * the quarter of the machine's memory that Java takes for its heap when nothing sets it. The first 8 KiB of each
     * body take none of the room: with the buffers they are read into they cost some tens of KiB a connection, as
     * Tomcat's own buffers do, so what they take of the heap only a proxy that limits the connections keeps small. 10
     * seconds: the largest body, 1 MiB, takes 8 on an uplink of 1 Mbit/s.
     */
    public static final BodyLimits DEFAULT = new BodyLimits(32 * MIB, Duration.ofSeconds(10));

    /** With the files' part as it always is: 2 GiB, of which servers have half and one tenant's half of that, 10 of the largest. */
    public BodyLimits(long room, Duration deadline) {
        this(room, deadline, 2048 * MIB, Duration.ofMinutes(10));
    }

    public BodyLimits {
        // The smallest part of it that Room tells apart is a 256th.
        if (room < 256 || disk < 256) {
            throw new IllegalArgumentException("Bodies must have room, not " + Math.min(room, disk) + " bytes");
        }
        if (deadline == null || deadline.toMillis() < 2 || fileDeadline == null || fileDeadline.toMillis() < 2) {
            throw new IllegalArgumentException("A body needs some time to come, not " + deadline + " or " + fileDeadline);
        }
    }
}
