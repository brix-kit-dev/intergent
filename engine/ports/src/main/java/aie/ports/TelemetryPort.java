package aie.ports;

/**
 * Tracing (blueprint 13.1, M3-7-3): the engine's spans, joined to the caller's trace by W3C Trace Context, and sent on to
 * a collector when the deployment names one: each request's, and each model call's under the request that asked for it.
 * A span holds metadata only, such as names, IDs, counts and times, never a text of what anyone said (S-6). The engine
 * knows only this port (A-2); the first adapter is OpenTelemetry's.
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
     * @param model the model's ID in the registry, which names the span
     * @param parent a traceparent header in its first version's form, such as {@link #traceparent()} gave on the thread
     *     that asked, or null
     */
    Span modelCall(String model, String parent);
}
