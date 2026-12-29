package aie.adapters.telemetryotel;

import aie.ports.TelemetryPort;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.DoubleCounter;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongHistogram;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapSetter;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.SdkMeterProviderBuilder;
import io.opentelemetry.sdk.metrics.export.MetricReader;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * {@link TelemetryPort} by OpenTelemetry's SDK (M3-7-3-1). Every request has a span, and so a trace ID for its logs. Spans
 * go on to a collector only when the deployment names one, by OTLP over HTTP, which the JDK's own client sends; without
 * one, nothing leaves the process. A caller's traceparent that says not to sample is followed: its span is not recorded,
 * and neither are the spans under it.
 *
 * <p>A model call's span (M3-7-3-2) follows OpenTelemetry's conventions for generative AI as far as they fit: a client
 * span named by the operation and the model, such as {@code chat fake}, with {@code gen_ai.operation.name} and
 * {@code gen_ai.request.model}.
 *
 * <p>The metrics (M3-7-4-1) go to the same collector by OTLP over HTTP, every minute and once more when it closes; without
 * one they go nowhere. Each model call counts in five, all by tenant, task, model, who pays for it ({@code aie.paid_by},
 * point 53-5-3-1) and ending, and the failure's kind:
 * {@code aie.model.calls}, {@code gen_ai.client.operation.duration}, {@code aie.model.time_to_first_piece},
 * {@code gen_ai.client.token.usage} and {@code aie.model.cost}. Their names, and their histograms' buckets, are
 * OpenTelemetry's conventions for generative AI where these have them. The cost is a double, for trends: the exact sums
 * stay in metering. Each request counts in {@code http.server.request.duration} (M3-7-4-2), by method, route and status,
 * or the failure's class, as OpenTelemetry's conventions for HTTP have it: a method HTTP does not define counts as
 * {@code _OTHER}, so that what a client sends cannot add series without bound.
 */
public final class OtelTelemetry implements TelemetryPort, AutoCloseable {

    /** The name of the service the spans belong to. */
    public static final String SERVICE = "aie-engine";
    private static final String TRACEPARENT = "traceparent";
    private static final AttributeKey<String> METHOD = AttributeKey.stringKey("http.request.method");
    private static final AttributeKey<String> OPERATION = AttributeKey.stringKey("gen_ai.operation.name");
    private static final AttributeKey<String> MODEL = AttributeKey.stringKey("gen_ai.request.model");
    private static final AttributeKey<String> TENANT = AttributeKey.stringKey("aie.tenant_id");
    private static final AttributeKey<String> TASK = AttributeKey.stringKey("aie.task");
    private static final AttributeKey<String> PAID_BY = AttributeKey.stringKey("aie.paid_by");
    private static final AttributeKey<String> ENDING = AttributeKey.stringKey("aie.ending");
    private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");
    private static final AttributeKey<String> TOKEN_TYPE = AttributeKey.stringKey("gen_ai.token.type");
    private static final AttributeKey<String> ROUTE = AttributeKey.stringKey("http.route");
    private static final AttributeKey<Long> STATUS = AttributeKey.longKey("http.response.status_code");
    /** The methods HTTP defines, which a request's metric keeps as they are. */
    static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE", "PATCH");
    /** What a request's metric counts any other method as, by OpenTelemetry's conventions. */
    static final String OTHER_METHOD = "_OTHER";
    /** The buckets of {@code http.server.request.duration} in OpenTelemetry's conventions, in seconds. */
    static final List<Double> REQUEST_BUCKETS = List.of(0.005, 0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1.0, 2.5, 5.0, 7.5,
            10.0);
    /** How often the metrics go to the collector. */
    static final Duration METRICS_EVERY = Duration.ofMinutes(1);
    /** The buckets of {@code gen_ai.client.operation.duration} in OpenTelemetry's conventions, in seconds. */
    static final List<Double> DURATION_BUCKETS =
            List.of(0.01, 0.02, 0.04, 0.08, 0.16, 0.32, 0.64, 1.28, 2.56, 5.12, 10.24, 20.48, 40.96, 81.92);
    /** The buckets the conventions give a time to the first token, in seconds. */
    static final List<Double> FIRST_PIECE_BUCKETS =
            List.of(0.001, 0.005, 0.01, 0.02, 0.04, 0.06, 0.08, 0.1, 0.25, 0.5, 0.75, 1.0, 2.5, 5.0, 7.5, 10.0);
    /** The buckets of {@code gen_ai.client.token.usage} in the conventions. */
    static final List<Long> TOKEN_BUCKETS = List.of(1L, 4L, 16L, 64L, 256L, 1024L, 4096L, 16384L, 65536L, 262144L, 1048576L,
            4194304L, 16777216L, 67108864L);
    /** Writes a traceparent header into a one-place array. */
    private static final TextMapSetter<String[]> INTO = (header, key, value) -> {
        if (header != null && TRACEPARENT.equals(key)) {
            header[0] = value;
        }
    };
    private static final TextMapGetter<String> HEADER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(String header) {
            return List.of(TRACEPARENT);
        }

