package aie.adapters.telemetryotel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.ports.TelemetryPort;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** M3-7-3-1: OpenTelemetry's SDK behind the port, and the collector's address as OpenTelemetry's variable means it. */
class OtelTelemetryTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String CALLERS_SPAN = "00f067aa0ba902b7";

    /** The traces are at /v1/traces under the endpoint, whatever path it has. */
    @ParameterizedTest
    @CsvSource({
        "http://127.0.0.1:4318, http://127.0.0.1:4318/v1/traces",
        "http://127.0.0.1:4318/, http://127.0.0.1:4318/v1/traces",
        "https://collector.example/otlp, https://collector.example/otlp/v1/traces",
        "' HTTP://127.0.0.1:4318 ', HTTP://127.0.0.1:4318/v1/traces"
    })
    void theTracesAreAtTheirPathUnderTheEndpoint(String endpoint, String traces) {
        assertThat(OtelTelemetry.traces(endpoint)).isEqualTo(traces);
    }

    /** Anything else is refused, with what it has to be, so the role refuses to start rather than send nowhere. */
    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1:4318", "ftp://127.0.0.1:4318", "http://", "http:///v1", "not a url",
        "http://127.0.0.1:4318?query", "http://127.0.0.1:4318#part", "http://user:secret@127.0.0.1:4318", ""})
    void anEndpointThatIsNoHttpUrlIsRefused(String endpoint) {
        assertThatThrownBy(() -> OtelTelemetry.traces(endpoint)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("must be an http or https URL with a host, such as http://127.0.0.1:4318");
    }

    @Test
    void aRequestWithATraceIsTheChildOfTheCallersSpan() {
        InMemorySpanExporter spans = InMemorySpanExporter.create();
        try (OtelTelemetry telemetry = OtelTelemetry.exportingTo(spans)) {
            try (TelemetryPort.Span span = telemetry.request("POST", "00-" + TRACE + "-" + CALLERS_SPAN + "-01")) {
                assertThat(span.traceId()).isEqualTo(TRACE);
            }

            assertThat(spans.getFinishedSpanItems()).singleElement().satisfies(span -> {
                assertThat(span.getTraceId()).isEqualTo(TRACE);
                assertThat(span.getParentSpanId()).isEqualTo(CALLERS_SPAN);
                assertThat(span.getResource().getAttribute(AttributeKey.stringKey("service.name")))
                        .isEqualTo(OtelTelemetry.SERVICE);
            });
        }
    }

    @Test
    void aRequestWithoutATraceStartsOneOfItsOwn() {
        try (OtelTelemetry telemetry = OtelTelemetry.local();
                TelemetryPort.Span first = telemetry.request("GET", null)) {
            try (TelemetryPort.Span second = telemetry.request("GET", null)) {
                assertThat(first.traceId()).matches("[0-9a-f]{32}").isNotEqualTo("0".repeat(32));
                assertThat(second.traceId()).matches("[0-9a-f]{32}").isNotEqualTo(first.traceId());
            }
        }
    }

    /** While a request's span is open it is the thread's current one, so the work under it joins it; after, it is not. */
    @Test
    void aSpanIsTheThreadsCurrentOneWhileItIsOpen() {
        try (OtelTelemetry telemetry = OtelTelemetry.local()) {
            String trace;
            try (TelemetryPort.Span span = telemetry.request("GET", null)) {
                trace = span.traceId();
                assertThat(Span.current().getSpanContext().getTraceId()).isEqualTo(trace);
            }
            assertThat(Span.current().getSpanContext().isValid()).isFalse();
        }
    }
}
