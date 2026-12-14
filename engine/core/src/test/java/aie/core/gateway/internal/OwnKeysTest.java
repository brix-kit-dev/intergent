package aie.core.gateway.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.core.gateway.api.Gateway;
import aie.core.gateway.api.Gateway.Checked;
import aie.core.gateway.api.Gateway.Completed;
import aie.core.gateway.api.Gateway.Failed;
import aie.core.gateway.api.Gateway.Request;
import aie.core.gateway.api.Gateway.Result;
import aie.core.gateway.api.Gateway.Role;
import aie.core.gateway.api.Gateway.Turn;
import aie.core.gateway.api.Gateway.Usage;
import aie.core.gateway.api.ModelSpec;
import aie.core.metering.api.Budgets;
import aie.core.metering.api.Metering;
import aie.core.tenancy.api.ModelKey;
import aie.core.tenancy.api.ModelKeys;
import aie.core.trust.api.Audit;
import aie.core.trust.api.CheckMode;
import aie.core.trust.api.Checks;
import aie.core.trust.api.DataClass;
import aie.ports.ModelPort;
import aie.ports.TelemetryPort;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * Point 53-5-3-3-1: an application that placed its own key for a provider whose models the region pack lets a tenant pay
 * for pays for its own calls. The gateway reads its keys once before an answer, sends each call with the key, to the
 * models of the route that the key may call alone, and never to one only the platform's key calls; it records that the
 * tenant pays, and the key by its ID, never the key. An application without a key answers as before, with the platform's.
 */
@ExtendWith(OutputCaptureExtension.class)
class OwnKeysTest {

