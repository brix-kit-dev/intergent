package aie.core.gateway.internal;

import aie.core.LogContext;
import aie.core.gateway.api.Gateway;
import aie.core.gateway.api.ModelKeyChecks;
import aie.core.gateway.api.ModelSpec;
import aie.core.metering.api.Budgets;
import aie.core.metering.api.Metering;
import aie.core.tenancy.api.ModelChoices;
import aie.core.tenancy.api.ModelKeys;
import aie.core.trust.api.Audit;
import aie.core.trust.api.Checks;
import aie.core.trust.api.DataClass;
import aie.ports.DatabasePort;
import aie.ports.ModelPort;
import aie.ports.TelemetryPort;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * {@link Gateway} by route table (blueprint 8.2 to 8.4). It is built once from the models, the routes and the trust
 * layer's checks, and refuses a route to a model it was not given, so that such a mistake stops the role at startup
 * instead of failing requests later. What the end user said goes through the input check before anything of it is
 * stored, and a model gets it only with the receipt this gateway gave for it (M3-4-1, A-15). Every turn a model is shown
 * is masked by the trust layer first, each time it is sent, and a call's class is at least the one its check found
 * (M3-4-2). What the model writes reaches the caller only through the route's output check, which holds it by the
 * sentence or whole and can stop the answer (M3-4-3). Every call carries its route's time limit (A-9). A call from inside
 * a database transaction is refused before anything else (A-14). The model gets its family's prompt as instructions
 * (M3-2). A call goes to the first model of its route that takes the call's data class, and never to one below it
 * (blueprint 7.3, M3-3-2). The trust layer's audit gets an entry for a blocked text, one before each model call, which
 * the call cannot go without, and one at its end (M3-5-1); each carries the request ID of the calling thread's log
 * context, so an entry and its request's log lines share it. The entry before a call is given the question as it was
 * checked, and the one at its end what the caller got of the answer, for the audit to keep the HMAC of when the call is
 * sensitive (M3-5-3); neither goes to the log. Each call's end is metered too: the tokens the model reports and what they
 * cost by the model's price in the registry (M3-6-1). A question whose payer has spent its monthly limit, the tenant's
 * budget with the platform or the application's own for its keys, gets no receipt, so no model call (M3-6-2, point
 * 53-6-1). Each model call has a span (M3-7-3-2), the child of the span that was current where its text was
 * checked, which is the request's that asked, even though the call runs on the answer's own thread; it holds the call's
 * metadata only (S-6), and the model's request names it as its parent (M3-7-3-3). Each model call also counts in the
 * metrics, by its tenant, task and model (M3-7-4-1). A call that fails before anything of its answer went out, as a
 * model error, a request its model would not take, or the platform's key its service would not take (point 53-5-1),
 * leaves the answer to the next model of the route that takes the class, within the time the route gives one answer
 * (blueprint 8.6, M3-12-1); each such call is a call of its own, with its own entries, metering, span and metrics. A
 * model error leaves it to the same model again first, at most twice, after a random wait of up to 0.5 s before the
 * first retry and 1 s before the second, which a stop cuts short (M3-12-2). A model that sends nothing for longer than
 * its route allows is stopped, and the answer left to the next model at once (point 84). Each model has a breaker on this
 * instance for the calls with the platform's key (M3-12-3): once more than half of at least 10 calls of it in the last
 * 60 s failed as model errors, ran out of time or fell silent, answers skip it for 30 s and go on to the next model of
 * the route; then one trial call tells whether it is called again. The breakers keep one apart for each key an
 * application placed and each model too (point 53-5-3-2).
 *
 * <p>Who pays for a call (point 53-5-3-3, ADR-0002): before an answer, the gateway reads the application's own key for
 * each provider whose models the region pack lets a tenant pay for, the providers it checks keys for. An application
 * that placed one pays for its own calls: its answer goes to the models of the route that such a key may call alone,
 * each call with that key in place of the adapter's own, and never to a model only the platform's key calls; with no
 * such model that takes the class, the answer fails at once, with no call. Such a call counts in the key's own
 * breakers, and its metering, span and metrics say that the tenant pays, its audit entries name the key by its ID, and
 * the log tells the answer's keys by their IDs, never a key. A key that cannot be read ends the answer before any model
 * is asked. A call whose provider refused the application's key ends the answer there, with no other model, of that
 * provider or another, and the key's first refusal is noted with the status the provider answered (point 53-5-4-3-1).
 * From then on, the key is read as refused, and each answer of its application fails at once, with no call, until the
 * application places a key again (point 53-5-4-3-2). An application that placed none, and every application of a
 * gateway given no keys to read, has its calls go with the platform's key, which the platform pays for (point
 * 53-5-3-1).
 *
 * <p>It also checks the keys that applications bring (point 53-4-2-1), each with the adapter of its provider's deployment
 * whose models take a tenant's key, within 10 s. A check holds one of the tenant's places while it is under way, as a
 * model call does, but it is no model call: it is not metered, it counts against no budget, no breaker hears of it and
 * the audit gets no entry. The log notes its outcome by the tenant and the provider, never by the key.
 */
public final class RoutingGateway implements Gateway, ModelKeyChecks {

    private static final Logger LOG = LoggerFactory.getLogger(RoutingGateway.class);

    /** The metadata of a model call's span (M3-7-3-2): OpenTelemetry's names where it has them, the engine's otherwise. */
    static final String TASK = "aie.task";
    static final String PROMPT = "aie.prompt";
    static final String DATA_CLASS = "aie.data_class";
    static final String PAID_BY = "aie.paid_by";
    static final String ENDING = "aie.ending";
    static final String ERROR_TYPE = "error.type";
    static final String INPUT_TOKENS = "gen_ai.usage.input_tokens";
    static final String OUTPUT_TOKENS = "gen_ai.usage.output_tokens";
    static final String COST = "aie.cost_usd";
    static final String FIRST_PIECE = "aie.time_to_first_piece_ms";
    /** No piece has come yet: any time since the call started is 0 or more. */
    private static final long NO_PIECE = -1;
    /**
     * The failures after which the next model of the route answers instead (M3-12 decision 1): a model error, a silence
     * longer than the route allows (point 84), a request the model would not take, which another model may well take, a
     * limit its service has reached (point 123), which is the model's own, or a key its service would not take (point
     * 53-5-1), as the next model goes with another key. Only the platform's key goes on so: the application's own key
     * refused ends the answer (point 53-5-4-3).
     */
    private static final Set<ModelPort.Failed.Kind> FALLING_BACK =
            EnumSet.of(ModelPort.Failed.Kind.MODEL_ERROR, ModelPort.Failed.Kind.SILENT, ModelPort.Failed.Kind.REJECTED,
                    ModelPort.Failed.Kind.RATE_LIMITED, ModelPort.Failed.Kind.KEY_REFUSED);
    /**
     * How many times one answer tries a model again after a model error (M3-12 decision 2), so 3 calls of it at most. A
     * request the model would not take is not tried again, nor a key its service would not take: it goes to the next model
     * at once. So does a call that met a limit of the model's service, unless no other model takes it (point 123).
     */
    static final int RETRIES = 2;
    /** The wait before a retry is at most this, doubled with each retry: 0.5 s before the first, 1 s before the second. */
    private static final Duration BASE_WAIT = Duration.ofMillis(250);
    /** The longest wait before any retry. */
    private static final Duration LONGEST_WAIT = Duration.ofSeconds(2);
    /** How often a wait before a retry looks whether the answer is to stop. */
    private static final Duration LOOK = Duration.ofMillis(10);
    /** How long a check of a key may take, all of it (point 53-4 decision 2). */
    static final Duration KEY_CHECK_LIMIT = Duration.ofSeconds(10);

    private final Map<String, Model> models;
    /** The adapter that checks a tenant's key for each provider that takes one, by the provider (point 53-4-2-1). */
    private final Map<String, ModelPort.KeyChecker> keyCheckers;
    private final Map<String, Route> routes;
    /** Each task's ceiling: the highest class a model of its route takes. */
    private final Map<String, DataClass> ceilings;
    private final Checks checks;
    private final Audit audit;
    private final Metering metering;
    private final Budgets budgets;
    private final TelemetryPort telemetry;
    /** The calls that each tenant has under way on this instance, of as many as it may have at once (M3-6-3). */
    private final Places places;
    /** The turn that each tenant's texts take to be read here, for every tenant that has any to read now (point 100). */
    private final TextTurns reading = new TextTurns();
    private final BooleanSupplier insideTx;
    /** How long an answer waits before it tries its model again (M3-12-2). */
    private final Backoff backoff;
    /** Each model's breaker on this instance (M3-12-3), and each key's of each model (point 53-5-3-2). */
    private final Breakers breakers;
    /** The time of the breakers and of the reads before an answer's first call, in nanoseconds as System.nanoTime. */
    private final LongSupplier clock;
    /** Where the applications' own keys are read (point 53-5-3-3). */
    private final Keys keys;
    /**
     * The providers whose keys the gateway reads before an answer, in order: those it checks keys for, whose models the
     * region pack lets a tenant pay for, whether or not a route uses them (point 53-5-3-3).
     */
    private final List<String> tenantKeyProviders;

