package aie.adapters.modelopenai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.modelopenai.FakeOpenAi.Exchange;
import aie.adapters.modelopenai.FakeOpenAi.Script;
import aie.adapters.modelopenai.OpenAiModel.Options;
import aie.ports.ModelPort.Completed;
import aie.ports.ModelPort.KeyCheck;
import aie.ports.ModelPort.KeyRefused;
import aie.ports.ModelPort.KeyTaken;
import aie.ports.ModelPort.KeyUnchecked;
import aie.ports.ModelPort.Request;
import aie.ports.ModelPort.Role;
import aie.ports.ModelPort.Turn;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The adapter's checks of the keys that applications bring (point 53-4), against a fake API on a local socket: the
 * request a check sends, with which key, and what each answer of the service makes of the key.
 */
class KeyCheckTest {

    private static final String ID = "local/gpt-test";
    private static final String PLATFORM_KEY = "platform-key-for-the-fake-api";
    /** The key a test checks, put together when it runs, so that the source holds nothing a secret scanner takes for a key. */
    private static final String KEY = "sk-" + "proj-tenant-key-for-the-fake-api";
    private static final Duration WAIT = Duration.ofSeconds(10);
    /** How long the fake keeps a check waiting when a test lets it run out of time long before. */
    private static final Duration LONG = Duration.ofSeconds(30);
    /** How soon a check that runs out of time must end, far below LONG, with room for a busy machine. */
    private static final Duration SOON = Duration.ofSeconds(5);
    /** A list of models as the API answers it. */
    private static final String MODELS = "{\"object\":\"list\",\"data\":[{\"id\":\"gpt-test\",\"object\":\"model\","
            + "\"created\":0,\"owned_by\":\"openai\"}]}";
    /** The thread the library starts for each client's options, to wait between retries. */
    private static final String SLEEPER = "DefaultSleeper";
    /** What the checks' client holds in place of a key of its own, which no request may carry. */
    private static final String NO_KEY_OF_ITS_OWN = "no-key-of-its-own";
    private static final String REDIRECTED = "The service redirected the check, or OkHttp sent it again of its own accord,"
            + " which a check does not take";

    private FakeOpenAi api;
    private OpenAiModel model;

    /** An error body as OpenAI writes it, whose message quotes the key, as OpenAI's own does in part. */
    private static String error(String code, String type) {
        return "{\"error\":{\"message\":\"Incorrect API key provided: " + KEY + ".\",\"type\":\"" + type + "\","
                + "\"param\":null,\"code\":" + (code == null ? "null" : "\"" + code + "\"") + "}}";
    }

    /** One check before the tests, whatever their order: the first in a JVM loads the HTTP client's classes. */
    @BeforeAll
    static void makeTheFirstCheckOfThisJvm() throws IOException {
        try (FakeOpenAi first = new FakeOpenAi();
                OpenAiModel warm = new OpenAiModel(ID, first.baseUrl(), PLATFORM_KEY, Options.NONE)) {
            first.then(Script.json(200, MODELS));
            assertThat(warm.checkKey(KEY, WAIT)).isEqualTo(new KeyTaken());
        }
    }

    @BeforeEach
    void start() throws IOException {
        api = new FakeOpenAi();
        model = new OpenAiModel(ID, api.baseUrl(), PLATFORM_KEY, Options.NONE);
    }

    @AfterEach
    void stop() throws IOException {
        model.close();
        api.close();
    }

