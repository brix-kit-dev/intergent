package aie.core.gateway.internal;

import aie.ports.TelemetryPort;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracing and metrics for the gateway's tests (M3-7-3-2, M3-7-4-1): it keeps each model call's span as the gateway started
 * and described it, and each call the gateway counted. A test sets the span current on a thread, as a traceparent header,
 * the way a request's filter makes its span current.
 */
final class RecordingTelemetry implements TelemetryPort {

    /** The span current on each thread, as a traceparent header; none unless a test sets one. */
    final ThreadLocal<String> current = new ThreadLocal<>();
    /** The model calls' spans, in the order they started. */
    final List<Recorded> spans = new CopyOnWriteArrayList<>();
    /** The model calls the gateway counted in the metrics, in order (M3-7-4-1). */
    final List<ModelCall> counted = new CopyOnWriteArrayList<>();
    /** The ID of the next span, so that each has its own. */
    private final AtomicLong next = new AtomicLong(1);

    @Override
    public Span request(String method, String traceparent) {
        throw new UnsupportedOperationException("The gateway starts no request's span");
    }

    @Override
    public void requestEnded(HttpRequest request) {
        throw new UnsupportedOperationException("The gateway counts no request");
    }

    @Override
    public String traceparent() {
        return current.get();
    }

    @Override
    public void modelCallEnded(ModelCall call) {
        counted.add(call);
    }

    @Override
    public Span modelCall(Operation operation, String model, String parent) {
        Recorded span = new Recorded(operation, model, parent, Thread.currentThread().getName(), "%016x".formatted(next.getAndIncrement()));
        spans.add(span);
        return span;
    }

    /**
     * A model call's span: what the call does, the model and the parent it started with, the thread it started on, its own ID, and its
     * metadata. Metadata set after it ended, or an end twice, is a mistake, so it throws.
     */
    static final class Recorded implements Span {

        final Operation operation;
        final String model;
        final String parent;
        final String thread;
        final String id;
        final Map<String, Object> attributes = new ConcurrentHashMap<>();
        volatile boolean ended;

        private Recorded(Operation operation, String model, String parent, String thread, String id) {
            this.operation = operation;
            this.model = model;
            this.parent = parent;
            this.thread = thread;
            this.id = id;
        }

        @Override
        public String traceId() {
            return "4bf92f3577b34da6a3ce929d0e0e4736";
        }

        @Override
        public String traceparent() {
            return "00-" + traceId() + "-" + id + "-01";
        }

        @Override
        public void set(String key, String value) {
            put(key, value);
        }

        @Override
        public void set(String key, long value) {
            put(key, value);
        }

        private void put(String key, Object value) {
            if (ended) {
                throw new IllegalStateException("The span of " + model + " got " + key + " after it ended");
            }
            attributes.put(key, value);
        }

        @Override
        public void close() {
            if (ended) {
                throw new IllegalStateException("The span of " + model + " ended twice");
            }
            ended = true;
        }
    }
}