    /**
     * A gateway that waits at random before a retry, by full jitter (M3-12 decision 2).
     *
     * @param models the registry: each model's ID, the adapter that calls it and the highest class it takes
     * @param routes each task's route
     * @param checks the trust layer's checks on the way to the model and back (A-15)
     * @param audit the trust layer's audit, which gets an entry before every model call (blueprint 9.4)
     * @param metering where each model call's use is recorded at its end (M3-6-1)
     * @param budgets where the monthly limit of whoever pays is asked before a text is checked (M3-6-2), and again before
     *     an answer's first call when its payer changed in between (point 53-6-1)
     * @param telemetry where each model call's span goes (M3-7-3-2)
     * @param tenantCalls how many model calls one tenant may have under way on this instance at once, 1 or more (M3-6-3)
     * @param insideTx whether the calling thread is inside a database transaction, asked on every call; the role passes
     *     {@link aie.ports.DatabasePort#insideTx} of its pool
     * @throws IllegalArgumentException for a route to a model that is not in the registry, or a tenant limit below 1
     */
    public RoutingGateway(Map<String, Model> models, Map<String, Route> routes, Checks checks, Audit audit, Metering metering,
            Budgets budgets, TelemetryPort telemetry, int tenantCalls, BooleanSupplier insideTx) {
        this(Backoff.FULL_JITTER, models, routes, checks, audit, metering, budgets, telemetry, tenantCalls, insideTx);
    }

    /**
     * A gateway that also checks the keys that applications bring (point 53-4-2-1), with the adapter given for each
     * provider, and reads an application's key in use for each of those providers before its answer, which then goes with
     * that key (point 53-5-3-3), and notes its refusal (point 53-5-4-3). The rest is as above.
     *
     * @param keyCheckers the adapter that checks a tenant's key for each provider that takes one, by the provider: the
     *     name of the adapter of its models in the region pack, such as anthropic
     * @param keys where an application's key in use for one of those providers is read, opened or refused, and its
     *     refusal noted: the role's {@link ModelKeys}, by {@link Keys#of}
     */
    public RoutingGateway(Map<String, Model> models, Map<String, ModelPort.KeyChecker> keyCheckers, Keys keys,
            Map<String, Route> routes, Checks checks, Audit audit, Metering metering, Budgets budgets, TelemetryPort telemetry,
            int tenantCalls, BooleanSupplier insideTx) {
        this(Backoff.FULL_JITTER, System::nanoTime, models, keyCheckers, keys, routes, checks, audit, metering, budgets,
                telemetry, tenantCalls, insideTx);
    }

    /** A gateway that waits before a retry as this backoff says, for tests that may not wait at random (M3-12-2). */
    RoutingGateway(Backoff backoff, Map<String, Model> models, Map<String, Route> routes, Checks checks, Audit audit,
            Metering metering, Budgets budgets, TelemetryPort telemetry, int tenantCalls, BooleanSupplier insideTx) {
        this(backoff, System::nanoTime, models, routes, checks, audit, metering, budgets, telemetry, tenantCalls, insideTx);
    }

    /**
     * A gateway whose breakers, and the reads before an answer's first call, tell the time by this clock, in nanoseconds as
     * {@link System#nanoTime}, for tests that may not wait 30 s (M3-12-3) or 25 s (point 53-7-2).
     */
    RoutingGateway(Backoff backoff, LongSupplier clock, Map<String, Model> models, Map<String, Route> routes, Checks checks,
            Audit audit, Metering metering, Budgets budgets, TelemetryPort telemetry, int tenantCalls, BooleanSupplier insideTx) {
        this(backoff, clock, models, Map.of(), Keys.NONE, routes, checks, audit, metering, budgets, telemetry, tenantCalls,
                insideTx);
    }

    /**
     * A gateway that also reads the applications' own keys before an answer (point 53-5-3-3), from {@code keys}, for each
     * provider it checks keys for: the rest is as above.
     */
    RoutingGateway(Backoff backoff, LongSupplier clock, Map<String, Model> models, Map<String, ModelPort.KeyChecker> keyCheckers,
            Keys keys, Map<String, Route> routes, Checks checks, Audit audit, Metering metering, Budgets budgets,
            TelemetryPort telemetry, int tenantCalls, BooleanSupplier insideTx) {
        Objects.requireNonNull(backoff, "A gateway needs to know how long to wait before a retry (M3-12-2)");
        Objects.requireNonNull(clock, "A gateway's breakers need a clock (M3-12-3)");
        Objects.requireNonNull(keys, "A gateway needs to know where the applications' own keys are read (point 53-5-3-3)");
        Objects.requireNonNull(checks, "A gateway calls no model without the trust layer's checks (A-15)");
        Objects.requireNonNull(audit, "A gateway calls no model without the trust layer's audit (blueprint 9.4)");
        Objects.requireNonNull(metering, "A gateway calls no model without metering (M3-6-1)");
        Objects.requireNonNull(budgets, "A gateway calls no model without budgets (M3-6-2, T-4)");
        Objects.requireNonNull(telemetry, "A gateway calls no model without a span for the call (M3-7-3-2)");
        Objects.requireNonNull(insideTx, "A gateway needs to know whether a call comes from inside a transaction");
        routes.forEach((task, route) -> Stream.concat(route.models().stream(), route.choices().stream()).forEach(model -> {
            if (!models.containsKey(model)) {
                throw new IllegalArgumentException(
                        "The route of " + task + " names the model " + model + ", which the gateway was not given");
            }
        }));
        this.models = Map.copyOf(models);
        this.keyCheckers = Map.copyOf(keyCheckers);
        this.routes = Map.copyOf(routes);
        Map<String, DataClass> ceilings = new HashMap<>();
        this.routes.forEach((task, route) -> ceilings.put(task, route.models().stream()
                .map(model -> this.models.get(model).maxDataClass()).max(Comparator.naturalOrder()).orElseThrow()));
        this.ceilings = Map.copyOf(ceilings);
        this.checks = checks;
        this.audit = audit;
        this.metering = metering;
        this.budgets = budgets;
        this.telemetry = telemetry;
        this.places = new Places(tenantCalls);
        this.insideTx = insideTx;
        this.backoff = backoff;
        this.breakers = new Breakers(clock, this.models.keySet());
        this.clock = clock;
        this.keys = keys;
        this.tenantKeyProviders = this.keyCheckers.keySet().stream().sorted().toList();
    }

    /** How long its answers wait before a retry. */
    Backoff backoff() {
        return backoff;
    }

    /**
     * Refuses a call from inside a transaction first, because a check may come to call a service. Then the call takes one
     * of the tenant's places among the calls under way here, which its receipt holds (M3-6-3); without a free place it gets
     * none, and the log notes the tenant and its limit. So no more texts of one tenant read the database here (point 55-3)
     * or wait to be checked, one at a time (point 100), than it may have calls, however many it sends. A text that gets no
     * receipt gives the place back, whatever refused it, a blocked one once the audit has it, and so does a read or a check
     * that fails. The budget comes before the text, the tenant's with the platform or the application's own for its own keys
     * (point 53-6-1), so whoever has spent it gets no check of its text either; that is noted in the log, by the tenant, the
     * month and the sums. A blocked text is noted in the log by its rule and task, never by its words, and so is it in the
     * audit. The receipt keeps the span current here, the request's, so that the call's span is its child wherever the call
     * runs (M3-7-3-2).
     */
    @Override
    public InputCheck checkInput(Caller caller, String task, String text) {
        if (insideTx.getAsBoolean()) {
            throw new IllegalStateException("No text is checked inside a database transaction (A-14), so end it first");
        }
        if (caller == null) {
            throw new IllegalArgumentException("The input check needs the caller, whom the audit names");
        }
        if (task == null || !routes.containsKey(task)) {
            throw new IllegalArgumentException("No route answers the task " + task);
        }
        if (text == null) {
            throw new IllegalArgumentException("The input check needs the text the end user said");
        }
        if (!places.take(caller.tenantId())) {
            LOG.info("The tenant {} has {} question(s) and model call(s) under way here, as many as it may have at once, so"
                    + " its text gets no receipt now", caller.tenantId(), places.most());
            return new TooManyCalls();
        }
        Receipt receipt = null;
        try {
            boolean ownKeys = paysWithItsOwnKeys(caller);
            if (!allowsACall(caller, ownKeys, null)) {
                return new OverBudget();
            }
            return switch (reading.inTurn(caller.tenantId(), () -> checks.input(task, text))) {
                case Checks.Passed passed ->
                        receipt = new Receipt(this, caller, task, text, passed.dataClass(), ownKeys, telemetry.traceparent());
                case Checks.Blocked blocked -> {
                    LOG.info("The input check blocked a text for the task {} by the rule {}", task, blocked.rule());
                    tell(new Audit.Entry(requestId(), caller.tenantId(), caller.applicationId(), caller.endUserId(),
                            caller.conversationId(), null, task, Audit.Event.INPUT_BLOCKED, null, null, null, blocked.rule(), null),
                            Audit.Content.NONE);
                    yield new Blocked(blocked.rule());
                }
            };
        } finally {
            if (receipt == null) {
                places.giveBack(caller.tenantId());
            }
        }
    }