    @Test
    void aKeyTheServiceListsModelsForIsTakenAndGoesAloneWithNothingOfThePlatformsOrOfThisMachine() throws Exception {
        api.then(Script.json(200, MODELS));

        assertThat(model.checkKey(KEY, WAIT)).isEqualTo(new KeyTaken());

        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.method).isEqualTo("GET");
        assertThat(seen.path).isEqualTo("/v1/models");
        assertThat(seen.headers.get("authorization")).as("the key it checks, once").containsExactly("Bearer " + KEY);
        assertThat(seen.headers).doesNotContainKey("x-api-key");
        assertThat(seen.headers.values().stream().flatMap(List::stream))
                .noneMatch(value -> value.contains(PLATFORM_KEY) || value.contains(NO_KEY_OF_ITS_OWN));
        assertThat(seen.headers.keySet()).noneMatch(name -> name.startsWith("x-stainless-"));
        assertThat(seen.body).isEmpty();
        assertThat(api.exchanges()).hasSize(1);
    }

    /**
     * An adapter for a deployment whose models the platform calls with no key of its own (point 53-4, decision 4): it
     * checks keys, and calls no model without a key that the call goes with (point 53-5-2).
     */
    @Test
    void anAdapterWithNoKeyOfThePlatformsChecksKeysAndCallsNoModelWithoutAKeyOfTheCalls() throws Exception {
        try (OpenAiModel checking = OpenAiModel.checkingKeys(ID, api.baseUrl(), Options.NONE)) {
            api.then(Script.json(401, error("invalid_api_key", "invalid_request_error"))).then(Script.json(200, MODELS));

            assertThat(checking.checkKey("sk-" + "proj-another-key-of-the-tenant", WAIT)).isInstanceOf(KeyRefused.class);
            assertThat(checking.checkKey(KEY, WAIT)).isEqualTo(new KeyTaken());
            assertThatThrownBy(() -> checking.generate(new Request(ID, "Be brief.", List.of(new Turn(Role.USER, "Hi")),
                    WAIT, () -> false, null), piece -> { }))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("no key of the platform's");

            assertThat(api.exchanges()).as("the call sent nothing").hasSize(2);
            assertThat(api.exchange(1, WAIT).headers.get("authorization")).containsExactly("Bearer " + KEY);
        }
        assertThatThrownBy(() -> OpenAiModel.checkingKeys("gpt-test", api.baseUrl(), Options.NONE))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("deployment/model");
        assertThatThrownBy(() -> OpenAiModel.checkingKeys(ID, URI.create("http://user:" + KEY + "@127.0.0.1/v1"),
                Options.NONE)).isInstanceOf(IllegalArgumentException.class).message().doesNotContain(KEY);
        assertThatThrownBy(() -> OpenAiModel.checkingKeys(ID, api.baseUrl(), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("options");
    }

    /** A 403 is also a key without the permission to read models, which a restricted key may lack. */
    @ParameterizedTest
    @CsvSource(value = {"401, invalid_api_key, invalid_request_error", "403, null, invalid_request_error"},
            nullValues = "null")
    void a401OrA403RefusesTheKeyAndTheReasonQuotesNothingTheServiceSaid(int status, String code, String type) {
        api.then(Script.json(status, error(code, type)));

        KeyCheck check = model.checkKey(KEY, WAIT);

        assertThat(check).isInstanceOfSatisfying(KeyRefused.class, refused -> assertThat(refused.reason())
                .isEqualTo("The service answered " + status + " (code " + (code == null ? "none" : code) + ", type " + type
                        + ", param none)"));
        assertThat(check.toString()).doesNotContain(KEY).doesNotContain("Incorrect");
    }

    @Test
    void aBusyServiceSaysNothingAboutTheKeyAndHowLongToWait() {
        api.then(Script.json(429, error("rate_limit_exceeded", "requests")).header("retry-after", "23"))
                .then(Script.json(503, error(null, "server_error")).header("retry-after", "Wed, 21 Oct 2026 07:28:00 GMT"))
                .then(Script.json(500, error(null, "server_error")));

        assertThat(model.checkKey(KEY, WAIT)).isEqualTo(new KeyUnchecked(
                "The service answered 429 (code rate_limit_exceeded, type requests, param none)", Duration.ofSeconds(23)));
        assertThat(model.checkKey(KEY, WAIT)).as("a date is no number of seconds").isEqualTo(new KeyUnchecked(
                "The service answered 503 (code none, type server_error, param none)", null));
        assertThat(model.checkKey(KEY, WAIT)).isEqualTo(new KeyUnchecked(
                "The service answered 500 (code none, type server_error, param none)", null));
    }

    /** A status about something else than the key, such as a request the service does not know, says nothing of it. */
    @ParameterizedTest
    @CsvSource({"400, invalid_request_error", "404, invalid_request_error"})
    void aStatusAboutSomethingElseLeavesTheKeyUnchecked(int status, String type) {
        api.then(Script.json(status, error(null, type)));

        assertThat(model.checkKey(KEY, WAIT)).isEqualTo(new KeyUnchecked(
                "The service answered " + status + " (code none, type " + type + ", param none)", null));
    }

    /**
     * The library follows a redirect, but OkHttp sends the key on only to the same host, port and scheme, and the check
     * takes no answer from elsewhere.
     */
    @ParameterizedTest
    @ValueSource(ints = {301, 302, 303, 307, 308})
    void aRedirectElsewhereGetsNoKeyAndNoAnswerAboutIt(int status) throws Exception {
        try (FakeOpenAi elsewhere = new FakeOpenAi()) {
            elsewhere.always(Script.json(200, MODELS));
            api.then(Script.json(status, "").header("Location", elsewhere.baseUrl() + "/models"));

            assertThat(model.checkKey(KEY, WAIT)).isEqualTo(new KeyUnchecked(REDIRECTED, null));

            assertThat(api.exchanges()).hasSize(1);
            Exchange there = elsewhere.exchange(0, WAIT);
            assertThat(there.headers).doesNotContainKey("authorization");
            assertThat(there.headers.values().stream().flatMap(List::stream)).noneMatch(value -> value.contains(KEY));
        }
    }

    @Test
    void aRedirectToTheSameServiceTakesTheKeyThereButGivesNoAnswerAboutIt() throws Exception {
        api.then(Script.json(307, "").header("Location", "/v1/models?moved=yes")).then(Script.json(200, MODELS));

        assertThat(model.checkKey(KEY, WAIT)).isEqualTo(new KeyUnchecked(REDIRECTED, null));

        assertThat(api.exchange(1, WAIT).path).isEqualTo("/v1/models?moved=yes");
        assertThat(api.exchange(1, WAIT).headers.get("authorization")).containsExactly("Bearer " + KEY);
    }

    /** OkHttp sends a request again of its own accord after a 503 that asks to wait no time (candidate 58). */
    @Test
    void anAnswerToARequestOkHttpSentAgainIsNoAnswerAboutTheKey() throws Exception {
        api.then(Script.json(503, error(null, "server_error")).header("retry-after", "0")).then(Script.json(200, MODELS));

        assertThat(model.checkKey(KEY, WAIT)).isEqualTo(new KeyUnchecked(REDIRECTED, null));

        assertThat(api.exchange(1, WAIT).headers.get("authorization")).containsExactly("Bearer " + KEY);
    }

    @Test
    void aServiceThatGivesNoAnswerInTimeLeavesTheKeyUncheckedAndTheCheckHangsUp() throws Exception {
        api.then(Script.json(200, MODELS).think(LONG));

        long started = System.nanoTime();
        KeyCheck check = model.checkKey(KEY, Duration.ofMillis(500));
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(check).isInstanceOfSatisfying(KeyUnchecked.class, unchecked -> {
            assertThat(unchecked.reason()).matches("No answer within PT0\\.5S: [A-Za-z0-9_.$]+( < [A-Za-z0-9_.$]+)*");
            assertThat(unchecked.retryAfter()).isNull();
        });
        assertThat(took).isLessThan(SOON);
        assertThat(api.exchange(0, WAIT).awaitGone(SOON)).as("the check hung up").isTrue();
    }

    /** A service that sends its answer a byte at a time, each within the time, still cannot keep a check longer. */
    @Test
    void theTimeBoundsTheWholeCheckNotEachRead() throws Exception {
        api.then(Script.json(200, MODELS).delay(Duration.ofMillis(100)));

        long started = System.nanoTime();
        KeyCheck check = model.checkKey(KEY, Duration.ofSeconds(1));
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(check).isInstanceOfSatisfying(KeyUnchecked.class,
                unchecked -> assertThat(unchecked.reason()).startsWith("No answer within PT1S: "));
        assertThat(took).as("the body alone would take %s s", MODELS.length() / 10).isLessThan(SOON);
        assertThat(api.exchange(0, WAIT).awaitGone(SOON)).as("the check hung up").isTrue();
    }

    /** Nothing listens at the port, or no such host is known: {@code .invalid} names none (RFC 2606). */
    @ParameterizedTest
    @ValueSource(strings = {"a closed port", "no such host"})
    void aServiceThatCannotBeReachedLeavesTheKeyUnchecked(String where) throws IOException {
        URI address = URI.create("http://check-of-a-key.invalid" + "/v1");
        if (where.equals("a closed port")) {
            try (ServerSocket socket = new ServerSocket(0)) {
                address = URI.create("http://127.0.0.1:" + socket.getLocalPort() + "/v1");
            }
        }
        try (OpenAiModel nowhere = OpenAiModel.checkingKeys(ID, address, Options.NONE)) {
            assertThat(nowhere.checkKey(KEY, WAIT)).isInstanceOfSatisfying(KeyUnchecked.class,
                    unchecked -> assertThat(unchecked.reason()).startsWith("The service could not be reached: ")
                            .doesNotContain(KEY));
        }
    }

    @Test
    void aServiceThatHangsUpWithoutAWordLeavesTheKeyUnchecked() {
        api.always(Script.hangUp());

        assertThat(model.checkKey(KEY, WAIT)).isInstanceOfSatisfying(KeyUnchecked.class, unchecked -> {
            assertThat(unchecked.reason()).matches("The check broke off: [A-Za-z0-9_.$]+( < [A-Za-z0-9_.$]+)*");
            assertThat(unchecked.retryAfter()).isNull();
        });
    }

    /** Such as a network's sign-in page, or a service at the address that is not an OpenAI-compatible API. */
    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"data\":\"none\"}", "{\"data\":[1]}", "<html>Sign in to the network</html>", ""})
    void anAnswerOf200ThatIsNoListOfModelsLeavesTheKeyUnchecked(String body) {
        api.then(Script.json(200, body));

        KeyCheck check = model.checkKey(KEY, WAIT);

        assertThat(check).isInstanceOfSatisfying(KeyUnchecked.class, unchecked -> assertThat(unchecked.reason())
                .startsWith("The service sent what the library cannot read: "));
        assertThat(check.toString()).doesNotContain(KEY);
    }

    @Test
    void aKeyThatCannotGoIntoAHeaderOrATimeoutBelowOneIsAMistakeAndSendsNothing() {
        for (String key : new String[] {null, "", "sk-proj with-a-space", "sk-proj\twith-a-tab", "sk-proj\nwith-a-line",
                "sk-proj-café", "sk-proj\u0000nul", "sk-proj\u007fdel"}) {
            assertThatThrownBy(() -> model.checkKey(key, WAIT)).as(String.valueOf(key))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A key to check is printable ASCII without spaces");
        }
        for (Duration timeout : new Duration[] {null, Duration.ZERO, Duration.ofMillis(-1)}) {
            assertThatThrownBy(() -> model.checkKey(KEY, timeout)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("timeout above zero");
        }
        assertThat(api.exchanges()).isEmpty();
    }

    /**
     * The library's OkHttp client refuses a request once it is closed, before sending it, which the adapter leaves to it:
     * a library that sent it would fail here.
     */
    @Test
    void aClosedAdapterChecksNothing() {
        model.close();

        assertThatThrownBy(() -> model.checkKey(KEY, WAIT)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
        assertThat(api.exchanges()).isEmpty();
    }

    /**
     * The adapter's two clients share one timer thread of the library, and checks start no thread; closing the adapter
     * ends every thread it made, those of its calls too.
     */
    @Test
    void checksStartNoThreadAndClosingEndsEveryThreadOfTheAdapter() throws Exception {
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        OpenAiModel calling = new OpenAiModel(ID, api.baseUrl(), PLATFORM_KEY, Options.NONE);
        OpenAiModel checking = OpenAiModel.checkingKeys(ID, api.baseUrl(), Options.NONE);
        api.then(Script.stream("ok"));
        assertThat(calling.generate(new Request(ID, "Be brief.", List.of(new Turn(Role.USER, "Hi")), WAIT, () -> false,
                null), piece -> { })).isInstanceOf(Completed.class);
        Set<Thread> made = madeSince(before);
        assertThat(made).filteredOn(thread -> thread.getName().equals(SLEEPER)).as("one timer for each adapter").hasSize(2);
        assertThat(made).as("a thread of the call").anyMatch(thread -> thread.getName().startsWith("openai-call-"));

        api.always(Script.json(200, MODELS));
        for (int i = 0; i < 20; i++) {
            assertThat(calling.checkKey(KEY, WAIT)).isEqualTo(new KeyTaken());
            assertThat(checking.checkKey(KEY, WAIT)).isEqualTo(new KeyTaken());
        }
        assertThat(madeSince(before)).as("no thread of the checks").isEqualTo(made);

        calling.close();
        checking.close();
        for (Thread thread : made) {
            thread.join(SOON.toMillis());
            assertThat(thread.isAlive()).as("%s of a closed adapter", thread.getName()).isFalse();
        }
    }

    /** The threads that adapters made since then: the library's timers, and OkHttp's of their calls. */
    private static Set<Thread> madeSince(Set<Thread> before) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.isAlive() && !before.contains(thread))
                .filter(thread -> thread.getName().equals(SLEEPER) || thread.getName().startsWith("openai-"))
                .collect(Collectors.toSet());
    }

    @Test
    void aRetryAfterIsAWholeNumberOfSeconds() {
        assertThat(OpenAiModel.retryAfter(List.of(" 23 "))).isEqualTo(Duration.ofSeconds(23));
        assertThat(OpenAiModel.retryAfter(List.of("0", "9"))).as("the first").isEqualTo(Duration.ZERO);
        assertThat(Stream.of(List.<String>of(), List.of(""), List.of("-1"), List.of("1.5"), List.of("1e3"),
                List.of("1234567890"), List.of("Wed, 21 Oct 2026 07:28:00 GMT")).map(OpenAiModel::retryAfter))
                .containsOnlyNulls();
    }
}
