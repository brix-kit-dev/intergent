package aie.core.telemetry.api;

import java.time.Duration;

/**
 * Tracing for the interface layer (blueprint 13.1, M3-7-3-1): the span of each request, and its count in the metrics
 * (M3-7-4-2), by the telemetry port, which the interface layer does not reach itself (A-1). Both hold metadata only, never
 * a text of what anyone said (S-6).
 */
public interface Tracing {

    /** A request's span under way. Its context is the thread's current one until it ends. */
    interface Span extends AutoCloseable {

        /** Its trace's ID as the logs carry it: 32 lowercase hexadecimal digits, never all zeros. */
        String traceId();

        /** A piece of metadata, such as {@code http.route}. */
        void set(String key, String value);

        /** A number, such as {@code http.response.status_code}. */
        void set(String key, long value);

        /** Ends it, and its context is no longer the thread's current one. */
        @Override
        void close();
    }

    /**
     * Starts a request's span on this thread: the child of the caller's span when it sent one, the root of a new trace
     * when it did not.
     *
     * @param method the request's method, such as POST, which names the span
     * @param traceparent the caller's traceparent header, valid and in its first version's form, or null
     */
    Span request(String method, String traceparent);

    /**
     * Counts a request that has ended in the metrics (M3-7-4-2), whether its trace is sampled or not.
     *
     * @param method its method as the client sent it
     * @param route the pattern of the route that took it, or null when none did
     * @param status the status of its response, or null when a failure left the request before one was set
     * @param errorType the class of the failure that left it, or null when none did
     * @param duration how long it took
     */
    void requestEnded(String method, String route, Integer status, String errorType, Duration duration);
}
