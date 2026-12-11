package aie.adapters.modelanthropic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.modelanthropic.AnthropicModel.Options;
import aie.adapters.modelanthropic.FakeAnthropic.Exchange;
import aie.adapters.modelanthropic.FakeAnthropic.Script;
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

    private static final String ID = "local/claude-test";
    private static final String PLATFORM_KEY = "platform-key-for-the-fake-api";
    /** The key a test checks, put together when it runs, so that the source holds nothing a secret scanner takes for a key. */
    private static final String KEY = "sk-" + "ant-tenant-key-for-the-fake-api";
    private static final Options OPTIONS = new Options(1024L, null);
    private static final Duration WAIT = Duration.ofSeconds(10);
    /** How long the fake keeps a check waiting when a test lets it run out of time long before. */
    private static final Duration LONG = Duration.ofSeconds(30);
    /** How soon a check that runs out of time must end, far below LONG, with room for a busy machine. */
    private static final Duration SOON = Duration.ofSeconds(5);
    /** A list of models as the API answers it, the first model alone, as a check asks for. */
    private static final String MODELS = "{\"data\":[{\"type\":\"model\",\"id\":\"claude-test\",\"display_name\":\"Claude"
            + " Test\",\"created_at\":\"2026-01-01T00:00:00Z\"}],\"has_more\":true,\"first_id\":\"claude-test\","
            + "\"last_id\":\"claude-test\"}";
    /** The thread the library starts for each client's options, to wait between retries. */
    private static final String SLEEPER = "DefaultSleeper";

    private FakeAnthropic api;
    private AnthropicModel model;

    /** An error body as Anthropic writes it, whose message quotes the key, as a service's message may. */
    private static String error(String type) {
        return "{\"type\":\"error\",\"error\":{\"type\":\"" + type + "\",\"message\":\"invalid x-api-key " + KEY + "\"},"
                + "\"request_id\":\"req_fake\"}";
    }

    /** One check before the tests, whatever their order: the first in a JVM loads the HTTP client's classes. */
    @BeforeAll
    static void makeTheFirstCheckOfThisJvm() throws IOException {
        try (FakeAnthropic first = new FakeAnthropic();
                AnthropicModel warm = new AnthropicModel(ID, first.baseUrl(), PLATFORM_KEY, OPTIONS)) {
            first.then(Script.json(200, MODELS));
            assertThat(warm.checkKey(KEY, WAIT)).isEqualTo(new KeyTaken());
        }
    }

    @BeforeEach
    void start() throws IOException {
        api = new FakeAnthropic();
        model = new AnthropicModel(ID, api.baseUrl(), PLATFORM_KEY, OPTIONS);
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
        assertThat(seen.path).as("the list's first model alone").isEqualTo("/v1/models?limit=1");
        assertThat(seen.headers.get("x-api-key")).as("the key it checks, once").containsExactly(KEY);
        assertThat(seen.headers).as("no bearer token, so no key of the platform's").doesNotContainKey("authorization");
        assertThat(seen.headers.values().stream().flatMap(List::stream)).noneMatch(value -> value.contains(PLATFORM_KEY));
        assertThat(seen.header("anthropic-version")).as("the library's API version").isNotBlank();
        assertThat(seen.body).isEmpty();
        for (String header : List.of("x-stainless-os", "x-stainless-os-version", "x-stainless-arch",
                "x-stainless-runtime-version", "x-stainless-kotlin-version")) {
            assertThat(seen.headers.get(header)).as(header).containsExactly(AnthropicModel.UNKNOWN);
        }
        assertThat(api.exchanges()).hasSize(1);
    }

    /**
     * An adapter for a deployment whose models the platform calls with no key of its own (point 53-4, decision 4): it
     * checks keys, and calls no model without a key that the call goes with (point 53-5-1).
     */
    @Test
    void anAdapterWithNoKeyOfThePlatformsChecksKeysAndCallsNoModelWithoutAKeyOfTheCalls() throws Exception {
        try (AnthropicModel checking = AnthropicModel.checkingKeys(ID, api.baseUrl(), OPTIONS)) {
            api.then(Script.json(401, error("authentication_error"))).then(Script.json(200, MODELS));

            assertThat(checking.checkKey("sk-" + "ant-another-key-of-the-tenant", WAIT)).isInstanceOf(KeyRefused.class);
            assertThat(checking.checkKey(KEY, WAIT)).isEqualTo(new KeyTaken());
            assertThatThrownBy(() -> checking.generate(new Request(ID, "Be brief.", List.of(new Turn(Role.USER, "Hi")),
                    WAIT, () -> false, null), piece -> { }))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("no key of the platform's");

            assertThat(api.exchanges()).as("the call sent nothing").hasSize(2);
            assertThat(api.exchange(1, WAIT).headers.get("x-api-key")).containsExactly(KEY);
            assertThat(api.exchange(1, WAIT).headers).doesNotContainKey("authorization");
        }
        assertThatThrownBy(() -> AnthropicModel.checkingKeys("claude-test", api.baseUrl(), OPTIONS))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("deployment/model");
        assertThatThrownBy(() -> AnthropicModel.checkingKeys(ID, URI.create("http://user:" + KEY + "@127.0.0.1"), OPTIONS))
                .isInstanceOf(IllegalArgumentException.class).message().doesNotContain(KEY);
        assertThatThrownBy(() -> AnthropicModel.checkingKeys(ID, api.baseUrl(), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("options");
    }

    @ParameterizedTest
    @CsvSource({"401, authentication_error", "403, permission_error"})
    void a401OrA403RefusesTheKeyAndTheReasonQuotesNothingTheServiceSaid(int status, String type) {
        api.then(Script.json(status, error(type)));

        KeyCheck check = model.checkKey(KEY, WAIT);

        assertThat(check).isInstanceOfSatisfying(KeyRefused.class, refused -> assertThat(refused.reason())
                .isEqualTo("The service answered " + status + " (type " + type + ", code none)"));
        assertThat(check.toString()).doesNotContain(KEY).doesNotContain("invalid");
    }

    @Test
    void aBusyServiceSaysNothingAboutTheKeyAndHowLongToWait() {
        api.then(Script.json(429, error("rate_limit_error")).header("retry-after", "23"))
                .then(Script.json(529, error("overloaded_error")).header("retry-after", "Wed, 21 Oct 2026 07:28:00 GMT"))
                .then(Script.json(500, error("api_error")));

        assertThat(model.checkKey(KEY, WAIT)).isEqualTo(new KeyUnchecked(
                "The service answered 429 (type rate_limit_error, code none)", Duration.ofSeconds(23)));
        assertThat(model.checkKey(KEY, WAIT)).as("a date is no number of seconds").isEqualTo(new KeyUnchecked(
                "The service answered 529 (type overloaded_error, code none)", null));
        assertThat(model.checkKey(KEY, WAIT)).isEqualTo(new KeyUnchecked(
                "The service answered 500 (type api_error, code none)", null));
    }

    /** A status about something else than the key, such as a request the service does not know, says nothing of it. */
    @ParameterizedTest
    @CsvSource({"400, invalid_request_error", "404, not_found_error", "413, request_too_large"})
    void aStatusAboutSomethingElseLeavesTheKeyUnchecked(int status, String type) {
        api.then(Script.json(status, error(type)));

        assertThat(model.checkKey(KEY, WAIT)).isEqualTo(new KeyUnchecked(
                "The service answered " + status + " (type " + type + ", code none)", null));
    }

    /** OkHttp would send x-api-key on to any address, so the key goes nowhere a redirect points. */
    @ParameterizedTest
    @ValueSource(ints = {301, 302, 303, 307, 308})
    void aRedirectIsNotFollowedSoTheKeyGoesNowhereElse(int status) throws Exception {
        try (FakeAnthropic elsewhere = new FakeAnthropic()) {
            elsewhere.always(Script.json(200, MODELS));
            api.then(Script.redirect(status, elsewhere.baseUrl().resolve("/v1/models?limit=1")));

            assertThat(model.checkKey(KEY, WAIT)).isEqualTo(new KeyUnchecked("The service answered " + status
                    + " (type none, code none), a redirect, which a check does not follow", null));

            assertThat(api.exchanges()).hasSize(1);
            assertThat(elsewhere.exchanges()).isEmpty();
        }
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
        URI address = URI.create("http://check-of-a-key.invalid");
        if (where.equals("a closed port")) {
            try (ServerSocket socket = new ServerSocket(0)) {
                address = URI.create("http://127.0.0.1:" + socket.getLocalPort());
            }
        }
        try (AnthropicModel nowhere = AnthropicModel.checkingKeys(ID, address, OPTIONS)) {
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

    /** Such as a network's sign-in page, or a service at the address that is not Anthropic's API. */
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
        for (String key : new String[] {null, "", "sk-ant with-a-space", "sk-ant\twith-a-tab", "sk-ant\nwith-a-line",
                "sk-ant-café", "sk-ant\u0000nul", "sk-ant\u007fdel"}) {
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
        AnthropicModel calling = new AnthropicModel(ID, api.baseUrl(), PLATFORM_KEY, OPTIONS);
        AnthropicModel checking = AnthropicModel.checkingKeys(ID, api.baseUrl(), OPTIONS);
        api.then(Script.stream("ok"));
        assertThat(calling.generate(new Request(ID, "Be brief.", List.of(new Turn(Role.USER, "Hi")), WAIT, () -> false,
                null), piece -> { })).isInstanceOf(Completed.class);
        Set<Thread> made = madeSince(before);
        assertThat(made).filteredOn(thread -> thread.getName().equals(SLEEPER)).as("one timer for each adapter").hasSize(2);
        assertThat(made).as("a thread of the call").anyMatch(thread -> thread.getName().startsWith("anthropic-call-"));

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
                .filter(thread -> thread.getName().equals(SLEEPER) || thread.getName().startsWith("anthropic-"))
                .collect(Collectors.toSet());
    }

    @Test
    void aRetryAfterIsAWholeNumberOfSeconds() {
        assertThat(AnthropicModel.retryAfter(List.of(" 23 "))).isEqualTo(Duration.ofSeconds(23));
        assertThat(AnthropicModel.retryAfter(List.of("0", "9"))).as("the first").isEqualTo(Duration.ZERO);
        assertThat(Stream.of(List.<String>of(), List.of(""), List.of("-1"), List.of("1.5"), List.of("1e3"),
                List.of("1234567890"), List.of("Wed, 21 Oct 2026 07:28:00 GMT")).map(AnthropicModel::retryAfter))
                .containsOnlyNulls();
    }
}
