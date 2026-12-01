package aie.core.telemetry.internal;

import aie.core.telemetry.api.Tracing;
import aie.ports.TelemetryPort;
import java.time.Duration;
import java.util.Objects;

/** {@link Tracing} by the telemetry port, whatever adapter stands behind it (M3-7-3-1, M3-7-4-2). */
public final class PortTracing implements Tracing {

    private final TelemetryPort telemetry;

    public PortTracing(TelemetryPort telemetry) {
        this.telemetry = Objects.requireNonNull(telemetry, "Tracing needs a telemetry port");
    }

    @Override
    public Span request(String method, String traceparent) {
        return new RequestSpan(telemetry.request(method, traceparent));
    }

    @Override
    public void requestEnded(String method, String route, Integer status, String errorType, Duration duration) {
        telemetry.requestEnded(new TelemetryPort.HttpRequest(method, route, status, errorType, duration));
    }

    /** The port's span, as the interface layer sees it. */
    private record RequestSpan(TelemetryPort.Span span) implements Span {

        @Override
        public String traceId() {
            return span.traceId();
        }

        @Override
        public void set(String key, String value) {
            span.set(key, value);
        }

        @Override
        public void set(String key, long value) {
            span.set(key, value);
        }

        @Override
        public void close() {
            span.close();
        }
    }
}
