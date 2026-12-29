package aie.adapters.telemetryotel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import aie.ports.TelemetryPort;
import aie.ports.TelemetryPort.Operation;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.PointData;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * M3-7-3 and M3-7-4-1: OpenTelemetry's SDK behind the port, the collector's address as OpenTelemetry's variable means
 * it, a model call's span under the request's, across threads, and a model call's metrics.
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

    /** M3-7-4-1: the metrics are at /v1/metrics under the endpoint, by the same rule. */
    @ParameterizedTest
    @CsvSource({
        "http://127.0.0.1:4318, http://127.0.0.1:4318/v1/metrics",
        "https://collector.example/otlp/, https://collector.example/otlp/v1/metrics"
    })
    void theMetricsAreAtTheirPathUnderTheEndpoint(String endpoint, String metrics) {
        assertThat(OtelTelemetry.metrics(endpoint)).isEqualTo(metrics);
        assertThatThrownBy(() -> OtelTelemetry.metrics("ftp://127.0.0.1:4318")).isInstanceOf(IllegalArgumentException.class);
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
                try (TelemetryPort.Span call = telemetry.modelCall(Operation.CHAT, "fake", parent)) {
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
            try (TelemetryPort.Span call = telemetry.modelCall(Operation.CHAT, "fake", "00-" + TRACE + "-" + CALLERS_SPAN + "-01")) {
                given = call.traceparent();
            }
            assertThat(given).isEqualTo("00-" + TRACE + "-" + spans.getFinishedSpanItems().getFirst().getSpanId() + "-01");
            try (TelemetryPort.Span call = telemetry.modelCall(Operation.CHAT, "fake", "00-" + TRACE + "-" + CALLERS_SPAN + "-00")) {
                assertThat(call.traceparent()).startsWith("00-" + TRACE + "-").endsWith("-00").doesNotContain(CALLERS_SPAN);
            }
        }
    }

    /** Point 148: a call that makes vectors is told from one that answers, in its span and in its metrics. */
    @Test
    void aCallThatMakesVectorsHasItsOwnOperation() {
        InMemorySpanExporter spans = InMemorySpanExporter.create();
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        try (OtelTelemetry telemetry = OtelTelemetry.exportingTo(spans, reader)) {
            telemetry.modelCall(Operation.EMBEDDINGS, "fake/embedding", null).close();
            telemetry.modelCallEnded(new TelemetryPort.ModelCall("ten_a", "text_embedding", Operation.EMBEDDINGS, "fake/embedding",
                    "platform", "completed", null, Duration.ofMillis(100), null, 12, 0, BigDecimal.ZERO));

            AttributeKey<String> operation = AttributeKey.stringKey("gen_ai.operation.name");
            assertThat(spans.getFinishedSpanItems()).singleElement().satisfies(span -> {
                assertThat(span.getName()).isEqualTo("embeddings fake/embedding");
                assertThat(span.getAttributes().get(operation)).isEqualTo("embeddings");
            });
            assertThat(reader.collectAllMetrics()).filteredOn(metric -> metric.getName().equals("aie.model.calls")).singleElement()
                    .satisfies(metric -> assertThat(metric.getLongSumData().getPoints()).singleElement()
                            .satisfies(point -> assertThat(point.getAttributes().get(operation)).isEqualTo("embeddings")));
        }
    }

    /**
     * M3-7-4-1: a model call counts in five metrics, with their units and the conventions' buckets, by tenant, task,
     * model, who pays for it (point 53-5-3-1), ending and the failure's kind: a count, its time, its first piece's when one
     * came, its tokens in and out, and its cost.
     */
    @Test
    void aModelCallCountsInItsMetrics() {
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        try (OtelTelemetry telemetry = OtelTelemetry.exportingTo(InMemorySpanExporter.create(), reader)) {
            telemetry.modelCallEnded(new TelemetryPort.ModelCall("ten_a", "customer_chat", Operation.CHAT, "fake", "platform", "completed", null,
                    Duration.ofMillis(1500), Duration.ofMillis(200), 52, 28, new BigDecimal("0.000123")));
            telemetry.modelCallEnded(new TelemetryPort.ModelCall("ten_a", "customer_chat", Operation.CHAT, "fake", "tenant", "failed", "timed_out",
                    Duration.ofSeconds(120), null, 40, 0, BigDecimal.ZERO));

            Map<String, MetricData> metrics = reader.collectAllMetrics().stream()
                    .collect(Collectors.toMap(MetricData::getName, Function.identity()));

            assertThat(metrics).containsOnlyKeys("aie.model.calls", "gen_ai.client.operation.duration",
                    "aie.model.time_to_first_piece", "gen_ai.client.token.usage", "aie.model.cost");
            assertThat(metrics.values()).extracting(MetricData::getName, MetricData::getUnit).containsExactlyInAnyOrder(
                    tuple("aie.model.calls", "{call}"),
                    tuple("gen_ai.client.operation.duration", "s"),
                    tuple("aie.model.time_to_first_piece", "s"),
                    tuple("gen_ai.client.token.usage", "{token}"),
                    tuple("aie.model.cost", "{USD}"));
            Attributes completed = Attributes.builder().put("aie.tenant_id", "ten_a").put("aie.task", "customer_chat")
                    .put("gen_ai.operation.name", "chat").put("gen_ai.request.model", "fake").put("aie.paid_by", "platform")
                    .put("aie.ending", "completed").build();
            Attributes failed = completed.toBuilder().put("aie.paid_by", "tenant").put("aie.ending", "failed")
                    .put("error.type", "timed_out").build();
            assertThat(metrics.get("aie.model.calls").getLongSumData().getPoints())
                    .extracting(PointData::getAttributes, point -> point.getValue())
                    .containsExactlyInAnyOrder(tuple(completed, 1L),
                            tuple(failed, 1L));
            assertThat(metrics.get("gen_ai.client.operation.duration").getHistogramData().getPoints())
                    .extracting(PointData::getAttributes, HistogramPointData::getSum)
                    .containsExactlyInAnyOrder(tuple(completed, 1.5),
                            tuple(failed, 120.0));
            assertThat(metrics.get("gen_ai.client.operation.duration").getHistogramData().getPoints())
                    .allSatisfy(point -> assertThat(point.getBoundaries()).isEqualTo(OtelTelemetry.DURATION_BUCKETS));
            assertThat(metrics.get("aie.model.time_to_first_piece").getHistogramData().getPoints()).singleElement()
                    .satisfies(point -> {
                        assertThat(point.getAttributes()).isEqualTo(completed);
                        assertThat(point.getSum()).isEqualTo(0.2);
                        assertThat(point.getBoundaries()).isEqualTo(OtelTelemetry.FIRST_PIECE_BUCKETS);
                    });
            assertThat(metrics.get("gen_ai.client.token.usage").getHistogramData().getPoints())
                    .extracting(point -> point.getAttributes().get(AttributeKey.stringKey("aie.ending")),
                            point -> point.getAttributes().get(AttributeKey.stringKey("gen_ai.token.type")),
                            HistogramPointData::getSum)
                    .containsExactlyInAnyOrder(tuple("completed", "input", 52.0),
                            tuple("completed", "output", 28.0),
                            tuple("failed", "input", 40.0),
                            tuple("failed", "output", 0.0));
            assertThat(metrics.get("aie.model.cost").getDoubleSumData().getPoints())
                    .extracting(PointData::getAttributes, point -> point.getValue())
                    .containsExactlyInAnyOrder(tuple(completed, 0.000123),
                            tuple(failed, 0.0));
        }
    }

    /**
     * M3-7-4-1: the metrics not yet sent go out when it closes, as the api stops, without waiting for the next minute.
     * The exporter keeps the names it got even once it is shut down, which a reader does right after its last export.
     */
    @Test
    void theLastMetricsGoOutWhenItCloses() {
        List<String> sent = new CopyOnWriteArrayList<>();
        MetricExporter exporter = new MetricExporter() {
            @Override
            public CompletableResultCode export(Collection<MetricData> metrics) {
                metrics.forEach(metric -> sent.add(metric.getName()));
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public AggregationTemporality getAggregationTemporality(InstrumentType instrument) {
                return AggregationTemporality.CUMULATIVE;
            }
        };
        OtelTelemetry telemetry = OtelTelemetry.exportingTo(InMemorySpanExporter.create(),
                PeriodicMetricReader.builder(exporter).setInterval(Duration.ofHours(1)).build());
        telemetry.modelCallEnded(new TelemetryPort.ModelCall("ten_a", "customer_chat", Operation.CHAT, "fake", "platform", "completed", null,
                Duration.ofMillis(10), null, 1, 1, BigDecimal.ZERO));
        assertThat(sent).isEmpty();

        telemetry.close();

        assertThat(sent).contains("aie.model.calls");
    }

    /**
     * M3-7-4-2: a request counts in http.server.request.duration, in seconds with the HTTP conventions' buckets, by its
     * method, route and status, or its failure's class; a route or a status it does not have is left out, and a method
     * HTTP does not define, or one in other letters, counts as _OTHER.
     */
    @Test
    void aRequestCountsInItsMetric() {
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        try (OtelTelemetry telemetry = OtelTelemetry.exportingTo(InMemorySpanExporter.create(), reader)) {
            telemetry.requestEnded(new TelemetryPort.HttpRequest("POST", "/v1/conversations", 201, null, Duration.ofMillis(30)));
            telemetry.requestEnded(new TelemetryPort.HttpRequest("GET", null, null, "java.lang.IllegalStateException",
                    Duration.ofMillis(2)));
            telemetry.requestEnded(new TelemetryPort.HttpRequest("FOO", "/healthz", 405, null, Duration.ofMillis(1)));
            telemetry.requestEnded(new TelemetryPort.HttpRequest("get", "/healthz", 405, null, Duration.ofMillis(1)));

            MetricData metric = reader.collectAllMetrics().stream()
                    .filter(data -> data.getName().equals("http.server.request.duration")).findFirst().orElseThrow();

            assertThat(metric.getUnit()).isEqualTo("s");
            assertThat(metric.getHistogramData().getPoints()).extracting(PointData::getAttributes, HistogramPointData::getCount)
                    .containsExactlyInAnyOrder(
                            tuple(Attributes.builder().put("http.request.method", "POST").put("http.route", "/v1/conversations")
                                    .put("http.response.status_code", 201L).build(), 1L),
                            tuple(Attributes.builder().put("http.request.method", "GET")
                                    .put("error.type", "java.lang.IllegalStateException").build(), 1L),
                            tuple(Attributes.builder().put("http.request.method", "_OTHER").put("http.route", "/healthz")
                                    .put("http.response.status_code", 405L).build(), 2L));
            assertThat(metric.getHistogramData().getPoints())
                    .allSatisfy(point -> assertThat(point.getBoundaries()).isEqualTo(OtelTelemetry.REQUEST_BUCKETS))
                    .anySatisfy(point -> assertThat(point.getSum()).isEqualTo(0.03));
        }
    }

    /** M3-7-3-2: a model call without a parent starts a trace of its own. */
    @Test
    void aModelCallWithoutAParentStartsATraceOfItsOwn() {
        InMemorySpanExporter spans = InMemorySpanExporter.create();
        try (OtelTelemetry telemetry = OtelTelemetry.exportingTo(spans)) {
            telemetry.modelCall(Operation.CHAT, "fake", null).close();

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
            try (TelemetryPort.Span call = telemetry.modelCall(Operation.CHAT, "fake", parent)) {
                assertThat(call.traceId()).isEqualTo(TRACE);
            }

            assertThat(spans.getFinishedSpanItems()).isEmpty();
        }
    }
}
