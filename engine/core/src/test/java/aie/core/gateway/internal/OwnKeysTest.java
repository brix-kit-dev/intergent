package aie.core.gateway.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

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
import aie.core.tenancy.api.ApiKeyLookup.Owner;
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
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * Point 53-5-3-3-1: an application that placed its own key for a provider whose models the region pack lets a tenant pay
 * for pays for its own calls. The gateway reads its keys once before an answer, sends each call with the key, to the
 * models of the route that the key may call alone, and never to one only the platform's key calls; it records that the
 * tenant pays, and the key by its ID, never the key. An application without a key answers as before, with the platform's.
 * Point 53-5-4-3-1: a call whose provider refused the application's key ends its answer, and the refusal is noted.
 * Point 53-5-4-3-2: from then on, the key is read as refused, and each answer of its application fails at once, with no
 * call, until the application places a key again.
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
    /** The key the application places for anthropic once its first one was refused. */
    private static final String NEW_KEY = "sk-" + "ant-api03-" + "placed".repeat(8);
    private static final String NEW_KEY_ID = "mkey_01KCV3T5ZJ8Q9M4N2B7XWD6HRC";
    /** When the refusals noted here were noted. */
    private static final Instant NOTED_AT = Instant.parse("2026-12-14T05:00:00Z");
    private static final ModelSpec.Price PRICE = new ModelSpec.Price(new BigDecimal("3"), new BigDecimal("15"));
    private static final ModelPort.Result DONE = new ModelPort.Completed(new ModelPort.Usage(5, 2));
    private static final ModelPort.Result DOWN = new ModelPort.Failed(ModelPort.Failed.Kind.MODEL_ERROR, "down", 0,
            new ModelPort.Usage(1, 0));
    private static final ModelPort.Result REFUSED_KEY = refused(401);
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
    /** The keys in use, by tenant/application/provider: opened, or refused, once a refusal of the key was noted. */
    private final Map<String, ModelKeys.InUse> placed = new ConcurrentHashMap<>();
    /** What a read throws instead, while a test says so. */
    private volatile RuntimeException unreadable;
    /** The refusals the gateway noted, as tenant/application, the key's ID and the status, in order. */
    private final List<String> refusals = new CopyOnWriteArrayList<>();
    /** What noting a refusal throws instead, while a test says so. */
    private volatile RuntimeException unnoted;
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
    /**
     * Where the gateway reads the applications' keys, and notes their refusals, as the tenancy module's {@link
     * ModelKeys} do: each refusal is noted here, and only the first of a key in use says it was noted, as the key is
     * read as refused from then on.
     */
    private final RoutingGateway.Keys keys = new RoutingGateway.Keys() {
        @Override
        public Optional<ModelKeys.InUse> read(String tenantId, String applicationId, String provider) {
            reads.add(tenantId + "/" + applicationId + "/" + provider);
            if (unreadable != null) {
                throw unreadable;
            }
            return Optional.ofNullable(placed.get(tenantId + "/" + applicationId + "/" + provider));
        }

        @Override
        public boolean markRefused(String tenantId, String applicationId, String modelKeyId, int status) {
            refusals.add(tenantId + "/" + applicationId + " " + modelKeyId + " " + status);
            if (unnoted != null) {
                throw unnoted;
            }
            for (Map.Entry<String, ModelKeys.InUse> inUse : placed.entrySet()) {
                if (inUse.getKey().startsWith(tenantId + "/" + applicationId + "/")
                        && inUse.getValue() instanceof ModelKeys.Opened opened
                        && opened.modelKeyId().equals(modelKeyId)) {
                    return placed.replace(inUse.getKey(), opened, new ModelKeys.Refused(modelKeyId,
                            new ModelKeys.Refusal(NOTED_AT, status)));
                }
            }
            return false;
        }
    };
    /** The breakers' clock, in nanoseconds. */
    private final AtomicLong clock = new AtomicLong();

    /** The application of {@link #CALLER} places its key for the provider. */
    private void place(String provider, String key, String keyId) {
        placed.put(CALLER.tenantId() + "/" + CALLER.applicationId() + "/" + provider, new ModelKeys.Opened(keyId, ModelKey.of(key)));
    }

    /** The key of the application of {@link #CALLER} for the provider, which the provider refused with this status. */
    private void placeRefused(String provider, String keyId, int status) {
        placed.put(CALLER.tenantId() + "/" + CALLER.applicationId() + "/" + provider,
                new ModelKeys.Refused(keyId, new ModelKeys.Refusal(NOTED_AT, status)));
    }

    /** A call whose provider refused its key with this status, as an adapter gives it (point 53-5-4-1). */
    private static ModelPort.Result refused(int status) {
        return new ModelPort.Failed(ModelPort.Failed.Kind.KEY_REFUSED, "The service answered " + status, 0,
                new ModelPort.Usage(0, 0), status);
    }

    /** The key a call went with, by name. */
    private static String keyOf(ModelPort.Request request) {
        if (request.key() == null) {
            return "the platform's key";
        }
        String key = request.key().reveal();
        return KEY.equals(key) ? "its key" : OTHER_KEY.equals(key) ? "its other key"
                : NEW_KEY.equals(key) ? "its new key" : "another key";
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

    /** The one line of the log that holds this text. */
    private static String lineWith(CapturedOutput output, String text) {
        List<String> lines = output.getAll().lines().filter(line -> line.contains(text)).toList();
        assertThat(lines).as("the lines that hold: " + text).hasSize(1);
        return lines.getFirst();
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

    /**
     * Point 53-5-4-3-1: a call whose provider refused the application's own key, as a 401, 402 or 403, or a 429 that
     * says the money behind the key has run out, ends the answer there, with no retry and no other model, of the key's
     * provider or the platform's; the key's refusal is noted with the status the provider answered. The call is
     * metered, audited and counted as the tenant's, as any call with the key is, and the log tells the key by its ID,
     * never the key.
     */
    @ParameterizedTest
    @ValueSource(ints = {401, 402, 403, 429})
    void aRefusedKeyEndsTheAnswerAndItsRefusalIsNoted(int status, CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(models(request -> refused(status), request -> DONE),
                route(CLAUDE, PLATFORMS, BACKUP));

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));

        assertThat(calls).containsExactly(CLAUDE + " with its key");
        assertThat(refusals).containsExactly("ten_a/app_a " + KEY_ID + " " + status);
        assertThat(entries()).containsExactly("model_called anthropic/claude " + KEY_ID,
                "failed anthropic/claude " + KEY_ID);
        assertThat(metered).extracting(Metering.Use::model, Metering.Use::paidBy)
                .containsExactly(tuple(CLAUDE, Metering.Payer.TENANT));
        assertThat(telemetry.counted).extracting(TelemetryPort.ModelCall::paidBy, TelemetryPort.ModelCall::errorType)
                .containsExactly(tuple("tenant", "key_refused"));
        assertThat(output).contains(" WARN ").contains("The provider anthropic refused the application's own key "
                + KEY_ID + " with the status " + status + ", so the answer to the task chat ends there, with no other"
                + " model: the refusal is noted").doesNotContain(KEY);
    }

    /** A refusal after a retry and a fallback ends the answer too, with the tokens its calls used. */
    @Test
    void aRefusalAfterARetryAndAFallbackEndsTheAnswerWithWhatItsCallsUsed() {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(models(request -> DOWN, request -> REFUSED_KEY), route(CLAUDE, BACKUP));

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(3, 0)));

        assertThat(calls).containsExactly(CLAUDE + " with its key", CLAUDE + " with its key", CLAUDE + " with its key",
                BACKUP + " with its key");
        assertThat(refusals).containsExactly("ten_a/app_a " + KEY_ID + " 401");
    }

    /**
     * With keys for two providers, one key refused ends the answer, though the other provider's key might have answered
     * it: an answer goes with the keys its application placed, all of them in good standing, or fails.
     */
    @Test
    void oneProvidersKeyRefusedEndsTheAnswerThoughAnotherProvidersKeyMightAnswer() {
        place(ANTHROPIC, KEY, KEY_ID);
        place(OTHER, OTHER_KEY, OTHER_KEY_ID);
        Map<String, RoutingGateway.Model> models = new HashMap<>(models(request -> REFUSED_KEY, request -> DONE));
        models.put("other/model", model("other/model", DataClass.SENSITIVE, OTHER, request -> DONE));
        Gateway gateway = gateway(models, route(CLAUDE, "other/model"));

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));

        assertThat(calls).containsExactly(CLAUDE + " with its key");
        assertThat(refusals).containsExactly("ten_a/app_a " + KEY_ID + " 401");
    }

    /**
     * Point 53-5-4-3-2: once its refusal is noted, the key is read as refused, and the next answer of its application
     * fails at once, with no call, with the key or the platform's: nothing is audited, metered or counted, and the log
     * tells the key by its ID, when its provider refused it and with which status, and that the application places a
     * key again. Once it has, its answers go with the new key.
     */
    @Test
    void aRefusedKeyIsNotCalledAgainUntilItsApplicationPlacesAKeyAgain(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(models(request -> "its key".equals(keyOf(request)) ? REFUSED_KEY : DONE,
                request -> DONE), route(PLATFORMS, CLAUDE, BACKUP));

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));
        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));

        assertThat(calls).containsExactly(CLAUDE + " with its key");
        assertThat(refusals).containsExactly("ten_a/app_a " + KEY_ID + " 401");
        assertThat(entries()).containsExactly("model_called anthropic/claude " + KEY_ID,
                "failed anthropic/claude " + KEY_ID);
        assertThat(metered).hasSize(1);
        assertThat(telemetry.spans).hasSize(1);
        assertThat(telemetry.counted).hasSize(1);
        assertThat(lineWith(output, "No model answers")).contains(" WARN ").contains("No model answers the task chat,"
                + " as its application pays for its calls with its own key(s), and their provider refused"
                + " {anthropic=the key " + KEY_ID + " at 2026-12-14T05:00:00Z, with the status 401}: no model is"
                + " called, with these keys or the platform's, until the application places a key again");
        assertThat(output).doesNotContain(KEY);

        place(ANTHROPIC, NEW_KEY, NEW_KEY_ID);

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(calls).containsExactly(CLAUDE + " with its key", CLAUDE + " with its new key");
        assertThat(entries()).endsWith("model_called anthropic/claude " + NEW_KEY_ID,
                "completed anthropic/claude " + NEW_KEY_ID);
    }

    /**
     * A key read as refused, as its refusal was noted on another instance, or before the engine started, fails the
     * answer at once too (point 53-5-4-3-2): no call, no entry, no use, no refusal noted again. The answer gives back
     * its place among the tenant's calls.
     */
    @Test
    void aKeyReadAsRefusedFailsTheAnswerAtOnceWithNoCall(CapturedOutput output) {
        placeRefused(ANTHROPIC, KEY_ID, 403);
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE), 1);

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));

        assertThat(reads).containsExactly("ten_a/app_a/anthropic", "ten_a/app_a/other");
        assertThat(calls).isEmpty();
        assertThat(refusals).isEmpty();
        assertThat(audited).isEmpty();
        assertThat(metered).isEmpty();
        assertThat(telemetry.spans).isEmpty();
        assertThat(telemetry.counted).isEmpty();
        assertThat(lineWith(output, "No model answers")).contains(" WARN ").contains("their provider refused"
                + " {anthropic=the key " + KEY_ID + " at 2026-12-14T05:00:00Z, with the status 403}: no model is"
                + " called");
        assertThat(output).doesNotContain("The answer to the task chat goes with");

        place(ANTHROPIC, KEY, NEW_KEY_ID);

        assertThat(answer(gateway)).as("the tenant's one place is free again")
                .isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(calls).containsExactly(CLAUDE + " with its key");
    }

    /**
     * With keys for two providers, one read as refused fails the answer at once, though the other's might answer it, as
     * a refusal during an answer ends it (point 53-5-4-3-1): an answer goes with all of its application's keys, none of
     * them refused, or with none. The log tells the refused key alone.
     */
    @Test
    void aKeyOfAnotherProviderReadAsRefusedFailsTheAnswerThoughThisProvidersKeyMightAnswer(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        placeRefused(OTHER, OTHER_KEY_ID, 401);
        Gateway gateway = gateway(answering(), route(CLAUDE, PLATFORMS));

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));

        assertThat(calls).isEmpty();
        assertThat(lineWith(output, "No model answers")).contains(" WARN ").contains("their provider refused {other=the"
                + " key " + OTHER_KEY_ID + " at 2026-12-14T05:00:00Z, with the status 401}: no model is called");
        assertThat(output).doesNotContain(KEY_ID).doesNotContain(OTHER_KEY);
    }

    /**
     * A key replaced while a call with it is under way is no longer in use when its provider refuses it, so the refusal
     * is not noted, and the log says so; the answer ends all the same, and the next goes with the new key.
     */
    @Test
    void aKeyReplacedDuringItsRefusedCallIsNotNotedAndTheNextAnswerGoesWithTheNewKey(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(models(request -> {
            if (!"its key".equals(keyOf(request))) {
                return DONE;
            }
            place(ANTHROPIC, NEW_KEY, NEW_KEY_ID);
            return REFUSED_KEY;
        }, request -> DONE), route(CLAUDE, BACKUP));

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));
        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).containsExactly(CLAUDE + " with its key", CLAUDE + " with its new key");
        assertThat(refusals).containsExactly("ten_a/app_a " + KEY_ID + " 401");
        assertThat(output).contains(" WARN ").contains("The provider anthropic refused the application's own key "
                + KEY_ID + " with the status 401, so the answer to the task chat ends there, with no other model: a"
                + " refusal of the key was noted before, or it is no longer in use").doesNotContain("No model answers")
                .doesNotContain(KEY);
    }

    /**
     * A refusal that cannot be noted, as when the database is down, goes to the log at ERROR, with the key's ID and the
     * status, so that this line keeps it, as an audit entry or a use that cannot be recorded does; the answer ends all
     * the same, with no other model. The key, not noted as refused, is read as before, so the next answer calls with
     * it.
     */
    @Test
    void aRefusalThatCannotBeNotedGoesToTheLogAndTheAnswerEndsAllTheSame(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        unnoted = new IllegalStateException("The database is down");
        Gateway gateway = gateway(models(request -> REFUSED_KEY, request -> DONE), route(CLAUDE, BACKUP));

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));

        assertThat(calls).containsExactly(CLAUDE + " with its key");
        assertThat(output).contains(" ERROR ").contains("The provider anthropic refused the application's own key "
                + KEY_ID + " with the status 401, so the answer to the task chat ends there, with no other model; the"
                + " refusal could not be noted, so this line keeps it")
                .contains("java.lang.IllegalStateException: The database is down")
                .doesNotContain("the refusal is noted").doesNotContain(KEY);
        unnoted = null;

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));
        assertThat(calls).containsExactly(CLAUDE + " with its key", CLAUDE + " with its key");
        assertThat(refusals).containsExactly("ten_a/app_a " + KEY_ID + " 401", "ten_a/app_a " + KEY_ID + " 401");
        assertThat(output).contains("with no other model: the refusal is noted");
    }

    /**
     * The platform's key refused is as before (point 53-5-1): the answer goes on to the next model, and nothing is
     * noted, as no application's key was refused.
     */
    @Test
    void thePlatformsKeyRefusedStillLeavesTheAnswerToTheNextModel(CapturedOutput output) {
        Map<String, RoutingGateway.Model> models = new HashMap<>(answering());
        models.put(PLATFORMS, model(PLATFORMS, DataClass.SENSITIVE, null, request -> REFUSED_KEY));
        Gateway gateway = gateway(models, route(PLATFORMS, CLAUDE));

        assertThat(answer(gateway, WITHOUT_KEYS, DataClass.PUBLIC)).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).containsExactly(PLATFORMS + " with the platform's key", CLAUDE + " with the platform's key");
        assertThat(refusals).isEmpty();
        assertThat(output).doesNotContain("refused the application's own key");
    }

    /**
     * A refused key's calls count in no breaker, as before (point 53-5-3-2): the key's provider refused it, and its
     * model did not fail. Its calls go on while no refusal of it can be noted, as when the database is down; once its
     * provider takes it again, its next answer goes to the model as ever.
     */
    @Test
    void aRefusedKeysCallsOpenNoBreaker(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        unnoted = new IllegalStateException("The database is down");
        AtomicBoolean refusing = new AtomicBoolean(true);
        Gateway gateway = gateway(models(request -> refusing.get() ? REFUSED_KEY : DONE, request -> DONE),
                route(CLAUDE, BACKUP));
        for (int answer = 0; answer < 12; answer++) {
            assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));
        }
        refusing.set(false);

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).hasSize(13).containsOnly(CLAUDE + " with its key");
        assertThat(output).doesNotContain("The breaker of the model anthropic/claude");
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
                + " 10 calls in the last 60 s failed as a model error, ran out of time or fell silent: the gateway skips the model with this"
                + " key for 30 s").contains("The task chat does not try the model anthropic/claude again, as its breaker is open");
        calls.clear();

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(answer(gateway, WITHOUT_KEYS, DataClass.PUBLIC)).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).containsExactly(BACKUP + " with its key", CLAUDE + " with the platform's key");
        assertThat(output).doesNotContain("The breaker of the model anthropic/claude opens").doesNotContain(KEY);
    }

    /**
     * The tenancy module's keys, as the api hands them to the gateway (point 53-5-4-3): read, opened or refused, by
     * their read, and noted as refused by their markRefused, which says whether it noted the refusal. No keys read none
     * and note nothing.
     */
    @Test
    void theTenancyModulesKeysAreReadAndNotedAsRefusedThroughKeysOf() {
        List<String> asked = new ArrayList<>();
        ModelKeys.Refused refused = new ModelKeys.Refused(OTHER_KEY_ID, new ModelKeys.Refusal(NOTED_AT, 403));
        ModelKeys tenancy = new ModelKeys() {
            @Override
            public Optional<InUse> read(String tenantId, String applicationId, String provider) {
                asked.add("read " + tenantId + "/" + applicationId + "/" + provider);
                if (ANTHROPIC.equals(provider)) {
                    return Optional.of(new Opened(KEY_ID, ModelKey.of(KEY)));
                }
                return Optional.of(refused);
            }

            @Override
            public boolean markRefused(String tenantId, String applicationId, String modelKeyId, int status) {
                asked.add("mark refused " + tenantId + "/" + applicationId + " " + modelKeyId + " " + status);
                return status == 401;
            }

            @Override
            public PlacedKey place(Owner caller, String provider, ModelKey key, String attestedVersion) {
                throw new UnsupportedOperationException("The gateway places no key");
            }

            @Override
            public boolean remove(Owner caller, String provider) {
                throw new UnsupportedOperationException("The gateway removes no key");
            }

            @Override
            public List<PlacedKey> list(Owner caller) {
                throw new UnsupportedOperationException("The gateway lists no keys");
            }
        };
        RoutingGateway.Keys keys = RoutingGateway.Keys.of(tenancy);

        assertThat(keys.read("ten_a", "app_a", ANTHROPIC)).get().isInstanceOf(ModelKeys.Opened.class)
                .returns(KEY_ID, ModelKeys.InUse::modelKeyId);
        assertThat(keys.read("ten_a", "app_a", OTHER)).containsSame(refused);
        assertThat(keys.markRefused("ten_a", "app_a", KEY_ID, 401)).isTrue();
        assertThat(keys.markRefused("ten_a", "app_a", KEY_ID, 429)).isFalse();
        assertThat(asked).containsExactly("read ten_a/app_a/anthropic", "read ten_a/app_a/other",
                "mark refused ten_a/app_a " + KEY_ID + " 401", "mark refused ten_a/app_a " + KEY_ID + " 429");
        assertThat(RoutingGateway.Keys.NONE.read("ten_a", "app_a", ANTHROPIC)).isEmpty();
        assertThat(RoutingGateway.Keys.NONE.markRefused("ten_a", "app_a", KEY_ID, 401)).isFalse();
        assertThatThrownBy(() -> RoutingGateway.Keys.of(null)).isInstanceOf(NullPointerException.class)
                .hasMessage("The gateway reads the applications' own keys from the tenancy module's");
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
