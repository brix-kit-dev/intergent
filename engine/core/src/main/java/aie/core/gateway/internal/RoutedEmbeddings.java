package aie.core.gateway.internal;

import aie.core.gateway.api.Embeddings;
import aie.core.gateway.api.ModelSpec;
import aie.core.metering.api.Budgets;
import aie.core.metering.api.Metering;
import aie.core.trust.api.Audit;
import aie.core.trust.api.Checks;
import aie.core.trust.api.DataClass;
import aie.ports.DatabasePort;
import aie.ports.EmbeddingPort;
import aie.ports.ModelPort;
import aie.ports.TelemetryPort;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link Embeddings} by the one model that the region's pack names. There is no fallback, as the vectors of another model
 * are in another space (blueprint 8.8). A call goes through what {@link RoutingGateway}'s go through: the budget first, then
 * the masking, an audit entry before it, without which it is not made, metering from before it to its end, a span, and an
 * audit entry at its end. The model has a breaker of its own on this instance, as {@link Breakers} tells, so that while its
 * service is down nobody waits for it. How many calls a tenant may have under way is for the caller to limit (T-4): the
 * worker's jobs are few and take turns by tenant.
 */
public final class RoutedEmbeddings implements Embeddings {

    private static final Logger LOG = LoggerFactory.getLogger(RoutedEmbeddings.class);

    private final String model;
    private final EmbeddingPort port;
    private final DataClass ceiling;
    private final ModelSpec.Price price;
    private final Duration timeout;
    private final Checks checks;
    private final Audit audit;
    private final Metering metering;
    private final Budgets budgets;
    private final TelemetryPort telemetry;
    private final BooleanSupplier insideTx;
    private final Breakers breakers;

    /**
     * @param model the model's ID in the registry
     * @param port the adapter that calls it
     * @param timeout the longest a call may take, by the region's pack (A-9)
     * @param insideTx whether the calling thread is inside a database transaction, asked on every call
     */
    public RoutedEmbeddings(ModelSpec model, EmbeddingPort port, Duration timeout, Checks checks, Audit audit, Metering metering,
            Budgets budgets, TelemetryPort telemetry, BooleanSupplier insideTx) {
        this.model = model.id();
        this.port = Objects.requireNonNull(port, "Vectors need the adapter of their model");
        this.ceiling = model.maxDataClass();
        this.price = model.price();
        this.timeout = Objects.requireNonNull(timeout, "A call needs a time limit (A-9)");
        this.checks = Objects.requireNonNull(checks, "No model is called without the trust layer's checks (A-15)");
        this.audit = Objects.requireNonNull(audit, "No model is called without the trust layer's audit (blueprint 9.4)");
        this.metering = Objects.requireNonNull(metering, "No model is called without metering (M3-6-1)");
        this.budgets = Objects.requireNonNull(budgets, "No model is called without budgets (M3-6-2, T-4)");
        this.telemetry = Objects.requireNonNull(telemetry, "No model is called without a span for the call (M3-7-3-2)");
        this.insideTx = Objects.requireNonNull(insideTx, "Whether a call comes from inside a transaction must be known");
        this.breakers = new Breakers(System::nanoTime, Set.of(this.model));
    }

    @Override
    public String space() {
        return model + "/" + port.dimensions();
    }

    @Override
    public DataClass ceiling() {
        return ceiling;
    }

    @Override
    public Result embed(Request request) {
        if (insideTx.getAsBoolean()) {
            throw new IllegalStateException("No model is called inside a database transaction (A-14), so end it first");
        }
        check(request);
        if (request.within() != null && request.within().toMillis() < 1) {
            LOG.info("The caller has no time left, so no vectors are made for the tenant {}", request.tenantId());
            return new NoVectors(Why.FAILED);
        }
        Budgets.Standing standing = budgets.standing(request.tenantId(), DatabasePort.UNDER_WAY);
        if (!standing.allowsACall()) {
            LOG.info("The tenant {} has spent {} of the {} US dollars that it may in {}, so no vectors are made for it",
                    request.tenantId(), standing.spent().toPlainString(), standing.limit().toPlainString(), standing.month());
            return new NoVectors(Why.OVER_BUDGET);
        }
        // Each by itself, as a vector says what its text does, whatever texts came with it.
        List<String> shown = request.texts().stream().map(checks::masked).toList();
        Breakers.Permit permit = breakers.enter(model);
        if (permit == null) {
            return new NoVectors(Why.FAILED);
        }
        Breakers.Outcome health = Breakers.Outcome.NEITHER;
        try {
            EmbeddingPort.Result result = call(request, shown);
            health = health(result);
            return switch (result) {
                case EmbeddingPort.Embedded embedded -> new Vectors(embedded.vectors());
                case EmbeddingPort.Failed failed ->
                        new NoVectors(failed.kind() == ModelPort.Failed.Kind.REJECTED ? Why.REJECTED : Why.FAILED);
            };
        } finally {
            permit.end(health);
        }
    }