    private static final Gateway.Caller CALLER = new Gateway.Caller("ten_a", "app_a", "eu_a", "conv_a");
    /** An application of another tenant, which placed no key of its own. */
    private static final Gateway.Caller WITHOUT_KEYS = new Gateway.Caller("ten_b", "app_b", "eu_b", "conv_b");
    private static final String TASK = "chat";
    private static final String MESSAGE = "msg_a";
    /** A model that only the platform's key calls. */
    private static final String PLATFORMS = "openai/gpt";
    /** Two models that an application's key for anthropic may call too. */
    private static final String CLAUDE = "anthropic/claude";
    private static final String BACKUP = "anthropic/claude-backup";
    private static final String ANTHROPIC = "anthropic";
    /** Another provider whose keys the gateway checks and reads, though no model of the route is of it. */
    private static final String OTHER = "other";
    /** The key the application placed for anthropic, made at run time, as no key-shaped text is written in the code. */
    private static final String KEY = "sk-" + "ant-api03-" + "tenant".repeat(8);
    private static final String KEY_ID = "mkey_01KCV3T5ZJ8Q9M4N2B7XWD6HRA";
    /** Its key for the other provider. */
    private static final String OTHER_KEY = "other-" + "key-".repeat(6);
    private static final String OTHER_KEY_ID = "mkey_01KCV3T5ZJ8Q9M4N2B7XWD6HRB";
    private static final ModelSpec.Price PRICE = new ModelSpec.Price(new BigDecimal("3"), new BigDecimal("15"));
    private static final ModelPort.Result DONE = new ModelPort.Completed(new ModelPort.Usage(5, 2));
    private static final ModelPort.Result DOWN = new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "down", 0,
            new ModelPort.Usage(1, 0));
    private static final ModelPort.Result REFUSED_KEY = new ModelPort.Failed(ModelPort.Failed.Kind.KEY_REFUSED, "401", 0,
            new ModelPort.Usage(0, 0), 401);
    private static final int TENANT_CALLS = 8;

    /** Checks that pass every text and every piece as it is. */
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

    /** Each model call, as the model and the key it went with, by name: the key itself is never noted. */
    private final List<String> calls = new CopyOnWriteArrayList<>();
    /** The reads of an application's key, as tenant/application/provider, in order. */
    private final List<String> reads = new CopyOnWriteArrayList<>();
    /** The keys placed, by tenant/application/provider. */
    private final Map<String, ModelKeys.Opened> placed = new ConcurrentHashMap<>();
    /** What a read throws instead, while a test says so. */
    private volatile RuntimeException unreadable;
    private final List<Audit.Entry> audited = new CopyOnWriteArrayList<>();
    private final List<Metering.Use> metered = new CopyOnWriteArrayList<>();
    private final RecordingTelemetry telemetry = new RecordingTelemetry();
    private final Audit audit = (entry, content) -> audited.add(entry);
    private final Metering metering = metered::add;
    private final Budgets budgets = new Budgets() {
        @Override
        public Standing standing(String tenantId) {
            return new Standing(YearMonth.of(2026, 12), new BigDecimal("100"), false, BigDecimal.ZERO);
        }

        @Override
        public void set(String tenantId, BigDecimal monthlyLimit) {
            throw new UnsupportedOperationException("The gateway never sets a budget");
        }
    };
    /** Where the gateway reads the applications' keys: it notes each read. */
    private final RoutingGateway.Keys keys = (tenantId, applicationId, provider) -> {
        reads.add(tenantId + "/" + applicationId + "/" + provider);
        if (unreadable != null) {
            throw unreadable;
        }
        return Optional.ofNullable(placed.get(tenantId + "/" + applicationId + "/" + provider));
    };
    /** The breakers' clock, in nanoseconds. */
    private final AtomicLong clock = new AtomicLong();

    /** The application of {@link #CALLER} places its key for the provider. */
    private void place(String provider, String key, String keyId) {
        placed.put(CALLER.tenantId() + "/" + CALLER.applicationId() + "/" + provider, new ModelKeys.Opened(keyId, ModelKey.of(key)));
    }

    /** The key a call went with, by name. */
    private static String keyOf(ModelPort.Request request) {
        if (request.key() == null) {
            return "the platform's key";
        }
        return KEY.equals(request.key().reveal()) ? "its key" : OTHER_KEY.equals(request.key().reveal()) ? "its other key"
                : "another key";
    }

    /** A model that notes each call and answers "Hi." or ends as the script says for the call. */
    private RoutingGateway.Model model(String name, DataClass max, String tenantKeyProvider,
            Function<ModelPort.Request, ModelPort.Result> script) {
        return new RoutingGateway.Model((request, output) -> {
            calls.add(name + " with " + keyOf(request));
            ModelPort.Result result = script.apply(request);
            if (result instanceof ModelPort.Completed) {
                output.text("Hi.");
            }
            return result;
        }, max, PRICE, tenantKeyProvider);
    }

    /** The models: the platform's alone, and the two that a key for anthropic may call, all answering. */
    private Map<String, RoutingGateway.Model> answering() {
        return models(request -> DONE, request -> DONE);
    }

    /** The models, with claude and its backup as these scripts say; the platform's answers. */
    private Map<String, RoutingGateway.Model> models(Function<ModelPort.Request, ModelPort.Result> claude,
            Function<ModelPort.Request, ModelPort.Result> backup) {
        return Map.of(PLATFORMS, model(PLATFORMS, DataClass.SENSITIVE, null, request -> DONE),
                CLAUDE, model(CLAUDE, DataClass.INTERNAL, ANTHROPIC, claude),
                BACKUP, model(BACKUP, DataClass.INTERNAL, ANTHROPIC, backup));
    }

    private static Route route(String... models) {
        Map<String, Prompt> prompts = new HashMap<>();
        for (String model : models) {
            prompts.put(model, new Prompt("chat/test/v1", "Answer the test."));
        }
        return new Route(List.of(models), Duration.ofMinutes(1), CheckMode.SENTENCE, prompts);
    }

    /** A gateway that checks and reads keys for anthropic and the other provider, and waits for no retry. */
    private RoutingGateway gateway(Map<String, RoutingGateway.Model> models, Route route) {
        return gateway(models, route, TENANT_CALLS);
    }

    private RoutingGateway gateway(Map<String, RoutingGateway.Model> models, Route route, int tenantCalls) {
        ModelPort.KeyChecker checker = (apiKey, timeout) -> new ModelPort.KeyTaken();
        return new RoutingGateway(retry -> Duration.ZERO, clock::get, models, Map.of(ANTHROPIC, checker, OTHER, checker), keys,
                Map.of(TASK, route), PASSING, audit, metering, budgets, telemetry, tenantCalls, () -> false);
    }

    private static Result answer(Gateway gateway, Gateway.Caller caller, DataClass dataClass) {
        Checked question = (Checked) gateway.checkInput(caller, TASK, "Hello");
        return gateway.answer(new Request(TASK, List.of(new Turn(Role.USER, "Hello")), () -> false, dataClass, question, MESSAGE),
                piece -> { });
    }

    private static Result answer(Gateway gateway) {
        return answer(gateway, CALLER, DataClass.PUBLIC);
    }

    /** The audit's entries as event, model and key ID. */
    private List<String> entries() {
        return audited.stream().map(entry -> entry.event().wireName() + " " + entry.model() + " " + entry.modelKeyId()).toList();
    }

    @Test
    void anApplicationWithoutAKeyOfItsOwnHasItsCallsGoWithThePlatformsKey(CapturedOutput output) {
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE));

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(reads).containsExactly("ten_a/app_a/anthropic", "ten_a/app_a/other");
        assertThat(calls).containsExactly(PLATFORMS + " with the platform's key");
        assertThat(entries()).containsExactly("model_called openai/gpt null", "completed openai/gpt null");
        assertThat(metered).extracting(Metering.Use::paidBy).containsExactly(Metering.Payer.PLATFORM);
        assertThat(telemetry.spans).singleElement().satisfies(span -> assertThat(span.attributes).containsEntry("aie.paid_by",
                "platform"));
        assertThat(telemetry.counted).extracting(TelemetryPort.ModelCall::paidBy).containsExactly("platform");
        assertThat(output).doesNotContain("own key");
    }

    /**
     * The answer goes to the first model that the application's key may call, past the platform's, with the key: the
     * tenant pays, the entries name the key's ID, and the log tells the key by its ID and the models it may call.
     */
    @Test
    void anApplicationWithAKeyOfItsOwnHasItsAnswerGoToTheModelsTheKeyMayCallWithTheKey(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE, BACKUP));

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).containsExactly(CLAUDE + " with its key");
        assertThat(entries()).containsExactly("model_called anthropic/claude " + KEY_ID, "completed anthropic/claude " + KEY_ID);
        assertThat(metered).singleElement().satisfies(use -> {
            assertThat(use.paidBy()).isEqualTo(Metering.Payer.TENANT);
            assertThat(use.model()).isEqualTo(CLAUDE);
            assertThat(use.cost()).isEqualByComparingTo("0.000045");
        });
        assertThat(telemetry.spans).singleElement().satisfies(span -> {
            assertThat(span.model).isEqualTo(CLAUDE);
            assertThat(span.attributes).containsEntry("aie.paid_by", "tenant");
            assertThat(span.attributes.values()).map(String::valueOf).noneMatch(value -> value.contains(KEY));
        });
        assertThat(telemetry.counted).extracting(TelemetryPort.ModelCall::paidBy).containsExactly("tenant");
        assertThat(output).contains(" INFO ").contains("The answer to the task chat goes with its application's own key(s)"
                + " {anthropic=" + KEY_ID + "}, as the application pays for its calls: the model(s) [anthropic/claude,"
                + " anthropic/claude-backup] may answer").doesNotContain(KEY);
        assertThat(audited).map(String::valueOf).noneMatch(entry -> entry.contains(KEY));
        assertThat(metered).map(String::valueOf).noneMatch(use -> use.contains(KEY));
    }

    /** Retries and fallbacks go with the same key, to the models it may call alone: the platform's never answers for it. */
    @Test
    void aRetryAndAFallbackGoWithTheSameKeyAndNeverToThePlatformsModel() {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(models(request -> DOWN, request -> DONE), route(CLAUDE, PLATFORMS, BACKUP));

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(8, 2)));

        assertThat(calls).containsExactly(CLAUDE + " with its key", CLAUDE + " with its key", CLAUDE + " with its key",
                BACKUP + " with its key");
        assertThat(metered).extracting(Metering.Use::paidBy).containsOnly(Metering.Payer.TENANT).hasSize(4);
        assertThat(reads).as("read once, before the answer").containsExactly("ten_a/app_a/anthropic", "ten_a/app_a/other");
    }

    /** A key its provider refuses leaves the answer to the next model the key may call, and never to the platform's key. */
    @Test
    void aRefusedKeyIsNeverFollowedByThePlatformsKey() {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(models(request -> REFUSED_KEY, request -> REFUSED_KEY), route(CLAUDE, PLATFORMS, BACKUP));

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));

        assertThat(calls).containsExactly(CLAUDE + " with its key", BACKUP + " with its key");
        assertThat(entries()).containsExactly("model_called anthropic/claude " + KEY_ID, "failed anthropic/claude " + KEY_ID,
                "model_called anthropic/claude-backup " + KEY_ID, "failed anthropic/claude-backup " + KEY_ID);
    }

    /** With no model of the route that its keys may call, the answer fails at once, with no call, and the log says why. */
    @Test
    void anAnswerWithNoModelItsKeyMayCallFailsAtOnce(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(answering(), route(PLATFORMS));

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));

        assertThat(calls).isEmpty();
        assertThat(audited).isEmpty();
        assertThat(metered).isEmpty();
        assertThat(telemetry.spans).isEmpty();
        assertThat(telemetry.counted).isEmpty();
        assertThat(output).contains(" WARN ").contains("No model answers the task chat, as its application pays for its calls"
                + " with its own key(s) {anthropic=" + KEY_ID + "}, and no model of the route that takes the class public goes"
                + " with them").doesNotContain(KEY);
    }

    /** The models its key may call take personal data, nor does the platform's model answer such a call for it. */
    @Test
    void anAnswerAboveTheClassOfTheModelsItsKeyMayCallFailsAtOnce(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(answering(), route(CLAUDE, PLATFORMS));

        assertThat(answer(gateway, CALLER, DataClass.PERSONAL)).isEqualTo(new Failed(0, new Usage(0, 0)));
        assertThat(answer(gateway, WITHOUT_KEYS, DataClass.PERSONAL)).as("an application without a key")
                .isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).containsExactly(PLATFORMS + " with the platform's key");
        assertThat(output).contains("no model of the route that takes the class personal goes with them");
    }

    /**
     * A key for a provider none of the route's models is of still makes the application pay for its own calls: nothing
     * answers it, as with a key for anthropic and no model of it.
     */
    @Test
    void aKeyForAProviderWithNoModelOfTheRouteLeavesNoModelToAnswer(CapturedOutput output) {
        place(OTHER, OTHER_KEY, OTHER_KEY_ID);
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE));

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));

        assertThat(calls).isEmpty();
        assertThat(output).contains("with its own key(s) {other=" + OTHER_KEY_ID + "}").doesNotContain(OTHER_KEY);
    }

    /** With keys for both providers, each model's call goes with its own provider's key. */
    @Test
    void eachCallGoesWithTheKeyOfItsModelsProvider(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        place(OTHER, OTHER_KEY, OTHER_KEY_ID);
        Map<String, RoutingGateway.Model> models = new HashMap<>(models(request -> DOWN, request -> DONE));
        models.put("other/model", model("other/model", DataClass.SENSITIVE, OTHER, request -> DONE));
        Gateway gateway = gateway(models, route(CLAUDE, PLATFORMS, "other/model"));

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(8, 2)));

        assertThat(calls).containsExactly(CLAUDE + " with its key", CLAUDE + " with its key", CLAUDE + " with its key",
                "other/model with its other key");
        assertThat(audited).extracting(Audit.Entry::modelKeyId).containsExactly(KEY_ID, KEY_ID, KEY_ID, KEY_ID, KEY_ID, KEY_ID,
                OTHER_KEY_ID, OTHER_KEY_ID);
        assertThat(output).contains("{anthropic=" + KEY_ID + ", other=" + OTHER_KEY_ID + "}");
    }

    /**
     * A key for a provider whose keys the gateway does not check, as the region pack lets no tenant pay for its models, is
     * not seen: it is not read, and the application's calls go with the platform's key.
     */
    @Test
    void aKeyForAProviderTheGatewayDoesNotReadIsNotSeen(CapturedOutput output) {
        placed.put("ten_a/app_a/openai", new ModelKeys.Opened(OTHER_KEY_ID, ModelKey.of(OTHER_KEY)));
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE));

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(reads).containsExactly("ten_a/app_a/anthropic", "ten_a/app_a/other");
        assertThat(calls).containsExactly(PLATFORMS + " with the platform's key");
        assertThat(output).doesNotContain("own key");
    }

    /** A gateway that checks no provider's keys reads none, and every call goes with the platform's key. */
    @Test
    void aGatewayThatChecksNoProvidersKeysReadsNone() {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = new RoutingGateway(retry -> Duration.ZERO, clock::get, answering(), Map.of(), keys,
                Map.of(TASK, route(CLAUDE)), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, () -> false);

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(reads).isEmpty();
        assertThat(calls).containsExactly(CLAUDE + " with the platform's key");
    }

    /**
     * A key that cannot be read ends the answer before any model is asked, with what the read threw: no call with the
     * platform's key either, no entry, no use. The answer's place among the tenant's calls is given back.
     */
    @Test
    void aKeyThatCannotBeReadEndsTheAnswerBeforeAnyModelIsAsked() {
        unreadable = new IllegalStateException("The key " + KEY_ID + " does not open with the master key");
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE), 1);

        assertThatThrownBy(() -> answer(gateway)).isSameAs(unreadable);

        assertThat(calls).isEmpty();
        assertThat(audited).isEmpty();
        assertThat(metered).isEmpty();
        assertThat(telemetry.spans).isEmpty();
        unreadable = null;
        assertThat(answer(gateway)).as("the tenant's one place is free again").isEqualTo(new Completed(new Usage(5, 2)));
    }

    /**
     * The calls with an application's key count in that key's breakers alone (point 53-5-3-2): once its calls of a model
     * failed, its answers skip the model, while another application's calls of it, with the platform's key, still go.
     */
    @Test
    void theCallsWithAnApplicationsKeyCountInItsOwnBreakers(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(models(request -> request.key() == null ? DONE : DOWN, request -> DONE), route(CLAUDE, BACKUP));
        for (int answer = 0; answer < 4; answer++) {
            assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(answer < 3 ? 8 : 6, 2)));
        }
        assertThat(calls).filteredOn(call -> call.startsWith(CLAUDE + " ")).hasSize(10);
        assertThat(output).contains("The breaker of the model anthropic/claude with the key " + KEY_ID + " opens, as 10 of its"
                + " 10 calls in the last 60 s failed as a model error or ran out of time: the gateway skips the model with this"
                + " key for 30 s").contains("The task chat does not try the model anthropic/claude again, as its breaker is open");
        calls.clear();

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(answer(gateway, WITHOUT_KEYS, DataClass.PUBLIC)).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).containsExactly(BACKUP + " with its key", CLAUDE + " with the platform's key");
        assertThat(output).doesNotContain("The breaker of the model anthropic/claude opens").doesNotContain(KEY);
    }

    @Test
    void aModelNamesTheProviderWhoseKeyMayCallItOrNone() {
        ModelPort port = (request, output) -> DONE;

        assertThat(new RoutingGateway.Model(port, DataClass.PUBLIC, PRICE).tenantKeyProvider()).isNull();
        assertThat(new RoutingGateway.Model(port, DataClass.PUBLIC, PRICE, ANTHROPIC).tenantKeyProvider()).isEqualTo(ANTHROPIC);
        assertThatThrownBy(() -> new RoutingGateway.Model(port, DataClass.PUBLIC, PRICE, " "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A model that a tenant's key may call names its provider");
        assertThatThrownBy(() -> new RoutingGateway(retry -> Duration.ZERO, clock::get, answering(), Map.of(), null,
                Map.of(TASK, route(CLAUDE)), PASSING, audit, metering, budgets, telemetry, TENANT_CALLS, () -> false))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("A gateway needs to know where the applications' own keys are read (point 53-5-3-3)");
    }

    @Test
    void anOpenedKeyHasItsIdAndItsKeyAndPrintsNeitherKey() {
        ModelKeys.Opened opened = new ModelKeys.Opened(KEY_ID, ModelKey.of(KEY));

        assertThat(opened).hasToString("Opened[modelKeyId=" + KEY_ID + ", key=<masked>]");
        assertThatThrownBy(() -> new ModelKeys.Opened(null, ModelKey.of(KEY))).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("An opened key has its ID and the key");
        assertThatThrownBy(() -> new ModelKeys.Opened(KEY_ID, null)).isInstanceOf(IllegalArgumentException.class);
    }
}
