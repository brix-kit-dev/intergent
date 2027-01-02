package aie.core.gateway.internal;

import aie.core.LogContext;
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
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * {@link Embeddings} by the one model that the region's pack names. There is no fallback, as the vectors of another model
 * are in another space (blueprint 8.8). A call goes through what {@link RoutingGateway}'s go through: the budget first, then
 * the masking, an audit entry before it, without which it is not made, metering from before it to its end, a span, and an
 * audit entry at its end. The model has a breaker of its own on this instance, as {@link Breakers} tells, so that while its
 * service is down nobody waits for it. A tenant has so many questions' calls under way at once, and no more (T-4), and its
 * texts are read in {@link TextTurns}. How many of a job's calls it has is for the worker to limit, whose jobs are few and
 * take turns by tenant.
 *
 * <p>A question's call has a thread of its own, so that whoever asks goes on once its time is up, whatever is waited for: a
 * write of the audit or the metering, a place in the library's line, or the model. The call still comes to its end, is
 * counted and audited, and keeps its place among the tenant's until then.
 */
public final class RoutedEmbeddings implements Embeddings {

    private static final Logger LOG = LoggerFactory.getLogger(RoutedEmbeddings.class);
    /** A call that had this long and got no answer tells of its model, which takes a fraction of it. With less it does not. */
    private static final Duration ENOUGH = Duration.ofSeconds(1);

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
    private final Places places;
    private final TextTurns reading = new TextTurns();
    private final BooleanSupplier insideTx;
    private final Breakers breakers;

