package aie.adapters.modelanthropic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import aie.adapters.modelanthropic.AnthropicModel.Options;
import aie.adapters.modelanthropic.FakeAnthropic.Exchange;
import aie.adapters.modelanthropic.FakeAnthropic.Script;
import aie.ports.ModelPort.Cancellation;
import aie.ports.ModelPort.Cancelled;
import aie.ports.ModelPort.Completed;
import aie.ports.ModelPort.Failed;
import aie.ports.ModelPort.Failed.Kind;
import aie.ports.ModelPort.Request;
import aie.ports.ModelPort.Result;
import aie.ports.ModelPort.Role;
import aie.ports.ModelPort.Turn;
import aie.ports.ModelPort.Usage;
import com.anthropic.backends.AnthropicBackend;
import com.anthropic.client.okhttp.OkHttpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The adapter's contract (A-9), against a fake API on a local socket: the answer, the request, the stops, the times,
 * the failures and the usage.
 */
class AnthropicModelTest {

    private static final String ID = "local/claude-test";
    private static final String KEY = "test-key-for-the-fake-api";
    private static final String PROMPT = "Answer briefly.";
    private static final String TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final Options OPTIONS = new Options(1024L, null);
    /** The input the fake counts at the start of each answer, unless a test gives another. */
    private static final long COUNTED = 11;
    /** What an estimate counts for a piece of one token of OpenAI's vocabulary, such as "1" (point 122). */
    private static final long PIECE = 2;
    private static final Duration WAIT = Duration.ofSeconds(10);
    /** How long the fake thinks or stalls when a test stops the call long before. */
    private static final Duration LONG = Duration.ofSeconds(30);
    /** How soon a stop must take effect, far below LONG, with room for a busy machine. */
    private static final Duration SOON = Duration.ofSeconds(5);
    private static final Cancellation NEVER = () -> false;
    /** The end of a reason that names an exception's classes, outermost first, and nothing they say. */
    private static final String CLASSES_ONLY = "[A-Za-z0-9_.$]+( < [A-Za-z0-9_.$]+)*, after \\d+ piece\\(s\\)";
    /** The library's headers that would tell about this machine, as the fake sees their names. */
    private static final List<String> MACHINE_HEADERS = List.of("x-stainless-os", "x-stainless-os-version",
            "x-stainless-arch", "x-stainless-runtime-version", "x-stainless-kotlin-version");

    private FakeAnthropic api;
    private AnthropicModel model;

    /**
     * One call before the tests, whatever their order. The first call in a JVM loads the HTTP client's classes, which on
     * a busy machine can take longer than the shortest timeout here, and a test would then see no request at all.
     */
    @BeforeAll
    static void makeTheFirstCallOfThisJvm() throws IOException {
        try (FakeAnthropic first = new FakeAnthropic();
                AnthropicModel warm = new AnthropicModel(ID, first.baseUrl(), KEY, OPTIONS)) {
            first.then(Script.stream("ok"));
            assertThat(warm.generate(ask("Hi"), piece -> { })).isInstanceOf(Completed.class);
        }
    }

    @BeforeEach
    void start() throws IOException {
        api = new FakeAnthropic();
        model = new AnthropicModel(ID, api.baseUrl(), KEY, OPTIONS);
    }

    @AfterEach
    void stop() throws IOException {
        model.close();
        api.close();
    }

    private static Request ask(String said, Duration timeout, Cancellation cancellation) {
        return new Request(ID, PROMPT, List.of(new Turn(Role.USER, said)), timeout, cancellation, null);
    }

    private static Request ask(String said) {
        return ask(said, WAIT, NEVER);
    }

    private long estimated(String said) {
        return model.estimatedInput(PROMPT, List.of(new Turn(Role.USER, said)));
    }

    private static Duration since(long nanos) {
        return Duration.ofNanos(System.nanoTime() - nanos);
    }

    private static List<String> fields(JsonNode body) {
        List<String> names = new ArrayList<>();
        body.fieldNames().forEachRemaining(names::add);
        return names;
    }

    @Test
    void streamsTheAnswerPieceByPieceAndEndsWithTheUsageTheServiceCounted() {
        api.then(Script.stream("こんにちは", "、", "world").usage(25, 1, 3));
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi"), said::add);

        assertThat(said).containsExactly("こんにちは", "、", "world");
        assertThat(result).isEqualTo(new Completed(new Usage(25, 3)));
    }

    /** A thinking model's thoughts and their signatures are not the answer; the text a text block starts with is. */
    @Test
    void onlyTextReachesTheOutput() {
        api.then(Script.stream("world")
                .raw("content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":"
                        + "{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}}")
                .raw("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":"
                        + "{\"type\":\"thinking_delta\",\"thinking\":\"a private thought\"}}")
                .raw("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":"
                        + "{\"type\":\"signature_delta\",\"signature\":\"c2lnbmVk\"}}")
                .raw("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}")
                .raw("content_block_start", "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":"
                        + "{\"type\":\"redacted_thinking\",\"data\":\"c2VjcmV0\"}}")
                .raw("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}")
                .raw("content_block_start", "{\"type\":\"content_block_start\",\"index\":2,\"content_block\":"
                        + "{\"type\":\"text\",\"text\":\"Hello, \"}}"));
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi"), said::add);

        assertThat(said).containsExactly("Hello, ", "world");
        assertThat(result).isInstanceOf(Completed.class);
    }