        @Override
        public String get(String header, String key) {
            return TRACEPARENT.equals(key) ? header : null;
        }
    };

    private final SdkTracerProvider provider;
    private final SdkMeterProvider meters;
    private final Tracer tracer;
    private final LongCounter calls;
    private final DoubleHistogram durations;
    private final DoubleHistogram firstPieces;
    private final LongHistogram tokens;
    private final DoubleCounter costs;
    private final DoubleHistogram requests;

    private OtelTelemetry(SdkTracerProviderBuilder spans, SdkMeterProviderBuilder metrics) {
        Resource resource = Resource.getDefault().toBuilder().put("service.name", SERVICE).build();
        this.provider = spans.setResource(resource).build();
        this.meters = metrics.setResource(resource).build();
        this.tracer = provider.get(OtelTelemetry.class.getName());
        Meter meter = meters.get(OtelTelemetry.class.getName());
        this.calls = meter.counterBuilder("aie.model.calls").setUnit("{call}")
                .setDescription("Model calls that ended, by how they ended").build();
        this.durations = meter.histogramBuilder("gen_ai.client.operation.duration").setUnit("s")
                .setDescription("How long a model call took").setExplicitBucketBoundariesAdvice(DURATION_BUCKETS).build();
        this.firstPieces = meter.histogramBuilder("aie.model.time_to_first_piece").setUnit("s")
                .setDescription("How long a model call's first piece took").setExplicitBucketBoundariesAdvice(FIRST_PIECE_BUCKETS)
                .build();
        this.tokens = meter.histogramBuilder("gen_ai.client.token.usage").ofLongs().setUnit("{token}")
                .setDescription("The tokens of a model call, in and out").setExplicitBucketBoundariesAdvice(TOKEN_BUCKETS).build();
        this.costs = meter.counterBuilder("aie.model.cost").ofDoubles().setUnit("{USD}")
                .setDescription("What model calls cost, in US dollars, for trends; metering keeps the exact sums").build();
        this.requests = meter.histogramBuilder("http.server.request.duration").setUnit("s")
                .setDescription("How long a request took").setExplicitBucketBoundariesAdvice(REQUEST_BUCKETS).build();
    }

    /** Spans and metrics recorded and let go: nothing leaves the process. */
    public static OtelTelemetry local() {
        return new OtelTelemetry(SdkTracerProvider.builder(), SdkMeterProvider.builder());
    }

    /**
     * Spans sent in batches, and metrics every minute, to the collector at this OTLP endpoint, such as
     * http://127.0.0.1:4318, whose traces are at /v1/traces and metrics at /v1/metrics under it, as OpenTelemetry's own
     * variable OTEL_EXPORTER_OTLP_ENDPOINT means it.
     *
     * @throws IllegalArgumentException for anything but an http or https URL with a host
     */
    public static OtelTelemetry exportingTo(String endpoint) {
        String traces = traces(endpoint);
        String metrics = metrics(endpoint);
        SpanExporter spans = OtlpHttpSpanExporter.builder().setEndpoint(traces).build();
        PeriodicMetricReader reader = PeriodicMetricReader.builder(OtlpHttpMetricExporter.builder().setEndpoint(metrics).build())
                .setInterval(METRICS_EVERY).build();
        return new OtelTelemetry(SdkTracerProvider.builder().addSpanProcessor(BatchSpanProcessor.builder(spans).build()),
                SdkMeterProvider.builder().registerMetricReader(reader));
    }

    /** Spans handed to this exporter as each ends, such as a test's; the metrics go nowhere. */
    public static OtelTelemetry exportingTo(SpanExporter exporter) {
        Objects.requireNonNull(exporter, "Spans need an exporter to go to");
        return new OtelTelemetry(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)),
                SdkMeterProvider.builder());
    }

    /** Spans handed to this exporter as each ends, and the metrics to this reader whenever it reads, such as a test's. */
    public static OtelTelemetry exportingTo(SpanExporter exporter, MetricReader reader) {
        Objects.requireNonNull(exporter, "Spans need an exporter to go to");
        Objects.requireNonNull(reader, "Metrics need a reader to go to");
        return new OtelTelemetry(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)),
                SdkMeterProvider.builder().registerMetricReader(reader));
    }

    /** The URL of the traces under an OTLP endpoint. */
    static String traces(String endpoint) {
        return under(endpoint, "traces");
    }

    /** The URL of the metrics under an OTLP endpoint (M3-7-4-1). */
    static String metrics(String endpoint) {
        return under(endpoint, "metrics");
    }

    /** The URL of a signal, traces or metrics, under an OTLP endpoint, which must be an http or https URL with a host. */
    private static String under(String endpoint, String signal) {
        URI uri;
        try {
            uri = new URI(Objects.requireNonNull(endpoint, "An OTLP endpoint is a URL").strip());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("must be an http or https URL with a host, such as http://127.0.0.1:4318", e);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!(scheme.equals("http") || scheme.equals("https")) || uri.getHost() == null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("must be an http or https URL with a host, such as http://127.0.0.1:4318");
        }
        String base = uri.toString();
        return (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/v1/" + signal;
    }

    @Override
    public TelemetryPort.Span request(String method, String traceparent) {
        // OpenTelemetry's span: within this class, Span is the port's.
        io.opentelemetry.api.trace.Span span = tracer.spanBuilder(method).setSpanKind(SpanKind.SERVER)
                .setParent(contextOf(traceparent)).setAttribute(METHOD, method).startSpan();
        return new Current(span, span.makeCurrent());
    }

    @Override
    public String traceparent() {
        return io.opentelemetry.api.trace.Span.current().getSpanContext().isValid() ? header(Context.current()) : null;
    }

    @Override
    public TelemetryPort.Span modelCall(Operation operation, String model, String parent) {
        io.opentelemetry.api.trace.Span span = tracer.spanBuilder(name(operation) + " " + model).setSpanKind(SpanKind.CLIENT)
                .setParent(contextOf(parent)).setAttribute(OPERATION, name(operation)).setAttribute(MODEL, model).startSpan();
        return new Current(span, span.makeCurrent());
    }

    /** What a model call does, in OpenTelemetry's words. */
    private static String name(Operation operation) {
        return switch (operation) {
            case CHAT -> "chat";
            case EMBEDDINGS -> "embeddings";
        };
    }

    /** The span of a context as a traceparent header, by W3C Trace Context. */
    private static String header(Context context) {
        String[] header = new String[1];
        W3CTraceContextPropagator.getInstance().inject(context, header, INTO);
        return header[0];
    }

    /** The context a traceparent header names, or the root, under which a span starts a new trace. */
    private static Context contextOf(String traceparent) {
        return traceparent == null ? Context.root()
                : W3CTraceContextPropagator.getInstance().extract(Context.root(), traceparent, HEADER);
    }

    @Override
    public void modelCallEnded(ModelCall call) {
        AttributesBuilder by = Attributes.builder().put(TENANT, call.tenantId()).put(TASK, call.task()).put(OPERATION, name(call.operation()))
                .put(MODEL, call.model()).put(PAID_BY, call.paidBy()).put(ENDING, call.ending());
        if (call.errorType() != null) {
            by.put(ERROR_TYPE, call.errorType());
        }
        Attributes attributes = by.build();
        calls.add(1, attributes);
        durations.record(seconds(call.duration()), attributes);
        if (call.firstPiece() != null) {
            firstPieces.record(seconds(call.firstPiece()), attributes);
        }
        tokens.record(call.inputTokens(), attributes.toBuilder().put(TOKEN_TYPE, "input").build());
        tokens.record(call.outputTokens(), attributes.toBuilder().put(TOKEN_TYPE, "output").build());
        costs.add(call.cost().doubleValue(), attributes);
    }

    @Override
    public void requestEnded(HttpRequest request) {
        AttributesBuilder by = Attributes.builder()
                .put(METHOD, request.method() != null && METHODS.contains(request.method()) ? request.method() : OTHER_METHOD);
        if (request.route() != null) {
            by.put(ROUTE, request.route());
        }
        if (request.status() != null) {
            by.put(STATUS, request.status().longValue());
        }
        if (request.errorType() != null) {
            by.put(ERROR_TYPE, request.errorType());
        }
        requests.record(seconds(request.duration()), by.build());
    }

    private static double seconds(Duration time) {
        return time.toNanos() / 1e9;
    }

    /** Ends the spans and the metrics: what is still in a batch goes to the collector first, the metrics' last minute too. */
    @Override
    public void close() {
        try {
            provider.close();
        } finally {
            meters.close();
        }
    }

    /** OpenTelemetry's span and the scope that makes it the thread's current one. */
    private record Current(io.opentelemetry.api.trace.Span span, Scope scope) implements TelemetryPort.Span {

        @Override
        public String traceId() {
            return span.getSpanContext().getTraceId();
        }

        @Override
        public String traceparent() {
            return header(Context.root().with(span));
        }

        @Override
        public void set(String key, String value) {
            span.setAttribute(key, value);
        }

        @Override
        public void set(String key, long value) {
            span.setAttribute(key, value);
        }

        @Override
        public void close() {
            try {
                scope.close();
            } finally {
                span.end();
            }
        }
    }
}
