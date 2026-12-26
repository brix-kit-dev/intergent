package aie.core.gateway.internal;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.core.gateway.api.Gateway;
import aie.core.gateway.api.Gateway.Checked;
import aie.core.gateway.api.Gateway.Completed;
import aie.core.gateway.api.Gateway.Request;
import aie.core.gateway.api.Gateway.Role;
import aie.core.gateway.api.Gateway.Turn;
import aie.core.gateway.api.ModelKeyChecks.KeyCheck;
import aie.core.gateway.api.ModelKeyChecks.KeyRefused;
import aie.core.gateway.api.ModelKeyChecks.KeyTaken;
import aie.core.gateway.api.ModelKeyChecks.KeyUnchecked;
import aie.core.gateway.api.ModelSpec;
import aie.core.metering.api.Budgets;
import aie.core.metering.api.Metering;
import aie.core.trust.api.Audit;
import aie.core.trust.api.CheckMode;
import aie.core.trust.api.Checks;
import aie.core.trust.api.DataClass;
import aie.ports.ModelPort;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * Point 53-4-2-1: the gateway checks a key that an application brings for a provider with the adapter that checks that
 * provider's keys, and with nothing else of a model call: no input check, no audit, no metering, no budget, no span and no
 * breaker. It does hold one of the tenant's places among the calls under way while the check is under way (M3-6-3).
 */
@ExtendWith(OutputCaptureExtension.class)
class KeyChecksTest {

    private static final String TENANT = "ten_a";
    private static final String OTHER_TENANT = "ten_b";
    private static final Gateway.Caller CALLER = new Gateway.Caller(TENANT, "app_a", "eu_a", "conv_a");
    private static final String PROVIDER = "anthropic";
    private static final String TASK = "chat";
    /** The provider's model that the route calls, which the tests of the places ask with the platform's key. */
    private static final String MODEL = "anthropic/claude-test";
    /** A key that an application brings, made at run time, as no key-shaped text is written in the code. */
    private static final String KEY = "sk-" + "ant-api03-" + "tenant".repeat(8);
    /** Another key, which the provider's adapter takes its time over in the tests of the places. */
    private static final String SLOW_KEY = "sk-" + "ant-api03-" + "slower".repeat(8);
    private static final int TENANT_CALLS = 8;
    private static final Duration TEN_SECONDS = Duration.ofSeconds(10);