    private void check(Request request) {
        if (request.tenantId() == null || request.applicationId() == null || request.dataClass() == null) {
            throw new IllegalArgumentException("Vectors are made for a tenant and its application, of texts of a class");
        }
        if (request.dataClass().compareTo(ceiling) > 0) {
            throw new IllegalArgumentException("The model " + model + " takes no " + request.dataClass().wireName()
                    + " data, only up to " + ceiling.wireName());
        }
        List<String> texts = request.texts();
        if (texts == null || texts.isEmpty() || texts.size() > MOST_TEXTS || texts.stream().anyMatch(text -> text == null || text.isBlank())) {
            throw new IllegalArgumentException("Vectors are made of 1 to " + MOST_TEXTS + " texts at once, none of them empty");
        }
    }

    /** One call of the model, as {@link RoutingGateway} makes its own. */
    private EmbeddingPort.Result call(Request request, List<String> shown) {
        audit.add(entry(request, Audit.Event.MODEL_CALLED));
        Metering.Open counting = metering.begin(use(request, port.estimatedInput(shown)));
        EmbeddingPort.Result result;
        try (TelemetryPort.Span span = telemetry.modelCall(TelemetryPort.Operation.EMBEDDINGS, model, telemetry.traceparent())) {
            span.set(RoutingGateway.TASK, TASK);
            span.set(RoutingGateway.DATA_CLASS, request.dataClass().wireName());
            span.set(RoutingGateway.PAID_BY, Metering.Payer.PLATFORM.wireName());
            long started = System.nanoTime();
            try {
                result = port.embed(new EmbeddingPort.Request(shown, within(request), span.traceparent()));
            } catch (RuntimeException | Error e) {
                span.set(RoutingGateway.ERROR_TYPE, e.getClass().getName());
                ended(request, Audit.Event.FAILED, e.getClass().getName(), since(started), 0, BigDecimal.ZERO);
                throw e;
            }
            // The call's time is the model's, not that of the metering and the writes that follow it.
            Duration took = since(started);
            Metering.Use used = use(request, result.inputTokens());
            RoutingGateway.meter(counting, used);
            Audit.Event ending = ending(result);
            String error = result instanceof EmbeddingPort.Failed failed ? failed.kind().name().toLowerCase(Locale.ROOT) : null;
            span.set(RoutingGateway.ENDING, ending.wireName());
            if (error != null) {
                span.set(RoutingGateway.ERROR_TYPE, error);
            }
            span.set(RoutingGateway.INPUT_TOKENS, used.inputTokens());
            span.set(RoutingGateway.COST, used.cost().toPlainString());
            ended(request, ending, error, took, used.inputTokens(), used.cost());
        }
        if (result instanceof EmbeddingPort.Failed failed) {
            LOG.warn("The model {} made no vectors of {} text(s) for the tenant {}: {} ({})", model, shown.size(), request.tenantId(),
                    failed.kind(), failed.reason());
        }
        RoutingGateway.tell(audit, entry(request, ending(result)), Audit.Content.NONE);
        return result;
    }

    private Duration within(Request request) {
        return request.within() == null || request.within().compareTo(timeout) > 0 ? timeout : request.within();
    }

    private void ended(Request request, Audit.Event ending, String error, Duration took, long inputTokens, BigDecimal cost) {
        telemetry.modelCallEnded(new TelemetryPort.ModelCall(request.tenantId(), TASK, TelemetryPort.Operation.EMBEDDINGS, model,
                Metering.Payer.PLATFORM.wireName(), ending.wireName(), error, took, null, inputTokens, 0, cost));
    }

    private static Duration since(long started) {
        return Duration.ofNanos(System.nanoTime() - started);
    }

    private static Audit.Event ending(EmbeddingPort.Result result) {
        return result instanceof EmbeddingPort.Embedded ? Audit.Event.COMPLETED : Audit.Event.FAILED;
    }

    /** What the call says of the model's service, as {@link Breakers} counts it. */
    /**
     * Unlike with the models that answer (point 123), a limit that was reached and a key that is refused count as down. No
     * visitor waits for a document's vectors and no other model makes them, and thousands of documents that each run into
     * the limit only keep it reached for longer.
     */
    private static Breakers.Outcome health(EmbeddingPort.Result result) {
        return switch (result) {
            case EmbeddingPort.Embedded embedded -> Breakers.Outcome.ANSWERED;
            case EmbeddingPort.Failed failed -> switch (failed.kind()) {
                case MODEL_ERROR, TIMED_OUT, SILENT, RATE_LIMITED, KEY_REFUSED -> Breakers.Outcome.FAILED;
                case REJECTED, REFUSED, INTERRUPTED -> Breakers.Outcome.NEITHER;
            };
        };
    }

    /** It is about no message and no end user, and has no prompt. */
    private Audit.Entry entry(Request request, Audit.Event event) {
        return new Audit.Entry(RoutingGateway.requestId(), request.tenantId(), request.applicationId(), null, null, null, TASK, event,
                request.dataClass(), model, null, null, null);
    }

    private Metering.Use use(Request request, long inputTokens) {
        return new Metering.Use(RoutingGateway.requestId(), request.tenantId(), request.applicationId(), null, TASK, model, inputTokens, 0,
                price.cost(inputTokens, 0, 0, 0), Metering.Payer.PLATFORM);
    }
}
