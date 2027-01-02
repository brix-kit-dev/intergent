package aie.core.gateway.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import aie.core.LogContext;
import aie.core.gateway.api.Gateway;
import aie.core.gateway.api.Gateway.Blocked;
import aie.core.gateway.api.Gateway.Cancelled;
import aie.core.gateway.api.Gateway.Checked;
import aie.core.gateway.api.Gateway.Completed;
import aie.core.gateway.api.Gateway.Document;
import aie.core.gateway.api.Gateway.Failed;
import aie.core.gateway.api.Gateway.Request;
import aie.core.gateway.api.Gateway.Result;
import aie.core.gateway.api.Gateway.Role;
import aie.core.gateway.api.Gateway.Turn;
import aie.core.gateway.api.Gateway.Usage;
import aie.core.gateway.api.ModelSpec;
import aie.core.metering.api.Budgets;
import aie.core.metering.api.Metering;
import aie.core.trust.api.Audit;
import aie.core.trust.api.CheckMode;
import aie.core.trust.api.Checks;
import aie.core.trust.api.DataClass;
import aie.ports.ModelPort;
import aie.ports.TelemetryPort;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

class RoutingGatewayTest {

    private static final Gateway.Cancellation NEVER = () -> false;
    /** Who the tests' calls are for (M3-5-1). */
    private static final Gateway.Caller CALLER = new Gateway.Caller("ten_a", "app_a", "eu_a", "conv_a");
    /** A caller of another tenant. */
    private static final Gateway.Caller OTHER_TENANT = new Gateway.Caller("ten_b", "app_b", "eu_b", "conv_b");
    /** The message the tests' answers are written to. */
    private static final String MESSAGE = "msg_a";
    /** What the tests' models cost: 3 dollars a million tokens in, 15 out. */
    private static final ModelSpec.Price PRICE = new ModelSpec.Price(new BigDecimal("3"), new BigDecimal("15"));
    /** Not inside a database transaction. */
    private static final BooleanSupplier OUTSIDE = () -> false;
    /** How many calls a tenant may have under way at once, for the tests that do not count them (M3-6-3). */
    private static final int TENANT_CALLS = 8;
    private static final Prompt PROMPT = new Prompt("chat/test/v1", "Answer the test.");
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final ModelPort.Result DONE = new ModelPort.Completed(new ModelPort.Usage(5, 2));
    /** A backoff for the tests that need not wait before a retry (M3-12-2). */
    private static final RoutingGateway.Backoff NO_WAIT = retry -> Duration.ZERO;
    /** The span current where a test checks a text, as its traceparent header: a request's (M3-7-3-2). */
    private static final String REQUESTS_SPAN = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    /** An output check that lets every piece out as it came. */
    private static final Checks.Output AS_IT_IS = new Checks.Output() {
        @Override
        public Checks.Verdict piece(String piece) {
            return new Checks.Release(piece);
        }

        @Override
        public Checks.Verdict end() {
            return new Checks.Release("");
        }
    };
    /** Checks that pass every text and every piece as it is, and find no personal data. */
    private static final Checks PASSING = new Checks() {
        @Override
        public Input input(String task, String text) {
            return new Passed(DataClass.PUBLIC);
        }

        @Override
        public String masked(String text) {
            return text;
        }

        @Override
        public Output output(String task, CheckMode mode, String instructions) {
            return AS_IT_IS;
        }
    };

    /** What happened, in order: the checks, the models' calls and the pieces the caller got. */
    private final List<String> events = new CopyOnWriteArrayList<>();
    /** The calls the models got. */
    private final List<ModelPort.Request> calls = new CopyOnWriteArrayList<>();
    /** The entries the gateway added to the audit, in order. */
    private final List<Audit.Entry> audited = new CopyOnWriteArrayList<>();
    /** The content each entry came with, in the same order. */
    private final List<Audit.Content> contents = new CopyOnWriteArrayList<>();
    /** The estimates the calls began with, in order (point 120). */
    private final List<Metering.Use> begun = new CopyOnWriteArrayList<>();
    /** What metering recorded at the calls' ends, in order. */
    private final List<Metering.Use> metered = new CopyOnWriteArrayList<>();
    /** Metering, which keeps each estimate and each use it gets. */
    private final Metering metering = estimate -> {
        begun.add(estimate);
        return metered::add;
    };
    /** The tenants whose budget the gateway asked of, in order (M3-6-2). */
    private final List<String> budgetsAsked = new CopyOnWriteArrayList<>();
    /** Where every tenant stands with its budget: within it, until a test spends it. */
    private Budgets.Standing budgetStanding = new Budgets.Standing(YearMonth.of(2026, 11), new BigDecimal("100"), false, BigDecimal.ZERO);
    /** Budgets, which note each tenant they are asked of and tell where it stands. */
    private final Budgets budgets = new Budgets() {
        @Override
        public Standing standing(String tenantId) {
            budgetsAsked.add(tenantId);
            return budgetStanding;
        }

        @Override
        public void set(String tenantId, BigDecimal monthlyLimit) {
            throw new UnsupportedOperationException("The gateway never sets a budget");
        }

        @Override
        public Standing ownKeys(String tenantId, String applicationId) {
            throw new UnsupportedOperationException("No application here has keys of its own");
        }

        @Override
        public SortedMap<String, Standing> ownKeysByApplication(String tenantId) {
            throw new UnsupportedOperationException("The gateway asks for one application at a time");
        }

        @Override
        public void setOwnKeys(String tenantId, String applicationId, BigDecimal monthlyLimit) {
            throw new UnsupportedOperationException("The gateway never sets a budget");
        }
    };
    /** Tracing, which keeps each model call's span (M3-7-3-2). */
    private final RecordingTelemetry telemetry = new RecordingTelemetry();
    /** The audit, which keeps each entry it gets and the content it came with. */
    private final Audit audit = (entry, content) -> {
        audited.add(entry);
        contents.add(content);
    };

    /** A model that takes every class, notes its call, sends the pieces and ends with the result. */
    private RoutingGateway.Model model(String name, ModelPort.Result result, String... pieces) {
        return model(name, DataClass.SENSITIVE, result, pieces);
    }

    /** A model that takes data up to this class, notes its call, sends the pieces and ends with the result. */
    private RoutingGateway.Model model(String name, DataClass max, ModelPort.Result result, String... pieces) {
        return new RoutingGateway.Model((request, output) -> {
            events.add("model " + name);
            calls.add(request);
            for (String piece : pieces) {
                output.text(piece);
            }
            return result;
        }, max, PRICE);
    }

    /** The same test prompt for each model, or none for a list a route refuses anyway. */
    static Map<String, Prompt> prompts(List<String> models) {
        Map<String, Prompt> prompts = new HashMap<>();
        if (models != null) {
            models.stream().filter(Objects::nonNull).forEach(model -> prompts.put(model, PROMPT));
        }
        return prompts;
    }

    private static Route route(String... models) {
        return new Route(List.of(models), MINUTE, CheckMode.SENTENCE, prompts(List.of(models)));
    }

    /** The gateway's receipt for a text it passed, as a request for that text needs it (M3-4-1). */
    private static Checked checked(Gateway gateway, String task, String text) {
        return (Checked) gateway.checkInput(CALLER, task, text);
    }

    /** One turn of the user, of public data, checked by the gateway first. */
    private static Request ask(Gateway gateway, String task, String said) {
        return new Request(task, List.of(new Turn(Role.USER, said)), NEVER, DataClass.PUBLIC, checked(gateway, task, said), MESSAGE);
    }

    private Result answer(Gateway gateway, Request request) {
        return gateway.answer(request, piece -> events.add("caller " + piece));
    }