    @Test
    void sendsTheConversationWithTheModelsOptionsAndTheTraceparent() throws Exception {
        api.then(Script.stream("ok"));
        Request request = new Request(ID, PROMPT, List.of(new Turn(Role.USER, "Hi"), new Turn(Role.ASSISTANT, "Hello"),
                new Turn(Role.USER, "How are you?")), WAIT, NEVER, TRACEPARENT);

        try (AnthropicModel tuned = new AnthropicModel(ID, api.baseUrl(), KEY, new Options(256L, "adaptive"))) {
            tuned.generate(request, piece -> { });
        }

        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.method).isEqualTo("POST");
        assertThat(seen.path).isEqualTo("/v1/messages");
        assertThat(seen.header("authorization")).as("as this library sends a key (V-4)").isEqualTo("Bearer " + KEY);
        assertThat(seen.header("x-api-key")).isNull();
        assertThat(seen.header("anthropic-version")).as("the library's API version").isNotBlank();
        assertThat(seen.header("traceparent")).isEqualTo(TRACEPARENT);
        JsonNode body = new ObjectMapper().readTree(seen.body);
        assertThat(fields(body)).containsExactlyInAnyOrder("model", "max_tokens", "system", "messages", "thinking", "stream");
        assertThat(body.get("model").asText()).as("the name after the deployment").isEqualTo("claude-test");
        assertThat(body.get("stream").asBoolean()).isTrue();
        assertThat(body.get("max_tokens").asLong()).isEqualTo(256);
        assertThat(body.at("/thinking/type").asText()).isEqualTo("adaptive");
        assertThat(body.get("system").asText()).isEqualTo(PROMPT);
        assertThat(body.get("messages")).hasSize(3);
        assertThat(body.get("messages").findValuesAsText("role")).containsExactly("user", "assistant", "user");
        assertThat(body.get("messages").findValuesAsText("content")).containsExactly("Hi", "Hello", "How are you?");
    }

    /**
     * Point 118: a connection that a firewall forgot stays open and answers nothing, and all calls after it would go there.
     * The library's client pings its connections every minute by itself, which closes such a one; this notices a new
     * version that no longer does.
     */
    @Test
    void theLibraryPingsItsConnectionsEveryMinuteToFindTheDeadOnes() throws Exception {
        AnthropicBackend backend = AnthropicBackend.builder().baseUrl(api.baseUrl().toString()).build();
        try (OkHttpClient http = OkHttpClient.builder().backend(backend).build()) {
            // The library hides this method from Java's compiler, though not from Java.
            var under = (okhttp3.OkHttpClient) OkHttpClient.class.getMethod("getOkHttpClient$anthropic_java_client_okhttp").invoke(http);
            assertThat(under.pingIntervalMillis()).isEqualTo(60_000);
        }
    }

    /** Nothing but what every request needs: the API of this library's version refuses temperature and the like. */
    @Test
    void sendsNoThinkingAndNoTraceparentItWasNotGiven() throws Exception {
        api.then(Script.stream("ok"));

        model.generate(ask("Hi"), piece -> { });

        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.header("traceparent")).isNull();
        JsonNode body = new ObjectMapper().readTree(seen.body);
        assertThat(fields(body)).containsExactlyInAnyOrder("model", "max_tokens", "system", "messages", "stream");
        assertThat(body.get("max_tokens").asLong()).isEqualTo(OPTIONS.maxTokens());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"adaptive", "disabled", "between_tools"})
    void sendsEachThinkingAsTheApiSpellsIt(String thinking) throws Exception {
        api.then(Script.stream("ok"));

        try (AnthropicModel tuned = new AnthropicModel(ID, api.baseUrl(), KEY, new Options(256L, thinking))) {
            tuned.generate(ask("Hi"), piece -> { });
        }

        JsonNode body = new ObjectMapper().readTree(api.exchange(0, WAIT).body);
        assertThat(fields(body.get("thinking"))).containsExactly("type");
        assertThat(body.at("/thinking/type").asText()).isEqualTo(thinking);
    }

    @Test
    void tellsTheServiceNothingAboutThisMachine() throws Exception {
        api.then(Script.stream("ok"));

        model.generate(ask("Hi"), piece -> { });

        Exchange seen = api.exchange(0, WAIT);
        for (String header : MACHINE_HEADERS) {
            assertThat(seen.headers.get(header)).as(header).containsExactly(AnthropicModel.UNKNOWN);
        }
        List<String> machine = Stream.of("os.name", "os.version", "os.arch", "java.version", "java.vm.version")
                .map(System::getProperty).toList();
        assertThat(seen.headers.values().stream().flatMap(List::stream))
                .noneMatch(value -> machine.stream().anyMatch(value::contains))
                .noneMatch(value -> value.contains(kotlin.KotlinVersion.CURRENT.toString()));
    }

    /**
     * The library reads these when it is asked to, and the adapter never asks: they would send each call elsewhere, as
     * another account, or with headers nobody chose. This machine's own ANTHROPIC_BASE_URL serves something else.
     */
    @Test
    void takesNothingFromTheEnvironment() throws Exception {
        assertThat(System.getenv()).as("set by this module's Surefire configuration")
                .containsKeys("ANTHROPIC_BASE_URL", "ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_CUSTOM_HEADERS");
        api.then(Script.stream("ok"));

        assertThat(model.generate(ask("Hi"), piece -> { })).as("the call went to the address given")
                .isInstanceOf(Completed.class);

        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.headers.get("authorization")).as("the key given, and not the environment's key or token")
                .containsExactly("Bearer " + KEY);
        assertThat(seen.header("x-api-key")).isNull();
        assertThat(seen.header("x-from-the-environment")).isNull();
    }

    @Test
    void printsNothingEvenWhenTheEnvironmentAsksTheLibraryForItsLog() {
        assertThat(System.getenv("ANTHROPIC_LOG")).as("set by this module's Surefire configuration").isEqualTo("debug");
        api.then(Script.stream("a private answer"));
        PrintStream stderr = System.err;
        PrintStream stdout = System.out;
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        PrintStream catcher = new PrintStream(printed, true, StandardCharsets.UTF_8);
        System.setErr(catcher);
        System.setOut(catcher);
        try {
            model.generate(ask("a private question"), piece -> { });
        } finally {
            System.setErr(stderr);
            System.setOut(stdout);
        }

        assertThat(printed.toString(StandardCharsets.UTF_8)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(ints = {408, 429, 500, 503, 504, 529})
    void triesOnceAsOnlyTheGatewayRetries(int status) {
        api.always(Script.status(status, "api_error", null).header("Retry-After", "1").header("x-should-retry", "true"));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class,
                failed -> assertThat(failed.status()).isEqualTo(status));
        assertThat(api.exchanges()).hasSize(1);
    }

    /**
     * OkHttp, under the library, asks once more at once when a 503 says Retry-After: 0, whatever the library's retries
     * are, and nothing outside it can turn that off. So such a 503 costs two requests (README, known limits).
     */
    @Test
    void okHttpAsksOnceMoreWhenA503SaysRetryAfterZero() {
        api.always(Script.status(503, "api_error", null).header("Retry-After", "0"));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR));
        assertThat(api.exchanges()).hasSize(2);
    }

    static Stream<Arguments> refusals() {
        return Stream.of(
                arguments(400, "invalid_request_error", null, Kind.REJECTED),
                arguments(401, "authentication_error", null, Kind.KEY_REFUSED),
                arguments(402, "billing_error", null, Kind.KEY_REFUSED),
                arguments(403, "permission_error", null, Kind.KEY_REFUSED),
                arguments(404, "not_found_error", null, Kind.REJECTED),
                arguments(408, "timeout_error", null, Kind.MODEL_ERROR),
                arguments(413, "request_too_large", null, Kind.REJECTED),
                arguments(429, "rate_limit_error", null, Kind.RATE_LIMITED),
                arguments(429, "rate_limit_error", "enforced_spend_limit_reached", Kind.KEY_REFUSED),
                arguments(500, "api_error", null, Kind.MODEL_ERROR),
                arguments(504, "timeout_error", null, Kind.MODEL_ERROR),
                arguments(529, "overloaded_error", null, Kind.MODEL_ERROR));
    }

    /**
     * The monthly spend limit comes as a 429 too, but lasts until it resets, so no retry or wait gets through (V-4): like a
     * 401, a 402 or a 403, it is a key the service would not take (point 53-5-1), the platform's here.
     */
    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("refusals")
    void aRefusalEndsAsItsKindUsesNothingAndNeverQuotesTheService(int status, String type, String code, Kind kind) {
        api.then(Script.status(status, type, code));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(kind);
            assertThat(failed.status()).as("the status the service answered").isEqualTo(status);
            assertThat(failed.pieces()).isZero();
            assertThat(failed.usage()).isEqualTo(new Usage(0, 0));
            assertThat(failed.reason()).contains("answered " + status).contains("type " + type)
                    .contains("code " + (code != null ? code : "none")).doesNotContain("private");
        });
    }

    /** What the service sends as its codes reaches the reason only as a short word, so that it cannot break a log line. */
    @Test
    void theServicesCodesReachTheReasonOnlyAsShortWords() {
        api.then(Script.status(400, "x".repeat(100), "bad\ncode"));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> assertThat(failed.reason())
                .contains("code bad?code").contains("type " + "x".repeat(64) + "...").doesNotContain("x".repeat(65))
                .doesNotContain("\n"));
    }

    /** A redirect would send the whole conversation to an address the adapter was never given (V-4). */
    @ParameterizedTest(name = "{0}")
    @ValueSource(ints = {301, 302, 303, 307, 308})
    void aRedirectIsNotFollowedAndIsARequestTheServiceWouldNotTake(int status) throws IOException {
        try (FakeAnthropic elsewhere = new FakeAnthropic()) {
            elsewhere.always(Script.stream("an answer from elsewhere"));
            api.then(Script.redirect(status, URI.create(elsewhere.baseUrl() + "/v1/messages")));

            Result result = model.generate(ask("Hi"), piece -> { });

            assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
                assertThat(failed.kind()).isEqualTo(Kind.REJECTED);
                assertThat(failed.status()).isEqualTo(status);
                assertThat(failed.usage()).isEqualTo(new Usage(0, 0));
                assertThat(failed.reason()).contains("answered " + status)
                        .contains(", a redirect, which this adapter does not follow");
            });
            assertThat(api.exchanges()).hasSize(1);
            assertThat(elsewhere.exchanges()).isEmpty();
        }
    }

    @Test
    void aCancelBetweenPiecesStopsTheAnswerThere() throws Exception {
        api.then(Script.stream("1", "2", "3", "4", "5", "6").delay(Duration.ofSeconds(1)));
        AtomicBoolean cancel = new AtomicBoolean();
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> {
            said.add(piece);
            cancel.set(said.size() == 2);
        });

        assertThat(result).isEqualTo(new Cancelled(new Usage(COUNTED, 2 * PIECE)));
        assertThat(said).containsExactly("1", "2");
        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.awaitGone(SOON)).as("the connection closed").isTrue();
        assertThat(seen.sent()).isLessThan(6);
    }

    /**
     * Point 106: what keeps coming after a stop is read on for a while at most, handed on to no one, counted, and then the
     * answer is closed.
     */
    @Test
    void aStoppedCallReadsOnForAWhileAtMostAndCountsWhatItRead() throws Exception {
        String[] many = new String[60];
        for (int i = 0; i < many.length; i++) {
            many[i] = Integer.toString(i + 1);
        }
        api.then(Script.stream(many).delay(Duration.ofMillis(50)));
        AtomicBoolean cancel = new AtomicBoolean();
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> {
            said.add(piece);
            cancel.set(said.size() == 2);
        });

        assertThat(said).containsExactly("1", "2");
        assertThat(result).isInstanceOfSatisfying(Cancelled.class,
                cancelled -> assertThat(cancelled.usage().outputTokens()).isGreaterThan(2).isLessThan(60));
        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.awaitGone(SOON)).as("the connection closed").isTrue();
        assertThat(seen.sent()).isLessThan(60);
    }

    /**
     * Pieces that came at once are read from the buffer before the watcher can look, so the reading thread looks too. It
     * hands none of them on, but reads on to their end, which counts what the answer used (point 106).
     */
    @Test
    void aCancelAlsoStopsThePiecesThatHaveComeAlready() {
        api.then(Script.stream("1", "2", "3", "4", "5", "6").usage(COUNTED, 1, 14));
        AtomicBoolean cancel = new AtomicBoolean();
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> {
            said.add(piece);
            cancel.set(said.size() == 2);
        });

        assertThat(said).containsExactly("1", "2");
        assertThat(result).isEqualTo(new Cancelled(new Usage(COUNTED, 14)));
    }

    /**
     * Point 106: while the reading thread hands a piece on, as when its write hangs, the service writes on into the
     * connection and charges for it. So a call stopped meanwhile reads on what came, handing none of it on, and has what the
     * end counted, not an estimate of what it read.
     */
    @Test
    void aStopWhileAPieceIsHandedOnReadsOnToTheEndThatCame() {
        api.then(Script.stream("1", "2", "3").usage(40, 2, 9));
        AtomicBoolean cancel = new AtomicBoolean();
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> {
            said.add(piece);
            cancel.set(true);
            try {
                Thread.sleep(AnthropicModel.DRAIN.plusMillis(300).toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        assertThat(said).containsExactly("1");
        assertThat(result).isEqualTo(new Cancelled(new Usage(40, 9)));
    }

    /**
     * Point 106: the half second of reading on counts from when the piece is handed on, not from the stop, as the reading
     * thread could read nothing meanwhile. So an end that comes soon after a long hand-on is still read.
     */
    @Test
    void anEndThatComesSoonAfterALongHandOnIsStillRead() {
        Duration handOn = AnthropicModel.DRAIN.plusMillis(300);
        // The end comes half a DRAIN after the hand-on: a DRAIN after the stop, but well within one after the hand-on.
        api.then(Script.stream("1", "2").delay(handOn.plus(AnthropicModel.DRAIN.dividedBy(2)).dividedBy(2)).usage(40, 2, 9));
        AtomicBoolean cancel = new AtomicBoolean();
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> {
            said.add(piece);
            cancel.set(true);
            try {
                Thread.sleep(handOn.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        assertThat(said).containsExactly("1");
        assertThat(result).isEqualTo(new Cancelled(new Usage(40, 9)));
    }

    @Test
    void aCancelWhileTheAnswerStallsClosesTheConnectionSoon() throws Exception {
        api.then(Script.stream("1", "2").stallAfter(1, LONG));
        CountDownLatch first = new CountDownLatch(1);
        AtomicBoolean cancel = new AtomicBoolean();
        AtomicLong cancelledAt = new AtomicLong();
        cancelLater(() -> first.await(WAIT.toNanos(), TimeUnit.NANOSECONDS), Duration.ofMillis(200), cancel, cancelledAt);

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> first.countDown());

        assertThat(since(cancelledAt.get())).isLessThan(SOON);
        assertThat(result).isEqualTo(new Cancelled(new Usage(COUNTED, PIECE)));
        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.awaitGone(SOON)).as("the connection closed").isTrue();
        assertThat(Duration.ofNanos(seen.goneAt() - cancelledAt.get())).isLessThan(SOON);
    }

    /**
     * Points 106 and 122: a call stopped before the end counted its output has an estimate. One piece may hold several
     * tokens, so the estimate counts those of the text, twice the 7 that OpenAI's cookbook prints for this one, not the
     * pieces.
     */
    @Test
    void anEstimateCountsTheTokensOfTheTextRead() throws Exception {
        api.then(Script.stream("2 + 2 = 4", "again").stallAfter(1, LONG));
        CountDownLatch first = new CountDownLatch(1);
        AtomicBoolean cancel = new AtomicBoolean();
        AtomicLong cancelledAt = new AtomicLong();
        cancelLater(() -> first.await(WAIT.toNanos(), TimeUnit.NANOSECONDS), Duration.ofMillis(200), cancel, cancelledAt);

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> first.countDown());

        assertThat(result).isEqualTo(new Cancelled(new Usage(COUNTED, 2 * 7)));
    }

    /**
     * Point 106: the pieces read after a stop, which nothing hands on, count by their text as well: twice the 7 of the
     * piece handed on and the 6 and 8 of the others, as OpenAI's cookbook prints them, not three pieces.
     */
    @Test
    void anEstimateCountsTheTextReadOnAfterAStop() {
        api.then(Script.stream("2 + 2 = 4", "antidisestablishmentarianism", "お誕生日おめでとう").stallAfter(3, LONG));
        AtomicBoolean cancel = new AtomicBoolean();
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> {
            said.add(piece);
            cancel.set(true);
        });

        assertThat(said).containsExactly("2 + 2 = 4");
        assertThat(result).isEqualTo(new Cancelled(new Usage(COUNTED, 2 * (7 + 6 + 8))));
    }

    /**
     * Anthropic starts its answer before the model thinks, with the input it counted (V-4). So a cancel while the model
     * thinks closes the answer's stream, and the call has the input as counted, not an estimate.
     */
    @Test
    void aCancelWhileTheModelThinksAfterTheStartClosesTheConnectionAndKeepsTheCountedInput() throws Exception {
        api.then(Script.stream("1").stallAfter(0, LONG).usage(40, 2, 9));
        AtomicBoolean cancel = new AtomicBoolean();
        AtomicLong cancelledAt = new AtomicLong();
        cancelLater(() -> api.exchange(0, WAIT) != null, Duration.ofSeconds(1), cancel, cancelledAt);
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi", WAIT, cancel::get), said::add);

        assertThat(since(cancelledAt.get())).isLessThan(SOON);
        assertThat(result).as("the output the start counted").isEqualTo(new Cancelled(new Usage(40, 2)));
        assertThat(said).isEmpty();
        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.awaitGone(SOON)).as("the connection closed while the model thought").isTrue();
        assertThat(Duration.ofNanos(seen.goneAt() - cancelledAt.get())).isLessThan(SOON);
    }

    @Test
    void aCancelBeforeTheAnswerBeginsClosesTheConnectionWithAnEstimate() throws Exception {
        api.then(Script.stream("1").think(LONG));
        AtomicBoolean cancel = new AtomicBoolean();
        AtomicLong cancelledAt = new AtomicLong();
        cancelLater(() -> api.exchange(0, WAIT) != null, Duration.ofMillis(200), cancel, cancelledAt);
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi", WAIT, cancel::get), said::add);

        assertThat(since(cancelledAt.get())).isLessThan(SOON);
        assertThat(result).isEqualTo(new Cancelled(new Usage(estimated("Hi"), 0)));
        assertThat(said).isEmpty();
        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.awaitGone(SOON)).as("the connection closed before any answer").isTrue();
        assertThat(Duration.ofNanos(seen.goneAt() - cancelledAt.get())).isLessThan(SOON);
        assertThat(seen.sent()).isZero();
    }

    /** Point 84: nor can a service that sent the status of an error, and then nothing of its body, hold a call. */
    @Test
    void aCancelWhileAnErrorsBodyStallsClosesTheConnectionAtOnce() throws Exception {
        api.then(Script.json(503, "{}").delay(LONG));
        AtomicBoolean cancel = new AtomicBoolean();
        AtomicLong cancelledAt = new AtomicLong();
        cancelLater(() -> api.exchange(0, WAIT) != null, Duration.ofMillis(200), cancel, cancelledAt);

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> { });

        assertThat(since(cancelledAt.get())).isLessThan(SOON);
        assertThat(result).isInstanceOf(Cancelled.class);
        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.awaitGone(SOON)).as("the connection closed").isTrue();
        assertThat(Duration.ofNanos(seen.goneAt() - cancelledAt.get())).isLessThan(SOON);
    }

    @Test
    void aCancelAskedBeforeTheCallStopsItAtOnce() {
        api.always(Script.stream("1").think(LONG));
        long started = System.nanoTime();

        Result result = model.generate(ask("Hi", WAIT, () -> true), piece -> { });

        assertThat(since(started)).isLessThan(SOON);
        assertThat(result).isInstanceOf(Cancelled.class);
        assertThat(result.usage().outputTokens()).isZero();
    }

    /** Sets the cancel a while after the condition holds, from another thread, as the engine's cancel comes. */
    private static void cancelLater(Condition after, Duration delay, AtomicBoolean cancel, AtomicLong cancelledAt) {
        Thread.ofVirtual().start(() -> {
            try {
                if (after.holds()) {
                    Thread.sleep(delay);
                    cancelledAt.set(System.nanoTime());
                    cancel.set(true);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    @FunctionalInterface
    private interface Condition {

        boolean holds() throws InterruptedException;
    }

    @Test
    void aServiceThatSendsNothingPastTheTimeoutTimesOutAndHangsUp() throws Exception {
        api.then(Script.stream("1").think(LONG));
        long started = System.nanoTime();

        Result result = model.generate(ask("Hi", Duration.ofSeconds(1), NEVER), piece -> { });

        assertThat(since(started)).isBetween(Duration.ofSeconds(1), SOON);
        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.TIMED_OUT);
            assertThat(failed.status()).as("no status: the failure is no answer of the service's").isNull();
            assertThat(failed.pieces()).isZero();
            assertThat(failed.usage()).isEqualTo(new Usage(estimated("Hi"), 0));
        });
        assertThat(api.exchange(0, WAIT).awaitGone(SOON)).as("the connection closed").isTrue();
    }

    @Test
    void aModelThatThinksPastTheTimeoutAfterTheStartTimesOutWithTheCountedInput() throws Exception {
        api.then(Script.stream("1").stallAfter(0, LONG).usage(40, 2, 9));
        long started = System.nanoTime();

        Result result = model.generate(ask("Hi", Duration.ofSeconds(2), NEVER), piece -> { });

        assertThat(since(started)).isBetween(Duration.ofSeconds(2), SOON);
        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.TIMED_OUT);
            assertThat(failed.pieces()).isZero();
            assertThat(failed.usage()).isEqualTo(new Usage(40, 2));
        });
        assertThat(api.exchange(0, WAIT).awaitGone(SOON)).as("the connection closed").isTrue();
    }

    @Test
    void anAnswerThatStallsPastTheTimeoutTimesOut() throws Exception {
        api.then(Script.stream("1", "2").stallAfter(1, LONG));
        long started = System.nanoTime();

        Result result = model.generate(ask("Hi", Duration.ofSeconds(1), NEVER), piece -> { });

        assertThat(since(started)).isBetween(Duration.ofSeconds(1), SOON);
        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.TIMED_OUT);
            assertThat(failed.pieces()).isEqualTo(1);
            assertThat(failed.usage()).isEqualTo(new Usage(COUNTED, PIECE));
        });
        assertThat(api.exchange(0, WAIT).awaitGone(SOON)).as("the connection closed").isTrue();
    }

    @Test
    void anAnswerTooSlowForTheTimeoutTimesOut() throws Exception {
        api.then(Script.stream(IntStream.rangeClosed(1, 100).mapToObj(Integer::toString).toArray(String[]::new))
                .delay(Duration.ofMillis(100)));
        long started = System.nanoTime();

        Result result = model.generate(ask("Hi", Duration.ofSeconds(1), NEVER), piece -> { });

        assertThat(since(started)).isBetween(Duration.ofSeconds(1), SOON);
        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.TIMED_OUT);
            assertThat(failed.pieces()).isBetween(1, 20);
        });
        assertThat(api.exchange(0, WAIT).awaitGone(SOON)).as("the connection closed").isTrue();
    }

    /**
     * The library sends at most 64 requests at once, and its own time limit only starts once a request is sent. So a
     * call that waits in its line still ends on time, by this adapter's clock.
     */
    @Test
    void aCallWaitingInTheLibrarysLineStillEndsOnTime() throws Exception {
        api.always(Script.stream("1").think(LONG));
        AtomicBoolean release = new AtomicBoolean();
        List<CompletableFuture<Result>> waiting = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            waiting.add(CompletableFuture.supplyAsync(() -> model.generate(ask("Hi", LONG, release::get), piece -> { }),
                    runnable -> Thread.ofVirtual().start(runnable)));
        }
        try {
            api.exchange(63, WAIT);
            long started = System.nanoTime();

            Result result = model.generate(ask("Hi", Duration.ofSeconds(1), NEVER), piece -> { });

            assertThat(since(started)).isBetween(Duration.ofSeconds(1), SOON);
            assertThat(result).isInstanceOfSatisfying(Failed.class,
                    failed -> assertThat(failed.kind()).isEqualTo(Kind.TIMED_OUT));
            assertThat(api.exchanges()).as("the 65th request never left").hasSize(64);
        } finally {
            release.set(true);
        }
        for (CompletableFuture<Result> call : waiting) {
            assertThat(call.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isInstanceOf(Cancelled.class);
        }
    }

    @Test
    void anAnswerThatBreaksOffFailsAsAModelError() {
        api.then(Script.stream("1", "2", "3").breakAfter(2));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR);
            assertThat(failed.status()).as("no status: the failure is no answer of the service's").isNull();
            assertThat(failed.pieces()).isEqualTo(2);
            assertThat(failed.usage()).isEqualTo(new Usage(COUNTED, 2 * PIECE));
            assertThat(failed.reason()).matches("The answer broke off: " + CLASSES_ONLY).endsWith(", after 2 piece(s)");
        });
    }

    /** Anthropic tells of a failure under way, as when the model is overloaded, with an error event in the answer. */
    @Test
    void anErrorInTheStreamFailsAsAModelError() {
        api.then(Script.stream("1", "2").errorAfter(1));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR);
            assertThat(failed.status()).as("no status: the failure is no answer of the service's").isNull();
            assertThat(failed.pieces()).isEqualTo(1);
            assertThat(failed.usage()).isEqualTo(new Usage(COUNTED, PIECE));
            assertThat(failed.reason()).contains("in the answer").contains("type overloaded_error").doesNotContain("private");
        });
    }

    /** The library's message quotes the word it cannot read, which the service sent, so the reason names classes only. */
    @Test
    void anEventTheLibraryCannotReadFailsAsAModelError() {
        api.then(Script.stream("1").raw("content_block_delta", "{\"type\": privateword}"));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR);
            assertThat(failed.status()).as("no status: the failure is no answer of the service's").isNull();
            assertThat(failed.pieces()).isZero();
            assertThat(failed.usage()).isEqualTo(new Usage(COUNTED, 1));
            assertThat(failed.reason()).matches("The service sent what the library cannot read: " + CLASSES_ONLY)
                    .doesNotContain("privateword");
        });
    }

    @Test
    void aServiceThatCannotBeReachedFailsAsAModelErrorAndUsesNothing() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        try (AnthropicModel nowhere = new AnthropicModel(ID, URI.create("http://127.0.0.1:" + closedPort), KEY, OPTIONS)) {
            Result result = nowhere.generate(ask("Hi"), piece -> { });

            assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
                assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR);
                assertThat(failed.status()).as("no status: the failure is no answer of the service's").isNull();
                assertThat(failed.usage()).isEqualTo(new Usage(0, 0));
                assertThat(failed.reason()).matches("The service could not be reached: " + CLASSES_ONLY)
                        .contains("java.net.ConnectException");
            });
        }
    }

    /** Claude declined to answer, which is a refusal (M3-12-1); the reason names its category, never the explanation. */
    @Test
    void anAnswerTheModelDeclinedIsRefused() {
        api.then(Script.stream("1", "2").refusal("cyber").usage(30, 1, 2));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.REFUSED);
            assertThat(failed.status()).as("no status: the failure is no answer of the service's").isNull();
            assertThat(failed.pieces()).isEqualTo(2);
            assertThat(failed.usage()).isEqualTo(new Usage(30, 2));
            assertThat(failed.reason()).contains("declined").contains("category cyber").doesNotContain("private");
        });
    }

    @Test
    void aRefusalWithoutItsDetailsIsRefusedAllTheSame() {
        api.then(Script.stream("1").finish("refusal"));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.REFUSED);
            assertThat(failed.reason()).contains("category none");
        });
    }

    /** An answer cut at the longest the request allows, or where the model's context ends, is an answer all the same. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"end_turn", "max_tokens", "model_context_window_exceeded"})
    void anAnswerThatEndedOrWasCutIsComplete(String finish) {
        api.then(Script.stream("1", "2").finish(finish).usage(30, 1, 2));

        assertThat(model.generate(ask("Hi"), piece -> { })).isEqualTo(new Completed(new Usage(30, 2)));
    }

    @Test
    void anAnswerWithoutItsEndFailsAsAModelError() {
        api.then(Script.stream("1", "2").finish(null));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR);
            assertThat(failed.status()).as("no status: the failure is no answer of the service's").isNull();
            assertThat(failed.pieces()).isEqualTo(2);
            assertThat(failed.usage()).isEqualTo(new Usage(COUNTED, 2 * PIECE));
            assertThat(failed.reason()).contains("without its end");
        });
    }

    /** The adapter asks for no stop sequences, tools or pauses, so such an end, or one the library does not know, is wrong. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"stop_sequence", "tool_use", "pause_turn", "abort"})
    void anAnswerWithAnEndItDidNotAskForFailsAsAModelError(String finish) {
        api.then(Script.stream("1").finish(finish));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR);
            assertThat(failed.reason()).contains("ended as " + finish);
        });
    }

    /** Point 137: and tells both apart, as they have prices of their own. */
    @Test
    void theInputCountsWhatTheModelWroteToItsCacheAndReadFromIt() {
        api.then(Script.stream("1").startUsage("{\"input_tokens\":5,\"cache_creation_input_tokens\":100,"
                + "\"cache_read_input_tokens\":1000,\"output_tokens\":1}"));

        assertThat(model.generate(ask("Hi"), piece -> { })).isEqualTo(new Completed(new Usage(1105, 1, 1000, 100)));
    }

    /** The end's counts are the call's totals, so each one it gives replaces the start's, and the others stand. */
    @Test
    void theCountsAtTheEndReplaceThoseAtTheStart() {
        api.then(Script.stream("1")
                .startUsage("{\"input_tokens\":5,\"cache_creation_input_tokens\":100,\"cache_read_input_tokens\":1000,"
                        + "\"output_tokens\":1}")
                .deltaUsage("{\"input_tokens\":7,\"cache_read_input_tokens\":2000,\"output_tokens\":9}"));

        assertThat(model.generate(ask("Hi"), piece -> { })).isEqualTo(new Completed(new Usage(7 + 100 + 2000, 9, 2000, 100)));
    }

    /** Point 122: twice the 7, 6 and 8 that OpenAI's cookbook prints, the 4 of each message and the 3 of the reply. */
    @Test
    void anEstimateOfTheInputCountsTwiceTheTokensOfOpenAisVocabulary() {
        assertThat(model.estimatedInput("2 + 2 = 4", List.of(new Turn(Role.USER, "antidisestablishmentarianism"),
                new Turn(Role.ASSISTANT, "お誕生日おめでとう")))).isEqualTo(2 * (7 + 6 + 8 + 3 * 4 + 3));
    }

    /**
     * Point 122: what Anthropic itself counts for a text, for claude-haiku-5-5 and claude-sonnet-5-5 alike, asked of its
     * token counting endpoint on 2026-12-27, less the 8 of the message around it. Characters say little about it: the
     * English line has 2.7 of them to a token, and the digits have one.
     */
    static Stream<Arguments> textsThatAnthropicCounted() {
        return Stream.of(
                arguments("Could you move my booking to three o'clock tomorrow afternoon?", 23),
                arguments("予約の時間を明日の午後三時に変更したいのですが、可能でしょうか。", 30),
                arguments("请问周六下午还有空位吗？我们一共四个人。", 21),
                arguments("토요일 오후에 예약할 수 있을까요? 네 명입니다.", 27),
                arguments("4 8 1 5 1 6 2 3 4 2 1 0 8 6 4 2 0 9 7 5", 39),
                arguments("2026-12-27 10:30 ¥12,800; 2026-12-28 11:45 ¥9,600", 36),
                arguments("{\"id\":17,\"name\":\"A-3\",\"size\":[12,7.5],\"ok\":true}", 29),
                arguments("dGhpcyBpcyBub3QgYSBrZXksIGp1c3Qgc29tZSB0ZXh0IGluIGJhc2U2NA==", 57),
                arguments("QXJZKWVPFGHTBNMLRDSCYEUOIA", 26),
                arguments("!?#%&*()[]{}<>|~^;:,.-_=+/@$", 27),
                arguments("𠮷𡈽𡌛𡑮𡢽", 20),
                arguments("😀🎉🧑🏽‍💻", 15));
    }

    @ParameterizedTest
    @MethodSource("textsThatAnthropicCounted")
    void anEstimateIsNoLowerThanAnthropicsOwnCount(String text, long counted) {
        api.then(Script.stream(text).finish(null));

        assertThat(model.generate(ask("Hi"), piece -> { }).usage().outputTokens()).isBetween(counted, 2 * counted);
    }

    @Test
    void aFailureOfTheOutputComesBackAsItIsAndHangsUp() throws Exception {
        api.then(Script.stream("1", "2").stallAfter(1, LONG));
        IllegalStateException broken = new IllegalStateException("The output broke");

        assertThatThrownBy(() -> model.generate(ask("Hi"), piece -> {
            throw broken;
        })).isSameAs(broken);

        assertThat(api.exchange(0, WAIT).awaitGone(SOON)).as("the connection closed").isTrue();
    }

    /** An output that fails as its thread is interrupted fails as itself, not as an interrupted call. */
    @Test
    void aFailureOfTheOutputComesBackAsItIsEvenWhenItsThreadIsInterrupted() throws Exception {
        api.then(Script.stream("1", "2").stallAfter(1, LONG));
        IllegalStateException broken = new IllegalStateException("The output broke, as its thread was interrupted");

        try {
            assertThatThrownBy(() -> model.generate(ask("Hi"), piece -> {
                Thread.currentThread().interrupt();
                throw broken;
            })).isSameAs(broken);
        } finally {
            Thread.interrupted();
        }

        assertThat(api.exchange(0, WAIT).awaitGone(SOON)).as("the connection closed").isTrue();
    }

    @Test
    void anInterruptedCallFailsAsInterruptedAndKeepsTheFlag() throws Exception {
        api.then(Script.stream("1").think(LONG));
        CompletableFuture<Result> result = new CompletableFuture<>();
        AtomicBoolean flagKept = new AtomicBoolean();
        Thread caller = Thread.ofVirtual().start(() -> {
            result.complete(model.generate(ask("Hi"), piece -> { }));
            flagKept.set(Thread.currentThread().isInterrupted());
        });
        api.exchange(0, WAIT);

        caller.interrupt();

        assertThat(result.get(SOON.toSeconds(), TimeUnit.SECONDS)).isInstanceOfSatisfying(Failed.class,
                failed -> assertThat(failed.kind()).isEqualTo(Kind.INTERRUPTED));
        caller.join(SOON);
        assertThat(flagKept).isTrue();
        assertThat(api.exchange(0, WAIT).awaitGone(SOON)).as("the connection closed").isTrue();
    }

    @Test
    void aRequestTheAdapterCannotSendIsAMistake() {
        Turn hi = new Turn(Role.USER, "Hi");
        assertThatThrownBy(() -> model.generate(new Request("local/other", PROMPT, List.of(hi), WAIT, NEVER, null), piece -> { }))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("local/other");
        assertThatThrownBy(() -> model.generate(new Request(ID, PROMPT, List.of(hi), Duration.ZERO, NEVER, null), piece -> { }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> model.generate(new Request(ID, PROMPT, List.of(hi), WAIT, null, null), piece -> { }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> model.generate(new Request(ID, null, List.of(hi), WAIT, NEVER, null), piece -> { }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> model.generate(new Request(ID, PROMPT, List.of(), WAIT, NEVER, null), piece -> { }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> model.generate(new Request(ID, PROMPT, List.of(new Turn(Role.ASSISTANT, "Hi")), WAIT, NEVER,
                null), piece -> { })).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> model.generate(new Request(ID, PROMPT, List.of(new Turn(Role.USER, null)), WAIT, NEVER,
                null), piece -> { })).isInstanceOf(IllegalArgumentException.class);
        assertThat(api.exchanges()).isEmpty();
    }

    @Test
    void anAdapterNeedsAnIdOfDeploymentAndModelAPlainAddressAKeyAndOptionsAndNeverRepeatsTheKey() {
        for (String id : List.of("claude-test", "/claude-test", "local/")) {
            assertThatThrownBy(() -> new AnthropicModel(id, api.baseUrl(), KEY, OPTIONS))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("deployment/model");
        }
        for (String address : List.of("ftp://127.0.0.1", "http://user:" + KEY + "@127.0.0.1",
                "http://127.0.0.1?key=" + KEY, "http://127.0.0.1#a", "/v1", "http:///v1")) {
            assertThatThrownBy(() -> new AnthropicModel(ID, URI.create(address), KEY, OPTIONS))
                    .isInstanceOf(IllegalArgumentException.class).message().doesNotContain(KEY);
        }
        for (String key : new String[] {null, "", "  "}) {
            assertThatThrownBy(() -> new AnthropicModel(ID, api.baseUrl(), key, OPTIONS))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("key");
        }
        assertThatThrownBy(() -> new AnthropicModel(ID, api.baseUrl(), KEY, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max_tokens");
        assertThatThrownBy(() -> new AnthropicModel(ID, null, KEY, OPTIONS))
                .isInstanceOf(IllegalArgumentException.class).message().doesNotContain(KEY);
    }

    /** A region pack's options for the adapter become these, so a misspelt thinking fails before the engine starts. */
    @Test
    void optionsHoldOnlyWhatTheApiTakes() {
        for (Long tokens : new Long[] {null, 0L, -1L}) {
            assertThatThrownBy(() -> new Options(tokens, null)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("max_tokens is at least 1, and every request gives it, not " + tokens);
        }
        for (String misspelt : List.of("Adaptive", "enabled", "auto", " ", "")) {
            assertThatThrownBy(() -> new Options(1L, misspelt)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("thinking is adaptive, disabled or between_tools, not " + misspelt);
        }
        for (String thinking : List.of("adaptive", "disabled", "between_tools")) {
            assertThat(new Options(1L, thinking).thinking()).isEqualTo(thinking);
        }
        assertThat(new Options(1L, null).thinking()).as("left to the model").isNull();
        assertThat(new Options(1L, "adaptive")).isEqualTo(new Options(1L, "adaptive"));
    }

    @Test
    void itsThreadsLetTheProcessEnd() {
        api.then(Script.stream("ok"));

        model.generate(ask("Hi"), piece -> { });

        assertThat(Thread.getAllStackTraces().keySet())
                .filteredOn(thread -> thread.getName().startsWith("anthropic-call-"))
                .isNotEmpty()
                .allMatch(Thread::isDaemon);
    }

    @Test
    void aCallLooksAtItsCancelNoMoreOnceItHasEnded() throws Exception {
        api.then(Script.stream("ok"));
        AtomicInteger looks = new AtomicInteger();

        model.generate(ask("Hi", WAIT, () -> looks.incrementAndGet() < 0), piece -> { });
        int atTheEnd = looks.get();
        Thread.sleep(200);

        assertThat(looks.get()).as("at most the look under way as the call ended").isLessThanOrEqualTo(atTheEnd + 1);
    }

    @Test
    void aClosedAdapterTakesNoMoreCalls() {
        model.close();

        assertThatThrownBy(() -> model.generate(ask("Hi"), piece -> { })).isInstanceOf(IllegalStateException.class);
        assertThat(api.exchanges()).isEmpty();
    }

    @Test
    void piecesReachTheOutputInOrderFromManyCallsAtOnce() throws Exception {
        api.always(Script.stream("a", "b", "c").delay(Duration.ofMillis(10)).usage(5, 1, 3));
        List<CompletableFuture<List<String>>> calls = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            calls.add(CompletableFuture.supplyAsync(() -> {
                List<String> said = new CopyOnWriteArrayList<>();
                assertThat(model.generate(ask("Hi"), said::add)).isEqualTo(new Completed(new Usage(5, 3)));
                return said;
            }, runnable -> Thread.ofVirtual().start(runnable)));
        }
        for (CompletableFuture<List<String>> call : calls) {
            assertThat(call.get(WAIT.toSeconds(), TimeUnit.SECONDS)).containsExactly("a", "b", "c");
        }
    }
}
