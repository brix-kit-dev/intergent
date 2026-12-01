package aie.http;

import aie.core.telemetry.api.Tracing;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import org.jspecify.annotations.Nullable;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Each request's span (blueprint 13.1, M3-7-3-1): the child of the caller's span when its traceparent header is valid,
 * the root of a new trace otherwise. Its trace ID goes into the logs, so the logs of the host and the engine line up, and
 * every request's lines carry one. The span holds metadata only (S-6): the method, the route as its pattern, never with
 * the IDs in it, and the status, or the class of the failure that left the request. It ends when the request does, a
 * stream's included.
 *
 * <p>Each request also counts in the metrics (M3-7-4-2), sampled or not: how long it took, by the same method, route and
 * status, or the failure's class. The error page's dispatch counts nothing more: it serves a request that has counted.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
class TraceparentFilter extends OncePerRequestFilter {

    static final String HEADER = "traceparent";
    static final String LOG_KEY = "trace_id";
    /** The request attribute that keeps the trace ID for the lines after the span: the error page's, a cut connection's. */
    static final String TRACE_ID = TraceparentFilter.class.getName() + ".traceId";

    private final Tracing tracing;

    TraceparentFilter(Tracing tracing) {
        this.tracing = tracing;
    }

    /** The failures that reach the error page are the ones most worth tracing, so this filter runs for them too. */
    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getDispatcherType() == DispatcherType.ERROR) {
            // The error page logs its request's failure once that request's span has ended: the line takes its trace.
            logged(request.getAttribute(TRACE_ID) instanceof String trace ? trace : null, request, response, chain);
            return;
        }
        String traceparent = Traceparent.header(Collections.list(request.getHeaders(HEADER))).orElse(null);
        long started = System.nanoTime();
        Integer status = null;
        String failed = null;
        try (Tracing.Span span = tracing.request(request.getMethod(), traceparent)) {
            request.setAttribute(TRACE_ID, span.traceId());
            try {
                logged(span.traceId(), request, response, chain);
                int sent = response.getStatus();
                span.set("http.response.status_code", sent);
                status = sent;
            } catch (IOException | ServletException | RuntimeException | Error failure) {
                failed = failure.getClass().getName();
                span.set("error.type", failed);
                throw failure;
            } finally {
                String route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String pattern
                        ? pattern : null;
                if (route != null) {
                    span.set("http.route", route);
                }
                tracing.requestEnded(request.getMethod(), route, status, failed, Duration.ofNanos(System.nanoTime() - started));
            }
        }
    }

    private static void logged(@Nullable String trace, HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (trace != null) {
            MDC.put(LOG_KEY, trace);
        }
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(LOG_KEY);
        }
    }
}