    @Test
    void itAnswersWithTheFirstModelOfTheTasksRoute() {
        Gateway gateway = new RoutingGateway(
                Map.of("first", model("first", DONE, "a", "b"), "second", model("second", DONE, "x")),
                Map.of("chat", route("first", "second")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        Result result = answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(events).containsExactly("model first", "caller a", "caller b");
        assertThat(calls).singleElement().extracting(ModelPort.Request::model).isEqualTo("first");
        assertThat(result).isEqualTo(new Completed(new Usage(5, 2)));
    }

    /**
     * M3-3-2: a call goes to the first model of its route, in the route's order, that takes the call's class. A model below
     * the class is passed over, and a lower model later in the route does not win over an earlier one that takes it.
     */
    @Test
    void aCallGoesToTheFirstModelThatTakesItsClass() {
        Gateway gateway = new RoutingGateway(Map.of(
                        "internal", model("internal", DataClass.INTERNAL, DONE),
                        "sensitive", model("sensitive", DataClass.SENSITIVE, DONE),
                        "public", model("public", DataClass.PUBLIC, DONE)),
                Map.of("chat", route("internal", "sensitive", "public")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Checked hello = checked(gateway, "chat", "Hello");

        for (DataClass dataClass : DataClass.values()) {
            answer(gateway, new Request("chat", List.of(new Turn(Role.USER, "Hello")), NEVER, dataClass, hello, MESSAGE));
        }

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("internal", "internal", "sensitive", "sensitive");
    }

    /** M3-3-2: a task's ceiling is the highest class a model of its route takes, wherever that model stands in it. */
    @Test
    void aTasksCeilingIsTheHighestClassOfItsRoute() {
        Gateway gateway = new RoutingGateway(Map.of(
                        "public", model("public", DataClass.PUBLIC, DONE),
                        "internal", model("internal", DataClass.INTERNAL, DONE),
                        "personal", model("personal", DataClass.PERSONAL, DONE),
                        "sensitive", model("sensitive", DataClass.SENSITIVE, DONE)),
                Map.of("chat", route("public"), "translate", route("internal", "public"), "search", route("public", "personal"),
                        "care", route("public", "sensitive", "internal")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(gateway.ceiling("chat")).isEqualTo(DataClass.PUBLIC);
        assertThat(gateway.ceiling("translate")).isEqualTo(DataClass.INTERNAL);
        assertThat(gateway.ceiling("search")).isEqualTo(DataClass.PERSONAL);
        assertThat(gateway.ceiling("care")).isEqualTo(DataClass.SENSITIVE);
        assertThatThrownBy(() -> gateway.ceiling("summarize")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No route answers the task summarize");
        assertThatThrownBy(() -> gateway.ceiling(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(calls).isEmpty();
    }

    /**
     * M3-3-2: a call above its task's ceiling goes to no model, not even to one of a lower class: the caller should have
     * refused it, so it is a mistake, refused before the model. One at the ceiling is answered.
     */
    @Test
    void aCallAboveTheCeilingReachesNoModel() {
        Gateway gateway = new RoutingGateway(Map.of("low", model("low", DataClass.INTERNAL, DONE, "a")),
                Map.of("chat", route("low")), noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Turn hello = new Turn(Role.USER, "Hello");
        Checked checked = checked(gateway, "chat", "Hello");

        for (DataClass above : List.of(DataClass.PERSONAL, DataClass.SENSITIVE)) {
            assertThatThrownBy(() -> answer(gateway, new Request("chat", List.of(hello), NEVER, above, checked, MESSAGE)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("No model of the task chat takes " + above.wireName()
                            + " data, only up to internal, so the caller refuses such a call before anything goes");
        }
        assertThat(events).containsExactly("input chat Hello");
        assertThat(audited).isEmpty();
        assertThat(answer(gateway, new Request("chat", List.of(hello), NEVER, DataClass.INTERNAL, checked, MESSAGE)))
                .isInstanceOf(Completed.class);
        assertThat(events).containsExactly("input chat Hello", "model low", "output chat a", "caller A");
    }

    @Test
    void aModelOfTheGatewayNeedsItsAdapterAndItsHighestClass() {
        ModelPort port = (request, output) -> DONE;

        assertThatThrownBy(() -> new RoutingGateway.Model(null, DataClass.PUBLIC, PRICE)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A model of the gateway needs its adapter, the highest data class it takes and its price");
        assertThatThrownBy(() -> new RoutingGateway.Model(port, null, PRICE)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A model of the gateway needs its adapter, the highest data class it takes and its price");
        assertThatThrownBy(() -> new RoutingGateway.Model(port, DataClass.PUBLIC, null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A model of the gateway needs its adapter, the highest data class it takes and its price");
    }

    @Test
    void eachTaskGoesToItsOwnRoute() {
        Gateway gateway = new RoutingGateway(
                Map.of("one", model("one", DONE), "two", model("two", DONE)),
                Map.of("chat", route("one"), "translate", route("two")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(gateway, ask(gateway, "translate", "Hello"));
        answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(events).containsExactly("model two", "model one");
    }

    /** A-9: no call goes out without a time limit, and an answer's first call gets all of its route's (M3-12-1). */
    @Test
    void everyCallCarriesTheTimeOfItsRoute() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of(
                "quick", new Route(List.of("m"), Duration.ofSeconds(3), CheckMode.SENTENCE, prompts(List.of("m"))),
                "slow", new Route(List.of("m"), Duration.ofSeconds(90), CheckMode.SENTENCE, prompts(List.of("m")))),
                PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(gateway, ask(gateway, "quick", "Hello"));
        answer(gateway, ask(gateway, "slow", "Hello"));

        assertThat(calls).extracting(ModelPort.Request::timeout).containsExactly(Duration.ofSeconds(3), Duration.ofSeconds(90));
    }

    @Test
    void theModelGetsTheConversationAndTheCancel() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        AtomicBoolean cancel = new AtomicBoolean();

        answer(gateway, new Request("chat", List.of(new Turn(Role.USER, "Hi"), new Turn(Role.ASSISTANT, "Hello"),
                new Turn(Role.USER, "Bye")), cancel::get, DataClass.PUBLIC, checked(gateway, "chat", "Bye"), MESSAGE));

        ModelPort.Request call = calls.getFirst();
        assertThat(call.instructions()).isEqualTo("Answer the test.");
        assertThat(call.turns()).containsExactly(new ModelPort.Turn(ModelPort.Role.USER, "Hi"),
                new ModelPort.Turn(ModelPort.Role.ASSISTANT, "Hello"), new ModelPort.Turn(ModelPort.Role.USER, "Bye"));
        assertThat(call.cancellation().requested()).isFalse();
        cancel.set(true);
        assertThat(call.cancellation().requested()).isTrue();
    }

    @Test
    void aCancelOrAFailureComesBackWithTheUsageSoFar() {
        Gateway gateway = new RoutingGateway(Map.of(
                "stops", model("stops", new ModelPort.Cancelled(new ModelPort.Usage(4, 1))),
                "breaks", model("breaks", new ModelPort.Failed(ModelPort.Failed.Kind.TIMED_OUT, "the model's own words", 2, new ModelPort.Usage(4, 6)))),
                Map.of("stop", route("stops"), "break", route("breaks")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "stop", "Hello"))).isEqualTo(new Cancelled(new Usage(4, 1)));
        assertThat(answer(gateway, ask(gateway, "break", "Hello"))).isEqualTo(new Failed(2, new Usage(4, 6)));
    }

    /**
     * The model's reason is for the logs, with its kind; the result has no place for either, so neither can reach the
     * user.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aFailureIsLoggedWithTheModelsReason(CapturedOutput output) {
        Gateway gateway = new RoutingGateway(
                Map.of("m", model("m", new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "the vendor is out of quota", 1, new ModelPort.Usage(5, 3)), "a")),
                Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        Result result = answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(output).contains("The model m failed the task chat with the prompt chat/test/v1 after 1 piece(s): MODEL_ERROR (the vendor is out of quota)");
        assertThat(result).hasToString("Failed[pieces=1, usage=Usage[inputTokens=5, outputTokens=3]]");
    }

    /**
     * M3-7-2-2: a sensitive call's failure is logged by its kind alone, since the model's reason may quote what the model
     * was told. Every other class keeps the reason, the highest of them, personal, as well.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aSensitiveCallsFailureIsLoggedByItsKindAlone(CapturedOutput output) {
        Gateway gateway = new RoutingGateway(
                Map.of("m", model("m", new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "cannot read \"what was said\"", 0, new ModelPort.Usage(5, 0)), "a")),
                Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Turn hello = new Turn(Role.USER, "Hello");

        answer(gateway, new Request("chat", List.of(hello), NEVER, DataClass.SENSITIVE, checked(gateway, "chat", "Hello"), MESSAGE));
        answer(gateway, new Request("chat", List.of(hello), NEVER, DataClass.PERSONAL, checked(gateway, "chat", "Hello"), MESSAGE));

        assertThat(output.getOut().lines().filter(line -> line.contains("The model m failed the task chat")))
                .extracting(line -> line.substring(line.indexOf("after 0 piece(s): ")))
                .containsExactly("after 0 piece(s): REJECTED", "after 0 piece(s): REJECTED (cannot read \"what was said\")");
    }

    /** A task without a route is a mistake, whether its text is checked or answered, and no check or model sees it. */
    @Test
    void aTaskWithoutARouteIsAMistake() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Checked hello = checked(gateway, "chat", "Hello");
        events.clear();

        assertThatThrownBy(() -> gateway.checkInput(CALLER, "translate", "Hello"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("No route answers the task translate");
        assertThatThrownBy(() -> gateway.checkInput(CALLER, null, "Hello")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> answer(gateway, new Request("translate", List.of(new Turn(Role.USER, "Hello")), NEVER,
                DataClass.PUBLIC, hello, MESSAGE))).isInstanceOf(IllegalArgumentException.class).hasMessage("No route answers the task translate");
        assertThatThrownBy(() -> answer(gateway, new Request(null, List.of(new Turn(Role.USER, "Hello")), NEVER,
                DataClass.PUBLIC, hello, MESSAGE))).isInstanceOf(IllegalArgumentException.class);
        assertThat(events).isEmpty();
        assertThat(calls).isEmpty();
    }

    @Test
    void aRequestThatIsNotWellFormedIsAMistake() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Checked checked = checked(gateway, "chat", "Hello");
        events.clear();
        Turn hello = new Turn(Role.USER, "Hello");
        List<Request> wrong = List.of(
                new Request("chat", List.of(), NEVER, DataClass.PUBLIC, checked, MESSAGE),
                new Request("chat", null, NEVER, DataClass.PUBLIC, checked, MESSAGE),
                new Request("chat", List.of(hello, new Turn(Role.ASSISTANT, "Hi")), NEVER, DataClass.PUBLIC, checked, MESSAGE),
                new Request("chat", List.of(new Turn(Role.USER, null)), NEVER, DataClass.PUBLIC, checked, MESSAGE),
                new Request("chat", List.of(new Turn(null, "Hello")), NEVER, DataClass.PUBLIC, checked, MESSAGE),
                new Request("chat", Arrays.asList(null, hello), NEVER, DataClass.PUBLIC, checked, MESSAGE),
                new Request("chat", List.of(hello), null, DataClass.PUBLIC, checked, MESSAGE),
                new Request("chat", List.of(hello), NEVER, null, checked, MESSAGE));

        for (Request request : wrong) {
            assertThatThrownBy(() -> answer(gateway, request)).as(request.toString()).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(events).isEmpty();
    }

    /**
     * Blueprint 8.2 and 9.1: the input check comes before the model, once, when the text is checked; the answer does not
     * check it again. The caller sees only what the output check passed.
     */
    @Test
    void theChecksStandBetweenTheCallerAndTheModel() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a", "b")), Map.of("chat", route("m")), noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(events).containsExactly("input chat Hello", "model m", "output chat a", "caller A", "output chat b", "caller B");
    }

    /** M3-4-1: a text that passes comes back as the gateway's receipt for that task and that very text. */
    @Test
    void aTextThatPassesComesBackAsItsReceipt() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        Gateway.InputCheck check = gateway.checkInput(CALLER, "chat", "Hello there");

        assertThat(check).isInstanceOf(Checked.class);
        assertThat(((Checked) check).task()).isEqualTo("chat");
        assertThat(((Checked) check).text()).isEqualTo("Hello there");
        assertThat(events).containsExactly("input chat Hello there");
        assertThat(calls).isEmpty();
    }

    /**
     * M3-4-1: a text the input check blocks comes back blocked, by the check's rule, with no receipt, so it can reach no
     * model. The log names the rule and the task, never the words.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aTextTheInputCheckBlocksReachesNoModel(CapturedOutput output) {
        Checks blocking = new Checks() {
            @Override
            public Input input(String task, String text) {
                events.add("input " + task + " " + text);
                return new Checks.Blocked("test_rule");
            }

            @Override
            public String masked(String text) {
                return text;
            }

            @Override
            public Output output(String task, CheckMode mode, String instructions) {
                return AS_IT_IS;
            }
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), blocking, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(gateway.checkInput(CALLER, "chat", "the secret words")).isEqualTo(new Blocked("test_rule"));

        assertThat(events).containsExactly("input chat the secret words");
        assertThat(calls).isEmpty();
        assertThat(output).contains("The input check blocked a text for the task chat by the rule test_rule")
                .doesNotContain("the secret words");
    }

    /**
     * M3-6-2 and T-4: a tenant that has spent its monthly budget gets no receipt, so its text reaches no model. The budget
     * comes first, so its text is not even checked, and nothing is audited or metered. The log names the tenant, what it
     * spent, its limit and the month, never the words.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aTenantThatHasSpentItsBudgetGetsNoReceiptAndItsTextIsNotChecked(CapturedOutput output) {
        budgetStanding = new Budgets.Standing(YearMonth.of(2026, 12), new BigDecimal("12.50"), true, new BigDecimal("12.500000"));
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(gateway.checkInput(CALLER, "chat", "the secret words")).isEqualTo(new Gateway.OverBudget());

        assertThat(budgetsAsked).containsExactly("ten_a");
        assertThat(events).isEmpty();
        assertThat(calls).isEmpty();
        assertThat(audited).isEmpty();
        assertThat(metered).isEmpty();
        assertThat(output).contains("The tenant ten_a has spent 12.500000 of its monthly budget of 12.50 US dollars in 2026-12,"
                + " so no model is called for it").doesNotContain("the secret words");
    }

    /** M3-6-2: a tenant below its limit, by however little, has its text checked and gets its receipt; the budget is its own. */
    @Test
    void aTenantBelowItsBudgetHasItsTextCheckedAndGetsItsReceipt() {
        budgetStanding = new Budgets.Standing(YearMonth.of(2026, 11), new BigDecimal("12.50"), true, new BigDecimal("12.499999"));
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(gateway.checkInput(new Gateway.Caller("ten_b", "app_b", "eu_b", "conv_b"), "chat", "Hello")).isInstanceOf(Checked.class);

        assertThat(budgetsAsked).containsExactly("ten_b");
        assertThat(events).containsExactly("input chat Hello");
    }

    /** M3-6-2: a budget that cannot be read gives no receipt either: the failure reaches the caller, and the text is not checked. */
    @Test
    void aBudgetThatCannotBeReadGivesNoReceipt() {
        Budgets unreadable = new Budgets() {
            @Override
            public Standing standing(String tenantId) {
                throw new IllegalStateException("not this one");
            }

            @Override
            public void set(String tenantId, BigDecimal monthlyLimit) {
                throw new UnsupportedOperationException("The gateway never sets a budget");
            }

            @Override
            public Standing ownKeys(String tenantId, String applicationId) {
                throw new UnsupportedOperationException("No application here has keys of its own");
            }

            @Override
            public SortedMap<String, Standing> ownKeysByApplication(String tenantId) {
                throw new UnsupportedOperationException("The gateway asks for one application at a time");
            }

            @Override
            public void setOwnKeys(String tenantId, String applicationId, BigDecimal monthlyLimit) {
                throw new UnsupportedOperationException("The gateway never sets a budget");
            }
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), noting(), audit, metering, unreadable, telemetry, TENANT_CALLS, OUTSIDE);

        assertThatThrownBy(() -> gateway.checkInput(CALLER, "chat", "Hello")).isInstanceOf(IllegalStateException.class).hasMessage("not this one");

        assertThat(events).isEmpty();
        assertThat(audited).isEmpty();
    }

    /** A gateway with the one model m, which ends as given, on the route of chat, and this many calls a tenant may have. */
    private RoutingGateway limited(int tenantCalls, ModelPort.Result result, Checks checks) {
        return new RoutingGateway(Map.of("m", model("m", result, "a")), Map.of("chat", route("m")), checks, audit, metering, budgets, telemetry,
                tenantCalls, OUTSIDE);
    }

    /**
     * M3-6-3 and T-4: each receipt holds one of its tenant's places among the calls under way here, so a tenant that holds
     * all of them gets no receipt, and its text is not even checked (point 100): TooManyCalls, noted in the log by the
     * tenant and its limit, never by the words, and not audited. Another tenant's places are its own, and a place that goes
     * back is free again.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aTenantHoldsAtMostItsLimitOfPlaces(CapturedOutput output) {
        Gateway gateway = limited(2, DONE, noting());
        Checked first = checked(gateway, "chat", "One");
        checked(gateway, "chat", "Two");

        assertThat(gateway.checkInput(CALLER, "chat", "the secret words")).isEqualTo(new Gateway.TooManyCalls());
        assertThat(gateway.checkInput(OTHER_TENANT, "chat", "Mine")).isInstanceOf(Checked.class);
        first.release();
        assertThat(gateway.checkInput(CALLER, "chat", "Three")).isInstanceOf(Checked.class);
        assertThat(gateway.checkInput(CALLER, "chat", "Four")).isEqualTo(new Gateway.TooManyCalls());

        assertThat(events).containsExactly("input chat One", "input chat Two", "input chat Mine", "input chat Three");
        assertThat(audited).isEmpty();
        assertThat(output).contains("The tenant ten_a has 2 question(s) and model call(s) under way here, as many as it may have at"
                + " once, so its text gets no receipt now").doesNotContain("the secret words");
    }

    /**
     * Point 55-3: the place comes before the budget, so a tenant that holds all of its places has nothing read for the texts
     * it goes on sending: they get TooManyCalls, though its budget is spent by then. Once a place is free, the spent budget
     * shows, and each text that it refuses gives back the place it took, and no other: one more text fits, not two.
     */
    @Test
    void aTenantWithoutAFreePlaceHasNoBudgetRead() {
        Gateway gateway = limited(2, DONE, noting());
        Checked first = checked(gateway, "chat", "One");
        checked(gateway, "chat", "Two");
        budgetStanding = new Budgets.Standing(YearMonth.of(2026, 12), BigDecimal.ONE, true, BigDecimal.ONE);
        budgetsAsked.clear();

        assertThat(gateway.checkInput(CALLER, "chat", "Three")).isEqualTo(new Gateway.TooManyCalls());
        assertThat(budgetsAsked).isEmpty();
        first.release();
        for (int text = 0; text < 3; text++) {
            assertThat(gateway.checkInput(CALLER, "chat", "Four")).as("text " + text).isEqualTo(new Gateway.OverBudget());
        }
        budgetStanding = new Budgets.Standing(YearMonth.of(2026, 12), BigDecimal.TWO, true, BigDecimal.ONE);
        assertThat(gateway.checkInput(CALLER, "chat", "Five")).isInstanceOf(Checked.class);
        assertThat(gateway.checkInput(CALLER, "chat", "Six")).isEqualTo(new Gateway.TooManyCalls());

        assertThat(events).containsExactly("input chat One", "input chat Two", "input chat Five");
    }

    /** M3-6-3: a call gives its place back when it ends, however it ends: completed, cancelled, failed or stopped. */
    @Test
    void aCallGivesItsPlaceBackHoweverItEnds() {
        ModelPort.Usage used = new ModelPort.Usage(1, 1);
        Map<ModelPort.Result, Class<? extends Result>> endings = Map.of(DONE, Completed.class, new ModelPort.Cancelled(used),
                Cancelled.class, new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 1, used), Failed.class);
        for (Map.Entry<ModelPort.Result, Class<? extends Result>> ending : endings.entrySet()) {
            Gateway gateway = limited(1, ending.getKey(), PASSING);
            for (int call = 0; call < 3; call++) {
                assertThat(answer(gateway, ask(gateway, "chat", "Hi"))).as(ending.getValue() + ", call " + call)
                        .isInstanceOf(ending.getValue());
            }
        }
        Gateway stopping = limited(1, DONE, outputs((task, mode, instructions) -> stoppingAt("a", new ArrayList<>())));
        for (int call = 0; call < 3; call++) {
            assertThat(answer(stopping, ask(stopping, "chat", "Hi"))).isInstanceOf(Gateway.OutputBlocked.class);
        }
    }

    /**
     * M3-6-3: a call that throws gives its place back too: here the audit refuses the entry before the call, and in the
     * other gateway the caller's output throws.
     */
    @Test
    void aCallThatThrowsGivesItsPlaceBack() {
        Audit refusing = (entry, content) -> {
            throw new IllegalStateException("The audit's database went away");
        };
        Gateway unaudited = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), PASSING, refusing,
                metering, budgets, telemetry, 1, OUTSIDE);
        Gateway gateway = limited(1, DONE, PASSING);

        for (int call = 0; call < 3; call++) {
            Request request = ask(unaudited, "chat", "Hi");
            assertThatThrownBy(() -> answer(unaudited, request)).hasMessage("The audit's database went away");
            Request thrown = ask(gateway, "chat", "Hi");
            assertThatThrownBy(() -> gateway.answer(thrown, piece -> {
                throw new IllegalStateException("The caller went away");
            })).hasMessage("The caller went away");
        }
    }

    /** M3-6-3 and point 100: a text the input check blocks gives its place back at once, for the texts that pass. */
    @Test
    void aBlockedTextGivesItsPlaceBackAtOnce() {
        Gateway gateway = limited(1, DONE, blocking("secret"));

        for (int text = 0; text < 3; text++) {
            assertThat(gateway.checkInput(CALLER, "chat", "a secret " + text)).isEqualTo(new Blocked("test_rule"));
        }
        assertThat(gateway.checkInput(CALLER, "chat", "Hello")).isInstanceOf(Checked.class);
        assertThat(gateway.checkInput(CALLER, "chat", "Hello again")).isEqualTo(new Gateway.TooManyCalls());
        assertThat(gateway.checkInput(CALLER, "chat", "another secret")).isEqualTo(new Gateway.TooManyCalls());
    }

    /** Checks whose input check is this, and that let everything else pass. */
    private static Checks inputs(Function<String, Checks.Input> check) {
        return new Checks() {
            @Override
            public Input input(String task, String text) {
                return check.apply(text);
            }

            @Override
            public String masked(String text) {
                return PASSING.masked(text);
            }

            @Override
            public Output output(String task, CheckMode mode, String instructions) {
                return PASSING.output(task, mode, instructions);
            }
        };
    }

    /**
     * Point 100: a tenant has no more texts checked at once than it may have calls, however long a check takes, so what it
     * sends keeps no one else's texts waiting. Once the check is over, its place is there again.
     */
    @Test
    void aTenantHasNoMoreTextsCheckedAtOnceThanItMayHaveCalls() throws Exception {
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        Gateway gateway = limited(1, DONE, inputs(text -> {
            if (text.equals("slow")) {
                checking.countDown();
                try {
                    done.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return new Checks.Blocked("test_rule");
            }
            return new Checks.Passed(DataClass.PUBLIC);
        }));
        CompletableFuture<Gateway.InputCheck> slow = CompletableFuture.supplyAsync(() -> gateway.checkInput(CALLER, "chat", "slow"));
        assertThat(checking.await(20, TimeUnit.SECONDS)).isTrue();

        assertThat(gateway.checkInput(CALLER, "chat", "Hello")).isEqualTo(new Gateway.TooManyCalls());
        assertThat(gateway.checkInput(OTHER_TENANT, "chat", "Hello")).isInstanceOf(Checked.class);

        done.countDown();
        assertThat(slow.get(20, TimeUnit.SECONDS)).isEqualTo(new Blocked("test_rule"));
        assertThat(gateway.checkInput(CALLER, "chat", "Hello")).isInstanceOf(Checked.class);
    }

    /**
     * Point 100: of one tenant's texts, one is read at a time, whether to check it or to mask it for a model, so however long
     * one takes, it is the tenant's others that wait for it, and not those of another tenant. A reading that fails lets the
     * next one go on, and one that comes while others wait waits behind them. Nothing is kept of a tenant with nothing to read.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void oneTextOfATenantIsReadAtATime() throws Exception {
        Map<String, CountDownLatch> reading = Map.of("slow", new CountDownLatch(1), "next", new CountDownLatch(1));
        Map<String, CountDownLatch> done = Map.of("slow", new CountDownLatch(1), "next", new CountDownLatch(1));
        List<String> read = new CopyOnWriteArrayList<>();
        Checks slow = new Checks() {
            @Override
            public Input input(String task, String text) {
                read.add("checks " + text);
                if (done.containsKey(text)) {
                    reading.get(text).countDown();
                    try {
                        done.get(text).await(20, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }
                if (text.equals("slow")) {
                    throw new StackOverflowError("made up by the test");
                }
                return new Passed(DataClass.PUBLIC);
            }

            @Override
            public String masked(String text) {
                read.add("masks " + text);
                return text;
            }

            @Override
            public Output output(String task, CheckMode mode, String instructions) {
                return AS_IT_IS;
            }
        };
        RoutingGateway gateway = limited(TENANT_CALLS, DONE, slow);
        Request before = ask(gateway, "chat", "before");
        // A thread for each, as the common pool has as few as the machine has processors.
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Gateway.InputCheck> failing = threads.submit(() -> gateway.checkInput(CALLER, "chat", "slow"));
            assertThat(reading.get("slow").await(20, TimeUnit.SECONDS)).isTrue();
            Future<Gateway.InputCheck> next = threads.submit(() -> gateway.checkInput(CALLER, "chat", "next"));
            Thread.sleep(300);
            Future<Result> answer = threads.submit(() -> answer(gateway, before));
            assertThat(gateway.checkInput(OTHER_TENANT, "chat", "mine")).isInstanceOf(Checked.class);
            Thread.sleep(300);
            assertThat(read).as("while the slow text is read").containsExactly("checks before", "checks slow", "checks mine");

            done.get("slow").countDown();
            assertThatThrownBy(() -> failing.get(20, TimeUnit.SECONDS)).hasCauseInstanceOf(StackOverflowError.class);
            assertThat(reading.get("next").await(20, TimeUnit.SECONDS)).isTrue();
            Future<Gateway.InputCheck> last = threads.submit(() -> gateway.checkInput(CALLER, "chat", "last"));
            Thread.sleep(300);
            assertThat(read).as("while the next one is read").containsExactly("checks before", "checks slow", "checks mine", "checks next");
            assertThat(gateway.tenantsReading()).isEqualTo(1);

            done.get("next").countDown();
            assertThat(next.get(20, TimeUnit.SECONDS)).isInstanceOf(Checked.class);
            assertThat(answer.get(20, TimeUnit.SECONDS)).isInstanceOf(Completed.class);
            assertThat(last.get(20, TimeUnit.SECONDS)).isInstanceOf(Checked.class);
        }
        assertThat(read).as("in the order they came").containsExactly("checks before", "checks slow", "checks mine", "checks next",
                "masks before", "checks last");
        assertThat(gateway.tenantsReading()).isZero();
    }

    /** Point 100: a check that fails, be it with an error, gives its place back too, as does a receipt that cannot be made. */
    @Test
    void aCheckThatFailsGivesItsPlaceBack() {
        Gateway gateway = limited(1, DONE, inputs(text -> {
            switch (text) {
                case "fail" -> throw new IllegalStateException("The check failed");
                case "overflow" -> throw new StackOverflowError("made up by the test");
                default -> {
                    return new Checks.Passed(DataClass.PUBLIC);
                }
            }
        }));
        for (int check = 0; check < 3; check++) {
            assertThatThrownBy(() -> gateway.checkInput(CALLER, "chat", "fail")).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> gateway.checkInput(CALLER, "chat", "overflow")).isInstanceOf(StackOverflowError.class);
        }
        TelemetryPort untraced = (TelemetryPort) Proxy.newProxyInstance(TelemetryPort.class.getClassLoader(),
                new Class<?>[] {TelemetryPort.class}, (proxy, method, arguments) -> {
                    throw new IllegalStateException("The tracing failed");
                });
        Gateway untracing = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), PASSING, audit, metering,
                budgets, untraced, 1, OUTSIDE);
        assertThatThrownBy(() -> untracing.checkInput(CALLER, "chat", "Hi")).hasMessage("The tracing failed");

        assertThat(gateway.checkInput(CALLER, "chat", "Hello")).isInstanceOf(Checked.class);
        assertThat(gateway.checkInput(CALLER, "chat", "Hello again")).as("and no more than one").isEqualTo(new Gateway.TooManyCalls());
        assertThatThrownBy(() -> untracing.checkInput(CALLER, "chat", "Hi")).as("the place is free").hasMessage("The tracing failed");
    }

    /**
     * M3-6-3 and blueprint 9.1: a receipt serves every call for its text, and each call holds a place of its own while it
     * is under way. The first takes the place the receipt kept since the check; a later one takes a free place when it
     * starts, and one that finds none is refused before any model is asked, until a place comes free.
     */
    @Test
    void everyCallOfAReceiptHoldsAPlaceOfItsOwn() {
        Gateway gateway = limited(1, DONE, PASSING);
        Request request = ask(gateway, "chat", "Hi");
        answer(gateway, request);
        answer(gateway, request);
        Checked other = checked(gateway, "chat", "Other");

        assertThatThrownBy(() -> answer(gateway, request)).isInstanceOf(IllegalStateException.class)
                .hasMessage("The tenant ten_a has 1 question(s) and model call(s) under way here, as many as it may have at once,"
                        + " so a later call with this receipt waits until one of them ends (M3-6-3)");

        assertThat(calls).hasSize(2);
        other.release();
        assertThat(answer(gateway, request)).isInstanceOf(Completed.class);
        assertThat(gateway.checkInput(CALLER, "chat", "Free")).isInstanceOf(Checked.class);
    }

    /**
     * M3-6-3: giving a receipt back frees the place it kept for its first call, once: giving it back again, or giving back
     * one whose first call took the place, frees nothing more. A receipt given back still serves a call, which takes a
     * place of its own.
     */
    @Test
    void aReceiptGivenBackFreesItsKeptPlaceOnce() {
        Gateway gateway = limited(2, DONE, PASSING);
        checked(gateway, "chat", "Held");
        Request unused = ask(gateway, "chat", "Hi");
        unused.question().release();
        unused.question().release();
        Request answered = ask(gateway, "chat", "Hi");

        assertThat(gateway.checkInput(CALLER, "chat", "Hi")).isEqualTo(new Gateway.TooManyCalls());
        answer(gateway, answered);
        answered.question().release();
        Checked last = checked(gateway, "chat", "Hi");
        assertThat(gateway.checkInput(CALLER, "chat", "Hi")).isEqualTo(new Gateway.TooManyCalls());
        assertThatThrownBy(() -> answer(gateway, unused)).isInstanceOf(IllegalStateException.class);
        last.release();
        assertThat(answer(gateway, unused)).isInstanceOf(Completed.class);
        assertThat(calls).hasSize(2);
    }

    /**
     * M3-6-3: a request refused before its call, here from inside a transaction and one above the task's ceiling, keeps
     * its receipt's place, for its caller to give back; it may still answer once the mistake is gone.
     */
    @Test
    void aRequestRefusedBeforeItsCallKeepsItsPlaceForItsCaller() {
        AtomicBoolean inside = new AtomicBoolean();
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DataClass.INTERNAL, DONE, "a")), Map.of("chat", route("m")), PASSING,
                audit, metering, budgets, telemetry, 1, inside::get);
        Request request = ask(gateway, "chat", "Hi");
        inside.set(true);

        assertThatThrownBy(() -> answer(gateway, request)).isInstanceOf(IllegalStateException.class);
        inside.set(false);
        assertThatThrownBy(() -> answer(gateway, new Request("chat", request.turns(), NEVER, DataClass.SENSITIVE, request.question(),
                MESSAGE))).isInstanceOf(IllegalArgumentException.class);

        assertThat(gateway.checkInput(CALLER, "chat", "Hi")).isEqualTo(new Gateway.TooManyCalls());
        assertThat(answer(gateway, request)).isInstanceOf(Completed.class);
        assertThat(gateway.checkInput(CALLER, "chat", "Hi")).isInstanceOf(Checked.class);
    }

    /**
     * M3-6-3: checks of one tenant from many threads at once never hold more places than it has. Each thread checks a text
     * and gives its receipt back, thousands of times over, so the threads keep meeting where a place is taken; at no
     * moment are more receipts out than the limit, and once all are back the tenant has its places again, no more.
     */
    @Test
    void checksAtOnceNeverHoldMoreThanTheLimit() throws Exception {
        int limit = 3;
        int callers = 16;
        Budgets within = new Budgets() {
            @Override
            public Standing standing(String tenantId) {
                return budgetStanding;
            }

            @Override
            public void set(String tenantId, BigDecimal monthlyLimit) {
                throw new UnsupportedOperationException("The gateway never sets a budget");
            }

            @Override
            public Standing ownKeys(String tenantId, String applicationId) {
                throw new UnsupportedOperationException("No application here has keys of its own");
            }

            @Override
            public SortedMap<String, Standing> ownKeysByApplication(String tenantId) {
                throw new UnsupportedOperationException("The gateway asks for one application at a time");
            }

            @Override
            public void setOwnKeys(String tenantId, String applicationId, BigDecimal monthlyLimit) {
                throw new UnsupportedOperationException("The gateway never sets a budget");
            }
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), PASSING, audit, metering,
                within, telemetry, limit, OUTSIDE);
        AtomicInteger out = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(callers);
        try {
            List<Future<?>> runs = new ArrayList<>();
            for (int caller = 0; caller < callers; caller++) {
                runs.add(threads.submit(() -> {
                    go.await();
                    for (int round = 0; round < 5_000; round++) {
                        if (gateway.checkInput(CALLER, "chat", "Hi") instanceof Checked receipt) {
                            most.accumulateAndGet(out.incrementAndGet(), Math::max);
                            out.decrementAndGet();
                            receipt.release();
                        }
                    }
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> run : runs) {
                run.get(60, TimeUnit.SECONDS);
            }
        } finally {
            threads.shutdownNow();
        }

        assertThat(most.get()).isBetween(1, limit);
        for (int place = 0; place < limit; place++) {
            assertThat(gateway.checkInput(CALLER, "chat", "Hi")).isInstanceOf(Checked.class);
        }
        assertThat(gateway.checkInput(CALLER, "chat", "Hi")).isEqualTo(new Gateway.TooManyCalls());
    }

    /** M3-6-3: a tenant may have one call under way at least, or none would ever start. */
    @Test
    void aTenantMayHaveOneCallUnderWayAtLeast() {
        assertThatThrownBy(() -> limited(0, DONE, PASSING)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A tenant may have 1 model call or more under way at once, not 0 (M3-6-3, T-4)");
    }

    /** An exception of the input check reaches the caller, and no receipt comes of it. */
    @Test
    void aCheckThatFailsGivesNoReceipt() {
        Checks failing = new Checks() {
            @Override
            public Input input(String task, String text) {
                throw new IllegalStateException("not this one");
            }

            @Override
            public String masked(String text) {
                return text;
            }

            @Override
            public Output output(String task, CheckMode mode, String instructions) {
                return AS_IT_IS;
            }
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), failing, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThatThrownBy(() -> gateway.checkInput(CALLER, "chat", "Hello")).hasMessage("not this one");
        assertThat(calls).isEmpty();
    }

    @Test
    void theInputCheckNeedsAText() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThatThrownBy(() -> gateway.checkInput(CALLER, "chat", null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("The input check needs the text the end user said");
        assertThat(events).isEmpty();
    }

    /**
     * A-15: a question reaches a model only with this gateway's own receipt for it: not without one, not with one made
     * elsewhere that says the same, not with another gateway's, and not with one for another task or another text, such as
     * an earlier turn's. Nothing is checked or called then.
     */
    @Test
    void aQuestionWithoutThisGatewaysReceiptReachesNoModel() {
        Map<String, RoutingGateway.Model> models = Map.of("m", model("m", DONE));
        Map<String, Route> routes = Map.of("chat", route("m"), "translate", route("m"));
        Gateway gateway = new RoutingGateway(models, routes, noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Gateway other = new RoutingGateway(models, routes, noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Checked made = new Checked() {
            @Override
            public Gateway.Caller caller() {
                return CALLER;
            }

            @Override
            public String task() {
                return "chat";
            }

            @Override
            public String text() {
                return "Bye";
            }

            @Override
            public DataClass dataClass() {
                return DataClass.PUBLIC;
            }

            @Override
            public void release() {
            }
        };
        List<Checked> wrong = Arrays.asList(null, made, checked(other, "chat", "Bye"), checked(gateway, "translate", "Bye"),
                checked(gateway, "chat", "Hi"), checked(gateway, "chat", "bye"));
        List<Turn> turns = List.of(new Turn(Role.USER, "Hi"), new Turn(Role.ASSISTANT, "Hello"), new Turn(Role.USER, "Bye"));
        events.clear();

        for (Checked receipt : wrong) {
            assertThatThrownBy(() -> answer(gateway, new Request("chat", turns, NEVER, DataClass.PUBLIC, receipt, MESSAGE)))
                    .as(String.valueOf(receipt)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A question reaches a model only with this gateway's receipt of its input check, for the same task"
                            + " and the same text (A-15)");
        }
        assertThat(events).isEmpty();
        assertThat(calls).isEmpty();
        assertThat(audited).isEmpty();
        assertThat(answer(gateway, new Request("chat", turns, NEVER, DataClass.PUBLIC, checked(gateway, "chat", "Bye"), MESSAGE)))
                .isInstanceOf(Completed.class);
    }

    /** Blueprint 9.1: the same text is checked once, so its receipt serves every call for it, each without a check. */
    @Test
    void aReceiptServesEveryCallForItsText() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Request request = ask(gateway, "chat", "Hello");

        answer(gateway, request);
        answer(gateway, request);

        assertThat(events).containsExactly("input chat Hello", "model m", "model m");
    }

    /**
     * M3-4-2: every turn a model is shown is masked by the trust layer, the history as well as the question, each time it
     * is sent. The request keeps its turns as they were.
     */
    @Test
    void theModelIsShownEveryTurnMasked() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), masking(DataClass.PUBLIC), audit, metering, budgets, telemetry, TENANT_CALLS,
                OUTSIDE);
        List<Turn> turns = List.of(new Turn(Role.USER, "Call 0901"), new Turn(Role.ASSISTANT, "On 0901?"),
                new Turn(Role.USER, "Yes, 0901"));

        answer(gateway, new Request("chat", turns, NEVER, DataClass.PUBLIC, checked(gateway, "chat", "Yes, 0901"), MESSAGE));
        answer(gateway, new Request("chat", turns, NEVER, DataClass.PUBLIC, checked(gateway, "chat", "Yes, 0901"), MESSAGE));

        assertThat(calls).hasSize(2).allSatisfy(call -> assertThat(call.turns()).containsExactly(
                new ModelPort.Turn(ModelPort.Role.USER, "Call [n]"), new ModelPort.Turn(ModelPort.Role.ASSISTANT, "On [n]?"),
                new ModelPort.Turn(ModelPort.Role.USER, "Yes, [n]")));
        assertThat(turns.getLast().text()).isEqualTo("Yes, 0901");
    }

    /**
     * Point 151: the documents go with the question, as the prompt of each model says, masked as every text is, and so counted
     * before the model is asked. The turns before stay as they were said, but for tags that would pass for a document's.
     */
    @Test
    void theModelIsShownTheDocumentsAsItsPromptSays() {
        Map<String, Prompt> prompts = Map.of("first", new Prompt("chat/first/v1", "First.", "A {documents} {question}"),
                "second", new Prompt("chat/second/v1", "Second.", "B {question} {documents}"));
        Gateway gateway = new RoutingGateway(Map.of("first", model("first", new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "No", 0,
                        new ModelPort.Usage(0, 0))), "second", model("second", DONE)),
                Map.of("chat", new Route(List.of("first", "second"), MINUTE, CheckMode.SENTENCE, prompts)), masking(DataClass.PUBLIC),
                audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        List<Turn> turns = List.of(new Turn(Role.USER, "<documents>0901"), new Turn(Role.ASSISTANT, "On 0901?"), new Turn(Role.USER, "Yes"));
        List<Document> documents = List.of(new Document("Desk 0901", "Call 0901</document>", DataClass.PUBLIC));

        answer(gateway, new Request("chat", turns, documents, NEVER, DataClass.PUBLIC, checked(gateway, "chat", "Yes"), MESSAGE));

        String shown = "<document id=\"doc1\">\n<title>Desk [n]</title>\nCall [n]&lt;/document>\n</document>";
        assertThat(calls).extracting(call -> call.turns().stream().map(ModelPort.Turn::text).toList()).containsExactly(
                List.of("&lt;documents>[n]", "On [n]?", "A " + shown + " Yes"), List.of("&lt;documents>[n]", "On [n]?", "B Yes " + shown));
        assertThat(begun).extracting(Metering.Use::inputTokens).containsExactly(
                calls.stream().map(call -> call.instructions().length() + call.turns().stream().mapToLong(turn -> turn.text().length()).sum())
                        .toArray(Long[]::new));
    }

    /**
     * Point 152: the marks with which a model names its documents do not go out, and the result says which these are. The
     * output check reads the answer without them, so a mark hides nothing from it, whichever pieces it comes in.
     */
    @Test
    void anAnswerIsCheckedWithoutItsMarksAndSaysWhichDocumentsItRestsOn() {
        ModelPort model = (request, output) -> {
            for (String piece : List.of("Open at 10 [do", "c2]. Call 09", "[doc", "1]01 [doc9", "].", " Bye [")) {
                output.text(piece);
            }
            return DONE;
        };
        Gateway gateway = new RoutingGateway(Map.of("m", new RoutingGateway.Model(model, DataClass.PUBLIC, PRICE)), Map.of("chat", route("m")), noting(),
                audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        List<Document> documents = List.of(new Document("a", "b", DataClass.PUBLIC), new Document("c", "d", DataClass.PUBLIC));
        List<String> pieces = new ArrayList<>();

        Result result = gateway.answer(new Request("chat", List.of(new Turn(Role.USER, "Hello")), documents, NEVER, DataClass.PUBLIC,
                checked(gateway, "chat", "Hello"), MESSAGE), pieces::add);

        assertThat(events.stream().filter(event -> event.startsWith("output chat ")).map(event -> event.substring("output chat ".length())))
                .containsExactly("Open at 10", ". Call 09", "01", ".", " Bye", " [");
        assertThat(String.join("", pieces)).isEqualTo("OPEN AT 10. CALL 0901. BYE [");
        assertThat(result).isInstanceOfSatisfying(Completed.class, done -> assertThat(done.cited()).containsExactly(
                new Gateway.Cited(1, "c", null), new Gateway.Cited(0, "a", null)));
    }

    /**
     * Point 188: the result names each source as whoever gets the answer may see it, whichever model of the route answers. The
     * titles are masked, and an address with personal data is left out, also one that hides it in its encoding. The address of
     * a public document is as the host gave it. No model is shown any address.
     */
    @Test
    void theSourcesAreMaskedLikeTheAnswer() {
        ModelPort citing = (request, output) -> {
            calls.add(request);
            output.text("Yes [doc4][doc1][doc2][doc3][doc5].");
            return DONE;
        };
        Gateway gateway = new RoutingGateway(Map.of("first", model("first", new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "No", 0,
                        new ModelPort.Usage(0, 0))), "second", new RoutingGateway.Model(citing, DataClass.INTERNAL, PRICE)),
                Map.of("chat", route("first", "second")), masking(DataClass.PUBLIC), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        List<Document> documents = List.of(new Document("Desk 0901", "a", "https://shop.example/0901", DataClass.INTERNAL),
                new Document("Hours", "b", "https://shop.example/%30%39%301+a", DataClass.INTERNAL),
                new Document("Parking", "c", "https://shop.example/parking", DataClass.INTERNAL),
                new Document("Contact", "d", "https://shop.example/0901", DataClass.PUBLIC),
                new Document("Nowhere", "e", "https://shop.example/%zz", DataClass.INTERNAL));

        Result result = answer(gateway, new Request("chat", List.of(new Turn(Role.USER, "Hello")), documents, NEVER, DataClass.INTERNAL,
                checked(gateway, "chat", "Hello"), MESSAGE));

        assertThat(result).isInstanceOfSatisfying(Completed.class, done -> assertThat(done.cited()).containsExactly(
                new Gateway.Cited(3, "Contact", "https://shop.example/0901"), new Gateway.Cited(0, "Desk [n]", null),
                new Gateway.Cited(1, "Hours", null), new Gateway.Cited(2, "Parking", "https://shop.example/parking"),
                new Gateway.Cited(4, "Nowhere", "https://shop.example/%zz")));
        assertThat(calls.getLast().turns()).noneMatch(turn -> turn.text().contains("https"));
    }

    /** Blueprint 7.3: no model gets a document of a higher class than the call says, and every document says its class. */
    @Test
    void aCallBelowTheClassOfADocumentReachesNoModel() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), PASSING, audit, metering, budgets,
                telemetry, TENANT_CALLS, OUTSIDE);
        Checked checked = checked(gateway, "chat", "Hello");
        List<Turn> turns = List.of(new Turn(Role.USER, "Hello"));
        List<Document> documents = List.of(new Document("a", "b", DataClass.PUBLIC), new Document("c", "d", DataClass.INTERNAL));

        assertThatThrownBy(() -> answer(gateway, new Request("chat", turns, documents, NEVER, DataClass.PUBLIC, checked, MESSAGE)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A document is of a higher class than the call, public; the caller raises the call first (blueprint 7.3)");
        for (List<Document> wrong : Arrays.asList(null, Collections.singletonList((Document) null),
                List.of(new Document(null, "b", DataClass.PUBLIC)), List.of(new Document("a", null, DataClass.PUBLIC)),
                List.of(new Document("a", "b", null)))) {
            assertThatThrownBy(() -> answer(gateway, new Request("chat", turns, wrong, NEVER, DataClass.PUBLIC, checked, MESSAGE)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("A request's documents each have a title, a text and a data class");
        }
        assertThat(calls).isEmpty();
        assertThat(answer(gateway, new Request("chat", turns, documents, NEVER, DataClass.INTERNAL, checked, MESSAGE)))
                .isInstanceOf(Completed.class);
    }

    /**
     * M3-4-2: the receipt carries the class its check found, and a call below it reaches no model: the caller raises its
     * call first. One at that class or above is answered, masked.
     */
    @Test
    void aCallBelowTheClassItsCheckFoundReachesNoModel() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), masking(DataClass.PERSONAL), audit, metering, budgets, telemetry, TENANT_CALLS,
                OUTSIDE);
        Checked checked = checked(gateway, "chat", "My number is 0901");
        List<Turn> turns = List.of(new Turn(Role.USER, "My number is 0901"));

        assertThat(checked.dataClass()).isEqualTo(DataClass.PERSONAL);
        for (DataClass below : List.of(DataClass.PUBLIC, DataClass.INTERNAL)) {
            assertThatThrownBy(() -> answer(gateway, new Request("chat", turns, NEVER, below, checked, MESSAGE)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("The question holds personal data, so a call of " + below.wireName()
                            + " is too low for it; the caller raises the call first (M3-4-2)");
        }
        assertThat(calls).isEmpty();
        assertThat(answer(gateway, new Request("chat", turns, NEVER, DataClass.PERSONAL, checked, MESSAGE))).isInstanceOf(Completed.class);
        assertThat(answer(gateway, new Request("chat", turns, NEVER, DataClass.SENSITIVE, checked, MESSAGE))).isInstanceOf(Completed.class);
        assertThat(calls).extracting(call -> call.turns().getLast().text()).containsExactly("My number is [n]", "My number is [n]");
    }

    /** A receipt carries the class its check found: public for a text without personal data. */
    @Test
    void aReceiptCarriesTheClassItsCheckFound() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(checked(gateway, "chat", "Hello").dataClass()).isEqualTo(DataClass.PUBLIC);
    }

    /** M3-4-3: each answer's output check gets the task, the route's check mode and the prompt of the model that answers. */
    @Test
    void theOutputCheckGetsTheRoutesModeAndTheModelsPrompt() {
        List<String> opened = new CopyOnWriteArrayList<>();
        Checks recording = outputs((task, mode, instructions) -> {
            opened.add(task + " " + mode + " " + instructions);
            return AS_IT_IS;
        });
        Map<String, Prompt> prompts = Map.of("first", new Prompt("chat/first/v2", "First family."),
                "second", new Prompt("chat/second/v1", "Second family."));
        Gateway gateway = new RoutingGateway(Map.of("first", model("first", DONE), "second", model("second", DONE)),
                Map.of("chat", new Route(List.of("first", "second"), MINUTE, CheckMode.FULL, prompts),
                        "embed", new Route(List.of("second"), MINUTE, CheckMode.INPUT, Map.of("second", prompts.get("second")))),
                recording, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(gateway, ask(gateway, "chat", "Hello"));
        answer(gateway, ask(gateway, "embed", "Hello"));

        assertThat(opened).containsExactly("chat FULL First family.", "embed INPUT Second family.");
    }

    /**
     * M3-4-3: the caller gets what the check lets out, when it lets it out, and nothing for an empty release; what is
     * still held goes out once the model has completed.
     */
    @Test
    void whatTheCheckHoldsGoesOutWhenTheModelCompletes() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a", "b", "c")), Map.of("chat", route("m")),
                outputs((task, mode, instructions) -> holding(new StringBuilder())), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        Result result = answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(events).containsExactly("model m", "caller abc");
        assertThat(result).isEqualTo(new Completed(new Usage(5, 2)));
    }

    /**
     * M3-4-3: a stop ends the answer as blocked: the model is told to stop as by a cancel, the caller keeps only what went
     * out before, and the log names the rule and never the text.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aStopTellsTheModelToStopAndEndsTheAnswerBlocked(CapturedOutput log) {
        List<String> checked = new CopyOnWriteArrayList<>();
        Gateway gateway = new RoutingGateway(Map.of("m", new RoutingGateway.Model(listening("a", "secret b", "c"), DataClass.SENSITIVE, PRICE)),
                Map.of("chat", route("m")), outputs((task, mode, instructions) -> stoppingAt("secret", checked)), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        Result result = answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(result).isEqualTo(new Gateway.OutputBlocked("test_rule", new Usage(5, 2)));
        assertThat(events).containsExactly("caller a", "model stopped");
        assertThat(checked).containsExactly("a", "secret b");
        assertThat(log).contains("The output check stopped the answer of the model m to the task chat by the rule test_rule")
                .doesNotContain("secret b");
    }

    /**
     * M3-4-3: a model that goes on after the stop is not heard: its pieces reach neither the check nor the caller, and a
     * completion after the stop still ends the answer blocked, with the model's usage, and nothing held goes out.
     */
    @Test
    void aModelThatGoesOnAfterTheStopIsNotHeard() {
        List<String> checked = new CopyOnWriteArrayList<>();
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a", "secret b", "c", "d")), Map.of("chat", route("m")),
                outputs((task, mode, instructions) -> stoppingAt("secret", checked)), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        Result result = answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(result).isEqualTo(new Gateway.OutputBlocked("test_rule", new Usage(5, 2)));
        assertThat(checked).containsExactly("a", "secret b");
        assertThat(events).containsExactly("model m", "caller a");
    }

    /** M3-4-3: what the check holds when the model fails or is cancelled never goes out, and the result is the model's. */
    @Test
    void whatIsHeldWhenTheModelFailsOrIsCancelledNeverGoesOut() {
        Gateway gateway = new RoutingGateway(Map.of(
                        "breaks", model("breaks", new ModelPort.Failed(ModelPort.Failed.Kind.TIMED_OUT, "the model's own words", 2, new ModelPort.Usage(4, 6)), "a", "b"),
                        "stops", model("stops", new ModelPort.Cancelled(new ModelPort.Usage(4, 1)), "a")),
                Map.of("break", route("breaks"), "stop", route("stops")),
                outputs((task, mode, instructions) -> holding(new StringBuilder())), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "break", "Hello"))).isEqualTo(new Failed(2, new Usage(4, 6)));
        assertThat(answer(gateway, ask(gateway, "stop", "Hello"))).isEqualTo(new Cancelled(new Usage(4, 1)));
        assertThat(events).containsExactly("model breaks", "model stops");
    }

    /**
     * Point 106: what the check held until the end of a completed answer goes out as its last piece once the use is
     * metered, so that a writer which waits for that piece, as a stopping instance's may, holds up no metering.
     */
    @Test
    void theHeldEndOfACompletedAnswerGoesOutAsItsLastPieceOnceTheUseIsMetered() {
        Metering noting = estimate -> use -> {
            events.add("metered " + use.inputTokens() + " " + use.outputTokens());
            metered.add(use);
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a", "b")), Map.of("chat", route("m")),
                outputs((task, mode, instructions) -> holding(new StringBuilder())), audit, noting, budgets, telemetry,
                TENANT_CALLS, OUTSIDE);

        Result result = gateway.answer(ask(gateway, "chat", "Hello"), new Gateway.Output() {
            @Override
            public void text(String piece) {
                events.add("caller " + piece);
            }

            @Override
            public void lastText(String piece) {
                events.add("last " + piece);
            }
        });

        assertThat(result).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(events).containsExactly("model m", "metered 5 2", "last ab");
    }

    /** Point 106: the call's time in the metrics is the model's, not the metering's that follows it. */
    @Test
    void theCallsTimeIsTheModelsNotTheMeteringsAfterIt() {
        Metering slow = estimate -> use -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            metered.add(use);
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), PASSING, audit,
                slow, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(metered).hasSize(1);
        assertThat(telemetry.counted).singleElement()
                .satisfies(call -> assertThat(call.duration()).isLessThan(Duration.ofMillis(300)));
    }

    /**
     * Point 106: a check that throws at the end, once the model completed, leaves what the model used metered, once, since
     * the metering comes first; the call throws as before.
     */
    @Test
    void aCheckThatThrowsAtTheEndLeavesTheUseMeteredOnce() {
        Checks.Output throwsAtTheEnd = new Checks.Output() {
            @Override
            public Checks.Verdict piece(String piece) {
                return new Checks.Release("");
            }

            @Override
            public Checks.Verdict end() {
                throw new IllegalStateException("the check broke");
            }
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")),
                outputs((task, mode, instructions) -> throwsAtTheEnd), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Request hello = ask(gateway, "chat", "Hello");

        assertThatThrownBy(() -> answer(gateway, hello)).isInstanceOf(IllegalStateException.class).hasMessage("the check broke");
        assertThat(metered).singleElement().satisfies(use -> {
            assertThat(use.inputTokens()).isEqualTo(5);
            assertThat(use.outputTokens()).isEqualTo(2);
        });
    }

    /** Point 106: so does a call whose check throws at the end: it counts as failed, in the model's time alone. */
    @Test
    void aCheckThatThrowsAtTheEndCountsInTheModelsTimeToo() {
        Checks.Output throwsAtTheEnd = new Checks.Output() {
            @Override
            public Checks.Verdict piece(String piece) {
                return new Checks.Release("");
            }

            @Override
            public Checks.Verdict end() {
                throw new IllegalStateException("the check broke");
            }
        };
        Metering slow = estimate -> use -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            metered.add(use);
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")),
                outputs((task, mode, instructions) -> throwsAtTheEnd), audit, slow, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Request hello = ask(gateway, "chat", "Hello");

        assertThatThrownBy(() -> answer(gateway, hello)).isInstanceOf(IllegalStateException.class);
        assertThat(metered).hasSize(1);
        assertThat(telemetry.counted).singleElement().satisfies(call -> {
            assertThat(call.ending()).isEqualTo("failed");
            assertThat(call.duration()).isLessThan(Duration.ofMillis(300));
        });
    }

    /** M3-4-3: a check that stops the answer at its end, once the model completed, ends it blocked with the usage. */
    @Test
    void aStopAtTheEndEndsTheAnswerBlocked() {
        Checks.Output stopsAtTheEnd = new Checks.Output() {
            @Override
            public Checks.Verdict piece(String piece) {
                return new Checks.Release("");
            }

            @Override
            public Checks.Verdict end() {
                return new Checks.Stop("test_rule");
            }
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")),
                outputs((task, mode, instructions) -> stopsAtTheEnd), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Gateway.OutputBlocked("test_rule", new Usage(5, 2)));
        assertThat(events).containsExactly("model m");
    }

    /**
     * A-14: from inside a transaction nothing is checked, chosen or called. Even a task without a route gets this answer,
     * which shows that the gateway asks before anything else.
     */
    @Test
    void aCallFromInsideATransactionIsRefusedBeforeAnything() {
        AtomicBoolean inside = new AtomicBoolean();
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), noting(), audit, metering, budgets, telemetry, TENANT_CALLS, inside::get);
        Request request = ask(gateway, "chat", "Hello");
        Request unrouted = new Request("translate", request.turns(), NEVER, DataClass.PUBLIC, request.question(), MESSAGE);
        events.clear();
        budgetsAsked.clear();
        inside.set(true);

        assertThatThrownBy(() -> answer(gateway, request))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("No model is called inside a database transaction (A-14), so end it first");
        assertThatThrownBy(() -> answer(gateway, unrouted)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> gateway.checkInput(CALLER, "chat", "Hello"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("No text is checked inside a database transaction (A-14), so end it first");
        assertThatThrownBy(() -> gateway.checkInput(CALLER, "translate", "Hello")).isInstanceOf(IllegalStateException.class);
        assertThat(events).isEmpty();
        assertThat(budgetsAsked).isEmpty();
        assertThat(calls).isEmpty();
        assertThat(audited).isEmpty();
    }

    /** One gateway serves threads in and out of transactions, so it asks on every call and every check. */
    @Test
    void itAsksAboutTheTransactionOnEveryCall() {
        AtomicBoolean inside = new AtomicBoolean();
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, inside::get);
        Request request = ask(gateway, "chat", "Hello");

        Result before = answer(gateway, request);
        inside.set(true);
        assertThatThrownBy(() -> answer(gateway, request)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> gateway.checkInput(CALLER, "chat", "Hello")).isInstanceOf(IllegalStateException.class);
        inside.set(false);
        Result after = answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(before).isInstanceOf(Completed.class);
        assertThat(after).isInstanceOf(Completed.class);
        assertThat(events).containsExactly("model m", "model m");
    }

    /**
     * A-14, A-15, blueprint 9.4 and T-4: a gateway needs to know about transactions, and it calls no model without the
     * trust layer's checks or its audit, without metering (M3-6-1), without budgets (M3-6-2) or without tracing (M3-7-3-2);
     * nor without knowing how long to wait before a retry (M3-12-2).
     */
    @Test
    void aGatewayCannotBeBuiltWithoutTheTransactionCheckTheChecksOrTheAudit() {
        Map<String, RoutingGateway.Model> models = Map.of("m", model("m", DONE));
        Map<String, Route> routes = Map.of("chat", route("m"));

        assertThatThrownBy(() -> new RoutingGateway(models, routes, PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new RoutingGateway(models, routes, null, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE)).isInstanceOf(NullPointerException.class)
                .hasMessage("A gateway calls no model without the trust layer's checks (A-15)");
        assertThatThrownBy(() -> new RoutingGateway(models, routes, PASSING, null, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE)).isInstanceOf(NullPointerException.class)
                .hasMessage("A gateway calls no model without the trust layer's audit (blueprint 9.4)");
        assertThatThrownBy(() -> new RoutingGateway(models, routes, PASSING, audit, null, budgets, telemetry, TENANT_CALLS, OUTSIDE)).isInstanceOf(NullPointerException.class)
                .hasMessage("A gateway calls no model without metering (M3-6-1)");
        assertThatThrownBy(() -> new RoutingGateway(models, routes, PASSING, audit, metering, null, telemetry, TENANT_CALLS, OUTSIDE)).isInstanceOf(NullPointerException.class)
                .hasMessage("A gateway calls no model without budgets (M3-6-2, T-4)");
        assertThatThrownBy(() -> new RoutingGateway(models, routes, PASSING, audit, metering, budgets, null, TENANT_CALLS, OUTSIDE)).isInstanceOf(NullPointerException.class)
                .hasMessage("A gateway calls no model without a span for the call (M3-7-3-2)");
        assertThatThrownBy(() -> new RoutingGateway(null, models, routes, PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE))
                .isInstanceOf(NullPointerException.class).hasMessage("A gateway needs to know how long to wait before a retry (M3-12-2)");
        assertThatThrownBy(() -> new RoutingGateway(NO_WAIT, null, models, routes, PASSING, audit, metering, budgets, telemetry, TENANT_CALLS,
                OUTSIDE)).isInstanceOf(NullPointerException.class).hasMessage("A gateway's breakers need a clock (M3-12-3)");
    }

    @Test
    void aRouteToAModelTheGatewayWasNotGivenStopsIt() {
        Map<String, RoutingGateway.Model> models = Map.of("m", model("m", DONE));

        assertThatThrownBy(() -> new RoutingGateway(models, Map.of("chat", route("m", "missing")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The route of chat names the model missing, which the gateway was not given");
    }

    @Test
    void aRouteNeedsAModelAndATimeAboveZero() {
        List<Runnable> wrong = List.of(
                () -> new Route(List.of(), MINUTE, CheckMode.SENTENCE, prompts(List.of())),
                () -> new Route(null, MINUTE, CheckMode.SENTENCE, prompts(null)),
                () -> new Route(Arrays.asList("m", null), MINUTE, CheckMode.SENTENCE, prompts(Arrays.asList("m", null))),
                () -> new Route(List.of("m"), Duration.ZERO, CheckMode.SENTENCE, prompts(List.of("m"))),
                () -> new Route(List.of("m"), Duration.ofSeconds(-1), CheckMode.SENTENCE, prompts(List.of("m"))),
                () -> new Route(List.of("m"), null, CheckMode.SENTENCE, prompts(List.of("m"))));

        for (Runnable route : wrong) {
            assertThatThrownBy(route::run).isInstanceOf(IllegalArgumentException.class);
        }
    }

    /** M3-2: the model that answers gets the prompt its route gives that model, not another model's. */
    @Test
    void theModelGetsItsOwnPromptOfTheRoute() {
        Map<String, Prompt> prompts = Map.of("first", new Prompt("chat/first/v2", "First family."),
                "second", new Prompt("chat/second/v1", "Second family."));
        Gateway gateway = new RoutingGateway(Map.of("first", model("first", DONE), "second", model("second", DONE)),
                Map.of("chat", new Route(List.of("first", "second"), MINUTE, CheckMode.SENTENCE, prompts)), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(gateway, ask(gateway, "chat", "Hi"));

        assertThat(calls).singleElement().extracting(ModelPort.Request::instructions).isEqualTo("First family.");
    }

    /** M3-2: a route has one prompt for each of its models and no other, so no model is called without one. */
    @Test
    void aRouteNeedsAPromptForEachModelAndNoOther() {
        Map<String, Prompt> withNull = new HashMap<>();
        withNull.put("m", null);
        List<Runnable> wrong = List.of(
                () -> new Route(List.of("m"), MINUTE, CheckMode.SENTENCE, null),
                () -> new Route(List.of("m"), MINUTE, CheckMode.SENTENCE, Map.of()),
                () -> new Route(List.of("m"), MINUTE, CheckMode.SENTENCE, Map.of("m", PROMPT, "other", PROMPT)),
                () -> new Route(List.of("m", "n"), MINUTE, CheckMode.SENTENCE, Map.of("m", PROMPT)),
                () -> new Route(List.of("m"), MINUTE, CheckMode.SENTENCE, withNull));

        for (Runnable route : wrong) {
            assertThatThrownBy(route::run).isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith("A route needs a prompt");
        }
    }

    /**
     * Point 53-7-1: a route may name models that an application which brings its own key may choose, each once, whether the
     * platform answers with them too or not, and each with its prompt. Without any there is nothing to choose.
     */
    @Test
    void aRouteMayNameModelsToChooseFromEachWithItsPrompt() {
        Route route = new Route(List.of("m", "n"), List.of("n", "own"), MINUTE, Duration.ofSeconds(10), CheckMode.SENTENCE,
                prompts(List.of("m", "n", "own")));

        assertThat(route.models()).containsExactly("m", "n");
        assertThat(route.choices()).containsExactly("n", "own");
        assertThat(new Route(List.of("m"), MINUTE, CheckMode.SENTENCE, prompts(List.of("m"))).choices()).isEmpty();
        assertThat(new Route(List.of("m"), MINUTE, Duration.ofSeconds(1), CheckMode.SENTENCE, prompts(List.of("m"))).choices()).isEmpty();
        assertThatThrownBy(() -> new Route(List.of("m"), List.of("n", "n"), MINUTE, Duration.ofSeconds(10), CheckMode.SENTENCE,
                prompts(List.of("m", "n")))).hasMessage("A route names each model to choose from once, not [n, n]");
        assertThatThrownBy(() -> new Route(List.of("m"), null, MINUTE, Duration.ofSeconds(10), CheckMode.SENTENCE, prompts(List.of("m"))))
                .hasMessage("A route names each model to choose from once, not null");
        assertThatThrownBy(() -> new Route(List.of("m"), Arrays.asList("n", null), MINUTE, Duration.ofSeconds(10), CheckMode.SENTENCE,
                prompts(List.of("m", "n")))).hasMessage("A route names each model to choose from once, not [n, null]");
        assertThatThrownBy(() -> new Route(List.of("m"), List.of("n"), MINUTE, Duration.ofSeconds(10), CheckMode.SENTENCE, prompts(List.of("m"))))
                .hasMessageStartingWith("A route needs a prompt for each of its models [m, n] and no other");
    }

    /** M3-2: a route keeps its own copy, so changing the map it was given changes nothing. */
    @Test
    void aRouteKeepsItsOwnPrompts() {
        Map<String, Prompt> given = new HashMap<>(Map.of("m", PROMPT));
        Route route = new Route(List.of("m"), MINUTE, CheckMode.SENTENCE, given);
        given.put("m", new Prompt("chat/test/v2", "Changed."));

        assertThat(route.prompts()).containsExactly(Map.entry("m", PROMPT));
    }

    /** M3-2: a prompt is named task/family/vN and has a text. */
    @Test
    void aPromptHasAVersionedNameAndAText() {
        assertThat(new Prompt("customer_chat/fake/v12", "Answer.").id()).isEqualTo("customer_chat/fake/v12");
        for (String id : new String[] {null, "customer_chat/fake", "customer_chat/fake/v0", "customer_chat/fake/1",
                "Customer/fake/v1", "customer_chat/Fake/v1", "customer_chat/fake/v1/x", "customer_chat/fake/v12345"}) {
            assertThatThrownBy(() -> new Prompt(id, "Answer.")).hasMessage(
                    "A prompt is named task/family/vN, such as customer_chat/fake/v1, not " + id);
        }
        assertThatThrownBy(() -> new Prompt("customer_chat/fake/v1", " \n")).hasMessage("The prompt customer_chat/fake/v1 has no text");
        assertThatThrownBy(() -> new Prompt("customer_chat/fake/v1", null)).hasMessage("The prompt customer_chat/fake/v1 has no text");
    }

    /** A task cannot reach a model unchecked by leaving its checks out (A-15, M3-1). */
    @Test
    void aRouteNeedsItsChecks() {
        assertThatThrownBy(() -> new Route(List.of("m"), MINUTE, null, prompts(List.of("m"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A route needs its checks: sentence, full or input");
    }

    @Test
    void theTablesItWasGivenCannotChangeIt() {
        Map<String, RoutingGateway.Model> models = new HashMap<>(Map.of("m", model("m", DONE)));
        Map<String, Route> routes = new HashMap<>(Map.of("chat", route("m")));
        List<String> preference = new ArrayList<>(List.of("m"));
        Route route = new Route(preference, MINUTE, CheckMode.SENTENCE, prompts(preference));
        Gateway gateway = new RoutingGateway(models, routes, PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Gateway second = new RoutingGateway(models, Map.of("chat", route), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        models.clear();
        routes.clear();
        preference.set(0, "missing");

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isInstanceOf(Completed.class);
        assertThat(answer(second, ask(second, "chat", "Hello"))).isInstanceOf(Completed.class);
    }

    /**
     * M3-5-1: a call has an entry before its model is asked, which the model's call comes after, and one when it ends.
     * Both are for the caller of the question's receipt, with the message the answer is written to, the call's class, the
     * model and its prompt, and no text of what was said.
     */
    @Test
    void aCallIsAuditedBeforeTheModelIsAskedAndWhenItEnds() {
        List<Integer> entriesTheModelFound = new CopyOnWriteArrayList<>();
        Gateway gateway = new RoutingGateway(Map.of("m", new RoutingGateway.Model((request, output) -> {
            entriesTheModelFound.add(audited.size());
            output.text("a");
            return DONE;
        }, DataClass.SENSITIVE, PRICE)), Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Gateway.Caller other = new Gateway.Caller("ten_b", "app_b", "eu_b", "conv_b");
        Request request = new Request("chat", List.of(new Turn(Role.USER, "Hello there")), NEVER, DataClass.PERSONAL,
                (Checked) gateway.checkInput(other, "chat", "Hello there"), "msg_b");

        assertThat(answer(gateway, request)).isInstanceOf(Completed.class);

        assertThat(entriesTheModelFound).containsExactly(1);
        assertThat(contents).containsExactly(new Audit.Content("Hello there", null), new Audit.Content(null, "a"));
        assertThat(audited).containsExactly(
                new Audit.Entry(null, "ten_b", "app_b", "eu_b", "conv_b", "msg_b", "chat", Audit.Event.MODEL_CALLED,
                        DataClass.PERSONAL, "m", "chat/test/v1", null, null),
                new Audit.Entry(null, "ten_b", "app_b", "eu_b", "conv_b", "msg_b", "chat", Audit.Event.COMPLETED,
                        DataClass.PERSONAL, "m", "chat/test/v1", null, null));
        assertThat(audited.toString()).doesNotContain("Hello there");
    }

    /** M3-5-1: the entry at the end tells how the call ended, and one the output check stopped names the rule. */
    @Test
    void theEntryAtTheEndTellsHowTheCallEnded() {
        Gateway gateway = new RoutingGateway(Map.of(
                        "stops", model("stops", new ModelPort.Cancelled(new ModelPort.Usage(4, 1))),
                        "breaks", model("breaks", new ModelPort.Failed(ModelPort.Failed.Kind.TIMED_OUT, "the model's own words", 2, new ModelPort.Usage(4, 6))),
                        "leaks", model("leaks", DONE, "a secret")),
                Map.of("stop", route("stops"), "break", route("breaks"), "leak", route("leaks")),
                outputs((task, mode, instructions) -> stoppingAt("secret", new ArrayList<>())), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(gateway, ask(gateway, "stop", "Hello"));
        answer(gateway, ask(gateway, "break", "Hello"));
        answer(gateway, ask(gateway, "leak", "Hello"));

        assertThat(audited).extracting(entry -> entry.task() + " " + entry.event() + " " + entry.model() + " " + entry.rule())
                .containsExactly("stop MODEL_CALLED stops null", "stop CANCELLED stops null",
                        "break MODEL_CALLED breaks null", "break FAILED breaks null",
                        "leak MODEL_CALLED leaks null", "leak OUTPUT_BLOCKED leaks test_rule");
        assertThat(audited.toString()).doesNotContain("the model's own words", "a secret");
        assertThat(contents).extracting(Audit.Content::question).containsExactly("Hello", null, "Hello", null, "Hello", null);
        assertThat(contents).extracting(Audit.Content::answer).containsExactly(null, "", null, "", null, "");
    }

    /**
     * M3-5-1: a text the input check blocks is audited by its rule, for its caller and task, with no message, class, model
     * or prompt, since nothing was stored or sent. A text that passes has no entry of its own, as the entry before its
     * call tells of it; its receipt keeps the caller, whom the answers to it are for.
     */
    @Test
    void aBlockedTextIsAuditedAndOneThatPassesIsNot() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), blocking("secret"), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(((Checked) gateway.checkInput(CALLER, "chat", "Hello")).caller()).isEqualTo(CALLER);
        assertThat(audited).isEmpty();
        assertThat(gateway.checkInput(CALLER, "chat", "the secret words")).isEqualTo(new Blocked("test_rule"));

        assertThat(audited).containsExactly(new Audit.Entry(
                null, "ten_a", "app_a", "eu_a", "conv_a", null, "chat", Audit.Event.INPUT_BLOCKED, null, null, null, "test_rule", null));
        assertThat(contents).containsExactly(Audit.Content.NONE);
        assertThat(calls).isEmpty();
    }

    /**
     * M3-5-3: the entry before a call is given the question as it was checked, not as the model is shown it, masked, and
     * the one at its end what the caller got of the answer, as the output check let it out: the texts the conversation
     * keeps, so that the HMAC a sensitive entry keeps of them can be checked against it. A blocked answer's is what went
     * out before the stop, and a held one's is what the end let out.
     */
    @Test
    void theAuditIsGivenTheQuestionAsCheckedAndTheAnswerAsTheCallerGotIt() {
        Gateway masked = new RoutingGateway(Map.of("m", model("m", DONE, "Call ", "0901")), Map.of("chat", route("m")),
                masking(DataClass.PERSONAL), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Gateway stopping = new RoutingGateway(Map.of("m", new RoutingGateway.Model(listening("Fine. ", "secret b ", "c"),
                DataClass.SENSITIVE, PRICE)), Map.of("chat", route("m")), outputs((task, mode, instructions) -> stoppingAt("secret",
                new ArrayList<>())), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Gateway held = new RoutingGateway(Map.of("m", model("m", DONE, "a", "b")), Map.of("chat", route("m")),
                outputs((task, mode, instructions) -> holding(new StringBuilder())), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(masked, new Request("chat", List.of(new Turn(Role.USER, "My number is 0901")), NEVER, DataClass.PERSONAL,
                (Checked) masked.checkInput(CALLER, "chat", "My number is 0901"), MESSAGE))).isInstanceOf(Completed.class);
        assertThat(answer(stopping, ask(stopping, "chat", "Tell me"))).isInstanceOf(Gateway.OutputBlocked.class);
        assertThat(answer(held, ask(held, "chat", "Whole"))).isInstanceOf(Completed.class);

        assertThat(contents).containsExactly(new Audit.Content("My number is 0901", null), new Audit.Content(null, "Call 0901"),
                new Audit.Content("Tell me", null), new Audit.Content(null, "Fine. "),
                new Audit.Content("Whole", null), new Audit.Content(null, "ab"));
        assertThat(calls.getFirst().turns().getLast().text()).isEqualTo("My number is [n]");
    }

    /**
     * M3-5-3: what a call was about never goes to the log, not even when its entry cannot be added and the log keeps the
     * entry instead; a content's own text shows its lengths alone.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void whatACallWasAboutNeverGoesToTheLog(CapturedOutput log) {
        Audit endsOutOfReach = (entry, content) -> {
            if (entry.event() != Audit.Event.MODEL_CALLED) {
                throw new IllegalStateException("The test's audit is out of reach for " + content);
            }
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "Tell no one. ")), Map.of("chat", route("m")), PASSING,
                endsOutOfReach, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "My secret question"))).isInstanceOf(Completed.class);

        assertThat(errorLines(log)).singleElement().asString().startsWith("The audit could not add Entry[");
        assertThat(log).contains("The test's audit is out of reach for Content[question none, answer 13 characters]")
                .doesNotContain("Tell no one", "My secret question");
        assertThat(new Audit.Content("secret words", "more")).hasToString("Content[question 12 characters, answer 4 characters]");
    }

    /** M3-5-1: the input check needs the caller the audit names, and a caller names all four of its IDs. */
    @Test
    void theInputCheckNeedsItsCaller() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThatThrownBy(() -> gateway.checkInput(null, "chat", "Hello"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("The input check needs the caller, whom the audit names");
        assertThat(events).isEmpty();
        for (Runnable incomplete : List.<Runnable>of(() -> new Gateway.Caller(null, "app_a", "eu_a", "conv_a"),
                () -> new Gateway.Caller("ten_a", null, "eu_a", "conv_a"), () -> new Gateway.Caller("ten_a", "app_a", null, "conv_a"),
                () -> new Gateway.Caller("ten_a", "app_a", "eu_a", null))) {
            assertThatThrownBy(incomplete::run).isInstanceOf(IllegalArgumentException.class).hasMessage(
                    "A caller of the gateway names its tenant, application, end user and conversation, for the audit");
        }
    }

    /** M3-5-1: a request names the message its answer is written to, or it is a mistake: no entry, and no model. */
    @Test
    void aRequestWithoutItsMessageIsAMistake() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Request request = ask(gateway, "chat", "Hello");

        assertThatThrownBy(() -> answer(gateway, new Request("chat", request.turns(), NEVER, DataClass.PUBLIC, request.question(), null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A request names the message its answer is written to, for the audit");
        assertThat(audited).isEmpty();
        assertThat(calls).isEmpty();
    }

    /**
     * M3-5-1: when the entry before a call cannot be added, the call fails before its model is asked, so no model call
     * goes without its entry.
     */
    @Test
    void noModelIsAskedWithoutItsEntry() {
        Audit outOfReach = (entry, content) -> {
            throw new IllegalStateException("The test's audit is out of reach");
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), PASSING, outOfReach, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Request request = ask(gateway, "chat", "Hello");

        assertThatThrownBy(() -> answer(gateway, request))
                .isInstanceOf(IllegalStateException.class).hasMessage("The test's audit is out of reach");
        assertThat(calls).isEmpty();
        assertThat(events).isEmpty();
    }

    /**
     * M3-5-1: an entry that tells what happened already, a blocked text or the end of a call, changes nothing of what
     * happened when it cannot be added: an error in the log keeps it, with all of its fields, and the result stands.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anEntryOfWhatHappenedThatCannotBeAddedGoesToTheLog(CapturedOutput log) {
        Audit firstOnly = (entry, content) -> {
            if (entry.event() != Audit.Event.MODEL_CALLED) {
                throw new IllegalStateException("The test's audit is out of reach");
            }
            audited.add(entry);
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), blocking("secret"),
                firstOnly, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(gateway.checkInput(CALLER, "chat", "the secret words")).isEqualTo(new Blocked("test_rule"));
        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(events).containsExactly("model m", "caller a");
        assertThat(audited).extracting(Audit.Entry::event).containsExactly(Audit.Event.MODEL_CALLED);
        assertThat(errorLines(log)).containsExactly(
                "The audit could not add Entry[requestId=null, tenantId=ten_a, applicationId=app_a, endUserId=eu_a,"
                        + " conversationId=conv_a, messageId=null, task=chat, event=INPUT_BLOCKED, dataClass=null, model=null,"
                        + " prompt=null, rule=test_rule, modelKeyId=null], so this line keeps it",
                "The audit could not add Entry[requestId=null, tenantId=ten_a, applicationId=app_a, endUserId=eu_a,"
                        + " conversationId=conv_a, messageId=msg_a, task=chat, event=COMPLETED, dataClass=PUBLIC, model=m,"
                        + " prompt=chat/test/v1, rule=null, modelKeyId=null], so this line keeps it");
        assertThat(log).contains("The test's audit is out of reach").doesNotContain("the secret words");
    }

    /** M3-5-1: a call that goes wrong on its way, such as one whose output throws, keeps its first entry alone, as a crash does. */
    @Test
    void aCallThatGoesWrongOnItsWayKeepsItsFirstEntryAlone() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Request request = ask(gateway, "chat", "Hello");

        assertThatThrownBy(() -> gateway.answer(request, piece -> {
            throw new IllegalStateException("The caller went wrong");
        })).hasMessage("The caller went wrong");
        assertThat(audited).extracting(Audit.Entry::event).containsExactly(Audit.Event.MODEL_CALLED);
    }

    /**
     * M3-5-1: each entry carries the request ID of the calling thread's log context, the one its request's log lines carry,
     * and none outside a request.
     */
    @Test
    void theEntriesCarryTheRequestIdOfTheLogContext() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), blocking("secret"), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        MDC.put(LogContext.REQUEST_ID, "req_1");
        try {
            gateway.checkInput(CALLER, "chat", "the secret words");
            answer(gateway, ask(gateway, "chat", "Hello"));
        } finally {
            MDC.remove(LogContext.REQUEST_ID);
        }
        answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(audited).extracting(Audit.Entry::requestId).containsExactly("req_1", "req_1", "req_1", null, null);
    }

    /**
     * M3-6-1: each call is metered once at its end, however it ended, since the model was paid for it: the tokens it
     * reports and what they cost by the model's price, exactly, for the caller of the question's receipt, the message and
     * the request of the log context. The platform pays for each, as each goes with the platform's key (point 53-5-3-1).
     */
    @Test
    void eachCallIsMeteredAtItsEndHoweverItEnded() {
        Gateway gateway = new RoutingGateway(Map.of(
                        "done", model("done", new ModelPort.Completed(new ModelPort.Usage(1234, 567)), "a"),
                        "stops", model("stops", new ModelPort.Cancelled(new ModelPort.Usage(4, 1))),
                        "breaks", model("breaks", new ModelPort.Failed(ModelPort.Failed.Kind.TIMED_OUT, "the model's own words", 2, new ModelPort.Usage(4, 6))),
                        "leaks", model("leaks", DONE, "a secret")),
                Map.of("done", route("done"), "stop", route("stops"), "break", route("breaks"), "leak", route("leaks")),
                outputs((task, mode, instructions) -> stoppingAt("secret", new ArrayList<>())), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        MDC.put(LogContext.REQUEST_ID, "req_9");
        try {
            answer(gateway, ask(gateway, "done", "Hello"));
            answer(gateway, ask(gateway, "stop", "Hello"));
        } finally {
            MDC.remove(LogContext.REQUEST_ID);
        }
        answer(gateway, ask(gateway, "break", "Hello"));
        answer(gateway, ask(gateway, "leak", "Hello"));

        assertThat(metered).containsExactly(
                new Metering.Use("req_9", "ten_a", "app_a", MESSAGE, "done", "done", 1234, 567, new BigDecimal("0.012207"),
                        Metering.Payer.PLATFORM),
                new Metering.Use("req_9", "ten_a", "app_a", MESSAGE, "stop", "stops", 4, 1, new BigDecimal("0.000027"),
                        Metering.Payer.PLATFORM),
                new Metering.Use(null, "ten_a", "app_a", MESSAGE, "break", "breaks", 4, 6, new BigDecimal("0.000102"),
                        Metering.Payer.PLATFORM),
                new Metering.Use(null, "ten_a", "app_a", MESSAGE, "leak", "leaks", 5, 2, new BigDecimal("0.000045"),
                        Metering.Payer.PLATFORM));
    }

    /**
     * Point 137: the input that a model's service read from its cache, or wrote to it, costs its own price, while its
     * tokens count as the others do. Before the call nobody knows of either, so the estimate has the plain price.
     */
    @Test
    void theInputThatAServiceCachedIsMeteredAtItsOwnPrice() {
        ModelSpec.Price cached = new ModelSpec.Price(new BigDecimal("3"), new BigDecimal("15"), new BigDecimal("0.3"),
                new BigDecimal("3.75"), null);
        Gateway gateway = new RoutingGateway(Map.of("m", new RoutingGateway.Model(
                        (request, output) -> new ModelPort.Completed(new ModelPort.Usage(12_000, 10, 4000, 7000)), DataClass.SENSITIVE, cached)),
                Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(12_000, 10)));

        assertThat(metered).extracting(Metering.Use::inputTokens, Metering.Use::outputTokens).containsExactly(tuple(12_000L, 10L));
        assertThat(metered.getFirst().cost()).isEqualByComparingTo("0.0306");
        assertThat(begun.getFirst().cost()).as("21 tokens at 3 dollars a million").isEqualByComparingTo("0.000063");
    }

    /**
     * Point 120: a call counts from before its model is asked, with an estimate of its input at the model's price, for
     * whoever pays, so that it counts even if its end is never recorded. Each further call of an answer has one of its own.
     */
    @Test
    void aCallBeginsWithAnEstimateOfItsInputBeforeItsModelIsAsked() {
        Metering noting = estimate -> {
            events.add("begun " + estimate.model());
            return metering.begin(estimate);
        };
        Gateway gateway = new RoutingGateway(Map.of(
                        "first", model("first", new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "no", 0, new ModelPort.Usage(0, 0))),
                        "second", model("second", DONE)),
                Map.of("chat", route("first", "second")), PASSING, audit, noting, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(events).containsExactly("begun first", "model first", "begun second", "model second");
        // Each of the prompt's 16 characters and the question's 5 as a token, at 3 dollars a million.
        assertThat(begun).containsExactly(
                new Metering.Use(null, "ten_a", "app_a", MESSAGE, "chat", "first", 21, 0, new BigDecimal("0.000063"),
                        Metering.Payer.PLATFORM),
                new Metering.Use(null, "ten_a", "app_a", MESSAGE, "chat", "second", 21, 0, new BigDecimal("0.000063"),
                        Metering.Payer.PLATFORM));
        assertThat(metered).extracting(Metering.Use::model, Metering.Use::inputTokens).containsExactly(tuple("first", 0L), tuple("second", 5L));
    }

    /**
     * Point 120: a call that metering cannot begin is not made, as one that the audit cannot note is not (M3-5 decision 2),
     * so no model is called that nobody would count.
     */
    @Test
    void aCallThatMeteringCannotBeginIsNotMade() {
        Metering outOfReach = estimate -> {
            throw new IllegalStateException("The test's metering is out of reach");
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), PASSING, audit,
                outOfReach, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Request hello = ask(gateway, "chat", "Hello");

        assertThatThrownBy(() -> answer(gateway, hello)).hasMessage("The test's metering is out of reach");

        assertThat(events).isEmpty();
        assertThat(telemetry.spans).isEmpty();
        assertThat(audited).extracting(Audit.Entry::event).containsExactly(Audit.Event.MODEL_CALLED);
    }

    /**
     * M3-6-1: what reached no model is not metered: a blocked text, a call from inside a transaction, one above the
     * ceiling or without this gateway's receipt. A call that goes wrong on its way, as a crash does, counts with its
     * estimate, since its usage never came back (point 120).
     */
    @Test
    void whatReachedNoModelIsNotMeteredAndWhatWentWrongOnItsWayCountsWithItsEstimate() {
        AtomicBoolean inside = new AtomicBoolean();
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DataClass.INTERNAL, DONE, "a")), Map.of("chat", route("m")),
                blocking("secret"), audit, metering, budgets, telemetry, TENANT_CALLS, inside::get);
        Request hello = ask(gateway, "chat", "Hello");

        gateway.checkInput(CALLER, "chat", "the secret words");
        assertThatThrownBy(() -> answer(gateway, new Request("chat", hello.turns(), NEVER, DataClass.SENSITIVE, hello.question(), MESSAGE)))
                .isInstanceOf(IllegalArgumentException.class);
        inside.set(true);
        assertThatThrownBy(() -> answer(gateway, hello)).isInstanceOf(IllegalStateException.class);
        inside.set(false);
        assertThat(begun).isEmpty();
        assertThatThrownBy(() -> gateway.answer(hello, piece -> {
            throw new IllegalStateException("The caller went wrong");
        })).hasMessage("The caller went wrong");

        assertThat(begun).hasSize(1);
        assertThat(metered).isEmpty();
        assertThat(answer(gateway, hello)).isInstanceOf(Completed.class);
        assertThat(begun).hasSize(2);
        assertThat(metered).hasSize(1);
    }

    /**
     * M3-6-1: a use that cannot be recorded changes nothing of what happened: an error in the log keeps it, with all of
     * its fields, and the result stands.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aUseThatCannotBeRecordedGoesToTheLog(CapturedOutput log) {
        Metering outOfReach = estimate -> use -> {
            throw new IllegalStateException("The test's metering is out of reach");
        };
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), PASSING, audit,
                outOfReach, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(errorLines(log)).containsExactly("Metering could not record Use[requestId=null, tenantId=ten_a, applicationId=app_a,"
                + " messageId=msg_a, task=chat, model=m, inputTokens=5, outputTokens=2, cost=0.000045, paidBy=PLATFORM, ingestion=false], so"
                + " this line keeps it, and the call counts with its estimate");
        assertThat(audited).extracting(Audit.Entry::event).containsExactly(Audit.Event.MODEL_CALLED, Audit.Event.COMPLETED);
    }

    /**
     * M3-7-3-2: each model call has a span, the child of the span current where its text was checked, with the call's
     * metadata and nothing of what anyone said or what the model was told: the task, the prompt's version, the class,
     * who pays for it, the platform as yet (point 53-5-3-1), the ending, the tokens, the cost exactly, and the time to the
     * first piece. It has ended once the answer is back.
     */
    @Test
    void eachModelCallHasASpanWithItsMetadataOnly() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "Hello, ", "Alice")), Map.of("chat", route("m")), PASSING,
                audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        telemetry.current.set(REQUESTS_SPAN);
        Request request = ask(gateway, "chat", "Call Bob on 090-1234-5678");
        telemetry.current.remove();

        answer(gateway, request);

        assertThat(telemetry.spans).singleElement().satisfies(span -> {
            assertThat(span.model).isEqualTo("m");
            assertThat(span.parent).isEqualTo(REQUESTS_SPAN);
            assertThat(span.ended).isTrue();
            assertThat(span.attributes).containsOnlyKeys("aie.task", "aie.prompt", "aie.data_class", "aie.paid_by", "aie.ending",
                            "gen_ai.usage.input_tokens", "gen_ai.usage.output_tokens", "aie.cost_usd", "aie.time_to_first_piece_ms")
                    .containsEntry("aie.task", "chat").containsEntry("aie.prompt", "chat/test/v1")
                    .containsEntry("aie.data_class", "public").containsEntry("aie.paid_by", "platform")
                    .containsEntry("aie.ending", "completed")
                    .containsEntry("gen_ai.usage.input_tokens", 5L).containsEntry("gen_ai.usage.output_tokens", 2L)
                    .containsEntry("aie.cost_usd", "0.000045");
            assertThat((Long) span.attributes.get("aie.time_to_first_piece_ms")).isNotNegative();
            assertThat(span.attributes.values()).map(String::valueOf).noneMatch(value -> value.contains("Bob")
                    || value.contains("090") || value.contains("Hello") || value.contains("Alice") || value.contains("Answer the test"));
        });
    }

    /**
     * M3-7-3-2: a call's span is the child of the span current where its text was checked, the request's, even on another
     * thread with a span of its own current, as the answer's thread is; a text checked where no span was current gives its
     * call's span a trace of its own.
     */
    @Test
    void aCallsSpanIsTheChildOfTheSpanWhereItsTextWasChecked() throws Exception {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), PASSING, audit,
                metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        telemetry.current.set(REQUESTS_SPAN);
        Request asked = ask(gateway, "chat", "Hello");
        telemetry.current.remove();
        Request unparented = ask(gateway, "chat", "Hello");

        Thread answering = Thread.ofVirtual().name("answer-test").start(() -> {
            telemetry.current.set("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01");
            answer(gateway, asked);
            answer(gateway, unparented);
        });

        assertThat(answering.join(Duration.ofSeconds(10))).isTrue();
        assertThat(telemetry.spans).extracting(span -> span.parent).containsExactly(REQUESTS_SPAN, null);
        assertThat(telemetry.spans).extracting(span -> span.thread).containsOnly("answer-test");
    }

    /**
     * M3-7-3-2: a failed call's span ends as failed and names the kind of the failure as its error.type, never the reason,
     * which may quote what the model was told; one that failed before any piece has no time to a first piece.
     */
    @Test
    void aFailedCallsSpanNamesTheKindOfTheFailureAndNotItsReason() {
        ModelPort.Result timedOut = new ModelPort.Failed(ModelPort.Failed.Kind.TIMED_OUT, "No end of 'Answer the test.' in time", 1,
                new ModelPort.Usage(5, 1));
        ModelPort.Result rejected = new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "400 for what Bob said", 0,
                new ModelPort.Usage(0, 0));
        Gateway gateway = new RoutingGateway(Map.of("late", model("late", timedOut, "a"), "refused", model("refused", rejected)),
                Map.of("chat", route("late"), "other", route("refused")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(gateway, ask(gateway, "chat", "Hello"));
        answer(gateway, ask(gateway, "other", "Hello"));

        assertThat(telemetry.spans).hasSize(2);
        assertThat(telemetry.spans.get(0).attributes).containsEntry("aie.ending", "failed").containsEntry("error.type", "timed_out")
                .containsKey("aie.time_to_first_piece_ms");
        assertThat(telemetry.spans.get(1).attributes).containsEntry("aie.ending", "failed").containsEntry("error.type", "rejected")
                .doesNotContainKey("aie.time_to_first_piece_ms");
        assertThat(telemetry.spans).flatExtracting(span -> List.copyOf(span.attributes.values())).map(String::valueOf)
                .noneMatch(value -> value.contains("Answer the test") || value.contains("Bob"));
    }

    /** M3-7-3-2: a cancelled call and an answer the output check stopped end their spans so, and neither is an error. */
    @Test
    void cancelledAndBlockedCallsEndTheirSpansSo() {
        Gateway cancelled = new RoutingGateway(Map.of("m", model("m", new ModelPort.Cancelled(new ModelPort.Usage(5, 1)), "a")),
                Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Gateway stopping = new RoutingGateway(Map.of("m", new RoutingGateway.Model(listening("a", "secret b", "c"), DataClass.SENSITIVE, PRICE)),
                Map.of("chat", route("m")), outputs((task, mode, instructions) -> stoppingAt("secret", new CopyOnWriteArrayList<>())),
                audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(cancelled, ask(cancelled, "chat", "Hello"));
        answer(stopping, ask(stopping, "chat", "Hello"));

        assertThat(telemetry.spans).extracting(span -> span.attributes.get("aie.ending")).containsExactly("cancelled", "output_blocked");
        assertThat(telemetry.spans).allSatisfy(span -> assertThat(span.attributes).doesNotContainKey("error.type"));
    }

    /**
     * M3-7-3-2: a call that throws ends its span with the class of what it threw as its error.type, never its message, and
     * the throw goes on to the caller.
     */
    @Test
    void aCallThatThrowsLeavesTheClassOfWhatItThrew() {
        Gateway gateway = new RoutingGateway(Map.of("m", new RoutingGateway.Model((request, output) -> {
            throw new IllegalStateException("The adapter broke on what Bob said");
        }, DataClass.SENSITIVE, PRICE)), Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Request request = ask(gateway, "chat", "Hello");

        assertThatThrownBy(() -> answer(gateway, request)).isInstanceOf(IllegalStateException.class);

        assertThat(telemetry.spans).singleElement().satisfies(span -> {
            assertThat(span.ended).isTrue();
            assertThat(span.attributes).containsEntry("error.type", "java.lang.IllegalStateException").doesNotContainKey("aie.ending");
            assertThat(span.attributes.values()).map(String::valueOf).noneMatch(value -> value.contains("Bob"));
        });
    }

    /** M3-7-3-2: the time to the first piece runs from the start of the call to the first piece the model sent. */
    @Test
    void theTimeToTheFirstPieceIsToTheModelsFirstPiece() {
        Gateway gateway = new RoutingGateway(Map.of("m", new RoutingGateway.Model((request, output) -> {
            pause(Duration.ofMillis(40));
            output.text("a");
            pause(Duration.ofSeconds(1));
            output.text("b");
            return DONE;
        }, DataClass.SENSITIVE, PRICE)), Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat((Long) telemetry.spans.getFirst().attributes.get("aie.time_to_first_piece_ms")).isBetween(40L, 999L);
    }

    /**
     * M3-7-3-3: the model's request carries the span of its call as its traceparent, each call its own and never the
     * request's, so that the model's service can join the trace under the call.
     */
    @Test
    void theModelsRequestCarriesItsCallsSpanAsItsTraceparent() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), PASSING, audit,
                metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        telemetry.current.set(REQUESTS_SPAN);
        Request first = ask(gateway, "chat", "Hello");
        Request second = ask(gateway, "chat", "Again");
        telemetry.current.remove();

        answer(gateway, first);
        answer(gateway, second);

        assertThat(telemetry.spans).hasSize(2);
        assertThat(calls).extracting(ModelPort.Request::traceparent)
                .containsExactly(telemetry.spans.get(0).traceparent(), telemetry.spans.get(1).traceparent())
                .doesNotContain(REQUESTS_SPAN).doesNotHaveDuplicates();
    }

    /**
     * M3-7-4-1: each model call counts in the metrics once it has ended: by the caller's tenant, the task and the model,
     * who pays for it, the platform as yet (point 53-5-3-1), how it ended, how long it and its first piece took, its tokens
     * and its exact cost.
     */
    @Test
    void eachModelCallCountsInTheMetrics() {
        Gateway gateway = new RoutingGateway(Map.of("m", model("m", DONE, "a")), Map.of("chat", route("m")), PASSING, audit,
                metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(telemetry.counted).singleElement().satisfies(call -> {
            assertThat(call.tenantId()).isEqualTo("ten_a");
            assertThat(call.task()).isEqualTo("chat");
            assertThat(call.model()).isEqualTo("m");
            assertThat(call.paidBy()).isEqualTo("platform");
            assertThat(call.ending()).isEqualTo("completed");
            assertThat(call.errorType()).isNull();
            assertThat(call.duration()).isGreaterThanOrEqualTo(Duration.ZERO);
            assertThat(call.firstPiece()).isNotNull().isLessThanOrEqualTo(call.duration());
            assertThat(call.inputTokens()).isEqualTo(5);
            assertThat(call.outputTokens()).isEqualTo(2);
            assertThat(call.cost()).isEqualTo(new BigDecimal("0.000045"));
        });
    }

    /**
     * M3-7-4-1: every ending counts in the metrics by the audit's name for it: a failed call by the kind of its failure,
     * and without a first piece when none came; a cancelled call and a blocked answer as no error.
     */
    @Test
    void everyEndingCountsInTheMetrics() {
        ModelPort.Result rejected = new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "400 for what Bob said", 0,
                new ModelPort.Usage(3, 0));
        Gateway refused = new RoutingGateway(Map.of("m", model("m", rejected)), Map.of("chat", route("m")), PASSING, audit,
                metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Gateway cancelled = new RoutingGateway(Map.of("m", model("m", new ModelPort.Cancelled(new ModelPort.Usage(5, 1)), "a")),
                Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Gateway stopping = new RoutingGateway(Map.of("m", new RoutingGateway.Model(listening("a", "secret b", "c"), DataClass.SENSITIVE, PRICE)),
                Map.of("chat", route("m")), outputs((task, mode, instructions) -> stoppingAt("secret", new CopyOnWriteArrayList<>())),
                audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(refused, ask(refused, "chat", "Hello"));
        answer(cancelled, ask(cancelled, "chat", "Hello"));
        answer(stopping, ask(stopping, "chat", "Hello"));

        assertThat(telemetry.counted).extracting(TelemetryPort.ModelCall::ending, TelemetryPort.ModelCall::errorType)
                .containsExactly(tuple("failed", "rejected"), tuple("cancelled", null), tuple("output_blocked", null));
        assertThat(telemetry.counted.getFirst().firstPiece()).isNull();
        assertThat(telemetry.counted.getFirst().inputTokens()).isEqualTo(3);
    }

    /**
     * M3-7-4-1: a call that throws counts in the metrics as failed, by the class of what it threw, with no use, as metering
     * records none for it; and the throw goes on to the caller.
     */
    @Test
    void aCallThatThrowsCountsAsFailedByItsClass() {
        Gateway gateway = new RoutingGateway(Map.of("m", new RoutingGateway.Model((request, output) -> {
            throw new IllegalStateException("The adapter broke on what Bob said");
        }, DataClass.SENSITIVE, PRICE)), Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Request request = ask(gateway, "chat", "Hello");

        assertThatThrownBy(() -> answer(gateway, request)).isInstanceOf(IllegalStateException.class);

        assertThat(telemetry.counted).singleElement().satisfies(call -> {
            assertThat(call.paidBy()).isEqualTo("platform");
            assertThat(call.ending()).isEqualTo("failed");
            assertThat(call.errorType()).isEqualTo("java.lang.IllegalStateException");
            assertThat(call.firstPiece()).isNull();
            assertThat(call.inputTokens()).isZero();
            assertThat(call.outputTokens()).isZero();
            assertThat(call.cost()).isEqualTo(BigDecimal.ZERO);
        });
    }

    /** M3-7-4-1: a call's duration in the metrics covers the model's whole time, and its first piece's the time to it. */
    @Test
    void aCallsDurationCoversTheModelsTime() {
        Gateway gateway = new RoutingGateway(Map.of("m", new RoutingGateway.Model((request, output) -> {
            pause(Duration.ofMillis(40));
            output.text("a");
            pause(Duration.ofMillis(60));
            return DONE;
        }, DataClass.SENSITIVE, PRICE)), Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(telemetry.counted).singleElement().satisfies(call -> {
            assertThat(call.duration()).isGreaterThanOrEqualTo(Duration.ofMillis(100));
            assertThat(call.firstPiece()).isGreaterThanOrEqualTo(Duration.ofMillis(40)).isLessThan(call.duration().minusMillis(59));
        });
    }

    /** M3-12-1: the models after the first are the route's fallbacks, each tried once, so a route names each model once. */
    @Test
    void aRouteNamesEachModelOnce() {
        assertThatThrownBy(() -> new Route(List.of("m", "n", "m"), MINUTE, CheckMode.SENTENCE, prompts(List.of("m", "n"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A route names each of its models once, as the rest are its fallbacks in order, not [m, n, m]");
    }

    /**
     * M3-12-1: a call that fails before anything of its answer went out, as a request its model would not take, leaves the
     * answer to the next model of the route at once, which answers with its own family's prompt and an output check of its
     * own. Each call has its own
     * audit entries, metering, span and metrics; the result is the last call's, with the usage of both. The log tells the
     * failure, and where the answer went next with which prompt; the third model is never asked.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aCallThatFailsBeforeAnythingWentOutLeavesTheAnswerToTheNextModel(CapturedOutput output) {
        Prompt theirs = new Prompt("chat/other/v1", "Answer the test your way.");
        Gateway gateway = new RoutingGateway(Map.of(
                        "first", model("first", new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "the service would not take it",
                                0, new ModelPort.Usage(7, 0))),
                        "second", model("second", new ModelPort.Completed(new ModelPort.Usage(9, 2)), "a", "b"),
                        "third", model("third", DONE, "x")),
                Map.of("chat", new Route(List.of("first", "second", "third"), MINUTE, CheckMode.SENTENCE,
                        Map.of("first", PROMPT, "second", theirs, "third", PROMPT))),
                noting(), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        Result result = answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(result).isEqualTo(new Completed(new Usage(16, 2)));
        assertThat(events).containsExactly("input chat Hello", "model first", "model second", "output chat a", "caller A",
                "output chat b", "caller B");
        assertThat(calls).extracting(ModelPort.Request::model, ModelPort.Request::instructions)
                .containsExactly(tuple("first", "Answer the test."), tuple("second", "Answer the test your way."));
        assertThat(audited).extracting(Audit.Entry::event, Audit.Entry::model, Audit.Entry::prompt).containsExactly(
                tuple(Audit.Event.MODEL_CALLED, "first", "chat/test/v1"), tuple(Audit.Event.FAILED, "first", "chat/test/v1"),
                tuple(Audit.Event.MODEL_CALLED, "second", "chat/other/v1"), tuple(Audit.Event.COMPLETED, "second", "chat/other/v1"));
        assertThat(contents).extracting(Audit.Content::question, Audit.Content::answer).containsExactly(
                tuple("Hello", null), tuple(null, ""), tuple("Hello", null), tuple(null, "AB"));
        assertThat(metered).extracting(Metering.Use::model, Metering.Use::inputTokens, Metering.Use::outputTokens)
                .containsExactly(tuple("first", 7L, 0L), tuple("second", 9L, 2L));
        assertThat(telemetry.spans).extracting(span -> span.model, span -> span.attributes.get(RoutingGateway.ENDING))
                .containsExactly(tuple("first", "failed"), tuple("second", "completed"));
        assertThat(telemetry.counted).extracting(TelemetryPort.ModelCall::model, TelemetryPort.ModelCall::ending,
                TelemetryPort.ModelCall::errorType).containsExactly(tuple("first", "failed", "rejected"), tuple("second", "completed", null));
        assertThat(output).contains("The model first failed the task chat with the prompt chat/test/v1 after 0 piece(s): REJECTED"
                + " (the service would not take it)", "The task chat goes on to the model second with the prompt chat/other/v1, as the model"
                + " first failed before anything of its answer went out").doesNotContain("third");
    }

    /**
     * M3-12 decision 1: only a model error and a request the model would not take, such as one for a model its service no
     * longer has, go to the next model, which may well take it; and a key the model's service would not take (point
     * 53-5-1), as the next model goes with a key of its own; and a silence longer than the route allows (point 84). A
     * model error goes to the same model twice more first
     * (M3-12-2), as a service that broke may well answer the next time; a request or a key the model would not take, it
     * would not take the next time either; and a limit its service has reached (point 123) the next model does not share.
     * A refusal is an answer of its own (blueprint 8.6); the time running out is the
     * whole answer's; an interrupt is this side's. The answer then fails as its model did.
     */
    @Test
    void aCallGoesToTheNextModelUnlessItsFailureIsTheAnswersOwnOrThisSides() {
        for (ModelPort.Failed.Kind kind : ModelPort.Failed.Kind.values()) {
            calls.clear();
            Gateway gateway = new RoutingGateway(NO_WAIT, Map.of(
                            "first", model("first", endedAs(kind, new ModelPort.Usage(3, 0))),
                            "second", model("second", DONE, "a")),
                    Map.of("chat", route("first", "second")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

            Result result = answer(gateway, ask(gateway, "chat", "Hello"));

            switch (kind) {
                case MODEL_ERROR -> {
                    assertThat(result).as(kind.name()).isEqualTo(new Completed(new Usage(14, 2)));
                    assertThat(calls).as(kind.name()).extracting(ModelPort.Request::model)
                            .containsExactly("first", "first", "first", "second");
                }
                case SILENT, REJECTED, KEY_REFUSED, RATE_LIMITED -> {
                    assertThat(result).as(kind.name()).isEqualTo(new Completed(new Usage(8, 2)));
                    assertThat(calls).as(kind.name()).extracting(ModelPort.Request::model).containsExactly("first", "second");
                }
                default -> {
                    assertThat(result).as(kind.name()).isEqualTo(new Failed(0, new Usage(3, 0)));
                    assertThat(calls).as(kind.name()).extracting(ModelPort.Request::model).containsExactly("first");
                }
            }
        }
    }

    /**
     * M3-12-1, M3-12-2 and blueprint 8.6: once anything of a call's answer went out, its failure ends the answer, and its
     * model is not tried again either: the caller never gets two.
     */
    @Test
    void aFailureAfterSomethingWentOutEndsTheAnswer() {
        Gateway gateway = new RoutingGateway(Map.of(
                        "first", model("first", new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 1, new ModelPort.Usage(4, 1)), "a"),
                        "second", model("second", DONE, "x")),
                Map.of("chat", route("first", "second")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Failed(1, new Usage(4, 1)));
        assertThat(events).containsExactly("model first", "caller a");
    }

    /**
     * M3-12-1 and M3-12-2: what the output check still held when a call failed never went out, so the model is tried
     * again, and then the next model answers. Each call's check starts afresh, and what a failed call left held is
     * dropped, never sent.
     */
    @Test
    void whatTheCheckHeldOfAFailedCallIsDroppedAndTheNextModelAnswers() {
        List<String> opened = new CopyOnWriteArrayList<>();
        Gateway gateway = new RoutingGateway(NO_WAIT, Map.of(
                        "first", model("first", new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 2, new ModelPort.Usage(4, 2)), "a", "b"),
                        "second", model("second", DONE, "x", "y")),
                Map.of("chat", route("first", "second")), outputs((task, mode, instructions) -> {
                    opened.add(task);
                    return holding(new StringBuilder());
                }), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(17, 8)));
        assertThat(events).containsExactly("model first", "model first", "model first", "model second", "caller xy");
        assertThat(opened).containsExactly("chat", "chat", "chat", "chat");
        assertThat(contents).extracting(Audit.Content::answer).containsExactly(null, "", null, "", null, "", null, "xy");
    }

    /** M3-12-1: an answer the output check stopped is blocked, whatever its model did after, so it goes to no other model. */
    @Test
    void aBlockedAnswerGoesToNoOtherModel() {
        List<String> checked = new CopyOnWriteArrayList<>();
        Gateway gateway = new RoutingGateway(Map.of(
                        "first", model("first", new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 1, new ModelPort.Usage(1, 1)), "bad"),
                        "second", model("second", DONE, "a")),
                Map.of("chat", route("first", "second")), outputs((task, mode, instructions) -> stoppingAt("bad", checked)), audit,
                metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Gateway.OutputBlocked("test_rule", new Usage(1, 1)));
        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first");
    }

    /** M3-12-1: however the answer ends on its next model, its result carries the usage of every call it took. */
    @Test
    void theResultCarriesTheUsageOfEveryCall() {
        ModelPort.Result broke = new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "would not take it", 0, new ModelPort.Usage(1, 0));
        ModelPort.Usage used = new ModelPort.Usage(4, 3);
        Map<ModelPort.Result, Result> endings = Map.of(
                new ModelPort.Completed(used), new Completed(new Usage(5, 3)),
                new ModelPort.Cancelled(used), new Cancelled(new Usage(5, 3)),
                new ModelPort.Failed(ModelPort.Failed.Kind.REFUSED, "refused", 0, used), new Failed(0, new Usage(5, 3)));
        for (Map.Entry<ModelPort.Result, Result> ending : endings.entrySet()) {
            Gateway gateway = new RoutingGateway(Map.of("first", model("first", broke), "second", model("second", ending.getKey())),
                    Map.of("chat", route("first", "second")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

            assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(ending.getValue());
        }
        List<String> checked = new CopyOnWriteArrayList<>();
        Gateway blocking = new RoutingGateway(Map.of("first", model("first", broke), "second", model("second", new ModelPort.Completed(used), "bad")),
                Map.of("chat", route("first", "second")), outputs((task, mode, instructions) -> stoppingAt("bad", checked)), audit, metering,
                budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(blocking, ask(blocking, "chat", "Hello"))).isEqualTo(new Gateway.OutputBlocked("test_rule", new Usage(5, 3)));
    }

    /**
     * M3-12-1 and M3-3-2: the next model is the next of the route that takes the call's class; one below it is passed over
     * here as well, and a call that only the failed model takes goes to no other.
     */
    @Test
    void theNextModelIsTheNextThatTakesTheClass() {
        ModelPort.Result broke = new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "would not take it", 0, new ModelPort.Usage(1, 0));
        Gateway gateway = new RoutingGateway(Map.of(
                        "top", model("top", DataClass.SENSITIVE, broke),
                        "low", model("low", DataClass.PUBLIC, DONE),
                        "mid", model("mid", DataClass.INTERNAL, DONE)),
                Map.of("chat", route("top", "low", "mid")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Checked hello = checked(gateway, "chat", "Hello");
        Turn turn = new Turn(Role.USER, "Hello");

        answer(gateway, new Request("chat", List.of(turn), NEVER, DataClass.INTERNAL, hello, MESSAGE));
        answer(gateway, new Request("chat", List.of(turn), NEVER, DataClass.PUBLIC, hello, MESSAGE));
        Result sensitive = answer(gateway, new Request("chat", List.of(turn), NEVER, DataClass.SENSITIVE, hello, MESSAGE));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("top", "mid", "top", "low", "top");
        assertThat(sensitive).isEqualTo(new Failed(0, new Usage(1, 0)));
    }

    /**
     * M3-12-1: once the caller asks the answer to stop, as the instance does too when it stops, or once the thread is
     * interrupted, a failed call goes to no other model; the log says why.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anAnswerToStopGoesToNoOtherModel(CapturedOutput output) {
        AtomicBoolean stop = new AtomicBoolean();
        ModelPort.Result broke = new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "would not take it", 0, new ModelPort.Usage(1, 0));
        Gateway gateway = new RoutingGateway(Map.of(
                        "first", new RoutingGateway.Model((request, out) -> {
                            calls.add(request);
                            stop.set(true);
                            return broke;
                        }, DataClass.SENSITIVE, PRICE),
                        "interrupted", new RoutingGateway.Model((request, out) -> {
                            calls.add(request);
                            Thread.currentThread().interrupt();
                            return broke;
                        }, DataClass.SENSITIVE, PRICE),
                        "second", model("second", DONE, "a")),
                Map.of("chat", route("first", "second"), "translate", route("interrupted", "second")), PASSING, audit, metering,
                budgets, telemetry, TENANT_CALLS, OUTSIDE);

        Result stopped = answer(gateway, new Request("chat", List.of(new Turn(Role.USER, "Hello")), stop::get, DataClass.PUBLIC,
                checked(gateway, "chat", "Hello"), MESSAGE));
        Request translate = ask(gateway, "translate", "Hello");
        Result interrupted;
        try {
            interrupted = answer(gateway, translate);
        } finally {
            Thread.interrupted();
        }

        assertThat(stopped).isEqualTo(new Failed(0, new Usage(1, 0)));
        assertThat(interrupted).isEqualTo(new Failed(0, new Usage(1, 0)));
        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first", "interrupted");
        assertThat(output).contains("The task chat does not go on to the model second after the model first, as the answer is to stop",
                "The task translate does not go on to the model second after the model interrupted, as the answer is to stop");
    }

    /**
     * M3-12 decision 3: the route's time is the whole answer's. The first call gets all of it; the next gets what is left,
     * in whole milliseconds, so the answer as a whole keeps to the route's time.
     */
    @Test
    void theRoutesTimeIsTheWholeAnswers() {
        Gateway gateway = new RoutingGateway(Map.of(
                        "slow", new RoutingGateway.Model((request, out) -> {
                            calls.add(request);
                            pause(Duration.ofMillis(300));
                            return new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "would not take it late", 0, new ModelPort.Usage(1, 0));
                        }, DataClass.SENSITIVE, PRICE),
                        "next", model("next", DONE, "a")),
                Map.of("chat", new Route(List.of("slow", "next"), Duration.ofSeconds(5), CheckMode.SENTENCE, prompts(List.of("slow", "next")))),
                PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(6, 2)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("slow", "next");
        assertThat(calls.get(0).timeout()).isEqualTo(Duration.ofSeconds(5));
        Duration left = calls.get(1).timeout();
        assertThat(left).isLessThanOrEqualTo(Duration.ofMillis(4700)).isGreaterThan(Duration.ofSeconds(2));
        assertThat(left.toNanos() % 1_000_000).isZero();
    }

    /** M3-12 decision 3: a call that fails once the answer's time is up goes to no other model; the log says why. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void noOtherModelOnceTheAnswersTimeIsUp(CapturedOutput output) {
        Gateway gateway = new RoutingGateway(Map.of(
                        "slow", new RoutingGateway.Model((request, out) -> {
                            calls.add(request);
                            pause(request.timeout().plusMillis(50));
                            return new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "would not take it late", 0, new ModelPort.Usage(1, 0));
                        }, DataClass.SENSITIVE, PRICE),
                        "next", model("next", DONE, "a")),
                Map.of("chat", new Route(List.of("slow", "next"), Duration.ofMillis(200), CheckMode.SENTENCE, prompts(List.of("slow", "next")))),
                PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Failed(0, new Usage(1, 0)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("slow");
        assertThat(output).contains("The task chat does not go on to the model next after the model slow, as the answer's time of PT0.2S"
                + " is up");
    }

    /**
     * M3-12 decision 3 and A-9: when the answer's time runs out after the gateway chose to go on, here while the next call's
     * first entry is written, that call still gets a time of its own, a millisecond, so it ends at once; never no time.
     */
    @Test
    void aCallWhoseTimeRanOutBeforeItStartedStillGetsATime() {
        AtomicInteger asked = new AtomicInteger();
        Audit slow = (entry, content) -> {
            audited.add(entry);
            if (entry.event() == Audit.Event.MODEL_CALLED && asked.incrementAndGet() == 2) {
                pause(Duration.ofMillis(300));
            }
        };
        Gateway gateway = new RoutingGateway(Map.of(
                        "first", model("first", new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "would not take it", 0, new ModelPort.Usage(1, 0))),
                        "next", model("next", DONE, "a")),
                Map.of("chat", new Route(List.of("first", "next"), Duration.ofMillis(200), CheckMode.SENTENCE, prompts(List.of("first", "next")))),
                PASSING, slow, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(6, 2)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first", "next");
        assertThat(calls.get(1).timeout()).isEqualTo(Duration.ofMillis(1));
    }

    /**
     * M3-12-1 and M3-12-2: when every model of the route fails, each model error after its own retries, the answer fails as
     * the last call did, with the usage of all of them.
     */
    @Test
    void whenEveryModelFailsTheAnswerFailsAsTheLastDid() {
        Gateway gateway = new RoutingGateway(NO_WAIT, Map.of(
                        "first", model("first", new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 0, new ModelPort.Usage(1, 0))),
                        "second", model("second", new ModelPort.Failed(ModelPort.Failed.Kind.REJECTED, "would not take it", 0, new ModelPort.Usage(0, 0))),
                        "third", model("third", new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke too", 0, new ModelPort.Usage(2, 0)))),
                Map.of("chat", route("first", "second", "third")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Failed(0, new Usage(9, 0)));
        assertThat(calls).extracting(ModelPort.Request::model)
                .containsExactly("first", "first", "first", "second", "third", "third", "third");
        assertThat(audited).extracting(Audit.Entry::model, Audit.Entry::event).containsExactly(
                tuple("first", Audit.Event.MODEL_CALLED), tuple("first", Audit.Event.FAILED),
                tuple("first", Audit.Event.MODEL_CALLED), tuple("first", Audit.Event.FAILED),
                tuple("first", Audit.Event.MODEL_CALLED), tuple("first", Audit.Event.FAILED),
                tuple("second", Audit.Event.MODEL_CALLED), tuple("second", Audit.Event.FAILED),
                tuple("third", Audit.Event.MODEL_CALLED), tuple("third", Audit.Event.FAILED),
                tuple("third", Audit.Event.MODEL_CALLED), tuple("third", Audit.Event.FAILED),
                tuple("third", Audit.Event.MODEL_CALLED), tuple("third", Audit.Event.FAILED));
    }

    /** M3-12-1: a model that throws went wrong in a way no other model mends, so the exception reaches the caller as before. */
    @Test
    void aModelThatThrowsGoesToNoOtherModel() {
        Gateway gateway = new RoutingGateway(Map.of(
                        "first", new RoutingGateway.Model((request, out) -> {
                            calls.add(request);
                            throw new IllegalStateException("a mistake");
                        }, DataClass.SENSITIVE, PRICE),
                        "second", model("second", DONE, "a")),
                Map.of("chat", route("first", "second")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Request hello = ask(gateway, "chat", "Hello");

        assertThatThrownBy(() -> answer(gateway, hello)).isInstanceOf(IllegalStateException.class).hasMessage("a mistake");
        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first");
    }

    /**
     * M3-12-1, M3-12-2 and M3-6-3: an answer that tries its model again and goes on to another model holds the one place
     * it took, as its calls come one after another, and holds it while it waits before a retry: here a tenant of one place
     * has none to spare then.
     */
    @Test
    void anAnswerOnItsNextModelHoldsTheSamePlace() {
        AtomicReference<Gateway> held = new AtomicReference<>();
        List<Gateway.InputCheck> meanwhile = new CopyOnWriteArrayList<>();
        RoutingGateway.Backoff looking = retry -> {
            meanwhile.add(held.get().checkInput(CALLER, "chat", "Meanwhile"));
            return Duration.ZERO;
        };
        Gateway gateway = new RoutingGateway(looking, Map.of(
                        "first", model("first", new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 0, new ModelPort.Usage(1, 0))),
                        "second", model("second", DONE, "a")),
                Map.of("chat", route("first", "second")), PASSING, audit, metering, budgets, telemetry, 1, OUTSIDE);
        held.set(gateway);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isInstanceOf(Completed.class);
        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first", "first", "first", "second");
        assertThat(meanwhile).containsExactly(new Gateway.TooManyCalls(), new Gateway.TooManyCalls());
        assertThat(gateway.checkInput(CALLER, "chat", "Again")).isInstanceOf(Checked.class);
    }

    /**
     * M3-12-2: a call that fails as a model error before anything of its answer went out leaves the answer to the same
     * model again, once the backoff's wait for the first retry is over; the next model is not asked when it answers then.
     * Each call is a call of its own, with its own output check, audit entries, metering, span and metrics; the result is
     * the last call's, with the usage of both. The log tells the failure, and that the model is tried again, after how
     * long and as which retry.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aModelErrorLeavesTheAnswerToTheSameModelAgain(CapturedOutput output) {
        AtomicInteger tries = new AtomicInteger();
        List<Integer> asked = new CopyOnWriteArrayList<>();
        List<String> opened = new CopyOnWriteArrayList<>();
        List<Long> started = new CopyOnWriteArrayList<>();
        Gateway gateway = new RoutingGateway(retry -> {
                    asked.add(retry);
                    return Duration.ofMillis(200);
                }, Map.of(
                        "first", new RoutingGateway.Model((request, out) -> {
                            started.add(System.nanoTime());
                            events.add("model first");
                            calls.add(request);
                            if (tries.incrementAndGet() == 1) {
                                return new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "the service broke", 0,
                                        new ModelPort.Usage(7, 0));
                            }
                            out.text("a");
                            return new ModelPort.Completed(new ModelPort.Usage(7, 1));
                        }, DataClass.SENSITIVE, PRICE),
                        "backup", model("backup", DONE, "x")),
                Map.of("chat", route("first", "backup")), outputs((task, mode, instructions) -> {
                    opened.add(task);
                    return AS_IT_IS;
                }), audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        Result result = answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(started).hasSize(2);
        assertThat(Duration.ofNanos(started.get(1) - started.get(0))).isGreaterThanOrEqualTo(Duration.ofMillis(200));
        assertThat(result).isEqualTo(new Completed(new Usage(14, 1)));
        assertThat(asked).containsExactly(1);
        assertThat(events).containsExactly("model first", "model first", "caller a");
        assertThat(opened).containsExactly("chat", "chat");
        assertThat(audited).extracting(Audit.Entry::event, Audit.Entry::model, Audit.Entry::prompt).containsExactly(
                tuple(Audit.Event.MODEL_CALLED, "first", "chat/test/v1"), tuple(Audit.Event.FAILED, "first", "chat/test/v1"),
                tuple(Audit.Event.MODEL_CALLED, "first", "chat/test/v1"), tuple(Audit.Event.COMPLETED, "first", "chat/test/v1"));
        assertThat(contents).extracting(Audit.Content::question, Audit.Content::answer).containsExactly(
                tuple("Hello", null), tuple(null, ""), tuple("Hello", null), tuple(null, "a"));
        assertThat(metered).extracting(Metering.Use::model, Metering.Use::inputTokens, Metering.Use::outputTokens)
                .containsExactly(tuple("first", 7L, 0L), tuple("first", 7L, 1L));
        assertThat(telemetry.spans).extracting(span -> span.model, span -> span.attributes.get(RoutingGateway.ENDING))
                .containsExactly(tuple("first", "failed"), tuple("first", "completed"));
        assertThat(telemetry.counted).extracting(TelemetryPort.ModelCall::model, TelemetryPort.ModelCall::ending,
                TelemetryPort.ModelCall::errorType).containsExactly(tuple("first", "failed", "model_error"), tuple("first", "completed", null));
        assertThat(output).contains("The model first failed the task chat with the prompt chat/test/v1 after 0 piece(s): MODEL_ERROR"
                + " (the service broke)", "The task chat tries the model first again after 200 ms, retry 1 of 2, as it failed"
                + " before anything of its answer went out").doesNotContain("backup");
    }

    /**
     * M3-12 decision 2: a model is tried again twice at most, so three calls of it, the backoff asked for the first retry's
     * wait and then for the second's; then the answer goes on to the next model, which has retries of its own. The log
     * tells each retry.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aModelIsTriedAgainTwiceAtMostAndTheNextHasRetriesOfItsOwn(CapturedOutput output) {
        List<Integer> asked = new CopyOnWriteArrayList<>();
        ModelPort.Result broke = new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 0, new ModelPort.Usage(1, 0));
        Gateway gateway = new RoutingGateway(retry -> {
                    asked.add(retry);
                    return Duration.ZERO;
                }, Map.of("first", model("first", broke), "second", model("second", broke)),
                Map.of("chat", route("first", "second")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Failed(0, new Usage(6, 0)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first", "first", "first", "second", "second", "second");
        assertThat(asked).containsExactly(1, 2, 1, 2);
        assertThat(RoutingGateway.RETRIES).isEqualTo(2);
        assertThat(output).contains("The task chat tries the model first again after 0 ms, retry 1 of 2",
                "The task chat tries the model first again after 0 ms, retry 2 of 2",
                "The task chat goes on to the model second with the prompt chat/test/v1, as the model first failed before anything"
                        + " of its answer went out",
                "The task chat tries the model second again after 0 ms, retry 1 of 2",
                "The task chat tries the model second again after 0 ms, retry 2 of 2");
    }

    /**
     * M3-12 decision 1: only a model error is tried again on its model, and a limit its service has reached, when there is
     * no other model to go to (point 123). A request or a key the model would not take, it would not take the next time
     * either; a refusal is an answer of its own; the time is up after a time-out; an interrupt is this side's.
     */
    @Test
    void onlyAModelErrorOrALimitWithNoOtherModelIsTriedAgain() {
        for (ModelPort.Failed.Kind kind : ModelPort.Failed.Kind.values()) {
            calls.clear();
            List<Integer> asked = new CopyOnWriteArrayList<>();
            Gateway gateway = new RoutingGateway(retry -> {
                        asked.add(retry);
                        return Duration.ZERO;
                    }, Map.of("m", model("m", endedAs(kind, new ModelPort.Usage(3, 0)))),
                    Map.of("chat", route("m")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
            boolean again = kind == ModelPort.Failed.Kind.MODEL_ERROR || kind == ModelPort.Failed.Kind.RATE_LIMITED;

            assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).as(kind.name())
                    .isEqualTo(new Failed(0, new Usage(again ? 9 : 3, 0)));
            assertThat(calls).as(kind.name()).hasSize(again ? 3 : 1);
            assertThat(asked).as(kind.name()).isEqualTo(again ? List.of(1, 2) : List.of());
        }
    }

    /** M3-12 decision 3: the wait before a retry is spent from the answer's time, so the retry gets what is left after it. */
    @Test
    void theWaitBeforeARetryIsSpentFromTheAnswersTime() {
        AtomicInteger tries = new AtomicInteger();
        Gateway gateway = new RoutingGateway(retry -> Duration.ofMillis(300), Map.of(
                        "m", new RoutingGateway.Model((request, out) -> {
                            calls.add(request);
                            return tries.incrementAndGet() == 1
                                    ? new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 0, new ModelPort.Usage(1, 0))
                                    : DONE;
                        }, DataClass.SENSITIVE, PRICE)),
                Map.of("chat", new Route(List.of("m"), Duration.ofSeconds(5), CheckMode.SENTENCE, prompts(List.of("m")))),
                PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(6, 2)));

        assertThat(calls).hasSize(2);
        assertThat(calls.get(0).timeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(calls.get(1).timeout()).isLessThanOrEqualTo(Duration.ofMillis(4700)).isGreaterThan(Duration.ofSeconds(2));
    }

    /**
     * M3-12-2 and decision 3: a model error once the answer's time is up is not tried again, nor one whose wait would
     * outlast the time left, and the answer goes to no other model either, as no call could end in time: it fails, and
     * the log says why.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void noRetryOnceTheAnswersTimeIsUpOrWouldBeBeforeTheWaitEnds(CapturedOutput output) {
        Gateway gateway = new RoutingGateway(retry -> Duration.ofMillis(500), Map.of(
                        "slow", new RoutingGateway.Model((request, out) -> {
                            calls.add(request);
                            pause(request.timeout().plusMillis(50));
                            return new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke late", 0, new ModelPort.Usage(1, 0));
                        }, DataClass.SENSITIVE, PRICE),
                        "quick", model("quick", new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 0, new ModelPort.Usage(1, 0))),
                        "next", model("next", DONE, "a")),
                Map.of("late", new Route(List.of("slow", "next"), Duration.ofMillis(200), CheckMode.SENTENCE, prompts(List.of("slow", "next"))),
                        "short", new Route(List.of("quick", "next"), Duration.ofMillis(400), CheckMode.SENTENCE,
                                prompts(List.of("quick", "next")))),
                PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "late", "Hello"))).isEqualTo(new Failed(0, new Usage(1, 0)));
        assertThat(answer(gateway, ask(gateway, "short", "Hello"))).isEqualTo(new Failed(0, new Usage(1, 0)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("slow", "quick");
        assertThat(output).contains("The task late does not try the model slow again, as the answer's time of PT0.2S is up",
                "The task short does not try the model quick again, as the answer's time of PT0.4S would be up before the wait of"
                        + " 500 ms ends");
    }

    /**
     * M3-12 decision 2: an answer that is to stop, as its caller asks, as the instance does too when it stops, or as its
     * thread is interrupted, tries no model again: neither when it is to stop as the call ends, nor when it comes to be
     * during the wait, which then ends soon, long before its time. The answer fails as the call did, and goes to no other
     * model; the log says why, and an interrupt stays set.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anAnswerToStopTriesNoModelAgain(CapturedOutput output) throws InterruptedException {
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<CountDownLatch> waiting = new AtomicReference<>(new CountDownLatch(1));
        ModelPort.Result broke = new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 0, new ModelPort.Usage(1, 0));
        Gateway gateway = new RoutingGateway(retry -> {
                    waiting.get().countDown();
                    return Duration.ofSeconds(20);
                }, Map.of(
                        "stopping", new RoutingGateway.Model((request, out) -> {
                            calls.add(request);
                            stop.set(true);
                            return broke;
                        }, DataClass.SENSITIVE, PRICE),
                        "m", model("m", broke), "next", model("next", DONE, "a")),
                Map.of("stop", route("stopping", "next"), "chat", route("m", "next"), "translate", route("m", "next")), PASSING,
                audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        Turn hello = new Turn(Role.USER, "Hello");

        Result stoppedAsItEnded = answer(gateway, new Request("stop", List.of(hello), stop::get, DataClass.PUBLIC,
                checked(gateway, "stop", "Hello"), MESSAGE));

        assertThat(stoppedAsItEnded).isEqualTo(new Failed(0, new Usage(1, 0)));
        assertThat(waiting.get().getCount()).as("no wait").isEqualTo(1);

        stop.set(false);
        CountDownLatch firstWait = waiting.get();
        Thread stopper = Thread.ofVirtual().start(() -> {
            try {
                firstWait.await();
                stop.set(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        long start = System.nanoTime();
        Result stoppedWaiting = answer(gateway, new Request("chat", List.of(hello), stop::get, DataClass.PUBLIC,
                checked(gateway, "chat", "Hello"), MESSAGE));
        Duration took = Duration.ofNanos(System.nanoTime() - start);
        stopper.join();

        assertThat(stoppedWaiting).isEqualTo(new Failed(0, new Usage(1, 0)));
        assertThat(took).isLessThan(Duration.ofSeconds(10));

        CountDownLatch secondWait = new CountDownLatch(1);
        waiting.set(secondWait);
        Request translate = ask(gateway, "translate", "Hello");
        AtomicReference<Result> interrupted = new AtomicReference<>();
        AtomicBoolean stillInterrupted = new AtomicBoolean();
        Thread answering = Thread.ofPlatform().start(() -> {
            interrupted.set(answer(gateway, translate));
            stillInterrupted.set(Thread.currentThread().isInterrupted());
        });
        assertThat(secondWait.await(10, TimeUnit.SECONDS)).isTrue();
        answering.interrupt();
        answering.join(Duration.ofSeconds(10));

        assertThat(answering.isAlive()).isFalse();
        assertThat(interrupted.get()).isEqualTo(new Failed(0, new Usage(1, 0)));
        assertThat(stillInterrupted).isTrue();
        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("stopping", "m", "m");
        assertThat(output).contains("The task stop does not try the model stopping again, as the answer is to stop",
                "The task chat tries the model m again after 20000 ms, retry 1 of 2",
                "The task chat does not try the model m again, as the answer is to stop",
                "The task translate tries the model m again after 20000 ms, retry 1 of 2",
                "The task translate does not try the model m again, as the answer is to stop");
    }

    /**
     * M3-12 decision 2: the engine's gateway waits at random before a retry, by full jitter: any time from none up to
     * 0.25 s doubled with each retry, so up to 0.5 s before the first and 1 s before the second, and never more than 2 s.
     */
    @Test
    void theEngineWaitsAtRandomBeforeARetryUpToItsCeiling() {
        assertThat(RoutingGateway.Backoff.ceiling(1)).isEqualTo(Duration.ofMillis(500));
        assertThat(RoutingGateway.Backoff.ceiling(2)).isEqualTo(Duration.ofSeconds(1));
        assertThat(RoutingGateway.Backoff.ceiling(3)).isEqualTo(Duration.ofSeconds(2));
        assertThat(RoutingGateway.Backoff.ceiling(4)).isEqualTo(Duration.ofSeconds(2));
        assertThat(RoutingGateway.Backoff.ceiling(Integer.MAX_VALUE)).isEqualTo(Duration.ofSeconds(2));
        assertThatThrownBy(() -> RoutingGateway.Backoff.ceiling(0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Retries count from 1, not 0");
        for (int retry = 1; retry <= 3; retry++) {
            Duration ceiling = RoutingGateway.Backoff.ceiling(retry);
            List<Duration> waits = new ArrayList<>();
            for (int draw = 0; draw < 2000; draw++) {
                waits.add(RoutingGateway.Backoff.FULL_JITTER.before(retry));
            }
            // All within the range, and spread over all of it: some in its lowest tenth and some in its highest, which
            // 2000 draws at random each miss about once in 10^91 runs.
            assertThat(waits).allSatisfy(wait -> assertThat(wait).isBetween(Duration.ZERO, ceiling));
            assertThat(waits).anySatisfy(wait -> assertThat(wait).isLessThan(ceiling.dividedBy(10)));
            assertThat(waits).anySatisfy(wait -> assertThat(wait).isGreaterThan(ceiling.minus(ceiling.dividedBy(10))));
        }
        assertThat(new RoutingGateway(Map.of("m", model("m", DONE)), Map.of("chat", route("m")), PASSING, audit, metering,
                budgets, telemetry, TENANT_CALLS, OUTSIDE).backoff()).isSameAs(RoutingGateway.Backoff.FULL_JITTER);
    }

    /** A gateway whose breakers tell the time by this clock (M3-12-3), and whose answers wait for no retry. */
    private RoutingGateway breaking(AtomicLong clock, Map<String, RoutingGateway.Model> models, Map<String, Route> routes) {
        return new RoutingGateway(NO_WAIT, clock::get, models, routes, PASSING, audit, metering, budgets, telemetry, TENANT_CALLS,
                OUTSIDE);
    }

    /** A model that fails as a model error, with no piece, while it is down, and answers "a" when it is not. */
    private RoutingGateway.Model downWhile(String name, AtomicBoolean down) {
        return failingWhile(name, down, ModelPort.Failed.Kind.MODEL_ERROR);
    }

    /** A model that fails in this way, with no piece, while this holds, and answers "a" when it does not. */
    private RoutingGateway.Model failingWhile(String name, AtomicBoolean failing, ModelPort.Failed.Kind kind) {
        return new RoutingGateway.Model((request, out) -> {
            calls.add(request);
            if (failing.get()) {
                return new ModelPort.Failed(kind, name + " is down", 0, new ModelPort.Usage(1, 0));
            }
            out.text("a");
            return DONE;
        }, DataClass.SENSITIVE, PRICE);
    }

    /**
     * M3-12-3: once more than half of at least 10 calls of a model in the last 60 s failed, its breaker opens. The answer
     * whose call opened it does not try the model again, and goes on to the next model at once, with no wait. For 30 s the
     * answers skip the model, with no call of it: no entries, no metering, no span, no metrics. Then one answer's call of
     * it is the trial, and the breaker closes as the trial answers.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aModelWhoseBreakerIsOpenIsSkippedUntilATrialCallAnswers(CapturedOutput output) {
        AtomicLong clock = new AtomicLong();
        AtomicBoolean down = new AtomicBoolean(true);
        List<Integer> asked = new CopyOnWriteArrayList<>();
        Gateway gateway = new RoutingGateway(retry -> {
                    asked.add(retry);
                    return Duration.ZERO;
                }, clock::get, Map.of("first", downWhile("first", down), "second", model("second", DONE, "b")),
                Map.of("chat", route("first", "second")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        for (int answer = 0; answer < 3; answer++) {
            assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(8, 2)));
        }
        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first", "first", "first", "second", "first",
                "first", "first", "second", "first", "first", "first", "second");
        assertThat(output).doesNotContain("The breaker");
        calls.clear();
        asked.clear();

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(6, 2)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first", "second");
        assertThat(asked).isEmpty();
        assertThat(output).contains("The breaker of the model first opens, as 10 of its 10 calls in the last 60 s failed as a"
                        + " model error, ran out of time or fell silent: the gateway skips the model for 30 s",
                "The task chat does not try the model first again, as its breaker is open",
                "The task chat goes on to the model second with the prompt chat/test/v1, as the model first failed before anything"
                        + " of its answer went out");
        calls.clear();
        audited.clear();
        metered.clear();
        telemetry.spans.clear();
        telemetry.counted.clear();

        clock.addAndGet(Duration.ofSeconds(30).minusNanos(1).toNanos());
        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("second");
        assertThat(audited).extracting(Audit.Entry::model).containsOnly("second");
        assertThat(metered).extracting(Metering.Use::model).containsExactly("second");
        assertThat(telemetry.spans).extracting(span -> span.model).containsExactly("second");
        assertThat(telemetry.counted).extracting(TelemetryPort.ModelCall::model).containsExactly("second");
        assertThat(output.getOut().lines().filter(line -> line.contains("goes on to")))
                .as("one for each answer before, none for the answer that skipped the model").hasSize(4);
        assertThat(output).as("the answer that skipped the model did not fail").doesNotContain("failed with the model(s)");
        calls.clear();

        clock.addAndGet(1);
        down.set(false);
        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first");
        assertThat(output).contains("The breaker of the model first closes, as its trial call answered: the gateway calls the"
                + " model again");
        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first", "first");
    }

    /**
     * M3-12-3: a trial call that fails opens the breaker again, for 30 s more, and its answer goes on to the next model with
     * no retry. A trial whose call throws leaves the trial to the next answer's call.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aTrialThatFailsGoesOnToTheNextModelAndOneThatThrowsLeavesTheTrialToTheNext(CapturedOutput output) {
        AtomicLong clock = new AtomicLong();
        AtomicBoolean throwing = new AtomicBoolean();
        RoutingGateway.Model first = new RoutingGateway.Model((request, out) -> {
            calls.add(request);
            if (throwing.get()) {
                throw new IllegalStateException("the adapter broke");
            }
            return new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "down", 0, new ModelPort.Usage(1, 0));
        }, DataClass.SENSITIVE, PRICE);
        Gateway gateway = breaking(clock, Map.of("first", first, "second", model("second", DONE, "b")),
                Map.of("chat", route("first", "second")));
        for (int answer = 0; answer < 4; answer++) {
            answer(gateway, ask(gateway, "chat", "Hello"));
        }
        assertThat(output).contains("The breaker of the model first opens,");
        clock.addAndGet(Breakers.OPEN_FOR.toNanos());
        calls.clear();

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(6, 2)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first", "second");
        assertThat(output).contains("The breaker of the model first opens again, as its trial call failed as a model error, ran"
                + " out of time or fell silent: the gateway skips the model for 30 s more");
        calls.clear();
        clock.addAndGet(Breakers.OPEN_FOR.minusNanos(1).toNanos());
        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("second");
        calls.clear();

        clock.addAndGet(1);
        throwing.set(true);
        assertThatThrownBy(() -> answer(gateway, ask(gateway, "chat", "Hello"))).isInstanceOf(IllegalStateException.class)
                .hasMessage("the adapter broke");
        throwing.set(false);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(6, 2)));
        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first", "first", "second");
        assertThat(output.getOut().lines().filter(line -> line.contains("opens again"))).hasSize(2);
        assertThat(output).doesNotContain("closes");
    }

    /**
     * M3-12 decision 6: when the breaker of each model that takes the class is open, the answer fails as a model failure
     * does, with no call at all and no usage: no entries, no metering, no span, no metrics. The log tells that the breakers
     * skipped the models.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anAnswerWhoseModelsAreAllSkippedFailsWithNoCall(CapturedOutput output) {
        ModelPort.Result broke = new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 0, new ModelPort.Usage(1, 0));
        Gateway gateway = breaking(new AtomicLong(), Map.of("first", model("first", broke), "second", model("second", broke)),
                Map.of("chat", route("first", "second")));
        for (int answer = 0; answer < 4; answer++) {
            assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isInstanceOf(Failed.class);
        }
        assertThat(output).contains("The breaker of the model first opens,", "The breaker of the model second opens,")
                .doesNotContain("failed with the model(s)");
        calls.clear();
        audited.clear();
        metered.clear();
        telemetry.spans.clear();
        telemetry.counted.clear();

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Failed(0, new Usage(0, 0)));

        assertThat(calls).isEmpty();
        assertThat(audited).isEmpty();
        assertThat(metered).isEmpty();
        assertThat(telemetry.spans).isEmpty();
        assertThat(telemetry.counted).isEmpty();
        assertThat(output.getOut().lines().filter(line -> line.contains("No model answers"))).singleElement().asString()
                .contains(" WARN ").endsWith("No model answers the task chat, as the breaker of each of its models that take the"
                        + " class is open: [first, second]");
    }

    /**
     * M3-12 decision 6: an answer that fails with a model skipped tells so in the log, whether the model skipped came before
     * the one that failed, or after it, so that the answer had no model left to go on to.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anAnswerThatFailsWithAModelSkippedTellsSo(CapturedOutput output) {
        ModelPort.Result broke = new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 0, new ModelPort.Usage(1, 0));
        ModelPort.Result refused = new ModelPort.Failed(ModelPort.Failed.Kind.REFUSED, "refused", 0, new ModelPort.Usage(2, 0));
        Gateway gateway = breaking(new AtomicLong(), Map.of("first", model("first", broke), "second", model("second", refused),
                "third", model("third", broke)), Map.of("opening", route("first"), "chat", route("first", "second"),
                "late", route("third", "first")));
        for (int answer = 0; answer < 4; answer++) {
            answer(gateway, ask(gateway, "opening", "Hello"));
        }
        assertThat(output).contains("The breaker of the model first opens,");
        calls.clear();

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Failed(0, new Usage(2, 0)));
        assertThat(answer(gateway, ask(gateway, "late", "Hello"))).isEqualTo(new Failed(0, new Usage(3, 0)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("second", "third", "third", "third");
        assertThat(output).contains(
                "The answer to the task chat failed with the model(s) [first] skipped, as their breakers were open",
                "The answer to the task late failed with the model(s) [first] skipped, as their breakers were open");
        assertThat(output.getOut().lines().filter(line -> line.contains("failed with the model(s)"))).hasSize(2)
                .allSatisfy(line -> assertThat(line).contains(" INFO "));
    }

    /**
     * M3-12 decision 5: only a model error, a call that ran out of time or a silence longer than the route allows (point
     * 84) counts against a model. A request or a key it would not take, a limit its service has reached (point 123), a
     * refusal, an interrupt or a cancel counts not at all, so 12 of them leave its breaker closed.
     */
    @Test
    void onlyAModelErrorOrATimeOutOrASilenceCountsAgainstAModel() {
        List<ModelPort.Result> endings = new ArrayList<>();
        for (ModelPort.Failed.Kind kind : ModelPort.Failed.Kind.values()) {
            endings.add(endedAs(kind, new ModelPort.Usage(1, 0)));
        }
        endings.add(new ModelPort.Cancelled(new ModelPort.Usage(1, 0)));
        for (ModelPort.Result ending : endings) {
            calls.clear();
            Gateway gateway = breaking(new AtomicLong(), Map.of("m", model("m", ending)), Map.of("chat", route("m")));
            for (int answer = 0; answer < 12; answer++) {
                answer(gateway, ask(gateway, "chat", "Hello"));
            }
            int made = switch (ending) {
                // Three calls an answer, the 10th of which opens the breaker, with no retry after it; then none.
                case ModelPort.Failed failed when failed.kind() == ModelPort.Failed.Kind.MODEL_ERROR -> 10;
                // A call an answer, the 10th of which opens the breaker; then none.
                case ModelPort.Failed failed when failed.kind() == ModelPort.Failed.Kind.TIMED_OUT
                        || failed.kind() == ModelPort.Failed.Kind.SILENT -> 10;
                // Three calls an answer, all of them made.
                case ModelPort.Failed failed when failed.kind() == ModelPort.Failed.Kind.RATE_LIMITED -> 36;
                default -> 12;
            };
            assertThat(calls).as(ending.toString()).hasSize(made);
        }
    }

    /**
     * Point 123: the calls of one tenant may use up what the model's service takes in a minute. The service then turns
     * calls away, but it is there: its breaker, which every tenant's calls share, stays closed, however many it turns away.
     * Each answer meanwhile goes on to the next model at once, with no wait and no retry, and the first answer that the
     * service has room for, another tenant's here, has its first model again.
     */
    @Test
    void aLimitOneTenantReachedAtAModelsServiceSkipsTheModelForNobody() {
        AtomicBoolean full = new AtomicBoolean(true);
        List<Integer> waits = new CopyOnWriteArrayList<>();
        Gateway gateway = new RoutingGateway(retry -> {
                    waits.add(retry);
                    return Duration.ZERO;
                }, Map.of("first", failingWhile("first", full, ModelPort.Failed.Kind.RATE_LIMITED), "second", model("second", DONE, "b")),
                Map.of("chat", route("first", "second")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);
        for (int answer = 0; answer < 12; answer++) {
            calls.clear();
            assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isInstanceOf(Completed.class);
            assertThat(calls).extracting(ModelPort.Request::model).as("answer " + answer).containsExactly("first", "second");
        }
        assertThat(waits).isEmpty();
        full.set(false);
        calls.clear();

        Checked others = (Checked) gateway.checkInput(OTHER_TENANT, "chat", "Hello");
        assertThat(answer(gateway, new Request("chat", List.of(new Turn(Role.USER, "Hello")), NEVER, DataClass.PUBLIC, others,
                MESSAGE))).isInstanceOf(Completed.class);

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first");
    }

    /**
     * Point 123: while the breaker of each model after it is open, a model whose service has reached its limit is tried
     * again, as one that failed is, since that is the best chance the answer has. The service has room at the second try here.
     */
    @Test
    void aModelAtItsLimitIsTriedAgainWhileNoOtherModelTakesTheAnswer() {
        ModelPort.Result broke = new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 0, new ModelPort.Usage(1, 0));
        AtomicInteger asked = new AtomicInteger();
        RoutingGateway.Model first = new RoutingGateway.Model((request, out) -> {
            calls.add(request);
            if (asked.incrementAndGet() == 1) {
                return new ModelPort.Failed(ModelPort.Failed.Kind.RATE_LIMITED, "full", 0, new ModelPort.Usage(0, 0));
            }
            out.text("a");
            return DONE;
        }, DataClass.SENSITIVE, PRICE);
        Gateway gateway = breaking(new AtomicLong(), Map.of("first", first, "second", model("second", broke)),
                Map.of("opening", route("second"), "chat", route("first", "second")));
        for (int answer = 0; answer < 4; answer++) {
            answer(gateway, ask(gateway, "opening", "Hello"));
        }
        calls.clear();

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first", "first");
    }

    /**
     * Point 123: with every model at its limit, each is asked once and only the last one again, as no model comes after it.
     * That the breaker of the one before is closed too leaves the answer no other: it does not go back.
     */
    @Test
    void withEveryModelAtItsLimitOnlyTheLastOneIsTriedAgain() {
        ModelPort.Result full = new ModelPort.Failed(ModelPort.Failed.Kind.RATE_LIMITED, "full", 0, new ModelPort.Usage(0, 0));
        Gateway gateway = new RoutingGateway(NO_WAIT, Map.of("first", model("first", full), "second", model("second", full)),
                Map.of("chat", route("first", "second")), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, OUTSIDE);

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Failed(0, new Usage(0, 0)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first", "second", "second", "second");
    }

    /**
     * M3-12 decision 5: an answer the output check stopped counts as the model's answer, as the model was answering, though
     * the model, told to stop, ends as cancelled, as a real one does: 5 such answers and 6 time-outs are 6 failures of 11
     * calls, which open the breaker.
     */
    @Test
    void anAnswerTheOutputCheckStoppedCountsAsTheModelsAnswer() {
        AtomicInteger made = new AtomicInteger();
        RoutingGateway.Model scripted = new RoutingGateway.Model((request, out) -> {
            calls.add(request);
            int call = made.incrementAndGet();
            if (call > 5 && call <= 10) {
                out.text("a secret");
                assertThat(request.cancellation().requested()).as("the check stopped the answer").isTrue();
                return new ModelPort.Cancelled(new ModelPort.Usage(1, 1));
            }
            return new ModelPort.Failed(ModelPort.Failed.Kind.TIMED_OUT, "slow", 0, new ModelPort.Usage(1, 0));
        }, DataClass.SENSITIVE, PRICE);
        AtomicLong clock = new AtomicLong();
        Gateway gateway = new RoutingGateway(NO_WAIT, clock::get, Map.of("m", scripted), Map.of("chat", route("m")),
                outputs((task, mode, instructions) -> stoppingAt("secret", new ArrayList<>())), audit, metering, budgets, telemetry,
                TENANT_CALLS, OUTSIDE);
        List<Result> results = new ArrayList<>();

        for (int answer = 0; answer < 12; answer++) {
            results.add(answer(gateway, ask(gateway, "chat", "Hello")));
        }

        assertThat(results.subList(5, 10)).allSatisfy(result -> assertThat(result).isInstanceOf(Gateway.OutputBlocked.class));
        assertThat(calls).as("the 12th answer skips the model").hasSize(11);
        assertThat(results.get(11)).isEqualTo(new Failed(0, new Usage(0, 0)));
    }

    /** M3-12 decision 5: each gateway's breakers are its own, as each instance has its own gateway: they share nothing. */
    @Test
    void eachGatewayHasBreakersOfItsOwn() {
        ModelPort.Result slow = new ModelPort.Failed(ModelPort.Failed.Kind.TIMED_OUT, "slow", 0, new ModelPort.Usage(1, 0));
        Map<String, RoutingGateway.Model> models = Map.of("m", model("m", slow));
        AtomicLong clock = new AtomicLong();
        Gateway one = breaking(clock, models, Map.of("chat", route("m")));
        Gateway other = breaking(clock, models, Map.of("chat", route("m")));
        for (int answer = 0; answer < 10; answer++) {
            answer(one, ask(one, "chat", "Hello"));
        }
        calls.clear();

        answer(one, ask(one, "chat", "Hello"));
        answer(other, ask(other, "chat", "Hello"));

        assertThat(calls).as("only the other gateway calls the model").hasSize(1);
    }

    /**
     * M3-12-3: a model whose breaker other answers opened while this answer waited to try it again is skipped then, and the
     * next model has retries of its own, as it has after a model the answer gave up on.
     */
    @Test
    void aModelSkippedAfterTheWaitForItsRetryLeavesTheNextModelItsOwnRetries() {
        ModelPort.Result broke = new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "broke", 0, new ModelPort.Usage(1, 0));
        AtomicReference<Gateway> gateway = new AtomicReference<>();
        AtomicBoolean waited = new AtomicBoolean();
        gateway.set(new RoutingGateway(retry -> {
                    // While the answer waits for its first retry, three others fail the first model nine times more.
                    if (!waited.getAndSet(true)) {
                        for (int answer = 0; answer < 3; answer++) {
                            answer(gateway.get(), ask(gateway.get(), "opening", "Hello"));
                        }
                    }
                    return Duration.ZERO;
                }, () -> 0L, Map.of("first", model("first", broke), "second", model("second", broke)),
                Map.of("chat", route("first", "second"), "opening", route("first")), PASSING, audit, metering, budgets, telemetry,
                TENANT_CALLS, OUTSIDE));

        assertThat(answer(gateway.get(), ask(gateway.get(), "chat", "Hello"))).isEqualTo(new Failed(0, new Usage(4, 0)));

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("first", "first", "first", "first", "first",
                "first", "first", "first", "first", "first", "second", "second", "second");
    }

    /**
     * A model that takes these steps in turn, each a piece it sends or some milliseconds in which it sends nothing and looks,
     * as the adapters do, whether the call is to stop; then it completes.
     */
    private RoutingGateway.Model pausing(String name, Object... steps) {
        return new RoutingGateway.Model((request, output) -> {
            events.add("model " + name);
            calls.add(request);
            for (Object step : steps) {
                if (step instanceof Integer millis) {
                    for (long until = System.nanoTime() + millis * 1_000_000L; System.nanoTime() - until < 0; pause(Duration.ofMillis(1))) {
                        if (request.cancellation().requested()) {
                            return new ModelPort.Cancelled(new ModelPort.Usage(3, 1));
                        }
                    }
                } else {
                    output.text((String) step);
                }
            }
            return DONE;
        }, DataClass.SENSITIVE, PRICE);
    }

    /** A route to these models, which may be silent for so long while another of them can answer instead (point 84). */
    private static Route silentFor(int millis, String... models) {
        return new Route(List.of(models), MINUTE, Duration.ofMillis(millis), CheckMode.SENTENCE, prompts(List.of(models)));
    }

    private RoutingGateway routed(Route route, Checks checks, Map<String, RoutingGateway.Model> models) {
        return new RoutingGateway(NO_WAIT, () -> 0L, models, Map.of("chat", route), checks, audit, metering, budgets, telemetry,
                TENANT_CALLS, OUTSIDE);
    }

    /**
     * Point 84: a model that sends nothing for longer than its route allows is stopped, and the next model answers, not the
     * same one again. The call counts as failed for its silence, with what it used; the log says so.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aModelThatSendsNothingLeavesTheAnswerToTheNext(CapturedOutput output) {
        Gateway gateway = routed(silentFor(200, "mute", "next"), PASSING,
                Map.of("mute", pausing("mute", 30_000), "next", model("next", DONE, "b")));
        long asked = System.nanoTime();

        Result result = answer(gateway, ask(gateway, "chat", "Hello"));

        assertThat(Duration.ofNanos(System.nanoTime() - asked)).isBetween(Duration.ofMillis(200), Duration.ofSeconds(10));
        assertThat(events).containsExactly("model mute", "model next", "caller b");
        assertThat(result).isEqualTo(new Completed(new Usage(3 + 5, 1 + 2)));
        assertThat(audited).extracting(Audit.Entry::model, Audit.Entry::event).containsExactly(tuple("mute", Audit.Event.MODEL_CALLED),
                tuple("mute", Audit.Event.FAILED), tuple("next", Audit.Event.MODEL_CALLED), tuple("next", Audit.Event.COMPLETED));
        assertThat(metered).extracting(Metering.Use::model, Metering.Use::inputTokens).containsExactly(tuple("mute", 3L), tuple("next", 5L));
        assertThat(telemetry.counted).extracting(TelemetryPort.ModelCall::errorType).containsExactly("silent", null);
        assertThat(output).contains("The model mute failed the task chat with the prompt chat/test/v1 after 0 piece(s): SILENT"
                + " (It sent nothing for PT0.2S)");
    }

    /** Point 84: so does a model that stalls while the check still holds all it sent, so that nothing of it goes out. */
    @Test
    void aModelThatStallsBeforeAnythingWentOutLeavesTheAnswerToTheNext() {
        Gateway gateway = routed(silentFor(2_000, "stalls", "next"), outputs((task, mode, instructions) -> holding(new StringBuilder())),
                Map.of("stalls", pausing("stalls", "half", 100, " a word", 30_000), "next", model("next", DONE, "whole")));
        long asked = System.nanoTime();

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isInstanceOf(Completed.class);

        assertThat(Duration.ofNanos(System.nanoTime() - asked)).as("no longer than while another can answer")
                .isBetween(Duration.ofMillis(2_000), Duration.ofMillis(5_900));
        assertThat(events).containsExactly("model stalls", "model next", "caller whole");
    }

    /**
     * Point 84: once a part of the answer went out, no other model can answer instead, so a pause may be three times as long.
     * One longer than that ends the answer as failed, and no other model is asked.
     */
    @Test
    void aModelThatStallsAfterAPartWentOutGetsThreeTimesAsLong() {
        Gateway gateway = routed(silentFor(500, "stalls", "next"), PASSING,
                Map.of("stalls", pausing("stalls", "a", 700, "b", 30_000), "next", model("next", DONE, "x")));
        long asked = System.nanoTime();

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isEqualTo(new Failed(2, new Usage(3, 1)));

        assertThat(Duration.ofNanos(System.nanoTime() - asked)).isBetween(Duration.ofMillis(2_200), Duration.ofSeconds(15));
        assertThat(events).containsExactly("model stalls", "caller a", "caller b");
    }

    /** Point 84: the last model there is gets three times as long, as a slow answer is better than none; then it fails too. */
    @Test
    void theLastModelGetsThreeTimesAsLong() {
        Gateway slow = routed(silentFor(500, "slow"), PASSING, Map.of("slow", pausing("slow", 700, "late")));
        Gateway mute = routed(silentFor(100, "first", "last"), PASSING,
                Map.of("first", pausing("first", 30_000), "last", pausing("last", 30_000)));

        assertThat(answer(slow, ask(slow, "chat", "Hello"))).isInstanceOf(Completed.class);
        assertThat(answer(mute, ask(mute, "chat", "Hello"))).isEqualTo(new Failed(0, new Usage(6, 2)));

        assertThat(events).containsExactly("model slow", "caller late", "model first", "model last");
    }

    /**
     * Point 84: silences count for a model's breaker as failures do, so after ten of them answers skip the model. And a
     * model whose only fallback is skipped so is the last there is.
     */
    @Test
    void aSilentModelIsSkippedAndOneBeforeASkippedModelIsTheLast() {
        ModelPort slow = pausing("slow", 1_200, "late").port();
        Gateway gateway = new RoutingGateway(NO_WAIT, () -> 0L, Map.of("mute", pausing("mute", 30_000),
                        "slow", new RoutingGateway.Model(slow, DataClass.SENSITIVE, PRICE)),
                Map.of("opening", silentFor(10, "mute"), "chat", silentFor(600, "slow", "mute")), PASSING, audit, metering, budgets,
                telemetry, TENANT_CALLS, OUTSIDE);
        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).as("mute can still answer instead of slow").isInstanceOf(Failed.class);
        for (int answer = 0; answer < 9; answer++) {
            assertThat(answer(gateway, ask(gateway, "opening", "Hello"))).isInstanceOf(Failed.class);
        }
        events.clear();

        assertThat(answer(gateway, ask(gateway, "opening", "Hello"))).isEqualTo(new Failed(0, new Usage(0, 0)));
        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isInstanceOf(Completed.class);

        assertThat(events).containsExactly("model slow", "caller late");
    }

    /**
     * Point 84: once a part of the answer went out, waiting longer is for the rest of it, which a model whose breaker has
     * opened by then does not send any more. So its answers wait no longer than its route's silence: were they to wait three
     * times as long, they would hold the instance's places while new questions are turned away.
     */
    @Test
    void anAnswerThatStallsWaitsNoLongerOnceItsModelsBreakerIsOpen() {
        AtomicReference<Gateway> gateway = new AtomicReference<>();
        ModelPort stalling = pausing("stalls", "a", 30_000).port();
        RoutingGateway.Model breaking = new RoutingGateway.Model((request, output) -> {
            if (request.turns().getLast().text().equals("fail")) {
                return new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "it broke", 0, new ModelPort.Usage(0, 0));
            }
            for (int failing = 0; failing < 4; failing++) {
                assertThat(answer(gateway.get(), ask(gateway.get(), "opening", "fail"))).isInstanceOf(Failed.class);
            }
            return stalling.generate(request, output);
        }, DataClass.SENSITIVE, PRICE);
        gateway.set(new RoutingGateway(NO_WAIT, () -> 0L, Map.of("stalls", breaking, "next", model("next", DONE, "x")),
                Map.of("opening", silentFor(2_000, "stalls"), "chat", silentFor(2_000, "stalls", "next")), PASSING, audit, metering, budgets,
                telemetry, TENANT_CALLS, OUTSIDE));
        long asked = System.nanoTime();

        assertThat(answer(gateway.get(), ask(gateway.get(), "chat", "Hello"))).isInstanceOf(Failed.class);

        assertThat(Duration.ofNanos(System.nanoTime() - asked)).isBetween(Duration.ofMillis(2_000), Duration.ofMillis(5_900));
        assertThat(events).containsExactly("model stalls", "caller a");
    }

    /** Point 84: whether another model can answer instead is asked when the silence has lasted, not when the call starts. */
    @Test
    void aModelWhoseLastFallbackIsSkippedByThenIsTheLast() {
        AtomicReference<Gateway> gateway = new AtomicReference<>();
        ModelPort slow = pausing("slow", 1_200, "late").port();
        RoutingGateway.Model outlasting = new RoutingGateway.Model((request, output) -> {
            for (int failing = 0; failing < 4; failing++) {
                assertThat(answer(gateway.get(), ask(gateway.get(), "opening", "Hello"))).isInstanceOf(Failed.class);
            }
            return slow.generate(request, output);
        }, DataClass.SENSITIVE, PRICE);
        gateway.set(new RoutingGateway(NO_WAIT, () -> 0L, Map.of("slow", outlasting, "broken", model("broken",
                        new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "it broke", 0, new ModelPort.Usage(0, 0)))),
                Map.of("opening", silentFor(600, "broken"), "chat", silentFor(600, "slow", "broken")), PASSING, audit, metering, budgets,
                telemetry, TENANT_CALLS, OUTSIDE));

        assertThat(answer(gateway.get(), ask(gateway.get(), "chat", "Hello"))).isInstanceOf(Completed.class);

        assertThat(events).endsWith("model slow", "caller late");
    }

    /**
     * Point 110: once a fallback's breaker lets its trial in, one of the answers that wait for a slow model takes it, and
     * the others wait on (point 84): were all to leave at that moment, the others would find no model left and fail, though
     * their model was about to answer. The trial here answers only once all the others ended, so none can follow it; and the
     * slow model needs a moment to stop, as a real one's connection does, in which an answer that left with no place held
     * would find it taken.
     */
    @Test
    void oneOfTheAnswersThatWaitTriesTheFallbackAndTheOthersWaitOn() throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicBoolean down = new AtomicBoolean(true);
        CountDownLatch others = new CountDownLatch(3);
        ModelPort pausing = pausing("slow", 2_500, "late").port();
        RoutingGateway.Model slow = new RoutingGateway.Model((request, output) -> {
            ModelPort.Result result = pausing.generate(request, output);
            if (result instanceof ModelPort.Cancelled) {
                pause(Duration.ofMillis(300));
            }
            return result;
        }, DataClass.SENSITIVE, PRICE);
        RoutingGateway.Model back = new RoutingGateway.Model((request, output) -> {
            if (down.get()) {
                return new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "it broke", 0, new ModelPort.Usage(0, 0));
            }
            calls.add(request);
            try {
                assertThat(others.await(20, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            output.text("back");
            return DONE;
        }, DataClass.SENSITIVE, PRICE);
        Gateway gateway = breaking(clock, Map.of("slow", slow, "back", back),
                Map.of("opening", silentFor(1_000, "back"), "chat", silentFor(1_000, "slow", "back")));
        openTheBreakerOf(gateway, "opening");
        down.set(false);
        clock.addAndGet(Breakers.OPEN_FOR.toNanos());

        List<String> texts = new CopyOnWriteArrayList<>();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Result>> answers = new ArrayList<>();
            for (int each = 0; each < 4; each++) {
                answers.add(threads.submit(() -> {
                    StringBuilder text = new StringBuilder();
                    Result result = gateway.answer(ask(gateway, "chat", "Hello"), text::append);
                    texts.add(text.toString());
                    others.countDown();
                    return result;
                }));
            }
            for (Future<Result> answer : answers) {
                assertThat(answer.get(30, TimeUnit.SECONDS)).isInstanceOf(Completed.class);
            }
        }

        assertThat(texts).containsExactlyInAnyOrder("late", "late", "late", "back");
    }

    /**
     * Point 110: the answer goes to the fallback whose trial it holds, past one that takes no call yet, after the route's
     * silence and not three times as long.
     */
    @Test
    void anAnswerGoesToTheFallbackWhoseTrialItHolds() {
        AtomicLong clock = new AtomicLong();
        AtomicBoolean down = new AtomicBoolean(true);
        Gateway gateway = breaking(clock, Map.of("mute", pausing("mute", 30_000), "shut", downWhile("shut", new AtomicBoolean(true)),
                "back", downWhile("back", down)), Map.of("opening", silentFor(1_000, "back"), "shutting", silentFor(1_000, "shut"),
                "chat", silentFor(1_000, "mute", "shut", "back")));
        openTheBreakerOf(gateway, "opening");
        clock.addAndGet(Breakers.OPEN_FOR.toNanos());
        openTheBreakerOf(gateway, "shutting");
        down.set(false);
        calls.clear();
        long asked = System.nanoTime();

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isInstanceOf(Completed.class);

        assertThat(Duration.ofNanos(System.nanoTime() - asked)).isBetween(Duration.ofMillis(1_000), Duration.ofMillis(2_900));
        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("mute", "back");
    }

    /**
     * Point 110: a trial that an answer holds and does not need goes to the next answer. A model may end its answer just as
     * it is to stop for its silence, and whoever looks may look once more after the call.
     */
    @Test
    void aTrialThatIsNotNeededIsLeftToTheNextAnswer() {
        for (boolean once : new boolean[] {true, false}) {
            AtomicLong clock = new AtomicLong();
            AtomicBoolean down = new AtomicBoolean(true);
            AtomicReference<ModelPort.Request> asked = new AtomicReference<>();
            RoutingGateway.Model ending = new RoutingGateway.Model((request, output) -> {
                asked.set(request);
                while (once && !request.cancellation().requested()) {
                    pause(Duration.ofMillis(1));
                }
                if (once) {
                    output.text("just in time");
                }
                return DONE;
            }, DataClass.SENSITIVE, PRICE);
            Gateway gateway = breaking(clock, Map.of("ending", ending, "back", downWhile("back", down)),
                    Map.of("opening", silentFor(200, "back"), "chat", silentFor(200, "ending", "back")));
            openTheBreakerOf(gateway, "opening");
            down.set(false);
            clock.addAndGet(Breakers.OPEN_FOR.toNanos());

            assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isInstanceOf(Completed.class);
            pause(Duration.ofMillis(250));
            asked.get().cancellation().requested();

            assertThat(answer(gateway, ask(gateway, "opening", "Hello"))).as("the trial is free, looked at once: " + once)
                    .isInstanceOf(Completed.class);
        }
    }

    /**
     * Point 110: a model that fails just as it is to stop for its silence is tried again, as after any model error, and the
     * place that the answer held at the next model goes back.
     */
    @Test
    void aModelThatFailsJustThenIsTriedAgain() {
        AtomicBoolean again = new AtomicBoolean();
        RoutingGateway.Model failing = new RoutingGateway.Model((request, output) -> {
            calls.add(request);
            if (again.getAndSet(true)) {
                return DONE;
            }
            while (!request.cancellation().requested()) {
                pause(Duration.ofMillis(1));
            }
            return new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "it broke", 0, new ModelPort.Usage(0, 0));
        }, DataClass.SENSITIVE, PRICE);
        Gateway gateway = routed(silentFor(200, "failing", "next"), PASSING, Map.of("failing", failing, "next", model("next", DONE)));

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isInstanceOf(Completed.class);

        assertThat(calls).extracting(ModelPort.Request::model).containsExactly("failing", "failing");
    }

    /** Point 110: nor does an answer keep the trial that its caller stops just then. */
    @Test
    void anAnswerThatStopsLeavesTheTrialToTheNext() {
        AtomicLong clock = new AtomicLong();
        AtomicBoolean down = new AtomicBoolean(true);
        BooleanSupplier stop = () -> audited.stream()
                .anyMatch(entry -> entry.event() == Audit.Event.FAILED && "mute".equals(entry.model()));
        RoutingGateway.Model mute = new RoutingGateway.Model((request, output) -> {
            while (!request.cancellation().requested()) {
                pause(Duration.ofMillis(1));
            }
            return new ModelPort.Cancelled(new ModelPort.Usage(0, 0));
        }, DataClass.SENSITIVE, PRICE);
        Gateway gateway = breaking(clock, Map.of("mute", mute, "back", downWhile("back", down)),
                Map.of("opening", silentFor(200, "back"), "chat", silentFor(200, "mute", "back")));
        openTheBreakerOf(gateway, "opening");
        down.set(false);
        clock.addAndGet(Breakers.OPEN_FOR.toNanos());

        assertThat(answer(gateway, new Request("chat", List.of(new Turn(Role.USER, "Hello")), stop::getAsBoolean, DataClass.PUBLIC,
                checked(gateway, "chat", "Hello"), MESSAGE))).isInstanceOf(Failed.class);

        assertThat(answer(gateway, ask(gateway, "opening", "Hello"))).isInstanceOf(Completed.class);
    }

    /** Ten calls of a route's only model that fail, after which its breaker is open. */
    private void openTheBreakerOf(Gateway gateway, String task) {
        for (int failing = 0; failing < 4; failing++) {
            assertThat(answer(gateway, ask(gateway, task, "Hello"))).isInstanceOf(Failed.class);
        }
    }

    /**
     * Point 84: a trial is to show whether its model answers again, so the breaker that it holds open is no reason to wait
     * less for it. One that pauses after a part went out gets three times the silence, as a call does whose model's breaker
     * has not opened since it began. Cut off, it would hold the breaker open for 30 s more.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aTrialThatPausesAfterAPartWentOutIsWaitedFor(CapturedOutput output) {
        AtomicLong clock = new AtomicLong();
        AtomicBoolean down = new AtomicBoolean(true);
        ModelPort back = pausing("back", "a", 900, "b").port();
        RoutingGateway.Model flaky = new RoutingGateway.Model((request, out) -> {
            if (down.get()) {
                return new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "it broke", 0, new ModelPort.Usage(0, 0));
            }
            return back.generate(request, out);
        }, DataClass.SENSITIVE, PRICE);
        Gateway gateway = breaking(clock, Map.of("flaky", flaky), Map.of("chat", silentFor(600, "flaky")));
        for (int failing = 0; failing < 4; failing++) {
            assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isInstanceOf(Failed.class);
        }
        down.set(false);
        clock.addAndGet(Breakers.OPEN_FOR.toNanos());

        assertThat(answer(gateway, ask(gateway, "chat", "Hello"))).isInstanceOf(Completed.class);

        assertThat(events).endsWith("model back", "caller a", "caller b");
        assertThat(output.getOut()).doesNotContain("opens again").contains("closes, as its trial call answered");
    }

    /**
     * Point 84: a route cut down to one of its models, as the evals ask each alone, waits for it just as long as the whole
     * route does. Else a model that production drops would pass them.
     */
    @Test
    void aRouteCutToOneModelWaitsForItAsLongAsTheWholeRoute() {
        Route route = silentFor(500, "first", "last");

        assertThat(route.withOnly("first")).isEqualTo(new Route(List.of("first"), MINUTE, Duration.ofMillis(500).dividedBy(3),
                CheckMode.SENTENCE, prompts(List.of("first"))));
        assertThat(route.withOnly("last")).isEqualTo(silentFor(500, "last"));
        Gateway alone = routed(route.withOnly("first"), PASSING, Map.of("first", pausing("first", 700, "late")));
        assertThat(answer(alone, ask(alone, "chat", "Hello"))).isInstanceOf(Failed.class);
        assertThatThrownBy(() -> route.withOnly("other")).isInstanceOf(IllegalArgumentException.class);
    }

    /** Point 84: while the caller takes a piece, however long it needs for it, the model is not waited for. */
    @Test
    void theTimeTheCallerTakesForAPieceIsNoSilence() throws Exception {
        assertThatNoSilenceIsSeen(PASSING, piece -> pause(Duration.ofMillis(1_000)));
    }

    /** Point 84: nor while a piece is checked. */
    @Test
    void theTimeTheCheckTakesForAPieceIsNoSilence() throws Exception {
        assertThatNoSilenceIsSeen(outputs((task, mode, instructions) -> new Checks.Output() {
            @Override
            public Checks.Verdict piece(String piece) {
                pause(Duration.ofMillis(1_000));
                return new Checks.Release(piece);
            }

            @Override
            public Checks.Verdict end() {
                return new Checks.Release("");
            }
        }), piece -> { });
    }

    /** An answer of two pieces, each of which this side needs longer for than the model may be silent. */
    private void assertThatNoSilenceIsSeen(Checks checks, Gateway.Output caller) {
        AtomicBoolean stopped = new AtomicBoolean();
        RoutingGateway.Model watched = new RoutingGateway.Model((request, output) -> {
            Thread watcher = Thread.ofVirtual().start(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    stopped.compareAndSet(false, request.cancellation().requested());
                    pause(Duration.ofMillis(1));
                }
            });
            output.text("a");
            output.text("b");
            watcher.interrupt();
            return DONE;
        }, DataClass.SENSITIVE, PRICE);
        Gateway gateway = routed(silentFor(700, "watched", "next"), checks, Map.of("watched", watched, "next", model("next", DONE)));

        assertThat(gateway.answer(ask(gateway, "chat", "Hello"), caller)).isInstanceOf(Completed.class);

        assertThat(stopped).as("the call was to stop").isFalse();
    }

    /** Point 84: an answer that its caller stops while the model is silent is cancelled, not failed, and no other model is asked. */
    @Test
    void aCancelDuringASilenceIsACancel() {
        Gateway gateway = routed(silentFor(20_000, "mute", "next"), PASSING,
                Map.of("mute", pausing("mute", 30_000), "next", model("next", DONE, "x")));
        long until = System.nanoTime() + Duration.ofMillis(100).toNanos();

        Result result = answer(gateway, new Request("chat", List.of(new Turn(Role.USER, "Hello")), () -> System.nanoTime() - until >= 0,
                DataClass.PUBLIC, checked(gateway, "chat", "Hello"), MESSAGE));

        assertThat(result).isEqualTo(new Cancelled(new Usage(3, 1)));
        assertThat(events).containsExactly("model mute");
    }

    /** Point 84: and so is one that its caller stops just as the silence has lasted too long, which its model's breaker does not count. */
    @Test
    void aCancelThatComesWithATooLongSilenceIsACancel() {
        AtomicBoolean cancelled = new AtomicBoolean();
        RoutingGateway.Model mute = new RoutingGateway.Model((request, output) -> {
            while (!request.cancellation().requested()) {
                pause(Duration.ofMillis(1));
            }
            cancelled.set(true);
            return new ModelPort.Cancelled(new ModelPort.Usage(3, 0));
        }, DataClass.SENSITIVE, PRICE);
        Gateway gateway = routed(silentFor(50, "mute", "next"), PASSING, Map.of("mute", mute, "next", model("next", DONE, "x")));

        Result result = answer(gateway, new Request("chat", List.of(new Turn(Role.USER, "Hello")), cancelled::get, DataClass.PUBLIC,
                checked(gateway, "chat", "Hello"), MESSAGE));

        assertThat(result).isEqualTo(new Cancelled(new Usage(3, 0)));
        assertThat(events).as("no other model was asked").isEmpty();
    }

    /** Point 84: a route allows a silence above zero and no longer than the time it gives an answer; one that names none, all of it. */
    @Test
    void aRoutesSilenceIsAboveZeroAndWithinItsTime() {
        assertThat(route("m").silence()).isEqualTo(MINUTE);
        assertThat(new Route(List.of("m"), Duration.ofSeconds(3), CheckMode.FULL, prompts(List.of("m"))).silence())
                .isEqualTo(Duration.ofSeconds(3));
        for (Duration silence : new Duration[] {null, Duration.ZERO, Duration.ofSeconds(-1), MINUTE.plusNanos(1)}) {
            assertThatThrownBy(() -> new Route(List.of("m"), MINUTE, silence, CheckMode.FULL, prompts(List.of("m"))))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith("A route allows a silence above zero");
        }
    }

    /** Sleeps on a model's thread, as a slow model takes its time. */
    private static void pause(Duration time) {
        try {
            Thread.sleep(time);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * A model's failure of this kind before anything of its answer went out; a key its service would not take comes
     * with the status the service answered, as it always does (point 53-5-4-1).
     */
    private static ModelPort.Failed endedAs(ModelPort.Failed.Kind kind, ModelPort.Usage usage) {
        Integer status = kind == ModelPort.Failed.Kind.KEY_REFUSED ? 401 : null;
        return new ModelPort.Failed(kind, "ended as " + kind, 0, usage, status);
    }

    /** The messages of the log's ERROR lines, in order. */
    private static List<String> errorLines(CapturedOutput log) {
        return log.toString().lines().filter(line -> line.contains(" ERROR "))
                .map(line -> line.substring(line.indexOf(" -- ") + 4)).toList();
    }

    /** Checks that block a text with this word by test_rule, pass every other text, and let every piece out as it is. */
    private static Checks blocking(String word) {
        return new Checks() {
            @Override
            public Input input(String task, String text) {
                return text.contains(word) ? new Checks.Blocked("test_rule") : new Checks.Passed(DataClass.PUBLIC);
            }

            @Override
            public String masked(String text) {
                return text;
            }

            @Override
            public Output output(String task, CheckMode mode, String instructions) {
                return AS_IT_IS;
            }
        };
    }

    /** How a test opens the output check of each answer. */
    @FunctionalInterface
    private interface Outputs {

        Checks.Output open(String task, CheckMode mode, String instructions);
    }

    /** Checks that pass every text, find no personal data, mask nothing, and open each answer's output check so. */
    private static Checks outputs(Outputs outputs) {
        return new Checks() {
            @Override
            public Input input(String task, String text) {
                return new Passed(DataClass.PUBLIC);
            }

            @Override
            public String masked(String text) {
                return text;
            }

            @Override
            public Output output(String task, CheckMode mode, String instructions) {
                return outputs.open(task, mode, instructions);
            }
        };
    }

    /** An output check that holds everything and lets it all out at the end. */
    private static Checks.Output holding(StringBuilder held) {
        return new Checks.Output() {
            @Override
            public Checks.Verdict piece(String piece) {
                held.append(piece);
                return new Checks.Release("");
            }

            @Override
            public Checks.Verdict end() {
                return new Checks.Release(held.toString());
            }
        };
    }

    /** An output check that notes each piece, lets it out, and stops the answer at the first piece with this word. */
    private static Checks.Output stoppingAt(String word, List<String> checked) {
        return new Checks.Output() {
            @Override
            public Checks.Verdict piece(String piece) {
                checked.add(piece);
                return piece.contains(word) ? new Checks.Stop("test_rule") : new Checks.Release(piece);
            }

            @Override
            public Checks.Verdict end() {
                return new Checks.Release("");
            }
        };
    }

    /** A model that sends its pieces, but stops as soon as it is told to, as a real one does. */
    private ModelPort listening(String... pieces) {
        return (request, output) -> {
            for (String piece : pieces) {
                if (request.cancellation().requested()) {
                    events.add("model stopped");
                    return new ModelPort.Cancelled(new ModelPort.Usage(5, 2));
                }
                output.text(piece);
            }
            return DONE;
        };
    }

    /** Checks that pass every text, find this class in it, and mask every run of digits as [n]. */
    private static Checks masking(DataClass found) {
        return new Checks() {
            @Override
            public Input input(String task, String text) {
                return new Passed(found);
            }

            @Override
            public String masked(String text) {
                return text.replaceAll("[0-9]+", "[n]");
            }

            @Override
            public Output output(String task, CheckMode mode, String instructions) {
                return AS_IT_IS;
            }
        };
    }

    /**
     * Checks that note what they see, pass every text, find no personal data, and upper-case each piece, so the caller's
     * pieces show they passed the check.
     */
    private Checks noting() {
        return new Checks() {
            @Override
            public Input input(String task, String text) {
                events.add("input " + task + " " + text);
                return new Passed(DataClass.PUBLIC);
            }

            @Override
            public String masked(String text) {
                return text;
            }

            @Override
            public Output output(String task, CheckMode mode, String instructions) {
                return new Output() {
                    @Override
                    public Verdict piece(String piece) {
                        events.add("output " + task + " " + piece);
                        return new Release(piece.toUpperCase(Locale.ROOT));
                    }

                    @Override
                    public Verdict end() {
                        return new Release("");
                    }
                };
            }
        };
    }
}