    /**
     * @param model the model's ID in the registry
     * @param port the adapter that calls it
     * @param timeout the longest a call may take, by the region's pack (A-9)
     * @param tenantCalls how many calls for questions one tenant may have under way on this instance at once, 1 or more
     * @param insideTx whether the calling thread is inside a database transaction, asked on every call
     */
    public RoutedEmbeddings(ModelSpec model, EmbeddingPort port, Duration timeout, Checks checks, Audit audit, Metering metering,
            Budgets budgets, TelemetryPort telemetry, int tenantCalls, BooleanSupplier insideTx) {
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
        this.places = new Places(tenantCalls);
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
    public Result ofQuestion(Question question) {
        refuseInsideATransaction();
        if (question.tenantId() == null || question.applicationId() == null || question.dataClass() == null
                || question.text() == null || question.text().isBlank() || question.before() == null || question.within() == null) {
            throw new IllegalArgumentException("A question to search by is a tenant's and its application's, of a class, with a"
                    + " text and a time");
        }
        if (question.checked() == null && !question.before().isEmpty()) {
            throw new IllegalArgumentException("What was said before a question comes only with one that was checked in its conversation");
        }
        if (question.checked() != null && !RoutingGateway.checked(question.checked(), question.tenantId(),
                question.applicationId(), question.text())) {
            throw new IllegalArgumentException("A question goes unchecked only with a gateway's receipt for this very text (A-15)");
        }
        long asked = System.nanoTime();
        String parent = telemetry.traceparent();
        Map<String, String> context = MDC.getCopyOfContextMap();
        FutureTask<Result> making = new FutureTask<>(() -> {
            if (context != null) {
                MDC.setContextMap(context);
            }
            return inItsPlace(question, asked, parent);
        });
        Thread.ofVirtual().name("question-vector").start(making);
        try {
            return making.get(question.within().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException late) {
            LOG.info("No vector was made in {} ms of a question of the tenant {}", question.within().toMillis(), question.tenantId());
        } catch (ExecutionException broken) {
            LOG.warn("No vector was made of a question of the tenant {}", question.tenantId(), broken.getCause());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
        return new NoVectors(Why.FAILED);
    }

    private Result inItsPlace(Question question, long asked, String parent) {
        if (!places.take(question.tenantId())) {
            LOG.info("The tenant {} has {} questions' calls for vectors under way here, as many as it may have at once, so"
                    + " another gets none", question.tenantId(), places.most());
            return new NoVectors(Why.FAILED);
        }
        try {
            MDC.put(LogContext.DATA_CLASS, question.dataClass().wireName());
            if (question.checked() != null) {
                return ofChecked(question, question.checked().dataClass(), asked, parent);
            }
            return switch (reading.inTurn(question.tenantId(), () -> checks.input(TASK, question.text()))) {
                case Checks.Blocked blocked -> {
                    LOG.info("The input check blocked a question by the rule {}, so no vector is made of it", blocked.rule());
                    RoutingGateway.tell(audit, new Audit.Entry(RoutingGateway.requestId(), question.tenantId(),
                            question.applicationId(), null, null, null, TASK, Audit.Event.INPUT_BLOCKED, null, null, null,
                            blocked.rule(), null), Audit.Content.NONE);
                    yield new NoVectors(Why.REJECTED);
                }
                case Checks.Passed passed -> ofChecked(question, passed.dataClass(), asked, parent);
            };
        } finally {
            places.giveBack(question.tenantId());
        }
    }

    private Result ofChecked(Question question, DataClass found, long asked, String parent) {
        DataClass dataClass = found.compareTo(question.dataClass()) > 0 ? found : question.dataClass();
        MDC.put(LogContext.DATA_CLASS, dataClass.wireName());
        if (dataClass.compareTo(ceiling) > 0) {
            LOG.info("The model {} takes no {} data, so no vector is made of a question that is", model, dataClass.wireName());
            return new NoVectors(Why.REJECTED);
        }
        return made(new Request(question.tenantId(), question.applicationId(), dataClass, question.texts()),
                budgets.standing(question.tenantId()), question.within(), asked, parent);
    }

    private void refuseInsideATransaction() {
        if (insideTx.getAsBoolean()) {
            throw new IllegalStateException("No model is called inside a database transaction (A-14), so end it first");
        }
    }

    @Override
    public Result embed(Request request) {
        refuseInsideATransaction();
        check(request);
        return made(request, budgets.ingestion(request.tenantId(), DatabasePort.UNDER_WAY), null, System.nanoTime(),
                telemetry.traceparent());
    }

    /**
     * @param within how long after {@code from} the model has to have answered, though it never has longer than the pack gives
     *     it, or null for as long as that, as for the pieces of a document
     * @param from when that time began, by {@link System#nanoTime}
     * @param parent the span that the call belongs to
     */
    private Result made(Request request, Budgets.Standing standing, Duration within, long from, String parent) {
        if (!standing.allowsACall()) {
            LOG.info("The tenant {} has spent {} of the {} US dollars that it may{} in {}, so no vectors are made for it",
                    request.tenantId(), standing.spent().toPlainString(), standing.limit().toPlainString(),
                    within == null ? ", with its documents," : "", standing.month());
            return new NoVectors(Why.OVER_BUDGET);
        }
        // Each by itself, as a vector says what its text does, whatever texts came with it.
        List<String> shown = reading.inTurn(request.tenantId(), () -> request.texts().stream().map(checks::masked).toList());
        if (left(within, from).toMillis() < 1) {
            LOG.info("There is no time left to make a vector for the tenant {}", request.tenantId());
            return new NoVectors(Why.FAILED);
        }
        Breakers.Permit permit = breakers.enter(model);
        if (permit == null) {
            LOG.info("The model {} is taken to be down, so no vectors are made for the tenant {}", model, request.tenantId());
            return new NoVectors(Why.FAILED);
        }
        Breakers.Outcome health = Breakers.Outcome.NEITHER;
        try {
            Called called = call(request, shown, within, from, parent);
            health = within == null ? healthByDocuments(called.result()) : healthByAQuestion(called);
            return switch (called.result()) {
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

    /**
     * What came of a call.
     *
     * @param given how long the model had
     */
    private record Called(EmbeddingPort.Result result, Duration given) {
    }

    /** One call of the model, as {@link RoutingGateway} makes its own. */
    private Called call(Request request, List<String> shown, Duration within, long from, String parent) {
        audit.add(entry(request, Audit.Event.MODEL_CALLED));
        Metering.Open counting = metering.begin(use(request, port.estimatedInput(shown), within == null));
        EmbeddingPort.Result result;
        Duration given;
        try (TelemetryPort.Span span = telemetry.modelCall(TelemetryPort.Operation.EMBEDDINGS, model, parent)) {
            span.set(RoutingGateway.TASK, TASK);
            span.set(RoutingGateway.DATA_CLASS, request.dataClass().wireName());
            span.set(RoutingGateway.PAID_BY, Metering.Payer.PLATFORM.wireName());
            long started = System.nanoTime();
            given = left(within, from);
            try {
                // The writes above may have taken the time, and a call that nobody waits for is paid for in vain.
                result = given.toMillis() < 1
                        ? new EmbeddingPort.Failed(ModelPort.Failed.Kind.TIMED_OUT, "No time was left to call it", 0)
                        : port.embed(new EmbeddingPort.Request(shown, given, span.traceparent()));
            } catch (RuntimeException | Error e) {
                span.set(RoutingGateway.ERROR_TYPE, e.getClass().getName());
                ended(request, Audit.Event.FAILED, e.getClass().getName(), since(started), 0, BigDecimal.ZERO);
                throw e;
            }
            // The call's time is the model's, not that of the metering and the writes that follow it.
            Duration took = since(started);
            Metering.Use used = use(request, result.inputTokens(), within == null);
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
        return new Called(result, given);
    }

    private Duration left(Duration within, long from) {
        if (within == null) {
            return timeout;
        }
        Duration left = within.minus(since(from));
        return left.compareTo(timeout) > 0 ? timeout : left;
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

    /**
     * What a call for documents says of the model's service, as {@link Breakers} counts it. Unlike with the models that answer
     * (point 123), a limit that was reached and a key that is refused count as down. No visitor waits for their vectors and
     * no other model makes them, and thousands of them that each run into the limit only keep it reached for longer.
     */
    private static Breakers.Outcome healthByDocuments(EmbeddingPort.Result result) {
        return switch (result) {
            case EmbeddingPort.Embedded embedded -> Breakers.Outcome.ANSWERED;
            case EmbeddingPort.Failed failed -> switch (failed.kind()) {
                case MODEL_ERROR, TIMED_OUT, SILENT, RATE_LIMITED, KEY_REFUSED -> Breakers.Outcome.FAILED;
                case REJECTED, REFUSED, INTERRUPTED -> Breakers.Outcome.NEITHER;
            };
        };
    }

    /**
     * What a question's call says of it. The next question may still get its vector while others reach the limit, and a call
     * that had little time left when it began says nothing by running out of it.
     */
    private static Breakers.Outcome healthByAQuestion(Called called) {
        return switch (called.result()) {
            case EmbeddingPort.Embedded embedded -> Breakers.Outcome.ANSWERED;
            case EmbeddingPort.Failed failed -> switch (failed.kind()) {
                case MODEL_ERROR, SILENT -> Breakers.Outcome.FAILED;
                case TIMED_OUT -> called.given().compareTo(ENOUGH) < 0 ? Breakers.Outcome.NEITHER : Breakers.Outcome.FAILED;
                case RATE_LIMITED, KEY_REFUSED, REJECTED, REFUSED, INTERRUPTED -> Breakers.Outcome.NEITHER;
            };
        };
    }

    /** It is about no message and no end user, and has no prompt. */
    private Audit.Entry entry(Request request, Audit.Event event) {
        return new Audit.Entry(RoutingGateway.requestId(), request.tenantId(), request.applicationId(), null, null, null, TASK, event,
                request.dataClass(), model, null, null, null);
    }

    private Metering.Use use(Request request, long inputTokens, boolean ingestion) {
        return new Metering.Use(RoutingGateway.requestId(), request.tenantId(), request.applicationId(), null, TASK, model, inputTokens, 0,
                price.cost(inputTokens, 0, 0, 0), Metering.Payer.PLATFORM, ingestion);
    }
}
