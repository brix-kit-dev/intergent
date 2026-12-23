package aie.http;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;

/**
 * Who has how many event streams open on this instance (points 40 and 86). A visitor, the end user of a browser's token,
 * has at most {@link #VISITOR}, whatever they are for, so that no one visitor takes what the others need. A stream that
 * follows an answer again, for a resume or a streamed retry, also takes one of the instance's {@link StreamLimit#max()}
 * slots. Half of them are the visitors' and half the servers', and one tenant's visitors, or its servers, have at most
 * half of their half: so a tenant has at most half the slots, and public site keys, which let anyone be a visitor, never
 * take what the servers need.
 *
 * <p>The stream of a new question takes no slot, so a question is asked and answered however full the slots are. It reads
 * the log only while its answer is being written, and an instance writes few answers at once, each tenant fewer still
 * (M3-6-3), so those bound these streams already.
 *
 * <p>A stream that may not open has done nothing: 429 with Retry-After, as when the instance writes as many answers as it
 * may. What a stream took comes back when it ends, whichever way it ends.
 */
final class StreamSlots {

    /** How many streams a visitor may have open at once: several tabs, or a connection lost and resumed a few times. */
    static final int VISITOR = 5;
    /** As for a full instance: long enough for some streams to end, short enough for a caller to wait. */
    static final Duration RETRY_AFTER = Duration.ofSeconds(5);

    /** Who opens a stream. */
    sealed interface Opener {

        /** A browser, for the end user of its token. */
        record Visitor(String tenantId, String endUserId) implements Opener {
        }

        /** A tenant's servers, with its server key, whichever tenant they act for. */
        record Servers(String tenantId) implements Opener {
        }
    }

    /** Open streams that count together: whose they are, how many there may be, and what the next one is told then. */
    private record Count(String whose, int most, String full) {
    }

    private final int half;
    private final int quarter;
    /** The open streams of each count that has any. */
    private final Map<String, Integer> open = new HashMap<>();

    StreamSlots(StreamLimit limit) {
        this.half = limit.max() / 2;
        this.quarter = limit.max() / 4;
    }

    /**
     * Runs the stream of a new question, from before it is asked until the stream has ended. A visitor with as many
     * streams open as it may have gets 429, and nothing is asked.
     */
    <T> T ask(Opener opener, Supplier<T> stream) {
        return run(switch (opener) {
            case Opener.Visitor visitor -> List.of(own(visitor));
            case Opener.Servers servers -> List.of();
        }, stream);
    }

    /**
     * Runs a stream that follows an answer again, from before it reads or sends anything until it has ended. With no slot
     * free for its opener it does not run, and the caller gets 429.
     */
    <T> T follow(Opener opener, Supplier<T> stream) {
        return run(switch (opener) {
            case Opener.Visitor visitor -> List.of(own(visitor),
                    new Count("the visitors of " + visitor.tenantId(), quarter,
                            "The tenant's visitors have as many event streams open on this instance as they may"),
                    new Count("the visitors", half, "This instance has as many event streams open as it may"));
            case Opener.Servers servers -> List.of(
                    new Count("the servers of " + servers.tenantId(), quarter,
                            "The tenant's servers have as many event streams open on this instance as they may"),
                    new Count("the servers", half, "This instance has as many event streams open as it may"));
        }, stream);
    }

    private static Count own(Opener.Visitor visitor) {
        return new Count("the visitor " + visitor.endUserId(), VISITOR,
                "This end user has as many event streams open as it may have at once");
    }

    /** Runs the stream while it counts in each of these, and gives that back however it ends, a failure included. */
    private <T> T run(List<Count> counts, Supplier<T> stream) {
        take(counts);
        try {
            return stream.get();
        } finally {
            giveBack(counts);
        }
    }

    /** One more stream in each of these counts, or in none of them when one is full. */
    private synchronized void take(List<Count> counts) {
        for (Count count : counts) {
            if (open.getOrDefault(count.whose(), 0) >= count.most()) {
                throw full(count.full());
            }
        }
        for (Count count : counts) {
            open.merge(count.whose(), 1, Integer::sum);
        }
    }

    private synchronized void giveBack(List<Count> counts) {
        for (Count count : counts) {
            open.computeIfPresent(count.whose(), (whose, streams) -> streams == 1 ? null : streams - 1);
        }
    }

    private static ErrorResponseException full(String why) {
        ErrorResponseException full = new ErrorResponseException(HttpStatus.TOO_MANY_REQUESTS, ProblemDetail.forStatusAndDetail(
                HttpStatus.TOO_MANY_REQUESTS, why + ", so try again after Retry-After"), null);
        full.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(RETRY_AFTER.toSeconds()));
        return full;
    }
}