    /** Checks that pass every text and every piece as it is, for the model calls that share the places with checks. */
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
            return new Output() {
                @Override
                public Verdict piece(String piece) {
                    return new Release(piece);
                }

                @Override
                public Verdict end() {
                    return new Release("");
                }
            };
        }
    };

    /** The keys the provider's adapter was asked about, in order. */
    private final List<String> asked = new CopyOnWriteArrayList<>();
    /** The longest each of those checks could take, in the same order. */
    private final List<Duration> limits = new CopyOnWriteArrayList<>();
    /** What the provider's adapter answers. */
    private final AtomicReference<ModelPort.KeyCheck> answer = new AtomicReference<>(new ModelPort.KeyTaken());
    /** Lets the adapter answer about {@link #SLOW_KEY}. */
    private final CountDownLatch answering = new CountDownLatch(1);
    /** Opens when the adapter starts on {@link #SLOW_KEY}. */
    private final CountDownLatch asking = new CountDownLatch(1);
    /** The adapter that checks the provider's keys: it notes each key and its limit, and answers as it is told. */
    private final ModelPort.KeyChecker checker = (apiKey, timeout) -> {
        asked.add(apiKey);
        limits.add(timeout);
        if (SLOW_KEY.equals(apiKey)) {
            asking.countDown();
            try {
                assertThat(answering.await(10, SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        return answer.get();
    };
    /** The model calls the route's model got. */
    private final List<ModelPort.Request> calls = new CopyOnWriteArrayList<>();
    /** What the audit, metering and budgets were given or asked, in order: nothing, for a check. */
    private final List<Object> accounted = new CopyOnWriteArrayList<>();
    /** Tracing, which keeps each model call's span and each call it counted. */
    private final RecordingTelemetry telemetry = new RecordingTelemetry();
    private final Audit audit = (entry, content) -> accounted.add(entry);
    private final Metering metering = estimate -> {
        accounted.add(estimate);
        return accounted::add;
    };
    private final Budgets budgets = new Budgets() {
        @Override
        public Standing standing(String tenantId) {
            accounted.add("budget of " + tenantId);
            return new Standing(YearMonth.of(2026, 12), new BigDecimal("100"), false, BigDecimal.ZERO);
        }

        @Override
        public void set(String tenantId, BigDecimal monthlyLimit) {
            throw new UnsupportedOperationException("The gateway never sets a budget");
        }

        @Override
        public Standing ownKeys(String tenantId, String applicationId) {
            throw new UnsupportedOperationException("A key is checked against no budget");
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
    /** Whether a call comes from inside a transaction: not unless a test says so. */
    private volatile boolean insideTx;

    /** A gateway whose route calls the provider's model and which checks the provider's keys with {@link #checker}. */
    private RoutingGateway gateway(int tenantCalls) {
        return gateway(tenantCalls, checker);
    }

    private RoutingGateway gateway(int tenantCalls, ModelPort.KeyChecker keyChecker) {
        RoutingGateway.Model model = new RoutingGateway.Model((request, output) -> {
            calls.add(request);
            output.text("Hi.");
            return new ModelPort.Completed(new ModelPort.Usage(5, 2));
        }, DataClass.SENSITIVE, new ModelSpec.Price(new BigDecimal("3"), new BigDecimal("15")));
        Route route = new Route(List.of(MODEL), Duration.ofMinutes(1), CheckMode.SENTENCE,
                Map.of(MODEL, new Prompt("chat/test/v1", "Answer the test.")));
        return new RoutingGateway(Map.of(MODEL, model), Map.of(PROVIDER, keyChecker), RoutingGateway.Keys.NONE, Map.of(TASK, route),
                PASSING, audit, metering, budgets, telemetry, tenantCalls, () -> insideTx);
    }

    /** The answer to "Hello", checked by the gateway first. */
    private static Gateway.Result hello(Gateway gateway) {
        Checked checked = (Checked) gateway.checkInput(CALLER, TASK, "Hello");
        return gateway.answer(new Request(TASK, List.of(new Turn(Role.USER, "Hello")), () -> false, DataClass.PUBLIC, checked,
                "msg_a"), piece -> { });
    }

    /**
     * The provider's answer comes back as the gateway's own: taken, refused with its reason, or unchecked with its reason
     * and the wait it asked for, if any. The adapter gets the key as the application brought it, and 10 s for the whole
     * check (point 53-4 decision 2).
     */
    @Test
    void eachAnswerOfTheProviderComesBackAsTheGatewaysOwn() {
        RoutingGateway gateway = gateway(TENANT_CALLS);

        assertThat(gateway.checkKey(TENANT, PROVIDER, KEY)).isEqualTo(new KeyTaken());
        answer.set(new ModelPort.KeyRefused("401 authentication_error"));
        assertThat(gateway.checkKey(TENANT, PROVIDER, KEY)).isEqualTo(new KeyRefused("401 authentication_error"));
        answer.set(new ModelPort.KeyUnchecked("429 rate_limit_error", Duration.ofSeconds(23)));
        assertThat(gateway.checkKey(TENANT, PROVIDER, KEY))
                .isEqualTo(new KeyUnchecked("429 rate_limit_error", Duration.ofSeconds(23)));
        answer.set(new ModelPort.KeyUnchecked("HttpTimeoutException", null));
        assertThat(gateway.checkKey(TENANT, PROVIDER, KEY)).isEqualTo(new KeyUnchecked("HttpTimeoutException", null));

        assertThat(asked).containsExactly(KEY, KEY, KEY, KEY);
        assertThat(limits).containsExactly(TEN_SECONDS, TEN_SECONDS, TEN_SECONDS, TEN_SECONDS);
    }

    /**
     * A check is no model call: it reaches neither the input check nor the model, the audit, metering, the budget nor
     * tracing; and no breaker hears of it, so a provider that said nothing twenty times is asked the twenty-first, and its
     * model still answers.
     */
    @Test
    void aCheckIsNoModelCallAndNoBreakerHearsOfIt() {
        RoutingGateway gateway = gateway(TENANT_CALLS);
        answer.set(new ModelPort.KeyUnchecked("500 api_error", null));

        for (int check = 0; check < 21; check++) {
            assertThat(gateway.checkKey(TENANT, PROVIDER, KEY)).isEqualTo(new KeyUnchecked("500 api_error", null));
        }

        assertThat(asked).hasSize(21);
        assertThat(calls).isEmpty();
        assertThat(accounted).isEmpty();
        assertThat(telemetry.spans).isEmpty();
        assertThat(telemetry.counted).isEmpty();
        assertThat(hello(gateway)).isInstanceOf(Completed.class);
        assertThat(calls).hasSize(1);
    }

    /** A check calls a service, so it is refused inside a transaction (A-14), before the provider is asked. */
    @Test
    void aCheckFromInsideATransactionIsRefusedBeforeTheProviderIsAsked() {
        RoutingGateway gateway = gateway(TENANT_CALLS);
        insideTx = true;

        assertThatThrownBy(() -> gateway.checkKey(TENANT, PROVIDER, KEY)).isInstanceOf(IllegalStateException.class)
                .hasMessage("No key is checked inside a database transaction (A-14), so end it first");
        assertThat(asked).isEmpty();
    }

    /**
     * A check needs the tenant, whose place it holds, and a provider for which the gateway has the adapter that checks its
     * keys; a gateway made without any checks none. The provider is not asked.
     */
    @Test
    void aCheckNeedsTheTenantAndAProviderWhoseKeysTheGatewayChecks() {
        RoutingGateway gateway = gateway(TENANT_CALLS);
        RoutingGateway without = new RoutingGateway(Map.of(), Map.of(), PASSING, audit, metering, budgets, telemetry,
                TENANT_CALLS, () -> false);

        assertThatThrownBy(() -> gateway.checkKey(null, PROVIDER, KEY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A check of a key needs the tenant whose application brings it");
        assertThatThrownBy(() -> gateway.checkKey(" ", PROVIDER, KEY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A check of a key needs the tenant whose application brings it");
        assertThatThrownBy(() -> gateway.checkKey(TENANT, "openai", KEY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No model here takes a tenant's key for the provider openai");
        assertThatThrownBy(() -> gateway.checkKey(TENANT, null, KEY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No model here takes a tenant's key for the provider null");
        assertThatThrownBy(() -> without.checkKey(TENANT, PROVIDER, KEY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No model here takes a tenant's key for the provider anthropic");
        assertThat(asked).isEmpty();
    }

    /**
     * A check holds one of the tenant's places among the calls under way while the provider is asked (M3-6-3): with its
     * one place taken by a check, the tenant gets neither another check nor a model call, and the provider is not asked
     * again; another tenant's places are its own; and the place comes back when the check ends.
     */
    @Test
    void aCheckHoldsOneOfTheTenantsPlacesWhileTheProviderIsAsked() throws Exception {
        RoutingGateway gateway = gateway(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<KeyCheck> slow = executor.submit(() -> gateway.checkKey(TENANT, PROVIDER, SLOW_KEY));
            assertThat(asking.await(10, SECONDS)).isTrue();

            assertThat(gateway.checkKey(TENANT, PROVIDER, KEY)).isEqualTo(new Gateway.TooManyCalls());
            assertThat(gateway.checkInput(CALLER, TASK, "Hello")).isEqualTo(new Gateway.TooManyCalls());
            assertThat(gateway.checkKey(OTHER_TENANT, PROVIDER, KEY)).isEqualTo(new KeyTaken());
            answering.countDown();
            assertThat(slow.get(10, SECONDS)).isEqualTo(new KeyTaken());
        } finally {
            answering.countDown();
            executor.shutdownNow();
        }

        assertThat(gateway.checkKey(TENANT, PROVIDER, KEY)).isEqualTo(new KeyTaken());
        assertThat(asked).containsExactly(SLOW_KEY, KEY, KEY);
    }

    /** A tenant whose places a model call holds gets no check either, until the call gives its place back. */
    @Test
    void aTenantWhosePlacesModelCallsHoldHasNoKeyChecked() {
        RoutingGateway gateway = gateway(1);
        Checked held = (Checked) gateway.checkInput(CALLER, TASK, "Hello");

        assertThat(gateway.checkKey(TENANT, PROVIDER, KEY)).isEqualTo(new Gateway.TooManyCalls());
        assertThat(asked).isEmpty();
        held.release();
        assertThat(gateway.checkKey(TENANT, PROVIDER, KEY)).isEqualTo(new KeyTaken());
    }

    /** The place comes back when the adapter throws, as it does for a key it cannot send, and the exception goes on. */
    @Test
    void thePlaceComesBackWhenTheAdapterThrows() {
        RoutingGateway gateway = gateway(1, (apiKey, timeout) -> {
            asked.add(apiKey);
            throw new IllegalArgumentException("A key is printable ASCII without spaces");
        });

        for (int check = 0; check < 2; check++) {
            assertThatThrownBy(() -> gateway.checkKey(TENANT, PROVIDER, "a key")).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A key is printable ASCII without spaces");
        }
        assertThat(asked).hasSize(2);
        assertThat(gateway.checkInput(CALLER, TASK, "Hello")).isInstanceOf(Checked.class);
    }

    /** The log says what the provider answered about whose key, and never the key. */
    @Test
    void theLogSaysWhatTheProviderAnsweredAndNeverTheKey(CapturedOutput output) {
        RoutingGateway gateway = gateway(1);

        gateway.checkKey(TENANT, PROVIDER, KEY);
        answer.set(new ModelPort.KeyRefused("401 authentication_error"));
        gateway.checkKey(TENANT, PROVIDER, KEY);
        answer.set(new ModelPort.KeyUnchecked("429 rate_limit_error", Duration.ofSeconds(23)));
        gateway.checkKey(TENANT, PROVIDER, KEY);
        answer.set(new ModelPort.KeyUnchecked("HttpTimeoutException", null));
        gateway.checkKey(TENANT, PROVIDER, KEY);
        Checked held = (Checked) gateway.checkInput(CALLER, TASK, "Hello");
        gateway.checkKey(TENANT, PROVIDER, KEY);
        held.release();

        assertThat(output.getAll()).contains(
                "The provider anthropic took the key that an application of the tenant ten_a brings",
                "The provider anthropic refused the key that an application of the tenant ten_a brings: 401 authentication_error",
                "The provider anthropic said nothing about the key that an application of the tenant ten_a brings: 429"
                        + " rate_limit_error, and asked to wait 23 s",
                "The provider anthropic said nothing about the key that an application of the tenant ten_a brings:"
                        + " HttpTimeoutException" + System.lineSeparator(),
                "The tenant ten_a has 1 question(s) and model call(s) under way here, as many as it may have at once, so its key"
                        + " for anthropic is not checked now");
        assertThat(output.getAll()).doesNotContain(KEY).doesNotContain("tenanttenant");
    }
}
