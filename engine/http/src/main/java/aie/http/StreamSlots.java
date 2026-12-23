package aie.http;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;

/**
 * Who has how many event streams open on this instance (points 40 and 86). A visitor, the end user of a browser's token,
 * has at most {@link #VISITOR}, whatever they are for and whichever token opened them, so that no one visitor takes what
 * the others need. A stream that follows an answer again, for a resume or a streamed retry, also takes one of the
 * instance's {@link StreamLimit#max()} slots. Half of them are for anonymous visitors, whose tokens a public site key
 * gives to anyone, and half for those a tenant answers for: its servers, and the users its servers signed in. One tenant
 * has at most half of each half, so at most half the slots, and whoever holds public site keys never takes what the
 * servers and the signed-in users need.
 *
 * <p>The stream of a new question takes no slot, so a question is asked and answered however full the slots are. It reads
 * the log only while its answer is being written, and an instance writes few answers at once ({@code Answers.MAX_RUNNING}),
 * so those bound how many of these streams read. One whose client does not read it waits on the client, not the database.
 *
 * <p>A stream that may not open has asked and stored nothing: 429 with Retry-After, as when the instance writes as many
 * answers as it may. What a stream took comes back when it ends, whichever way it ends.
 */
final class StreamSlots {

    /** How many streams a visitor may have open at once: several tabs, or a connection lost and resumed a few times. */
    static final int VISITOR = 5;
    /** As for a full instance: long enough for some streams to end, short enough for a caller to wait. */
    static final Duration RETRY_AFTER = Duration.ofSeconds(5);

    private static final Logger LOG = LoggerFactory.getLogger(StreamSlots.class);

    /** Who opens a stream. */
    sealed interface Opener {

        /** The tenant whose slots it takes. */
        String tenantId();

        /** A browser, for the end user of its token, anonymous or signed in. */
        record Visitor(String tenantId, String endUserId, boolean anonymous) implements Opener {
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
        return run(opener, switch (opener) {
            case Opener.Visitor visitor -> List.of(own(visitor));
            case Opener.Servers servers -> List.of();
        }, stream);
    }

    /**
     * Runs a stream that follows an answer again, from before it sends anything until it has ended. With no slot free for
     * its opener it does not run, and the caller gets 429.
     */
    <T> T follow(Opener opener, Supplier<T> stream) {
        return run(opener, switch (opener) {
            case Opener.Visitor visitor when visitor.anonymous() -> List.of(own(visitor),
                    new Count("anonymous visitors of " + visitor.tenantId(), quarter,
                            "The tenant's anonymous visitors have as many event streams open on this instance as they may"),
                    new Count("anonymous visitors", half,
                            "This instance has as many event streams open for anonymous visitors as it may"));
            case Opener.Visitor visitor -> List.of(own(visitor), known(visitor), allKnown());
            case Opener.Servers servers -> List.of(known(servers), allKnown());
        }, stream);
    }

    private static Count own(Opener.Visitor visitor) {
        return new Count("visitor " + visitor.endUserId(), VISITOR,
                "This end user has as many event streams open as it may have at once");
    }

    private Count known(Opener opener) {
        return new Count("servers and signed-in users of " + opener.tenantId(), quarter,
                "The tenant's servers and signed-in users have as many event streams open on this instance as they may");
    }

    private Count allKnown() {
        return new Count("servers and signed-in users", half,
                "This instance has as many event streams open for servers and signed-in users as it may");
    }

    /** Runs the stream while it counts in each of these, and gives that back however it ends, a failure included. */
    private <T> T run(Opener opener, List<Count> counts, Supplier<T> stream) {
        String full = take(counts);
        if (full != null) {
            LOG.info("No stream opens for the tenant {}: {}", opener.tenantId(), full);
            throw full(full);
        }
        try {
            return stream.get();
        } finally {
            giveBack(counts);
        }
    }

    /** One more stream in each of these counts, or in none of them when one is full: then what to tell the caller. */
    private synchronized @Nullable String take(List<Count> counts) {
        for (Count count : counts) {
            if (open.getOrDefault(count.whose(), 0) >= count.most()) {
                return count.full();
            }
        }
        for (Count count : counts) {
            open.merge(count.whose(), 1, Integer::sum);
        }
        return null;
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
