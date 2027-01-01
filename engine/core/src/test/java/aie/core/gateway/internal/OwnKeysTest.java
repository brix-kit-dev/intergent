package aie.core.gateway.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import aie.core.gateway.api.Gateway.Checked;
import aie.core.gateway.api.Gateway.Completed;
import aie.core.gateway.api.Gateway.Failed;
import aie.core.gateway.api.Gateway.Request;
import aie.core.gateway.api.Gateway.Result;
import aie.core.gateway.api.Gateway.Role;
import aie.core.gateway.api.Gateway.Turn;
import aie.core.gateway.api.Gateway.Usage;
import aie.core.gateway.api.Gateway;
import aie.core.gateway.api.ModelSpec;
import aie.core.metering.api.Budgets;
import aie.core.metering.api.Metering;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ModelChoices;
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
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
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
    /** A model that only an application's key for anthropic may call, once the application chose it (point 53-7-2). */
    private static final String CHOSEN = "anthropic/claude-chosen";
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
    /** What an application chose for {@link #TASK}, by tenant/application (point 53-7-2), and who was asked about. */
    private final Map<String, List<String>> choices = new ConcurrentHashMap<>();
    private final List<String> choicesRead = new CopyOnWriteArrayList<>();
    /** How long each read before an answer's first call was let go on trying a busy database, in order (point 53-7-2). */
    private final List<String> tries = new CopyOnWriteArrayList<>();
    /** How long each read of a key takes by the gateway's clock, while a test says so. */
    private volatile Duration readTakes = Duration.ZERO;
    /** What reading a choice throws instead, while a test says so. */
    private volatile RuntimeException unreadableChoice;
    /** What a read throws instead, while a test says so. */
    private volatile RuntimeException unreadable;
    /** What asking for the providers of the keys in use throws instead, while a test says so. */
    private volatile RuntimeException unreadableInUse;
    /** The refusals the gateway noted, as tenant/application, the key's ID and the status, in order. */
    private final List<String> refusals = new CopyOnWriteArrayList<>();
    /** What noting a refusal throws instead, while a test says so. */
    private volatile RuntimeException unnoted;
    private final List<Audit.Entry> audited = new CopyOnWriteArrayList<>();
    private final List<Metering.Use> metered = new CopyOnWriteArrayList<>();
    /** The estimates with which the calls began to count (point 120), in order. */
    private final List<Metering.Use> begun = new CopyOnWriteArrayList<>();
    private final RecordingTelemetry telemetry = new RecordingTelemetry();
    private final Audit audit = (entry, content) -> audited.add(entry);
    private final Metering metering = estimate -> {
        begun.add(estimate);
        return metered::add;
    };
    /** The budgets the gateway asked for, in order (point 53-6-1). */
    private final List<String> budgetsAsked = new CopyOnWriteArrayList<>();
    /** Where the tenant stands with the platform when a test says so, and else far below its limit. */
    private Budgets.Standing platformsStanding;
    /** Where the application stands with its own keys: far below its limit, until a test says otherwise. */
    private Budgets.Standing ownKeysStanding = new Budgets.Standing(YearMonth.of(2026, 12), new BigDecimal("100"), false, BigDecimal.ZERO);
    /** What asking for a budget throws instead, while a test says so. */
    private volatile RuntimeException unreadableBudget;
    private final Budgets budgets = new Budgets() {
        @Override
        public Standing standing(String tenantId) {
            budgetsAsked.add("the platform's of " + tenantId);
            return platforms();
        }

        @Override
        public Standing standing(String tenantId, Duration trying) {
            budgetsAsked.add("the platform's of " + tenantId + ", trying for " + trying);
            return platforms();
        }

        private Standing platforms() {
            if (unreadableBudget != null) {
                throw unreadableBudget;
            }
            return platformsStanding != null ? platformsStanding : new Standing(YearMonth.of(2026, 12), new BigDecimal("100"), false, BigDecimal.ZERO);
        }

        @Override
        public void set(String tenantId, BigDecimal monthlyLimit) {
            throw new UnsupportedOperationException("The gateway never sets a budget");
        }

        @Override
        public Standing ownKeys(String tenantId, String applicationId) {
            budgetsAsked.add("own keys of " + tenantId + "/" + applicationId);
            return applications();
        }

        @Override
        public Standing ownKeys(String tenantId, String applicationId, Duration trying) {
            budgetsAsked.add("own keys of " + tenantId + "/" + applicationId + ", trying for " + trying);
            return applications();
        }

        private Standing applications() {
            if (unreadableBudget != null) {
                throw unreadableBudget;
            }
            return ownKeysStanding;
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
    /**
     * Where the gateway reads the applications' keys, and notes their refusals, as the tenancy module's {@link
     * ModelKeys} do: each refusal is noted here, and only the first of a key in use says it was noted, as the key is
     * read as refused from then on.
     */
    private final RoutingGateway.Keys keys = new RoutingGateway.Keys() {
        @Override
        public Optional<ModelKeys.InUse> read(String tenantId, String applicationId, String provider, Duration trying) {
            reads.add(tenantId + "/" + applicationId + "/" + provider);
            tries.add("the key for " + provider + ", trying for " + trying);
            clock.addAndGet(readTakes.toNanos());
            if (unreadable != null) {
                throw unreadable;
            }
            return Optional.ofNullable(placed.get(tenantId + "/" + applicationId + "/" + provider));
        }

        @Override
        public Set<String> providersInUse(String tenantId, String applicationId) {
            if (unreadableInUse != null) {
                throw unreadableInUse;
            }
            String application = tenantId + "/" + applicationId + "/";
            return placed.keySet().stream().filter(at -> at.startsWith(application)).map(at -> at.substring(application.length()))
                    .collect(Collectors.toSet());
        }

        @Override
        public List<String> chosen(String tenantId, String applicationId, String task, Duration trying) {
            choicesRead.add(tenantId + "/" + applicationId + " " + task);
            tries.add("the choice, trying for " + trying);
            if (unreadableChoice != null) {
                throw unreadableChoice;
            }
            return choices.getOrDefault(tenantId + "/" + applicationId, List.of());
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
        return route(List.of(models), List.of());
    }

    /** A route to these models that lets an application choose from those (point 53-7-1). */
    private static Route route(List<String> models, List<String> choices) {
        Map<String, Prompt> prompts = new HashMap<>();
        Stream.concat(models.stream(), choices.stream()).forEach(model -> prompts.put(model, new Prompt("chat/test/v1", "Answer the test.")));
        return new Route(models, choices, Duration.ofMinutes(1), Duration.ofSeconds(10), CheckMode.SENTENCE, prompts);
    }

    /** The application of {@link #CALLER} chose these models for {@link #TASK}, first choice first. */
    private void choose(String... models) {
        choices.put(CALLER.tenantId() + "/" + CALLER.applicationId(), List.of(models));
    }

    /** The models of {@link #models}, and the one that only an application's own key calls, as this script says. */
    private Map<String, RoutingGateway.Model> andTheChosen(Function<ModelPort.Request, ModelPort.Result> chosen) {
        Map<String, RoutingGateway.Model> models = new HashMap<>(answering());
        models.put(CHOSEN, model(CHOSEN, DataClass.PUBLIC, ANTHROPIC, chosen));
        return models;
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

    /** The answer to a question that was checked before. */
    private static Result answer(Gateway gateway, Checked question) {
        return gateway.answer(new Request(TASK, List.of(new Turn(Role.USER, "Hello")), () -> false, DataClass.PUBLIC, question,
                MESSAGE), piece -> { });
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
        assertThat(begun).extracting(Metering.Use::paidBy).containsExactly(Metering.Payer.PLATFORM);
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
        assertThat(begun).extracting(Metering.Use::paidBy).containsOnly(Metering.Payer.TENANT).hasSize(4);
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
     * Point 123: when the application's own account is at its provider's limit, whether another model takes the answer is
     * told by the breakers of its key. The backup's is open here, so its answers try claude again, while those with the
     * platform's key, for which the backup's is closed, go on to the backup at once.
     */
    @Test
    void aLimitOfAnApplicationsKeyIsTriedAgainOrLeftByTheKeysOwnBreakers() {
        place(ANTHROPIC, KEY, KEY_ID);
        ModelPort.Result full = new ModelPort.Failed(ModelPort.Failed.Kind.RATE_LIMITED, "full", 0, new ModelPort.Usage(0, 0));
        Gateway gateway = gateway(models(request -> full, request -> request.key() == null ? DONE : DOWN), route(CLAUDE, BACKUP));
        for (int answer = 0; answer < 4; answer++) {
            answer(gateway);
        }
        assertThat(calls).as("the backup's 10 failures open its breaker").hasSize(14)
                .filteredOn(call -> call.equals(BACKUP + " with its key")).hasSize(10);
        calls.clear();

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(0, 0)));
        assertThat(calls).containsExactly(CLAUDE + " with its key", CLAUDE + " with its key", CLAUDE + " with its key");
        calls.clear();

        assertThat(answer(gateway, WITHOUT_KEYS, DataClass.PUBLIC)).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(calls).containsExactly(CLAUDE + " with the platform's key", BACKUP + " with the platform's key");
    }

    /**
     * Point 110: an answer with the application's key leaves a silent model for a place in the breaker of its own key, after the
     * route's silence and not three times as long, though the platform's breaker of the next model is open.
     */
    @Test
    void anAnswerWithAnApplicationsKeyHoldsItsPlaceByTheKeysOwnBreaker() {
        place(ANTHROPIC, KEY, KEY_ID);
        Route route = route(CLAUDE, BACKUP);
        Gateway gateway = gateway(models(request -> {
            while (request.key() != null && !request.cancellation().requested()) {
                LockSupport.parkNanos(1_000_000);
            }
            return request.key() == null ? DOWN : new ModelPort.Cancelled(new ModelPort.Usage(0, 0));
        }, request -> request.key() == null ? DOWN : DONE),
                new Route(route.models(), List.of(), route.timeout(), Duration.ofSeconds(1), CheckMode.SENTENCE, route.prompts()));
        for (int answer = 0; answer < 4; answer++) {
            assertThat(answer(gateway, WITHOUT_KEYS, DataClass.PUBLIC)).isInstanceOf(Failed.class);
        }
        calls.clear();
        long asked = System.nanoTime();

        assertThat(answer(gateway)).isInstanceOf(Completed.class);

        assertThat(Duration.ofNanos(System.nanoTime() - asked)).isBetween(Duration.ofMillis(1_000), Duration.ofMillis(2_900));
        assertThat(calls).containsExactly(CLAUDE + " with its key", BACKUP + " with its key");
    }

    /**
     * Point 53-6-1 (ADR-0002 decision 7): a text of an application that placed a key of its own is measured against the
     * application's own limit, and that alone, so it is checked though its tenant has spent the platform's budget; so is
     * one whose key its provider refused, as its calls go with no other. Without a key, the platform's budget holds.
     */
    @Test
    void anApplicationWithAKeyOfItsOwnIsMeasuredAgainstItsOwnLimitAlone() {
        platformsStanding = new Budgets.Standing(YearMonth.of(2026, 12), BigDecimal.ONE, true, BigDecimal.ONE);
        RoutingGateway gateway = gateway(Map.of("claude", model("claude", DataClass.SENSITIVE, ANTHROPIC, request -> DONE)), route("claude"));

        assertThat(gateway.checkInput(CALLER, TASK, "Hello")).isEqualTo(new Gateway.OverBudget());
        place(ANTHROPIC, KEY, KEY_ID);
        assertThat(gateway.checkInput(CALLER, TASK, "Hello")).isInstanceOf(Checked.class);
        placeRefused(ANTHROPIC, KEY_ID, 401);
        assertThat(gateway.checkInput(CALLER, TASK, "Hello")).isInstanceOf(Checked.class);

        String own = "own keys of " + CALLER.tenantId() + "/" + CALLER.applicationId();
        assertThat(budgetsAsked).containsExactly("the platform's of " + CALLER.tenantId(), own, own);
    }

    /**
     * Point 53-6-1: an application that has spent its own limit gets OverBudget, however far its tenant is from spending the
     * platform's budget. Its text is not checked, and the log tells the application, the month and the sums, never a key.
     */
    @Test
    void anApplicationThatHasSpentItsOwnLimitIsOverBudget(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        ownKeysStanding = new Budgets.Standing(YearMonth.of(2026, 12), new BigDecimal("5.50"), true, new BigDecimal("5.500001"));
        RoutingGateway gateway = gateway(Map.of("claude", model("claude", DataClass.SENSITIVE, ANTHROPIC, request -> DONE)), route("claude"));

        assertThat(gateway.checkInput(CALLER, TASK, "the secret words")).isEqualTo(new Gateway.OverBudget());

        assertThat(output).contains("The application " + CALLER.applicationId() + " of the tenant " + CALLER.tenantId()
                + " has spent 5.500001 of its monthly limit of 5.50 US dollars for calls with its own keys in 2026-12, so no model is"
                + " called for it").doesNotContain("the secret words", KEY);
        assertThat(audited).isEmpty();
    }

    /** Point 53-6-1: a key for a provider whose models no tenant may pay for here changes nothing: the platform pays. */
    @Test
    void aKeyThatNoModelHereGoesWithLeavesThePlatformsBudget() {
        place("elsewhere", KEY, KEY_ID);
        RoutingGateway gateway = gateway(Map.of("claude", model("claude", DataClass.SENSITIVE, ANTHROPIC, request -> DONE)), route("claude"));

        assertThat(gateway.checkInput(CALLER, TASK, "Hello")).isInstanceOf(Checked.class);

        assertThat(budgetsAsked).containsExactly("the platform's of " + CALLER.tenantId());
    }

    /**
     * Point 53-6-1: an application that removes its key between the check of its question and the answer leaves no call to
     * the platform's key while its tenant has spent the platform's budget. The answer reads the keys again, finds that the
     * platform would pay now, asks the platform's budget, and fails at once, with no call; the log tells why.
     */
    @Test
    void aKeyRemovedAfterTheCheckLeavesNoCallToThePlatformWhoseBudgetIsSpent(CapturedOutput output) {
        platformsStanding = new Budgets.Standing(YearMonth.of(2026, 12), BigDecimal.ONE, true, BigDecimal.ONE);
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE));
        Checked question = (Checked) gateway.checkInput(CALLER, TASK, "Hello");

        placed.clear();
        Result result = answer(gateway, question);

        assertThat(result).isEqualTo(new Failed(0, new Usage(0, 0)));
        assertThat(calls).isEmpty();
        assertThat(metered).isEmpty();
        assertThat(budgetsAsked).containsExactly("own keys of ten_a/app_a", "the platform's of ten_a, trying for PT25S");
        assertThat(lineWith(output, "changed after its question was checked")).contains("WARN", TASK, "the platform would pay");
    }

    /**
     * Point 53-6-1, the other way round: a key placed after a check that measured the question against the platform's
     * budget calls no model once the application has spent its own limit.
     */
    @Test
    void aKeyPlacedAfterTheCheckCallsNoModelOnceTheApplicationsOwnLimitIsSpent(CapturedOutput output) {
        ownKeysStanding = new Budgets.Standing(YearMonth.of(2026, 12), BigDecimal.ONE, true, BigDecimal.ONE);
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE));
        Checked question = (Checked) gateway.checkInput(CALLER, TASK, "Hello");

        place(ANTHROPIC, KEY, KEY_ID);
        Result result = answer(gateway, question);

        assertThat(result).isEqualTo(new Failed(0, new Usage(0, 0)));
        assertThat(calls).isEmpty();
        assertThat(metered).isEmpty();
        assertThat(budgetsAsked).containsExactly("the platform's of ten_a", "own keys of ten_a/app_a, trying for PT25S");
        assertThat(lineWith(output, "changed after its question was checked")).contains("the tenant, with the application's own"
                + " key(s), would pay").doesNotContain(KEY);
    }

    /**
     * Point 53-6-1: a key removed after the check while the platform's budget allows the call has the platform answer, as
     * for a question that came without a key, once its budget was asked. Keys that stay as they were ask no limit again.
     */
    @Test
    void aKeyRemovedAfterTheCheckHasThePlatformAnswerWithinItsBudget() {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE));
        Checked question = (Checked) gateway.checkInput(CALLER, TASK, "Hello");

        placed.clear();
        assertThat(answer(gateway, question)).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(calls).containsExactly(PLATFORMS + " with the platform's key");
        assertThat(metered).extracting(Metering.Use::paidBy).containsExactly(Metering.Payer.PLATFORM);
        assertThat(budgetsAsked).containsExactly("own keys of ten_a/app_a", "the platform's of ten_a, trying for PT25S");

        budgetsAsked.clear();
        place(ANTHROPIC, KEY, KEY_ID);
        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(calls).containsExactly(PLATFORMS + " with the platform's key", CLAUDE + " with its key");
        assertThat(budgetsAsked).containsExactly("own keys of ten_a/app_a");
    }

    /**
     * Point 53-6-1: the answer asks the limit again as an answer under way, which goes on trying a busy database as its read
     * of the keys does (ADR-0003). When even that fails, the answer ends with what went wrong, before any call, and gives
     * back its place among the tenant's calls.
     */
    @Test
    void aLimitThatTheAnswerCannotAskLeavesNoCallAndGivesBackItsPlace() {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE), 1);
        Checked question = (Checked) gateway.checkInput(CALLER, TASK, "Hello");
        placed.clear();
        unreadableBudget = new IllegalStateException("The database is busy");

        assertThatThrownBy(() -> answer(gateway, question)).isSameAs(unreadableBudget);

        assertThat(calls).isEmpty();
        assertThat(audited).isEmpty();
        assertThat(metered).isEmpty();
        assertThat(budgetsAsked).containsExactly("own keys of ten_a/app_a", "the platform's of ten_a, trying for PT25S");
        unreadableBudget = null;
        assertThat(gateway.checkInput(CALLER, TASK, "Hello")).as("the tenant's one place is free again").isInstanceOf(Checked.class);
    }

    /**
     * Point 53-7-2: the reads before an answer's first call go on trying a busy database for 25 seconds in all, from the
     * first, as long as the answer's lease surely holds (ADR-0003). A read that took 24 s leaves the next one 1 s, and once
     * the time is used up a read tries once, without waiting. The limit of who pays, asked when the keys changed after the
     * check, shares the time too.
     */
    @Test
    void theReadsBeforeTheFirstCallTryABusyDatabaseFor25SecondsInAll() {
        place(ANTHROPIC, KEY, KEY_ID);
        choose(CHOSEN);
        Gateway gateway = gateway(andTheChosen(request -> DONE), route(List.of(PLATFORMS, CLAUDE), List.of(CHOSEN)));
        readTakes = Duration.ofSeconds(24);

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(tries).containsExactly("the key for anthropic, trying for PT25S", "the key for other, trying for PT1S",
                "the choice, trying for PT0S");
        assertThat(calls).containsExactly(CHOSEN + " with its key");

        tries.clear();
        budgetsAsked.clear();
        readTakes = Duration.ofSeconds(10);
        placed.clear();
        Checked question = (Checked) gateway.checkInput(CALLER, TASK, "Hello");
        place(ANTHROPIC, KEY, KEY_ID);
        assertThat(answer(gateway, question)).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(tries).containsExactly("the key for anthropic, trying for PT25S", "the key for other, trying for PT15S",
                "the choice, trying for PT5S");
        assertThat(budgetsAsked).containsExactly("the platform's of ten_a", "own keys of ten_a/app_a, trying for PT5S");
    }

    /**
     * Point 53-7-2: a choice that cannot be read ends the answer before any model is asked, with what the read threw, as a
     * key that cannot be read does: no call with the application's key or the platform's, no entry, no use, and the
     * answer's place among the tenant's calls is given back.
     */
    @Test
    void aChoiceThatCannotBeReadEndsTheAnswerBeforeAnyModelIsAsked() {
        place(ANTHROPIC, KEY, KEY_ID);
        choose(CHOSEN);
        unreadableChoice = new IllegalStateException("The database is busy");
        Gateway gateway = gateway(andTheChosen(request -> DONE), route(List.of(PLATFORMS, CLAUDE), List.of(CHOSEN)), 1);

        assertThatThrownBy(() -> answer(gateway)).isSameAs(unreadableChoice);

        assertThat(calls).isEmpty();
        assertThat(audited).isEmpty();
        assertThat(metered).isEmpty();
        assertThat(telemetry.spans).isEmpty();
        unreadableChoice = null;
        assertThat(answer(gateway)).as("the tenant's one place is free again").isEqualTo(new Completed(new Usage(5, 2)));
    }

    /**
     * Point 55-3: a tenant that holds all of its places has nothing read for the texts it goes on sending, not even whether
     * its application has keys of its own: however many it sends while the database is slow, no more of them wait for it here
     * than the tenant has places.
     */
    @Test
    void aTenantWithoutAFreePlaceHasNoKeysRead() {
        place(ANTHROPIC, KEY, KEY_ID);
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE), 1);
        Checked first = (Checked) gateway.checkInput(CALLER, TASK, "Hello");
        unreadableInUse = new IllegalStateException("The keys in use are not to be read");

        assertThat(gateway.checkInput(CALLER, TASK, "Hello again")).isEqualTo(new Gateway.TooManyCalls());

        assertThat(budgetsAsked).containsExactly("own keys of ten_a/app_a");
        unreadableInUse = null;
        first.release();
        assertThat(gateway.checkInput(CALLER, TASK, "Hello again")).isInstanceOf(Checked.class);
    }

    /**
     * Point 53-6-1: a question whose keys in use, or whose application's own limit, cannot be read at the check fails with
     * what went wrong, and gives back the place it took among the tenant's calls (point 55-3).
     */
    @Test
    void aCheckThatCannotReadTheKeysInUseOrTheOwnLimitGivesItsPlaceBack() {
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE), 1);
        unreadableInUse = new IllegalStateException("The keys in use cannot be read");
        assertThatThrownBy(() -> gateway.checkInput(CALLER, TASK, "Hello")).isSameAs(unreadableInUse);
        unreadableInUse = null;

        place(ANTHROPIC, KEY, KEY_ID);
        unreadableBudget = new IllegalStateException("The limit cannot be read");
        assertThatThrownBy(() -> gateway.checkInput(CALLER, TASK, "Hello")).isSameAs(unreadableBudget);
        unreadableBudget = null;

        assertThat(gateway.checkInput(CALLER, TASK, "Hello")).as("the tenant's one place is free").isInstanceOf(Checked.class);
        assertThat(budgetsAsked).containsExactly("own keys of ten_a/app_a", "own keys of ten_a/app_a");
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
                throw new UnsupportedOperationException("The gateway says how long a read may wait");
            }

            @Override
            public Optional<InUse> read(String tenantId, String applicationId, String provider, Duration trying) {
                asked.add("read " + tenantId + "/" + applicationId + "/" + provider + ", trying for " + trying);
                if (ANTHROPIC.equals(provider)) {
                    return Optional.of(new Opened(KEY_ID, ModelKey.of(KEY)));
                }
                return Optional.of(refused);
            }

            @Override
            public Set<String> providersInUse(String tenantId, String applicationId) {
                asked.add("providers of " + tenantId + "/" + applicationId);
                return Set.of(ANTHROPIC, OTHER);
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
        ModelChoices chosen = new ModelChoices() {
            @Override
            public List<String> chosen(String tenantId, String applicationId, String task) {
                throw new UnsupportedOperationException("The gateway says how long a read may wait");
            }

            @Override
            public List<String> chosen(String tenantId, String applicationId, String task, Duration trying) {
                asked.add("chosen by " + tenantId + "/" + applicationId + " for " + task + ", trying for " + trying);
                return List.of(CLAUDE);
            }

            @Override
            public Set<String> choose(Owner caller, String task, List<String> models, Set<String> providers) {
                throw new UnsupportedOperationException("The gateway chooses nothing");
            }

            @Override
            public Map<String, List<String>> list(Owner caller) {
                throw new UnsupportedOperationException("The gateway asks for one task at a time");
            }
        };
        RoutingGateway.Keys keys = RoutingGateway.Keys.of(tenancy, chosen);

        assertThat(keys.read("ten_a", "app_a", ANTHROPIC, Duration.ofSeconds(3))).get().isInstanceOf(ModelKeys.Opened.class)
                .returns(KEY_ID, ModelKeys.InUse::modelKeyId);
        assertThat(keys.read("ten_a", "app_a", OTHER, Duration.ZERO)).containsSame(refused);
        assertThat(keys.providersInUse("ten_a", "app_a")).containsExactlyInAnyOrder(ANTHROPIC, OTHER);
        assertThat(keys.markRefused("ten_a", "app_a", KEY_ID, 401)).isTrue();
        assertThat(keys.markRefused("ten_a", "app_a", KEY_ID, 429)).isFalse();
        assertThat(keys.chosen("ten_a", "app_a", TASK, Duration.ofSeconds(2))).containsExactly(CLAUDE);
        assertThat(asked).containsExactly("read ten_a/app_a/anthropic, trying for PT3S", "read ten_a/app_a/other, trying for PT0S",
                "providers of ten_a/app_a", "mark refused ten_a/app_a " + KEY_ID + " 401", "mark refused ten_a/app_a " + KEY_ID + " 429",
                "chosen by ten_a/app_a for chat, trying for PT2S");
        assertThat(RoutingGateway.Keys.NONE.read("ten_a", "app_a", ANTHROPIC, Duration.ZERO)).isEmpty();
        assertThat(RoutingGateway.Keys.NONE.providersInUse("ten_a", "app_a")).isEmpty();
        assertThat(RoutingGateway.Keys.NONE.markRefused("ten_a", "app_a", KEY_ID, 401)).isFalse();
        assertThat(RoutingGateway.Keys.NONE.chosen("ten_a", "app_a", TASK, Duration.ZERO)).isEmpty();
        assertThatThrownBy(() -> RoutingGateway.Keys.of(null, chosen)).isInstanceOf(NullPointerException.class)
                .hasMessage("The gateway reads the applications' own keys from the tenancy module's");
        assertThatThrownBy(() -> RoutingGateway.Keys.of(tenancy, null)).isInstanceOf(NullPointerException.class)
                .hasMessage("The gateway reads the applications' choices of models from the tenancy module's");
    }

    /**
     * Point 53-7-2: an application that pays for its own calls has its answers go to the models it chose, in its order,
     * whether the platform's route uses them or not; the next one answers when the one before fails, and no other does.
     */
    @Test
    void anApplicationsAnswerGoesToTheModelsItChoseInItsOrder(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        choose(CHOSEN, BACKUP);
        Gateway gateway = gateway(andTheChosen(request -> DOWN), route(List.of(PLATFORMS, CLAUDE), List.of(BACKUP, CHOSEN)));

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(8, 2)));

        assertThat(calls).containsExactly(CHOSEN + " with its key", CHOSEN + " with its key", CHOSEN + " with its key",
                BACKUP + " with its key");
        assertThat(metered).extracting(Metering.Use::paidBy).containsOnly(Metering.Payer.TENANT);
        assertThat(choicesRead).as("read once, before the answer").containsExactly("ten_a/app_a chat");
        assertThat(output).contains("the model(s) [anthropic/claude-chosen, anthropic/claude-backup] may answer").doesNotContain("may answer: the region pack");
    }

    /** Once the models it chose have failed, the answer has: no model that it did not choose answers for them. */
    @Test
    void noModelAnswersThatTheApplicationDidNotChoose() {
        place(ANTHROPIC, KEY, KEY_ID);
        choose(CHOSEN);
        Gateway gateway = gateway(andTheChosen(request -> DOWN), route(List.of(CLAUDE, PLATFORMS), List.of(CLAUDE, CHOSEN)));

        assertThat(answer(gateway)).isEqualTo(new Failed(0, new Usage(3, 0)));

        assertThat(calls).containsOnly(CHOSEN + " with its key").hasSize(3);
    }

    /** A model it chose that does not take the class of the call is not asked, and neither is another in its place. */
    @Test
    void aChosenModelThatDoesNotTakeTheClassIsNotAsked() {
        place(ANTHROPIC, KEY, KEY_ID);
        choose(CHOSEN);
        Gateway gateway = gateway(andTheChosen(request -> DONE), route(List.of(CLAUDE), List.of(CLAUDE, CHOSEN)));

        assertThat(answer(gateway, CALLER, DataClass.INTERNAL)).isEqualTo(new Failed(0, new Usage(0, 0)));

        assertThat(calls).isEmpty();
    }

    /** A choice counts only for calls the application pays for: without a key of its own it is not even read. */
    @Test
    void aChoiceCountsOnlyWithAKeyOfTheApplicationsOwn() {
        choose(CHOSEN);
        Gateway gateway = gateway(andTheChosen(request -> DONE), route(List.of(PLATFORMS, CLAUDE), List.of(CHOSEN)));

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).containsExactly(PLATFORMS + " with the platform's key");
        assertThat(choicesRead).isEmpty();
    }

    /**
     * A later region pack may no longer let an application choose a model that it chose. That model answers nothing, and the
     * log says so; the others it chose do, and with none left the route's models that its key calls, as if it had not chosen.
     */
    @Test
    void aChosenModelThatThePackNoLongerOffersAnswersNothing(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        choose("anthropic/claude-gone", BACKUP);
        Gateway gateway = gateway(answering(), route(List.of(PLATFORMS, CLAUDE), List.of(CLAUDE, BACKUP)));

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(calls).containsExactly(BACKUP + " with its key");
        assertThat(lineWith(output, "The application app_a chose the models")).contains(" WARN ").endsWith("The application app_a"
                + " chose the models [anthropic/claude-gone, anthropic/claude-backup] for the task chat, of which"
                + " [anthropic/claude-backup] may answer: the route no longer lets an application choose the others, or the"
                + " application has no key of its own for them");

        calls.clear();
        choose("anthropic/claude-gone");
        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));
        assertThat(calls).containsExactly(CLAUDE + " with its key");
        assertThat(lineWith(output, "of which [] may answer")).endsWith("for them, so the route's models answer");
    }

    /**
     * A later region pack may let an application choose no model for the task at all. What it chose answers nothing then,
     * and is not even read, so it adds no transaction, no way to fail and no line to an answer: the route's models that
     * its key calls answer.
     */
    @Test
    void aChoiceForATaskThatOffersNoneNowIsNotRead(CapturedOutput output) {
        place(ANTHROPIC, KEY, KEY_ID);
        choose(CHOSEN);
        unreadableChoice = new IllegalStateException("The choice cannot be read");
        Gateway gateway = gateway(answering(), route(PLATFORMS, CLAUDE));

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).containsExactly(CLAUDE + " with its key");
        assertThat(choicesRead).isEmpty();
        assertThat(output.getAll()).doesNotContain("chose the models");
    }

    /** A chosen model of a provider whose key the application has no more answers nothing either. */
    @Test
    void aChosenModelWithoutAKeyForItsProviderAnswersNothing() {
        place(OTHER, OTHER_KEY, OTHER_KEY_ID);
        choose(CHOSEN, "other/model");
        Map<String, RoutingGateway.Model> models = new HashMap<>(andTheChosen(request -> DONE));
        models.put("other/model", model("other/model", DataClass.INTERNAL, OTHER, request -> DONE));
        Gateway gateway = gateway(models, route(List.of(PLATFORMS, CLAUDE), List.of(CHOSEN, "other/model")));

        assertThat(answer(gateway)).isEqualTo(new Completed(new Usage(5, 2)));

        assertThat(calls).containsExactly("other/model with its other key");
    }

    /** A route that lets an application choose a model the gateway was not given stops the role as it starts. */
    @Test
    void aRouteLetsAnApplicationChooseOnlyModelsTheGatewayHas() {
        assertThatThrownBy(() -> gateway(answering(), route(List.of(CLAUDE), List.of(CHOSEN))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The route of chat names the model anthropic/claude-chosen, which the gateway was not given");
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