    /**
     * Refuses a call from inside a transaction first. The question was checked when its receipt was made, so it is not
     * checked again (blueprint 9.1); every turn is masked, though, the question as well, since the history is sent again
     * with each answer (M3-4-2). Every piece goes through the answer's output check, with the route's check mode and the
     * model's prompt (M3-4-3). Once the check stops the answer, the model is told to stop as it would be by a cancel, the
     * pieces it still sends are dropped, and the answer ends as blocked, whatever the model says. What is still held when
     * the model completes is checked then; what a model that failed or was cancelled leaves held never goes out. The
     * model's reason for a failure goes to the log alone, with the task, the model and the pieces sent; a stopped answer
     * is logged by its rule. The audit's entry before the call comes once everything else is ready, and
     * after it the metering of the call begins (point 120): should that fail, the model is not asked, and the entry stands
     * without one for its end. That one comes once the answer has ended, before the result goes back. Once the request
     * is found well formed, the call takes one of its tenant's places (M3-6-3): the one the receipt kept since the check,
     * for its first call, or a free one for a later call, which is refused without one. The place goes back when the call
     * returns or throws. A request refused before that leaves the receipt's place kept, for its caller to give back. An
     * answer that tries its model again (M3-12-2) or goes on to another model (M3-12-1) holds the same place throughout,
     * its waits included, as its calls come one after another.
     */
    @Override
    public Result answer(Request request, Output output) {
        if (insideTx.getAsBoolean()) {
            throw new IllegalStateException("No model is called inside a database transaction (A-14), so end it first");
        }
        Route route = routeOf(request);
        Receipt question = (Receipt) request.question();
        String tenantId = question.caller.tenantId();
        if (!question.kept.compareAndSet(true, false) && !places.take(tenantId)) {
            throw new IllegalStateException("The tenant " + tenantId + " has " + places.most() + " question(s) and model call(s)"
                    + " under way here, as many as it may have at once, so a later call with this receipt waits until one of"
                    + " them ends (M3-6-3)");
        }
        try {
            return answer(request, output, route, question);
        } finally {
            places.giveBack(tenantId);
        }
    }

    /**
     * The answer, once it holds a place of its tenant: the place goes back when it returns, however it returns. It goes to
     * the first model of the route that takes the call's class (M3-3-2). After a call that failed before anything of its
     * answer went out, it tries the same model again (M3-12-2), or goes on to the next model that takes the class, in the
     * route's order (M3-12-1), as {@link #after} says; each model has retries of its own. A model whose breaker is open is
     * skipped, with no call, for the next one (M3-12-3); each call that its breaker lets through counts in it as it went.
     * An answer that leaves a silent model goes to the place it holds by then, as {@link Fallback} says (point 110). The turns are masked once for all of its calls. The route's time is the whole answer's (M3-12 decision 3): its first
     * call gets all of it, and each later call what is left, the waits before retries spent. The result is the last call's,
     * with the usage of all of them. Once no model is left that a breaker lets through, the answer ends as the last call
     * ended, or as failed with no call at all (M3-12 decision 6); the log tells the models skipped whenever an answer
     * fails.
     *
     * <p>The application's own keys come first (point 53-5-3-3): with any, the answer goes to the models that take the
     * class and that one of its keys may call alone, each call with that key, and none of the platform's; the log tells
     * the keys by their IDs and the models, and with no such model, the answer fails at once, with no call. When the
     * application chose models for the task, they are the ones, in its order (point 53-7-2), as {@link #preferred} says. A call
     * whose provider refused such a key ends the answer as it ended, with no retry and no other model, once the key's
     * refusal is noted, as {@link #refused} says (point 53-5-4-3-1). A key read as refused, as its refusal was noted
     * before, fails the answer at once, with no call, and the log tells the key by its ID, when its provider refused it
     * and with which status (point 53-5-4-3-2). Who pays is the keys' as read here, not at the check: when they changed
     * in between, so that the platform pays now where the application's own keys did, or the other way round, the limit
     * of who pays now is asked before any call, and with it spent the answer fails at once, with no call; the log tells
     * why (point 53-6-1). So each answer is measured against the limit of whoever pays for its calls, once, before the
     * first: its retries and fallbacks are not asked again, as calls under way finish (M3-6 decision 3). The keys, that
     * limit and the choice are read for an answer under way, which goes on trying a busy database (ADR-0003), but together
     * for no longer than one such read may, {@link DatabasePort#UNDER_WAY}, as {@link #readsLeft} says (point 53-7-2).
     */
    private Result answer(Request request, Output output, Route route, Receipt question) {
        long readsFrom = clock.getAsLong();
        Paying paying = paying(question.caller, readsFrom);
        if (paying.refused()) {
            LOG.warn("No model answers the task {}, as its application pays for its calls with its own key(s), and"
                    + " their provider refused {}: no model is called, with these keys or the platform's, until the"
                    + " application places a key again", request.task(), paying.refusals());
            return new Failed(0, new Usage(0, 0));
        }
        if (paying.own() != question.ownKeys && !allowsACall(question.caller, paying.own(), readsLeft(readsFrom))) {
            LOG.warn("No model answers the task {}, as its application's own keys changed after its question was checked,"
                    + " so that {} would pay for its calls now, and that limit is spent: no model is called", request.task(),
                    paying.own() ? "the tenant, with the application's own key(s)," : "the platform");
            return new Failed(0, new Usage(0, 0));
        }
        List<String> candidates = paying.usable(taking(preferred(request.task(), route, question.caller, paying, readsFrom),
                request.dataClass()));
        if (paying.own()) {
            if (candidates.isEmpty()) {
                LOG.warn("No model answers the task {}, as its application pays for its calls with its own key(s) {}, and no"
                        + " model of the route that takes the class {} goes with them", request.task(), paying.ids(),
                        request.dataClass().wireName());
                return new Failed(0, new Usage(0, 0));
            }
            LOG.info("The answer to the task {} goes with its application's own key(s) {}, as the application pays for its"
                    + " calls: the model(s) {} may answer", request.task(), paying.ids(), candidates);
        }
        Shown shown = masked(question.caller.tenantId(), request);
        Deadline deadline = new Deadline(route.timeout());
        Usage spent = new Usage(0, 0);
        List<String> skipped = new ArrayList<>();
        Call last = null;
        String lastModel = null;
        int at = 0;
        int retries = 0;
        Fallback fallback = new Fallback(paying, List.of());
        try {
            while (true) {
                Breakers.Permit permit = null;
                while (at < candidates.size() && (permit = fallback.enter(candidates.get(at))) == null) {
                    LOG.debug("The task {} skips the model {}, as its breaker is open", request.task(), candidates.get(at));
                    skipped.add(candidates.get(at));
                    at++;
                    retries = 0;
                }
                if (permit == null) {
                    if (last == null) {
                        LOG.warn("No model answers the task {}, as the breaker of each of its models that take the class is open: {}",
                                request.task(), skipped);
                        return new Failed(0, spent);
                    }
                    return ended(request, withUsage(last.result(), spent), skipped);
                }
                String model = candidates.get(at);
                if (lastModel != null && !lastModel.equals(model)) {
                    LOG.info("The task {} goes on to the model {} with the prompt {}, as the model {} failed before anything of its"
                            + " answer went out", request.task(), model, route.prompts().get(model).id(), lastModel);
                }
                ModelKeys.Opened key = paying.keyOf(model);
                List<String> others = candidates.subList(at + 1, candidates.size());
                BooleanSupplier another = () -> others.stream().anyMatch(other -> paying.takesAll(breakers, other));
                fallback = new Fallback(paying, others);
                Call call = null;
                try {
                    call = call(request, output, route, question, model, shown, deadline, key,
                            new Silence(route.silence(), fallback::holds, permit::openedSince));
                } finally {
                    permit.end(call == null ? Breakers.Outcome.NEITHER : health(call));
                    if (call == null || !silent(call)) {
                        fallback.letGo();
                    }
                }
                last = call;
                lastModel = model;
                spent = new Usage(spent.inputTokens() + call.result().usage().inputTokens(),
                        spent.outputTokens() + call.result().usage().outputTokens());
                if (key != null && call.outcome() instanceof ModelPort.Failed failed
                        && failed.kind() == ModelPort.Failed.Kind.KEY_REFUSED) {
                    refused(request, question.caller, model, key, failed.status());
                    return ended(request, withUsage(call.result(), spent), skipped);
                }
                String next = at + 1 < candidates.size() ? candidates.get(at + 1) : null;
                switch (after(request, call, model, retries, next, another, route, deadline, paying)) {
                    case RETRY -> retries++;
                    case NEXT -> {
                        at++;
                        retries = 0;
                    }
                    case END -> {
                        return ended(request, withUsage(call.result(), spent), skipped);
                    }
                }
            }
        } finally {
            fallback.letGo();
        }
    }

    /** Whether the call ended as its model was silent for too long, so that the answer goes on to the place it holds. */
    private static boolean silent(Call call) {
        return call.outcome() instanceof ModelPort.Failed failed && failed.kind() == ModelPort.Failed.Kind.SILENT;
    }

    /**
     * How a call went for its model's breaker (M3-12 decision 5): the model answered when it completed, or when the output
     * check stopped what it wrote, however the model then ended; it failed as a model error, once its time ran out or once
     * it was silent for too long; a request it would not take, a key it would not take, a limit its service has reached, a
     * refusal, an interrupt or a cancel tells nothing of its service. A limit would tell of the calls made, and one tenant
     * can make those that reach it: were it held against the model, the model would be skipped for every tenant (point 123).
     */
    private static Breakers.Outcome health(Call call) {
        if (call.result() instanceof OutputBlocked) {
            return Breakers.Outcome.ANSWERED;
        }
        return switch (call.outcome()) {
            case ModelPort.Completed done -> Breakers.Outcome.ANSWERED;
            case ModelPort.Failed failed when failed.kind() == ModelPort.Failed.Kind.MODEL_ERROR
                    || failed.kind() == ModelPort.Failed.Kind.TIMED_OUT
                    || failed.kind() == ModelPort.Failed.Kind.SILENT -> Breakers.Outcome.FAILED;
            case ModelPort.Failed failed -> Breakers.Outcome.NEITHER;
            case ModelPort.Cancelled cancelled -> Breakers.Outcome.NEITHER;
        };
    }

