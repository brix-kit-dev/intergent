package aie.ports;

import java.math.BigDecimal;
import java.time.Duration;

/**
 * Tracing and metrics (blueprint 13.1, M3-7-3 and M3-7-4): the engine's spans, joined to the caller's trace by W3C Trace
 * Context, and its metrics, both sent on to a collector when the deployment names one. Each request has a span, and each
 * model call one under the request that asked for it; both are counted in the metrics. Spans and metrics hold metadata
 * only, such as names, IDs, counts and times, never a text of what anyone said (S-6). The engine knows only this port
 * (A-2); the first adapter is OpenTelemetry's.
 */
public interface TelemetryPort {

    /** A span under way. Its context is the thread's current one until it ends. */
    interface Span extends AutoCloseable {

        /** Its trace's ID as the logs carry it: 32 lowercase hexadecimal digits, never all zeros. */
        String traceId();

        /**
         * This span as a traceparent header in its first version's form, sampled or not as it is, so that a call it
         * makes names it as the caller's span, such as a model call's request to its service (M3-7-3-3).
         */
        String traceparent();

        /** A piece of metadata, such as {@code http.route}; never a text of what anyone said. */
        void set(String key, String value);

        /** A number, such as {@code http.response.status_code}. */
        void set(String key, long value);

        /** Ends it, and its context is no longer the thread's current one. */
        @Override
        void close();
    }

    /**
     * Starts the span of a request on this thread: the child of the caller's span when it sent one, the root of a new
     * trace when it did not.
     *
     * @param method the request's method, such as POST, which names the span
     * @param traceparent the caller's traceparent header, valid and in its first version's form, or null
     */
    Span request(String method, String traceparent);

    /**
     * The span that is current on this thread, as a traceparent header in its first version's form, so that a span on
     * another thread can be its child (M3-7-3-2); null when the thread has none.
     */
    String traceparent();

    /**
     * Starts the span of a model call on this thread (M3-7-3-2): the child of the span the header names, such as the
     * request's that asked, the root of a new trace without one.
     *
     * @param operation what the call does, which names the span with the model
     * @param model the model's ID in the registry
     * @param parent a traceparent header in its first version's form, such as {@link #traceparent()} gave on the thread
     *     that asked, or null
     */
    Span modelCall(Operation operation, String model, String parent);

    /** What a model is called for. */
    enum Operation {
        /** To answer in a conversation. */
        CHAT,
        /** To turn texts into vectors (point 148). */
        EMBEDDINGS
    }

    /**
     * Counts a model call that has ended in the metrics (M3-7-4-1): by its tenant, task and model, who pays for it (point
     * 53-5-3-1), and how it ended, with how long it took and how long its first piece did, its tokens and its cost. Metrics
     * count every call, whether its trace is sampled or not.
     */
    void modelCallEnded(ModelCall call);

    /**
     * A model call that has ended, as the metrics count it (M3-7-4-1). It holds metadata only.
     *
     * @param tenantId the tenant the call was for: every metric is by tenant (M3-7, decision 4)
     * @param task the task, such as customer_chat
     * @param operation what the call does
     * @param model the model's ID in the registry
     * @param paidBy who pays the model's provider for the call: platform, or tenant when it went with the key an
     *     application placed (point 53-5-3-1)
     * @param ending how the call ended, by the audit's name for it: completed, cancelled, failed or output_blocked
     * @param errorType a failure's kind, such as timed_out, or the class of what the call threw; null for a call that
     *     did not fail
     * @param duration how long the call took, from right before the model was asked until its end was known
     * @param firstPiece how long the model's first piece took from the same start, or null when none came
     * @param inputTokens the tokens the model was sent, as it reported them
     * @param outputTokens the tokens it wrote
     * @param cost what the call cost in US dollars, exactly
     */
    record ModelCall(String tenantId, String task, Operation operation, String model, String paidBy, String ending, String errorType,
            Duration duration, Duration firstPiece, long inputTokens, long outputTokens, BigDecimal cost) {
    }

    /**
     * Counts a request that has ended in the metrics (M3-7-4-2): how long it took, by its method, its route and its
     * status, or the class of the failure that left it. Every request counts, whether its trace is sampled or not.
     */
    void requestEnded(HttpRequest request);

    /**
     * A request that has ended, as the metrics count it (M3-7-4-2). It holds metadata only.
     *
     * @param method its method as the client sent it; the adapter keeps the methods HTTP defines and counts any other as
     *     one, so that what a client sends cannot add to the metrics without bound
     * @param route the pattern of the route that took it, such as /v1/conversations/{conversation_id}/messages, without
     *     any ID; null when no route took it
     * @param status the status of its response, or null when a failure left the request before one was set
     * @param errorType the class of the failure that left the request, or null when none did
     * @param duration how long it took; a stream's request lasts until the stream ends
     */
    record HttpRequest(String method, String route, Integer status, String errorType, Duration duration) {
    }
}
