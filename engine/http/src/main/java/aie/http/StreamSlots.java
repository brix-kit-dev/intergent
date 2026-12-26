package aie.http;

import aie.core.Shares;
import java.time.Duration;
import java.util.function.Supplier;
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
 * gives to anyone, and half for those a tenant answers for: its servers, and the users its servers signed in. So whoever
 * holds public site keys never takes what the servers and the signed-in users need. No tenant has more slots of a half
 * than stay free in it, but for its first ({@link Shares}, point 119), so it has at most half of each half, and a few
 * tenants leave some for the others.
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

    /** The streams of each visitor, by its end user's ID. */
    private final Shares own = new Shares(Long.MAX_VALUE, VISITOR, VISITOR);
    /** The slots of each half, by the tenant. */
    private final Shares anonymous;
    private final Shares known;

    StreamSlots(StreamLimit limit) {
        this.anonymous = new Shares(limit.max() / 2, limit.max() / 2, 1);
        this.known = new Shares(limit.max() / 2, limit.max() / 2, 1);
    }

    /**
     * Runs the stream of a new question, from before it is asked until the stream has ended. A visitor with as many
     * streams open as it may have gets 429, and nothing is asked.
     */
    <T> T ask(Opener opener, Supplier<T> stream) {
        return switch (opener) {
            case Opener.Visitor visitor -> own(visitor, stream);
            case Opener.Servers servers -> stream.get();
        };
    }

    /**
     * Runs a stream that follows an answer again, from before it sends anything until it has ended. With no slot free for
     * its opener it does not run, and the caller gets 429.
     */
    <T> T follow(Opener opener, Supplier<T> stream) {
        return switch (opener) {
            case Opener.Visitor visitor when visitor.anonymous() -> own(visitor, () -> slot(anonymous, opener, "anonymous visitors", stream));
            case Opener.Visitor visitor -> own(visitor, () -> slot(known, opener, "servers and signed-in users", stream));
            case Opener.Servers servers -> slot(known, opener, "servers and signed-in users", stream);
        };
    }

    /** Runs the stream while it counts as one of the visitor's. */
    private <T> T own(Opener.Visitor visitor, Supplier<T> stream) {
        if (!own.take(visitor.endUserId(), 1)) {
            throw full(visitor, "This end user has as many event streams open as it may have at once");
        }
        try {
            return stream.get();
        } finally {
            own.giveBack(visitor.endUserId(), 1);
        }
    }

    /** Runs the stream while it holds one of the slots that are for these. */
    private <T> T slot(Shares slots, Opener opener, String whose, Supplier<T> stream) {
        if (!slots.take(opener.tenantId(), 1)) {
            throw full(opener, slots.held(opener.tenantId()) > 0
                    ? "The tenant's " + whose + " have as many event streams open on this instance as they may"
                    : "This instance has as many event streams open for " + whose + " as it may");
        }
        try {
            return stream.get();
        } finally {
            slots.giveBack(opener.tenantId(), 1);
        }
    }

    private static ErrorResponseException full(Opener opener, String why) {
        LOG.info("No stream opens for the tenant {}: {}", opener.tenantId(), why);
        ErrorResponseException full = new ErrorResponseException(HttpStatus.TOO_MANY_REQUESTS, ProblemDetail.forStatusAndDetail(
                HttpStatus.TOO_MANY_REQUESTS, why + ", so try again after Retry-After"), null);
        full.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(RETRY_AFTER.toSeconds()));
        return full;
    }
}