    /**
     * Notes that the provider refused the application's own key a call went with (point 53-5-4-3, decision 1 of
     * point 53-5), with the status it answered, before the answer ends. Only the key's first refusal while it is in use
     * is noted. The log tells the provider, the key by its ID and the status, never the key. A refusal that cannot be
     * noted goes to the log at ERROR, as an audit entry or a use that cannot be recorded does, and the answer ends all
     * the same.
     */
    private void refused(Request request, Caller caller, String model, ModelKeys.Opened key, int status) {
        String provider = models.get(model).tenantKeyProvider();
        boolean noted;
        try {
            noted = keys.markRefused(caller.tenantId(), caller.applicationId(), key.modelKeyId(), status);
        } catch (RuntimeException e) {
            LOG.error("The provider {} refused the application's own key {} with the status {}, so the answer to the"
                    + " task {} ends there, with no other model; the refusal could not be noted, so this line keeps it",
                    provider, key.modelKeyId(), status, request.task(), e);
            return;
        }
        LOG.warn("The provider {} refused the application's own key {} with the status {}, so the answer to the task {}"
                + " ends there, with no other model: {}", provider, key.modelKeyId(), status, request.task(),
                noted ? "the refusal is noted" : "a refusal of the key was noted before, or it is no longer in use");
    }

    /** The answer's result; when it failed, the log tells the models it skipped, as their breakers were open (M3-12-3). */
    private static Result ended(Request request, Result result, List<String> skipped) {
        if (result instanceof Failed && !skipped.isEmpty()) {
            LOG.info("The answer to the task {} failed with the model(s) {} skipped, as their breakers were open", request.task(),
                    skipped);
        }
        return result;
    }

    /** What an answer does after a call (M3-12-1, M3-12-2). */
    private enum Then {
        /** It tries the same model again. */
        RETRY,
        /** It goes on to the next model of the route that takes its class. */
        NEXT,
        /** It ends: the call's result is the answer's. */
        END
    }

    /**
     * What the answer does after a call (blueprint 8.6). Only a call that failed as a model error, a request its model would
     * not take (M3-12 decision 1), a limit its service has reached (point 123) or the platform's key its service would not
     * take (point 53-5-1; the application's own key refused ended the answer before, point 53-5-4-3), with nothing of its
     * answer gone out to the caller, so the caller never gets two answers, leaves the answer to another call: a refusal is
     * an answer of its own, the time is up after a time-out, and an interrupt is this side's. A model error goes to the
     * same model again while it has retries left (M3-12-2), after the backoff's wait, unless the model's breaker is open by
     * now (M3-12-3); so does a limit, while no model after it takes every call. A silence that was too long (point 84), a
     * request or a key the model would not take, any other limit, and a model error once the
     * retries are spent or the breaker open, go to the next model (M3-12-1), when there is one, which the log tells once a
     * breaker lets it through. Neither while the caller
     * asks the answer to stop, as the instance does too when it stops, or the thread is interrupted; nor once the answer's
     * time is up, or would be before the wait ends; a stop during the wait ends the answer too. Each of these is logged by
     * the task and the models, never a text.
     *
     * @param next the next model of the route that takes the class, or null when there is none
     * @param another tells whether a model after this one takes every call now, its breaker closed
     */
    private Then after(Request request, Call call, String model, int retries, String next, BooleanSupplier another,
            Route route, Deadline deadline, Paying paying) {
        if (!(call.result() instanceof Failed) || !(call.outcome() instanceof ModelPort.Failed failed)
                || !FALLING_BACK.contains(failed.kind()) || call.letOut()) {
            return Then.END;
        }
        boolean again = retries < RETRIES && (failed.kind() == ModelPort.Failed.Kind.MODEL_ERROR
                || failed.kind() == ModelPort.Failed.Kind.RATE_LIMITED && !another.getAsBoolean());
        if (again && paying.skips(breakers, model)) {
            LOG.info("The task {} does not try the model {} again, as its breaker is open", request.task(), model);
            again = false;
        }
        if (!again && next == null) {
            return Then.END;
        }
        String step = again ? "try the model " + model + " again" : "go on to the model " + next + " after the model " + model;
        if (stopping(request)) {
            LOG.info("The task {} does not {}, as the answer is to stop", request.task(), step);
            return Then.END;
        }
        if (deadline.isUp()) {
            LOG.info("The task {} does not {}, as the answer's time of {} is up", request.task(), step, route.timeout());
            return Then.END;
        }
        if (!again) {
            return Then.NEXT;
        }
        Duration wait = backoff.before(retries + 1);
        if (deadline.left().compareTo(wait) <= 0) {
            LOG.info("The task {} does not {}, as the answer's time of {} would be up before the wait of {} ms ends",
                    request.task(), step, route.timeout(), wait.toMillis());
            return Then.END;
        }
        LOG.info("The task {} tries the model {} again after {} ms, retry {} of {}, as it failed before anything of its answer"
                + " went out", request.task(), model, wait.toMillis(), retries + 1, RETRIES);
        if (!pause(request, wait)) {
            LOG.info("The task {} does not {}, as the answer is to stop", request.task(), step);
            return Then.END;
        }
        return Then.RETRY;
    }

    /**
     * Whether the answer is to stop: its caller asks so, as the instance does too when it stops, or its thread is
     * interrupted.
     */
    private static boolean stopping(Request request) {
        return request.cancellation().requested() || Thread.currentThread().isInterrupted();
    }

