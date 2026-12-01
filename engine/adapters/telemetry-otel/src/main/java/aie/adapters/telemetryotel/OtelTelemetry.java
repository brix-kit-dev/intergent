package aie.adapters.telemetryotel;

import aie.ports.TelemetryPort;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapSetter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * {@link TelemetryPort} by OpenTelemetry's SDK (M3-7-3-1). Every request has a span, and so a trace ID for its logs. Spans
 * go on to a collector only when the deployment names one, by OTLP over HTTP, which the JDK's own client sends; without
 * one, nothing leaves the process. A caller's traceparent that says not to sample is followed: its span is not recorded,
 * and neither are the spans under it.
 *
 * <p>A model call's span (M3-7-3-2) follows OpenTelemetry's conventions for generative AI as far as they fit: a client
 * span named by the operation and the model, such as {@code chat fake}, with {@code gen_ai.operation.name} and
 * {@code gen_ai.request.model}.
 */
public final class OtelTelemetry implements TelemetryPort, AutoCloseable {

    /** The name of the service the spans belong to. */
    public static final String SERVICE = "aie-engine";
    private static final String TRACEPARENT = "traceparent";
    private static final AttributeKey<String> METHOD = AttributeKey.stringKey("http.request.method");
    /** What a model call does, in OpenTelemetry's word for a call with turns of a conversation. */
    private static final String CHAT = "chat";
    private static final AttributeKey<String> OPERATION = AttributeKey.stringKey("gen_ai.operation.name");
    private static final AttributeKey<String> MODEL = AttributeKey.stringKey("gen_ai.request.model");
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
    private final Tracer tracer;

    private OtelTelemetry(SdkTracerProviderBuilder spans) {
        this.provider = spans.setResource(Resource.getDefault().toBuilder().put("service.name", SERVICE).build()).build();
        this.tracer = provider.get(OtelTelemetry.class.getName());
    }

    /** Spans recorded and let go: nothing leaves the process. */
    public static OtelTelemetry local() {
        return new OtelTelemetry(SdkTracerProvider.builder());
    }

    /**
     * Spans sent in batches to the collector at this OTLP endpoint, such as http://127.0.0.1:4318, whose traces are at
     * /v1/traces under it, as OpenTelemetry's own variable OTEL_EXPORTER_OTLP_ENDPOINT means it.
     *
     * @throws IllegalArgumentException for anything but an http or https URL with a host
     */
    public static OtelTelemetry exportingTo(String endpoint) {
        SpanExporter exporter = OtlpHttpSpanExporter.builder().setEndpoint(traces(endpoint)).build();
        return new OtelTelemetry(SdkTracerProvider.builder().addSpanProcessor(BatchSpanProcessor.builder(exporter).build()));
    }

    /** Spans handed to this exporter as each ends, such as a test's. */
    public static OtelTelemetry exportingTo(SpanExporter exporter) {
        Objects.requireNonNull(exporter, "Spans need an exporter to go to");
        return new OtelTelemetry(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)));
    }

    /** The URL of the traces under an OTLP endpoint. */
    static String traces(String endpoint) {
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
        return (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/v1/traces";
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
    public TelemetryPort.Span modelCall(String model, String parent) {
        io.opentelemetry.api.trace.Span span = tracer.spanBuilder(CHAT + " " + model).setSpanKind(SpanKind.CLIENT)
                .setParent(contextOf(parent)).setAttribute(OPERATION, CHAT).setAttribute(MODEL, model).startSpan();
        return new Current(span, span.makeCurrent());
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

    /** Ends the spans: the ones still in a batch go to the collector first. */
    @Override
    public void close() {
        provider.close();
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
