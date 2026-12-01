package aie.adapters.telemetryotel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.ports.TelemetryPort;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * M3-7-3-1 and M3-7-3-2: OpenTelemetry's SDK behind the port, the collector's address as OpenTelemetry's variable means
 * it, and a model call's span under the request's, across threads.
 */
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

    /** M3-7-3-2: the span current on a thread is given as its traceparent header, sampled or not as it is; none, null. */
    @Test
    void theCurrentSpanIsGivenAsItsTraceparent() {
        try (OtelTelemetry telemetry = OtelTelemetry.local()) {
            assertThat(telemetry.traceparent()).isNull();
            try (TelemetryPort.Span span = telemetry.request("POST", "00-" + TRACE + "-" + CALLERS_SPAN + "-01")) {
                assertThat(telemetry.traceparent())
                        .isEqualTo("00-" + span.traceId() + "-" + Span.current().getSpanContext().getSpanId() + "-01")
                        .doesNotContain(CALLERS_SPAN);
            }
            try (TelemetryPort.Span span = telemetry.request("POST", "00-" + TRACE + "-" + CALLERS_SPAN + "-00")) {
                assertThat(telemetry.traceparent()).startsWith("00-" + span.traceId() + "-").endsWith("-00");
            }
            assertThat(telemetry.traceparent()).isNull();
        }
    }

    /**
     * M3-7-3-2: a model call's span, started on another thread with the header of the request's span, is that span's
     * child: a client span named by the operation and the model, with the conventions' attributes and the metadata it is
     * given, current on its thread while it is open.
     */
    @Test
    void aModelCallIsAClientSpanUnderTheSpanItIsGiven() throws Exception {
        InMemorySpanExporter spans = InMemorySpanExporter.create();
        try (OtelTelemetry telemetry = OtelTelemetry.exportingTo(spans)) {
            String parent;
            try (TelemetryPort.Span request = telemetry.request("POST", "00-" + TRACE + "-" + CALLERS_SPAN + "-01")) {
                assertThat(request.traceId()).isEqualTo(TRACE);
                parent = telemetry.traceparent();
            }
            AtomicReference<String> currentWhileOpen = new AtomicReference<>();
            Thread answering = Thread.ofVirtual().start(() -> {
                try (TelemetryPort.Span call = telemetry.modelCall("fake", parent)) {
                    call.set("aie.task", "customer_chat");
                    call.set("gen_ai.usage.input_tokens", 5);
                    currentWhileOpen.set(Span.current().getSpanContext().getTraceId());
                }
            });
            assertThat(answering.join(Duration.ofSeconds(10))).isTrue();

            List<SpanData> ended = spans.getFinishedSpanItems();
            assertThat(ended).hasSize(2);
            assertThat(currentWhileOpen).hasValue(TRACE);
            assertThat(ended.get(1)).satisfies(call -> {
                assertThat(call.getKind()).isEqualTo(SpanKind.CLIENT);
                assertThat(call.getName()).isEqualTo("chat fake");
                assertThat(call.getTraceId()).isEqualTo(TRACE);
                assertThat(call.getParentSpanId()).isEqualTo(ended.get(0).getSpanId());
                assertThat(call.getAttributes().get(AttributeKey.stringKey("gen_ai.operation.name"))).isEqualTo("chat");
                assertThat(call.getAttributes().get(AttributeKey.stringKey("gen_ai.request.model"))).isEqualTo("fake");
                assertThat(call.getAttributes().get(AttributeKey.stringKey("aie.task"))).isEqualTo("customer_chat");
                assertThat(call.getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens"))).isEqualTo(5L);
                assertThat(call.getAttributes().size()).isEqualTo(4);
            });
        }
    }

    /**
     * M3-7-3-3: a span gives itself as a traceparent header, so that a call it makes names it as the parent: its own ID
     * in its trace, never its parent's, sampled or not as it is.
     */
    @Test
    void aSpanGivesItselfAsItsTraceparent() {
        InMemorySpanExporter spans = InMemorySpanExporter.create();
        try (OtelTelemetry telemetry = OtelTelemetry.exportingTo(spans)) {
            String given;
            try (TelemetryPort.Span call = telemetry.modelCall("fake", "00-" + TRACE + "-" + CALLERS_SPAN + "-01")) {
                given = call.traceparent();
            }
            assertThat(given).isEqualTo("00-" + TRACE + "-" + spans.getFinishedSpanItems().getFirst().getSpanId() + "-01");
            try (TelemetryPort.Span call = telemetry.modelCall("fake", "00-" + TRACE + "-" + CALLERS_SPAN + "-00")) {
                assertThat(call.traceparent()).startsWith("00-" + TRACE + "-").endsWith("-00").doesNotContain(CALLERS_SPAN);
            }
        }
    }

    /** M3-7-3-2: a model call without a parent starts a trace of its own. */
    @Test
    void aModelCallWithoutAParentStartsATraceOfItsOwn() {
        InMemorySpanExporter spans = InMemorySpanExporter.create();
        try (OtelTelemetry telemetry = OtelTelemetry.exportingTo(spans)) {
            telemetry.modelCall("fake", null).close();

            assertThat(spans.getFinishedSpanItems()).singleElement().satisfies(call -> {
                assertThat(call.getParentSpanContext().isValid()).isFalse();
                assertThat(call.getTraceId()).matches("[0-9a-f]{32}").isNotEqualTo("0".repeat(32)).isNotEqualTo(TRACE);
            });
        }
    }

    /** M3-7-3-2: under a request whose caller said not to sample, the model call is not recorded either. */
    @Test
    void aModelCallUnderARequestNotToSampleIsNotRecordedEither() {
        InMemorySpanExporter spans = InMemorySpanExporter.create();
        try (OtelTelemetry telemetry = OtelTelemetry.exportingTo(spans)) {
            String parent;
            try (TelemetryPort.Span request = telemetry.request("POST", "00-" + TRACE + "-" + CALLERS_SPAN + "-00")) {
                assertThat(request.traceId()).isEqualTo(TRACE);
                parent = telemetry.traceparent();
            }
            try (TelemetryPort.Span call = telemetry.modelCall("fake", parent)) {
                assertThat(call.traceId()).isEqualTo(TRACE);
            }

            assertThat(spans.getFinishedSpanItems()).isEmpty();
        }
    }
}