    /**
     * Waits this long before a retry, looking every {@link #LOOK} whether the answer is to stop (M3-12-2): false once it
     * is, and then an interrupt stays set.
     */
    private static boolean pause(Request request, Duration wait) {
        long end = System.nanoTime() + wait.toNanos();
        try {
            for (long left = wait.toNanos(); left > 0; left = end - System.nanoTime()) {
                TimeUnit.NANOSECONDS.sleep(Math.min(left, LOOK.toNanos()));
                if (request.cancellation().requested()) {
                    return false;
                }
            }
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** A result as it was, with the usage of all the answer's calls (M3-12-1). */
    private static Result withUsage(Result result, Usage usage) {
        return switch (result) {
            case Completed done -> new Completed(usage, done.cited());
            case Cancelled cancelled -> new Cancelled(usage);
            case Failed failed -> new Failed(failed.pieces(), usage);
            case OutputBlocked blocked -> new OutputBlocked(blocked.rule(), usage);
        };
    }

    /**
     * One model call, with its model's prompt and an output check of its own, so that a later call starts its check
     * afresh, and what a failed call left held never goes out (M3-12-1). Its time is what the answer has left. Its span
     * (M3-7-3-2) starts right before the model is asked and ends once the answer's end is known, so it holds the
     * metering and the writing of what the check held that follow the model. It holds what the call was and how it
     * went: the task, the model, the prompt's version, the class, who pays for it, the ending, a failure's kind, the
     * tokens, the cost, and how long the first piece took, when one came. A call that throws leaves the class of what
     * it threw. Never a text, nor a failure's reason, which may quote one. The model's request carries the span as its
     * traceparent header, so that the model's service can join the trace (M3-7-3-3). The call counts in the metrics as
     * it ends, by its tenant, task, model and who pays for it (M3-7-4-1, point 53-5-3-1); one that throws counts as
     * failed, by the class of what it threw, with no use. Either way its time there is the model's alone, up to its
     * return, not the metering's nor the writes' after it (point 106). The call counts with an estimate of its input from
     * before the model is asked, and one that cannot be recorded so is not made (point 120). Metering records the model's
     * use in the estimate's place as soon as the model returned, before what the check held until the end goes out as the
     * output's last piece (point 106): so a check that throws at that end leaves the use metered, though the metrics
     * count none, and a model that throws leaves the estimate. A call with the application's own key sends it in place of
     * the adapter's (point 53-5-3-3): the tenant pays for it, and its entries name the key by its ID. A model that is
     * silent for too long is stopped as a cancel stops it, and the call ends as failed for its silence (point 84); its
     * input counts, as the model read it.
     *
     * @param key the application's own key the call goes with, or null for the adapter's own, the platform's
     * @param silence how long the model may send nothing
     */
    private Call call(Request request, Output output, Route route, Receipt question, String model, Shown shown,
            Deadline deadline, ModelKeys.Opened key, Silence silence) {
        Caller caller = question.caller;
        Metering.Payer paidBy = key == null ? Metering.Payer.PLATFORM : Metering.Payer.TENANT;
        String modelKeyId = key == null ? null : key.modelKeyId();
        Prompt prompt = route.prompts().get(model);
        Checks.Output check = shown.checks().output(request.task(), route.checks(), prompt.text());
        Marks marks = new Marks(request.documents().size());
        AtomicReference<String> stopped = new AtomicReference<>();
        StringBuffer released = new StringBuffer();
        ModelPort port = models.get(model).port();
        List<ModelPort.Turn> turns = shown.with(prompt);
        audit.add(entry(caller, request, Audit.Event.MODEL_CALLED, model, prompt, null, modelKeyId),
                new Audit.Content(question.text, null));
        Metering.Open counting = metering.begin(use(caller, request, model,
                new ModelPort.Usage(port.estimatedInput(prompt.text(), turns), 0), paidBy));
        Result result;
        ModelPort.Result outcome;
        BigDecimal cost;
        try (TelemetryPort.Span span = telemetry.modelCall(TelemetryPort.Operation.CHAT, model, question.parent)) {
            ModelPort.Request call = new ModelPort.Request(model, prompt.text(), turns, deadline.nextCall(),
                    () -> stopped.get() != null || request.cancellation().requested() || silence.isTooLong(), span.traceparent(),
                    key == null ? null : ModelPort.ApiKey.of(key.key().reveal()));
            span.set(TASK, request.task());
            span.set(PROMPT, prompt.id());
            span.set(DATA_CLASS, request.dataClass().wireName());
            span.set(PAID_BY, paidBy.wireName());
            long started = System.nanoTime();
            AtomicLong firstPiece = new AtomicLong(NO_PIECE);
            Duration took = null;
            silence.begins();
            try {
                outcome = silence.of(request, port.generate(call, piece -> {
                    silence.breaks();
                    firstPiece.compareAndSet(NO_PIECE, System.nanoTime() - started);
                    String text = marks.piece(piece);
                    if (stopped.get() == null && !text.isEmpty()) {
                        release(check.piece(text), output, stopped, released);
                    }
                    silence.begins(released.length() > 0);
                }));
                // The call's time is the model's, not that of the metering and the writes that follow it.
                took = since(started);
                // What the model used is metered as soon as it returned, before the held end goes out: a writer that waits
                // for that end, as a stopping instance's may, holds up no metering (point 106).
                Metering.Use used = use(caller, request, model, outcome.usage(), paidBy);
                cost = used.cost();
                meter(counting, used);
                if (stopped.get() == null && outcome instanceof ModelPort.Completed) {
                    String left = marks.end();
                    if (!left.isEmpty()) {
                        release(check.piece(left), output::lastText, stopped, released);
                    }
                    if (stopped.get() == null) {
                        release(check.end(), output::lastText, stopped, released);
                    }
                }
                result = ending(request, model, prompt, outcome, stopped.get(),
                        marks.cited().stream().map(shown.sources()::get).toList());
                described(span, result, outcome, cost, firstPiece.get());
                telemetry.modelCallEnded(new TelemetryPort.ModelCall(caller.tenantId(), request.task(),
                        TelemetryPort.Operation.CHAT, model, paidBy.wireName(), ended(result).wireName(), errorType(result, outcome), took,
                        firstPiece(firstPiece.get()), result.usage().inputTokens(), result.usage().outputTokens(), cost));
            } catch (RuntimeException | Error e) {
                span.set(ERROR_TYPE, e.getClass().getName());
                telemetry.modelCallEnded(new TelemetryPort.ModelCall(caller.tenantId(), request.task(),
                        TelemetryPort.Operation.CHAT, model, paidBy.wireName(), Audit.Event.FAILED.wireName(), e.getClass().getName(),
                        took == null ? since(started) : took, firstPiece(firstPiece.get()), 0, 0, BigDecimal.ZERO));
                throw e;
            }
        }
        tell(entry(caller, request, ended(result), model, prompt, result instanceof OutputBlocked blocked ? blocked.rule() : null,
                modelKeyId), new Audit.Content(null, released.toString()));
        return new Call(result, outcome, released.length() > 0);
    }

    /** How the answer ended: blocked once the check stopped it, whatever the model said, or as the model ended it. */
    private static Result ending(Request request, String model, Prompt prompt, ModelPort.Result outcome, String stoppedBy,
            List<Cited> cited) {
        if (stoppedBy != null) {
            LOG.info("The output check stopped the answer of the model {} to the task {} by the rule {}",
                    model, request.task(), stoppedBy);
            return new OutputBlocked(stoppedBy, usage(outcome.usage()));
        }
        return switch (outcome) {
            case ModelPort.Completed done -> new Completed(usage(done.usage()), cited);
            case ModelPort.Cancelled cancelled -> new Cancelled(usage(cancelled.usage()));
            case ModelPort.Failed failed -> {
                // A sensitive call's line keeps to metadata (blueprint 7.3, M3-7-2-2): the reason may quote what the model was told.
                if (request.dataClass() == DataClass.SENSITIVE) {
                    LOG.warn("The model {} failed the task {} with the prompt {} after {} piece(s): {}",
                            model, request.task(), prompt.id(), failed.pieces(), failed.kind());
                } else {
                    LOG.warn("The model {} failed the task {} with the prompt {} after {} piece(s): {} ({})",
                            model, request.task(), prompt.id(), failed.pieces(), failed.kind(), failed.reason());
                }
                yield new Failed(failed.pieces(), usage(failed.usage()));
            }
        };
    }

    /**
     * What a call's span holds once the answer's end is known (M3-7-3-2): the ending by the audit's name for it, the kind
     * of a failure, the tokens, the cost exactly, and the time to the first piece the model sent, when one came.
     */
    private static void described(TelemetryPort.Span span, Result result, ModelPort.Result outcome, BigDecimal cost,
            long firstPiece) {
        span.set(ENDING, ended(result).wireName());
        String error = errorType(result, outcome);
        if (error != null) {
            span.set(ERROR_TYPE, error);
        }
        span.set(INPUT_TOKENS, result.usage().inputTokens());
        span.set(OUTPUT_TOKENS, result.usage().outputTokens());
        span.set(COST, cost.toPlainString());
        if (firstPiece != NO_PIECE) {
            span.set(FIRST_PIECE, TimeUnit.NANOSECONDS.toMillis(firstPiece));
        }
    }

    /** The kind of a failed call's failure, as error.type names it, such as timed_out; null for a call that did not fail. */
    private static String errorType(Result result, ModelPort.Result outcome) {
        return result instanceof Failed && outcome instanceof ModelPort.Failed failed
                ? failed.kind().name().toLowerCase(Locale.ROOT) : null;
    }

    /** The time since a call started, by {@link System#nanoTime}. */
    private static Duration since(long started) {
        return Duration.ofNanos(System.nanoTime() - started);
    }

    /** How long the first piece took, or null when none came. */
    private static Duration firstPiece(long took) {
        return took == NO_PIECE ? null : Duration.ofNanos(took);
    }

    /** The audit's event for how a call ended. */
    private static Audit.Event ended(Result result) {
        return switch (result) {
            case Completed done -> Audit.Event.COMPLETED;
            case Cancelled cancelled -> Audit.Event.CANCELLED;
            case Failed failed -> Audit.Event.FAILED;
            case OutputBlocked blocked -> Audit.Event.OUTPUT_BLOCKED;
        };
    }

    /**
     * The audit's entry of a call: its caller, the message, the class, the model and its prompt, and the ID of the
     * application's own key it goes with, or null for the platform's (point 53-5-3-3).
     */
    private static Audit.Entry entry(Caller caller, Request request, Audit.Event event, String model, Prompt prompt, String rule,
            String modelKeyId) {
        return new Audit.Entry(requestId(), caller.tenantId(), caller.applicationId(), caller.endUserId(),
                caller.conversationId(), request.messageId(), request.task(), event, request.dataClass(), model, prompt.id(), rule,
                modelKeyId);
    }

    /**
     * Adds an entry that tells what has happened already: a blocked text, or how a call ended. One that cannot be added
     * goes to the log with all of its fields, which hold no text of what anyone said, and what happened stands. Its
     * content never goes to the log.
     */
    private void tell(Audit.Entry entry, Audit.Content content) {
        tell(audit, entry, content);
    }

    static void tell(Audit audit, Audit.Entry entry, Audit.Content content) {
        try {
            audit.add(entry, content);
        } catch (RuntimeException e) {
            LOG.error("The audit could not add {}, so this line keeps it", entry, e);
        }
    }

    /** What a call used, with what that costs by its model's price. */
    private Metering.Use use(Caller caller, Request request, String model, ModelPort.Usage usage, Metering.Payer paidBy) {
        return new Metering.Use(requestId(), caller.tenantId(), caller.applicationId(), request.messageId(), request.task(), model,
                usage.inputTokens(), usage.outputTokens(), models.get(model).price().cost(usage.inputTokens(),
                        usage.outputTokens(), usage.cacheRead(), usage.cacheWritten()), paidBy);
    }

    /**
     * Records what a call used, once it has ended, however it ended. One that cannot be recorded goes to the log with all
     * of its fields, as an audit entry of what happened does, and what happened stands; the call goes on counting with its
     * estimate (point 120).
     */
    static void meter(Metering.Open counting, Metering.Use use) {
        try {
            counting.end(use);
        } catch (RuntimeException e) {
            LOG.error("Metering could not record {}, so this line keeps it, and the call counts with its estimate", use, e);
        }
    }

    /**
     * Refuses a check from inside a transaction first, as it calls a service. Then the check takes one of the tenant's
     * places, or there is no check now ({@link TooManyCalls}), and gives it back once the check has ended, however it
     * ended. The log notes the outcome by the tenant and the provider, with the adapter's reason, which holds no key and no
     * message of the provider.
     */
    @Override
    public KeyCheck checkKey(String tenantId, String provider, String apiKey) {
        if (insideTx.getAsBoolean()) {
            throw new IllegalStateException("No key is checked inside a database transaction (A-14), so end it first");
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("A check of a key needs the tenant whose application brings it");
        }
        ModelPort.KeyChecker checker = provider == null ? null : keyCheckers.get(provider);
        if (checker == null) {
            throw new IllegalArgumentException("No model here takes a tenant's key for the provider " + provider);
        }
        if (!places.take(tenantId)) {
            LOG.info("The tenant {} has {} question(s) and model call(s) under way here, as many as it may have at once, so"
                    + " its key for {} is not checked now", tenantId, places.most(), provider);
            return new TooManyCalls();
        }
        try {
            return switch (checker.checkKey(apiKey, KEY_CHECK_LIMIT)) {
                case ModelPort.KeyTaken taken -> {
                    LOG.info("The provider {} took the key that an application of the tenant {} brings", provider, tenantId);
                    yield new KeyTaken();
                }
                case ModelPort.KeyRefused refused -> {
                    LOG.info("The provider {} refused the key that an application of the tenant {} brings: {}", provider,
                            tenantId, refused.reason());
                    yield new KeyRefused(refused.reason());
                }
                case ModelPort.KeyUnchecked unchecked -> {
                    LOG.info("The provider {} said nothing about the key that an application of the tenant {} brings: {}{}",
                            provider, tenantId, unchecked.reason(), unchecked.retryAfter() == null ? ""
                                    : ", and asked to wait " + unchecked.retryAfter().toSeconds() + " s");
                    yield new KeyUnchecked(unchecked.reason(), unchecked.retryAfter());
                }
            };
        } finally {
            places.giveBack(tenantId);
        }
    }

    /** Whether a gateway checked this very text for this application, and let it through: nobody else can make its receipt. */
    static boolean checked(Checked receipt, String tenantId, String applicationId, String text) {
        return receipt instanceof Receipt own && own.caller.tenantId().equals(tenantId)
                && own.caller.applicationId().equals(applicationId) && own.text.equals(text);
    }

    /** The request ID of the calling thread's log context, which its request's log lines carry, or null outside one. */
    static String requestId() {
        return MDC.get(LogContext.REQUEST_ID);
    }

    @Override
    public DataClass ceiling(String task) {
        DataClass ceiling = task == null ? null : ceilings.get(task);
        if (ceiling == null) {
            throw new IllegalArgumentException("No route answers the task " + task);
        }
        return ceiling;
    }

    /**
     * The route of a well-formed request, whose class is not above the task's ceiling, and whose question has this
     * gateway's receipt for the same task and the same text, with a class no higher than the request's.
     */
    private Route routeOf(Request request) {
        List<Turn> turns = request.turns();
        if (turns == null || turns.isEmpty()
                || turns.stream().anyMatch(turn -> turn == null || turn.role() == null || turn.text() == null)
                || turns.getLast().role() != Role.USER) {
            throw new IllegalArgumentException("A request's turns each have a role and a text, and end with the user's turn");
        }
        if (request.documents() == null || request.documents().stream().anyMatch(document -> document == null
                || document.title() == null || document.text() == null || document.dataClass() == null)) {
            throw new IllegalArgumentException("A request's documents each have a title, a text and a data class");
        }
        if (request.cancellation() == null) {
            throw new IllegalArgumentException("A request needs a cancellation, even one that never asks to stop");
        }
        if (request.dataClass() == null) {
            throw new IllegalArgumentException("A request needs its data class, which the model has to take");
        }
        if (request.messageId() == null) {
            throw new IllegalArgumentException("A request names the message its answer is written to, for the audit");
        }
        Route route = request.task() == null ? null : routes.get(request.task());
        if (route == null) {
            throw new IllegalArgumentException("No route answers the task " + request.task());
        }
        DataClass ceiling = ceilings.get(request.task());
        if (request.dataClass().compareTo(ceiling) > 0) {
            throw new IllegalArgumentException("No model of the task " + request.task() + " takes " + request.dataClass().wireName()
                    + " data, only up to " + ceiling.wireName() + ", so the caller refuses such a call before anything goes");
        }
        if (!(request.question() instanceof Receipt receipt) || receipt.issuer != this
                || !receipt.task.equals(request.task()) || !receipt.text.equals(turns.getLast().text())) {
            throw new IllegalArgumentException("A question reaches a model only with this gateway's receipt of its input check,"
                    + " for the same task and the same text (A-15)");
        }
        if (request.dataClass().compareTo(receipt.dataClass) < 0) {
            throw new IllegalArgumentException("The question holds " + receipt.dataClass.wireName() + " data, so a call of "
                    + request.dataClass().wireName() + " is too low for it; the caller raises the call first (M3-4-2)");
        }
        if (request.documents().stream().anyMatch(document -> request.dataClass().compareTo(document.dataClass()) < 0)) {
            throw new IllegalArgumentException("A document is of a higher class than the call, " + request.dataClass().wireName()
                    + "; the caller raises the call first (blueprint 7.3)");
        }
        return route;
    }

    /**
     * Who pays for an answer's calls (point 53-5-3-3): the application's own key for each provider it placed one for among
     * those the gateway reads, read once before the answer: opened, or refused by its provider, which is not opened
     * (point 53-5-4-3-2). Each read happens in its own transaction, within the time {@link #readsLeft} leaves; one that
     * fails reaches the caller, and no model is asked.
     */
    private Paying paying(Caller caller, long readsFrom) {
        Map<String, ModelKeys.Opened> opened = new TreeMap<>();
        Map<String, ModelKeys.Refused> refused = new TreeMap<>();
        for (String provider : tenantKeyProviders) {
            keys.read(caller.tenantId(), caller.applicationId(), provider, readsLeft(readsFrom)).ifPresent(key -> {
                switch (key) {
                    case ModelKeys.Opened open -> opened.put(provider, open);
                    case ModelKeys.Refused refusal -> refused.put(provider, refusal);
                }
            });
        }
        return new Paying(opened, refused);
    }

    /**
     * How long a read before an answer's first call may go on trying a busy database: what is left of {@link
     * DatabasePort#UNDER_WAY} since the first, by the gateway's clock, so that the reads take no longer together than one
     * may alone, however many there are (point 53-7-2): a key for each provider, the limit of who pays and the choice. Once
     * it is used up, a read still tries once, if a connection is free at once, and not again. A try that has begun runs its
     * course, and the answer reads its history, writes its first audit record and begins its metering with times of their
     * own, so this keeps the reads from adding up, not the answer within its lease.
     */
    private Duration readsLeft(long readsFrom) {
        return Duration.ofNanos(Math.max(0, DatabasePort.UNDER_WAY.toNanos() - (clock.getAsLong() - readsFrom)));
    }

    /**
     * The application's own keys an answer goes with, by provider (point 53-5-3-3), or none, when the platform pays for its
     * calls; and those of its keys that their provider refused, which no answer goes with (point 53-5-4-3-2).
     */
    private final class Paying {

        private final Map<String, ModelKeys.Opened> byProvider;
        private final Map<String, ModelKeys.Refused> refused;

        Paying(Map<String, ModelKeys.Opened> byProvider, Map<String, ModelKeys.Refused> refused) {
            this.byProvider = Map.copyOf(byProvider);
            this.refused = Map.copyOf(refused);
        }

        /** Whether the application pays for its own calls, with a key of its own. */
        boolean own() {
            return !byProvider.isEmpty();
        }

        /** Whether the provider of a key of the application's own refused it, so that no answer goes with its keys. */
        boolean refused() {
            return !refused.isEmpty();
        }

        /** The refused keys by provider, as the log tells them: each by its ID, when it was refused, and how. */
        Map<String, String> refusals() {
            Map<String, String> told = new TreeMap<>();
            refused.forEach((provider, key) -> told.put(provider, "the key " + key.modelKeyId() + " at "
                    + key.refusal().at() + ", with the status " + key.refusal().status()));
            return told;
        }

        /** The keys' IDs by provider, as the log names them: never a key. */
        Map<String, String> ids() {
            Map<String, String> ids = new TreeMap<>();
            byProvider.forEach((provider, key) -> ids.put(provider, key.modelKeyId()));
            return ids;
        }

        /** The models of these that a call may go to: those one of its keys may call when it has any, or else all. */
        List<String> usable(List<String> taking) {
            return own() ? taking.stream().filter(model -> keyOf(model) != null).toList() : taking;
        }

        /** The key a call of this model goes with, or null for the platform's. */
        ModelKeys.Opened keyOf(String model) {
            String provider = models.get(model).tenantKeyProvider();
            return own() && provider != null ? byProvider.get(provider) : null;
        }

        /** A permit of the breaker of the model for the calls with its key, or with the platform's. */
        Breakers.Permit enter(Breakers breakers, String model) {
            ModelKeys.Opened key = keyOf(model);
            return key == null ? breakers.enter(model) : breakers.enter(model, key.modelKeyId());
        }

        /** Whether that breaker would skip a call of the model now. */
        boolean skips(Breakers breakers, String model) {
            ModelKeys.Opened key = keyOf(model);
            return key == null ? breakers.skips(model) : breakers.skips(model, key.modelKeyId());
        }

        /** Whether that breaker is closed, so that it takes every call now (point 84). */
        boolean takesAll(Breakers breakers, String model) {
            ModelKeys.Opened key = keyOf(model);
            return key == null ? breakers.takesAll(model) : breakers.takesAll(model, key.modelKeyId());
        }
    }

    /**
     * The models an answer may go to, first choice first: the route's, or, when the application pays for its own calls,
     * those it chose for the task (point 53-7-2). A model it chose counts while the route still lets an application choose
     * it and one of its keys calls it; the log tells when one does not. When the route lets it choose none now, its choice
     * counts for nothing and is not read: a read would add a transaction and a way to fail to each answer, and a line to
     * the log on each that the tenant could neither see nor stop, as the task offers nothing to choose then. When none is
     * left, or it chose none, they are the route's, so that a later region pack without a model does not leave an
     * application that chose it with no answers.
     */
    private List<String> preferred(String task, Route route, Caller caller, Paying paying, long readsFrom) {
        if (!paying.own() || route.choices().isEmpty()) {
            return route.models();
        }
        List<String> chosen = keys.chosen(caller.tenantId(), caller.applicationId(), task, readsLeft(readsFrom));
        List<String> left = paying.usable(chosen.stream().filter(route.choices()::contains).toList());
        if (left.size() < chosen.size()) {
            LOG.warn("The application {} chose the models {} for the task {}, of which {} may answer: the route no longer lets"
                    + " an application choose the others, or the application has no key of its own for them{}",
                    caller.applicationId(), chosen, task, left, left.isEmpty() ? ", so the route's models answer" : "");
        }
        return left.isEmpty() ? route.models() : left;
    }

    /**
     * Those of the models that take this class, in the same order of preference (blueprint 8.2, M3-3-2): the first answers,
     * and the others are its fallbacks, in that order (M3-12-1). A request's class is never above the task's ceiling, so
     * of a route's models there is always one.
     */
    private List<String> taking(List<String> preferred, DataClass dataClass) {
        return preferred.stream().filter(model -> models.get(model).maxDataClass().compareTo(dataClass) >= 0).toList();
    }

    /**
     * Hands the output what the check released, if anything, and keeps it with what went out before, or notes the rule
     * that stopped the answer.
     */
    private static void release(Checks.Verdict verdict, Output output, AtomicReference<String> stopped, StringBuffer released) {
        switch (verdict) {
            case Checks.Release piece when !piece.text().isEmpty() -> {
                output.text(piece.text());
                released.append(piece.text());
            }
            case Checks.Release nothing -> {
            }
            case Checks.Stop stop -> stopped.set(stop.rule());
        }
    }

    /**
     * Whether the application's calls go with its own keys (point 53-6-1, ADR-0002 decision 6): whether it has a key in use
     * for a provider whose models a tenant may pay for, be it refused, as its calls go with its keys then and no other. No
     * key is opened for it.
     */
    private boolean paysWithItsOwnKeys(Caller caller) {
        return !tenantKeyProviders.isEmpty()
                && !Collections.disjoint(tenantKeyProviders, keys.providersInUse(caller.tenantId(), caller.applicationId()));
    }

    /**
     * Whether a call may start as far as money goes (T-4): against the limit of whoever pays for it, the application's own
     * for the calls with its own keys (point 53-6-1, ADR-0002 decision 7), or else the tenant's budget with the platform.
     * When it may not, the log tells whose limit it is, the month and the sums.
     *
     * @param underWay for an answer under way, how long it goes on trying a busy database (ADR-0003); or null for a
     *     question that comes, which a busy database turns away (point 82)
     */
    private boolean allowsACall(Caller caller, boolean ownKeys, Duration underWay) {
        String tenantId = caller.tenantId();
        String applicationId = caller.applicationId();
        Budgets.Standing standing;
        if (underWay != null) {
            standing = ownKeys ? budgets.ownKeys(tenantId, applicationId, underWay) : budgets.standing(tenantId, underWay);
        } else {
            standing = ownKeys ? budgets.ownKeys(tenantId, applicationId) : budgets.standing(tenantId);
        }
        if (standing.allowsACall()) {
            return true;
        }
        String spent = standing.spent().toPlainString();
        String limit = standing.limit().toPlainString();
        if (ownKeys) {
            LOG.info("The application {} of the tenant {} has spent {} of its monthly limit of {} US dollars for calls with its"
                    + " own keys in {}, so no model is called for it", caller.applicationId(), caller.tenantId(), spent, limit,
                    standing.month());
        } else {
            LOG.info("The tenant {} has spent {} of its monthly budget of {} US dollars in {}, so no model is called for it",
                    caller.tenantId(), spent, limit, standing.month());
        }
        return false;
    }

    /**
     * What every model of the answer is shown, its personal data masked (M3-4-2). All of it is read in one turn, after what is
     * public of it, whose telephone numbers and addresses are left (point 134). How the
     * question and the documents are put is each model's prompt to say (blueprint 8.7).
     *
     * @param before the turns before the question
     * @param sources each of the documents as the answer may name it (point 188)
     * @param checks the checks of the answer, which know what its public documents say (point 134)
     */
    private record Shown(List<ModelPort.Turn> before, String question, List<Document> documents, List<Cited> sources, Checks checks) {

        List<ModelPort.Turn> with(Prompt prompt) {
            List<ModelPort.Turn> turns = new ArrayList<>(before);
            turns.add(new ModelPort.Turn(ModelPort.Role.USER, prompt.asked(documents, question)));
            return List.copyOf(turns);
        }
    }

    private Shown masked(String tenantId, Request request) {
        List<Turn> turns = request.turns();
        List<Document> documents = request.documents();
        List<String> published = documents.stream().filter(document -> document.dataClass() == DataClass.PUBLIC)
                .flatMap(document -> Stream.of(document.title(), document.text())).toList();
        Checks knowing = published.isEmpty() ? checks : reading.inTurn(tenantId, () -> checks.knowing(published));
        // The question last, as the last of the texts are read first, and most closely (point 100).
        Iterator<String> texts = reading.inTurn(tenantId, () -> knowing.masked(Stream.concat(
                documents.stream().flatMap(document -> Stream.of(document.title(), document.text())),
                turns.stream().map(Turn::text)).toList())).iterator();
        List<Document> shown = documents.stream().map(document -> new Document(texts.next(), texts.next(), document.dataClass())).toList();
        List<ModelPort.Turn> before = new ArrayList<>();
        for (Turn turn : turns.subList(0, turns.size() - 1)) {
            before.add(switch (turn.role()) {
                case USER -> new ModelPort.Turn(ModelPort.Role.USER, Prompt.escaped(texts.next()));
                case ASSISTANT -> new ModelPort.Turn(ModelPort.Role.ASSISTANT, texts.next());
            });
        }
        List<Cited> sources = documents.isEmpty() ? List.of() : reading.inTurn(tenantId, () -> sources(knowing, documents));
        return new Shown(before, texts.next(), shown, sources, knowing);
    }

    /**
     * The documents as an answer may name them, whoever it is for. Their titles are masked as for a model but by themselves, as
     * of all the texts that a model is shown, those before the last ones are masked more roughly where there are many digits.
     */
    private static List<Cited> sources(Checks checks, List<Document> documents) {
        List<String> titles = checks.masked(documents.stream().map(Document::title).toList());
        return IntStream.range(0, documents.size())
                .mapToObj(place -> new Cited(place, titles.get(place), address(checks, documents.get(place)))).toList();
    }

    /** The document's address as it is, or null when it holds someone's data. That of a public document is no secret. */
    private static String address(Checks checks, Document document) {
        String url = document.url();
        return url == null || document.dataClass() == DataClass.PUBLIC || !PageAddress.holdsPersonalData(url, checks) ? url : null;
    }

    /** For how many tenants anything is read here, or waits to be. */
    int tenantsReading() {
        return reading.tenants();
    }

    private static Usage usage(ModelPort.Usage usage) {
        return new Usage(usage.inputTokens(), usage.outputTokens());
    }

    /**
     * The receipt of a text that passed this gateway's input check. Its constructor is private, so only a gateway makes one, and it
     * knows the gateway that made it. It keeps one of its tenant's places for its first call, from the check until that
     * call starts or its caller gives it back (M3-6-3).
     */
    static final class Receipt implements Checked {

        private final RoutingGateway issuer;
        /** Whether it still keeps the place its tenant took for it at the check (M3-6-3). */
        private final AtomicBoolean kept = new AtomicBoolean(true);
        private final Caller caller;
        private final String task;
        private final String text;
        private final DataClass dataClass;
        /**
         * Whose limit the check measured the call against: the application's own, as its calls went with its own keys then,
         * or else the tenant's with the platform (point 53-6-1).
         */
        private final boolean ownKeys;
        /** The span current where the text was checked, as a traceparent header, or null: its calls' spans are its children. */
        private final String parent;

        private Receipt(RoutingGateway issuer, Caller caller, String task, String text, DataClass dataClass, boolean ownKeys,
                String parent) {
            this.issuer = issuer;
            this.caller = caller;
            this.task = task;
            this.text = text;
            this.dataClass = dataClass;
            this.ownKeys = ownKeys;
            this.parent = parent;
        }

        @Override
        public Caller caller() {
            return caller;
        }

        @Override
        public String task() {
            return task;
        }

        @Override
        public String text() {
            return text;
        }

        @Override
        public DataClass dataClass() {
            return dataClass;
        }

        @Override
        public void release() {
            if (kept.compareAndSet(true, false)) {
                issuer.places.giveBack(caller.tenantId());
            }
        }
    }

    /**
     * How one model call went: the answer's result as far as this call goes, with its usage alone; the model's own result;
     * and whether anything of its answer went out to the caller (M3-12-1).
     */
    private record Call(Result result, ModelPort.Result outcome, boolean letOut) {
    }

    /**
     * The time one answer may take, all its calls together (M3-12 decision 3): the route's, from when its first call starts.
     * The first call gets all of it, each later call what is left, in whole milliseconds and at least one, so that every
     * call has a time limit (A-9), even one whose time ran out between the gateway's choosing to make it and its start.
     * Only the answer's own thread uses it.
     */
    private static final class Deadline {

        private final Duration limit;
        /** When the time is up, by {@link System#nanoTime}, once the first call has started. */
        private long end;
        private boolean started;

        Deadline(Duration limit) {
            this.limit = limit;
        }

        /** The time of the call that starts now. */
        Duration nextCall() {
            long now = System.nanoTime();
            if (!started) {
                started = true;
                end = now + limit.toNanos();
                return limit;
            }
            return Duration.ofMillis(Math.max(1, Math.ceilDiv(end - now, TimeUnit.MILLISECONDS.toNanos(1))));
        }

        /** Whether the time is up, asked once a call has started. */
        boolean isUp() {
            return System.nanoTime() - end >= 0;
        }

        /** What is left of the time, asked once a call has started: none or less once it is up. */
        Duration left() {
            return Duration.ofNanos(end - System.nanoTime());
        }
    }

    /**
     * The model that an answer goes on to when its own is silent for too long (point 84), and the answer's place there, its
     * permit of the model's breaker. Holding the place before the answer leaves its model lets a breaker that is open take
     * its trial from the answers that wait: one of them goes, and the others, who get no place, wait on for a model that may
     * still answer (point 110). A place that is not used is let go, so that the trial is the next answer's. It is asked for by
     * whoever looks whether the call is to stop, on another thread than the answer's.
     */
    private final class Fallback {

        private final Paying paying;
        private final List<String> others;
        private String model;
        private Breakers.Permit permit;
        /** Whether the call is over, after which no place is taken any more. */
        private boolean over;

        /** @param others the models after the call's own, in the route's order */
        Fallback(Paying paying, List<String> others) {
            this.paying = paying;
            this.others = others;
        }

        /** Whether the answer holds a place at another model, which it takes now at the first that lets it in. */
        synchronized boolean holds() {
            for (int each = 0; permit == null && !over && each < others.size(); each++) {
                model = others.get(each);
                permit = paying.enter(breakers, model);
            }
            return permit != null;
        }

        /**
         * A permit for a call of this model: the one the answer holds, or, when it holds none, one of the model's breaker; or
         * null while that breaker skips the model, or when the answer holds its place at another one.
         */
        synchronized Breakers.Permit enter(String next) {
            over = true;
            if (permit == null) {
                return paying.enter(breakers, next);
            }
            if (!next.equals(model)) {
                return null;
            }
            Breakers.Permit held = permit;
            permit = null;
            return held;
        }

        /** Gives back the place that the answer holds, if any, as if it had not come. */
        synchronized void letGo() {
            over = true;
            if (permit != null) {
                permit.end(Breakers.Outcome.NEITHER);
                permit = null;
            }
        }
    }

    /**
     * How long the model of a call sends nothing, and whether that is too long (point 84). It is asked by whoever looks
     * whether the call is to stop, on another thread than the pieces come on. While a piece is checked and handed on, the
     * model is not waited for, so what this side takes for it, such as a slow database, is no silence of the model.
     */
    private static final class Silence {

        /** No silence: a piece is being handed on. */
        private static final long NONE = Long.MIN_VALUE;

        private final Duration most;
        private final BooleanSupplier another;
        private final BooleanSupplier failing;
        private volatile boolean letOut;
        private volatile long since = NONE;
        private volatile Duration tooLong;
        private int pieces;

        /**
         * @param most the longest silence while waiting on brings nothing
         * @param another tells whether another model of the route has a place for the answer, which it then holds. One whose
         *     breaker lets a trial in has one place for all the answers that wait (point 110).
         * @param failing tells whether the model's breaker is open now, which it opened after the call began, as its other
         *     calls fail; not once it closed again, as the model answered its trial. Never for a trial, which is to show
         *     whether the model answers again.
         */
        Silence(Duration most, BooleanSupplier another, BooleanSupplier failing) {
            this.most = most;
            this.another = another;
            this.failing = failing;
        }

        void begins() {
            long now = System.nanoTime();
            since = now == NONE ? now + 1 : now;
        }

        /** @param letOut whether a part of the answer has gone out, so that no other model can answer instead */
        void begins(boolean letOut) {
            this.letOut = letOut;
            begins();
        }

        void breaks() {
            since = NONE;
            pieces++;
        }

        boolean isTooLong() {
            long began = since;
            if (tooLong == null && began != NONE && System.nanoTime() - began >= most.toNanos()) {
                Duration longest = most.multipliedBy(Route.LAST_ONE_WAITS);
                if (System.nanoTime() - began >= longest.toNanos()) {
                    tooLong = longest;
                } else if (!worthWaiting()) {
                    tooLong = most;
                }
            }
            return tooLong != null;
        }

        /**
         * Whether to wait on, which is asked again and again once the silence has lasted, as either may change by then: for an
         * answer that no other model can give now, or for the rest of one that is out in part, unless the model's calls fail
         * by now. An answer that waits holds a place of its instance.
         */
        private boolean worthWaiting() {
            return letOut ? !failing.getAsBoolean() : !another.getAsBoolean();
        }

        /** How the call ended: as the model says, unless it was stopped for its silence and for nothing else. */
        ModelPort.Result of(Request request, ModelPort.Result outcome) {
            return outcome instanceof ModelPort.Cancelled cancelled && tooLong != null && !request.cancellation().requested()
                    ? new ModelPort.Failed(ModelPort.Failed.Kind.SILENT, "It sent nothing for " + tooLong, pieces, cancelled.usage())
                    : outcome;
        }
    }

    /** How long an answer waits before it tries its model again, by the retry's number from 1 (M3-12 decision 2). */
    @FunctionalInterface
    interface Backoff {

        /**
         * The engine's, "full jitter": any time from none up to the retry's {@link #ceiling}, at random, so that answers
         * whose model failed at the same moment do not all try it again at the same moment.
         */
        Backoff FULL_JITTER = retry -> Duration.ofNanos(ThreadLocalRandom.current().nextLong(ceiling(retry).toNanos() + 1));

        Duration before(int retry);

        /** The longest wait before this retry: 0.25 s doubled with each retry, so 0.5 s before the first, at most 2 s. */
        static Duration ceiling(int retry) {
            if (retry < 1) {
                throw new IllegalArgumentException("Retries count from 1, not " + retry);
            }
            Duration doubled = BASE_WAIT.multipliedBy(1L << Math.min(retry, 16));
            return doubled.compareTo(LONGEST_WAIT) < 0 ? doubled : LONGEST_WAIT;
        }
    }

    /**
     * A model of the registry, as the gateway needs it (blueprint 8.3).
     *
     * @param port the adapter that calls the model
     * @param maxDataClass the highest class of data the model takes, its region pack's {@code max_data_class}
     * @param price what a million tokens cost, its region pack's {@code price}, which metering counts from (M3-6-1)
     * @param tenantKeyProvider the provider whose key an application brings may call the model too, by the adapter of its
     *     models in the region pack, such as anthropic: when the pack's {@code paid_by} names a tenant; or null when only
     *     the platform's own key calls it (point 53-5-3-3)
     */
    public record Model(ModelPort port, DataClass maxDataClass, ModelSpec.Price price, String tenantKeyProvider) {

        public Model {
            if (port == null || maxDataClass == null || price == null) {
                throw new IllegalArgumentException("A model of the gateway needs its adapter, the highest data class it takes"
                        + " and its price");
            }
            if (tenantKeyProvider != null && tenantKeyProvider.isBlank()) {
                throw new IllegalArgumentException("A model that a tenant's key may call names its provider");
            }
        }

        /** A model that only the platform's own key calls, as every model did before ADR-0002. */
        public Model(ModelPort port, DataClass maxDataClass, ModelSpec.Price price) {
            this(port, maxDataClass, price, null);
        }
    }

    /**
     * Where the gateway reads an application's own key for a provider (point 53-5-3-3), and notes that the provider
     * refused it (point 53-5-4-3): the tenancy module's {@link ModelKeys}, as {@link #of} hands them over.
     */
    public interface Keys {

        /** No application has a key of its own: every call goes with the platform's key, so no refusal is noted. */
        Keys NONE = new Keys() {
            @Override
            public Optional<ModelKeys.InUse> read(String tenantId, String applicationId, String provider, Duration trying) {
                return Optional.empty();
            }

            @Override
            public Set<String> providersInUse(String tenantId, String applicationId) {
                return Set.of();
            }

            @Override
            public boolean markRefused(String tenantId, String applicationId, String modelKeyId, int status) {
                return false;
            }
        };

        /**
         * The application's key in use for the provider, with its ID, or empty when it has none: opened, or, once its
         * provider refused it, only how it was refused, as it is not opened (point 53-5-4-3-2): {@link
         * ModelKeys#read(String, String, String, Duration)}, going on trying a busy database for as long as {@code trying}.
         *
         * @throws RuntimeException when it cannot be read, such as a key that the master key does not open; the message
         *     never holds the key
         */
        Optional<ModelKeys.InUse> read(String tenantId, String applicationId, String provider, Duration trying);

        /**
         * The providers that the application has a key in use for, refused ones included, none of them opened (point
         * 53-6-1): {@link ModelKeys#providersInUse}.
         *
         * @throws RuntimeException when they cannot be read
         */
        Set<String> providersInUse(String tenantId, String applicationId);

        /**
         * Notes that the provider refused the application's key when a model was called with it, with the status it
         * answered (point 53-5-4-3): {@link ModelKeys#markRefused}.
         *
         * @return whether the refusal was noted, being the key's first while it is in use
         * @throws RuntimeException when it cannot be noted
         */
        boolean markRefused(String tenantId, String applicationId, String modelKeyId, int status);

        /**
         * The models that the application chose for the task, first choice first, or nothing when it chose none (point
         * 53-7-2): {@link ModelChoices#chosen(String, String, String, Duration)}, going on trying a busy database for as
         * long as {@code trying}. It is asked only for an answer that goes with the application's own keys.
         *
         * @throws RuntimeException when they cannot be read
         */
        default List<String> chosen(String tenantId, String applicationId, String task, Duration trying) {
            return List.of();
        }

        /** The tenancy module's keys, as the gateway reads them and notes their refusals, and the applications' choices. */
        static Keys of(ModelKeys keys, ModelChoices choices) {
            Objects.requireNonNull(keys, "The gateway reads the applications' own keys from the tenancy module's");
            Objects.requireNonNull(choices, "The gateway reads the applications' choices of models from the tenancy module's");
            return new Keys() {
                @Override
                public Optional<ModelKeys.InUse> read(String tenantId, String applicationId, String provider, Duration trying) {
                    return keys.read(tenantId, applicationId, provider, trying);
                }

                @Override
                public Set<String> providersInUse(String tenantId, String applicationId) {
                    return keys.providersInUse(tenantId, applicationId);
                }

                @Override
                public boolean markRefused(String tenantId, String applicationId, String modelKeyId, int status) {
                    return keys.markRefused(tenantId, applicationId, modelKeyId, status);
                }

                @Override
                public List<String> chosen(String tenantId, String applicationId, String task, Duration trying) {
                    return choices.chosen(tenantId, applicationId, task, trying);
                }
            };
        }
    }
}
