package aie.ports;

/**
 * Tracing (blueprint 13.1, M3-7-3): the engine's spans, joined to the caller's trace by W3C Trace Context, and sent on to
 * a collector when the deployment names one. A span holds metadata only, such as names, IDs, counts and times, never a
 * text of what anyone said (S-6). The engine knows only this port (A-2); the first adapter is OpenTelemetry's.
 */
public interface TelemetryPort {

    /** A span under way. Its context is the thread's current one until it ends. */
    interface Span extends AutoCloseable {

        /** Its trace's ID as the logs carry it: 32 lowercase hexadecimal digits, never all zeros. */
        String traceId();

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
}
