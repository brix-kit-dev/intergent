package aie.adapters.modelopenai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import aie.adapters.modelopenai.FakeOpenAi.Exchange;
import aie.adapters.modelopenai.FakeOpenAi.Script;
import aie.adapters.modelopenai.OpenAiModel.Options;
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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The adapter's contract (A-9), against a fake API on a local socket: the answer, the request, the stops, the times,
 * the failures and the usage.
 */
class OpenAiModelTest {

    private static final String ID = "local/gpt-test";
    private static final String KEY = "test-key-for-the-fake-api";
    private static final String PROMPT = "Answer briefly.";
    private static final String TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final Duration WAIT = Duration.ofSeconds(10);
    /** How long the fake thinks or stalls when a test stops the call long before. */
    private static final Duration LONG = Duration.ofSeconds(30);
    /** How soon a stop must take effect, far below LONG, with room for a busy machine. */
    private static final Duration SOON = Duration.ofSeconds(5);
    private static final Cancellation NEVER = () -> false;
    /** The end of a reason that names an exception's classes, outermost first, and nothing they say. */
    private static final String CLASSES_ONLY = "[A-Za-z0-9_.$]+( < [A-Za-z0-9_.$]+)*, after \\d+ piece\\(s\\)";

    private FakeOpenAi api;
    private OpenAiModel model;

    /**
     * One call before the tests, whatever their order. The first call in a JVM loads the HTTP client's classes, which on
     * a busy machine can take longer than the shortest timeout here, and a test would then see no request at all.
     */
    @BeforeAll
    static void makeTheFirstCallOfThisJvm() throws IOException {
        try (FakeOpenAi first = new FakeOpenAi(); OpenAiModel warm = new OpenAiModel(ID, first.baseUrl(), KEY, Options.NONE)) {
            first.then(Script.stream("ok"));
            assertThat(warm.generate(ask("Hi"), piece -> { })).isInstanceOf(Completed.class);
        }
    }

    @BeforeEach
    void start() throws IOException {
        api = new FakeOpenAi();
        model = new OpenAiModel(ID, api.baseUrl(), KEY, Options.NONE);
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

    @Test
    void streamsTheAnswerPieceByPieceAndEndsWithTheUsageTheServiceCounted() {
        api.then(Script.stream("こんにちは", "、", "world").usage(25, 3));
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi"), said::add);

        assertThat(said).containsExactly("こんにちは", "、", "world");
        assertThat(result).isEqualTo(new Completed(new Usage(25, 3)));
    }

    /**
     * Point 137: OpenAI keeps a long input in its cache unasked, and tells how much of an input it read from there and how
     * much it wrote, which have prices of their own. A service that tells of no cache used none, and one that tells of more
     * than the whole input is held to it, so that no call costs less than nothing.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"cached_tokens":4000,"cache_write_tokens":7000,"audio_tokens":0}   | 4000  | 7000
            {"cached_tokens":4000}                                              | 4000  | 0
            {"cache_write_tokens":7000}                                         | 0     | 7000
            {}                                                                  | 0     | 0
            null                                                                | 0     | 0
            {"cached_tokens":4000,"cache_write_tokens":9000}                    | 4000  | 8000
            {"cached_tokens":13000,"cache_write_tokens":7000}                   | 12000 | 0
            {"cached_tokens":-1,"cache_write_tokens":-1}                        | 0     | 0
            """)
    void theInputThatTheServiceReadFromItsCacheOrWroteToItIsToldApart(String details, long read, long written) {
        api.then(Script.stream("1").usage(12_000, 1).inputDetails(details));

        assertThat(model.generate(ask("Hi"), piece -> { })).isEqualTo(new Completed(new Usage(12_000, 1, read, written)));
    }

    /**
     * Point 137: the counts of a service that tells one below zero, or one that is no number, are as none, so that the call
     * ends with its answer and an estimate, as one whose service tells no usage does.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            -1    | 1  | null
            25    | -1 | null
            12000 | 1  | {"cached_tokens":"many"}
            """)
    void countsThatCannotBeLeaveAnEstimate(long input, long output, String details) {
        api.then(Script.stream("1", "2").usage(input, output).inputDetails(details));

        assertThat(model.generate(ask("Hi"), piece -> { })).isEqualTo(new Completed(new Usage(estimated("Hi"), 2)));
    }

    /** The adapter asks for one choice, so another one a service sends is not part of the answer. */
    @Test
    void onlyTheFirstChoiceReachesTheOutput() {
        api.then(Script.stream("a").raw("{\"id\":\"chatcmpl-fake\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                + "\"model\":\"gpt-test\",\"choices\":[{\"index\":1,\"delta\":{\"content\":\"another\"},\"finish_reason\":null}]}"));
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi"), said::add);

        assertThat(said).containsExactly("a");
        assertThat(result).isInstanceOf(Completed.class);
    }

    @Test
    void sendsTheConversationWithTheModelsOptionsAndTheTraceparent() throws Exception {
        api.then(Script.stream("ok"));
        Request request = new Request(ID, PROMPT, List.of(new Turn(Role.USER, "Hi"), new Turn(Role.ASSISTANT, "Hello"),
                new Turn(Role.USER, "How are you?")), WAIT, NEVER, TRACEPARENT);

        try (OpenAiModel tuned = new OpenAiModel(ID, api.baseUrl(), KEY, new Options(256L, "none"))) {
            tuned.generate(request, piece -> { });
        }

        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.method).isEqualTo("POST");
        assertThat(seen.path).isEqualTo("/v1/chat/completions");
        assertThat(seen.header("authorization")).isEqualTo("Bearer " + KEY);
        assertThat(seen.header("traceparent")).isEqualTo(TRACEPARENT);
        JsonNode body = new ObjectMapper().readTree(seen.body);
        assertThat(body.get("model").asText()).as("the name after the deployment").isEqualTo("gpt-test");
        assertThat(body.get("stream").asBoolean()).isTrue();
        assertThat(body.at("/stream_options/include_usage").asBoolean()).isTrue();
        assertThat(body.path("store")).as("said in each request, as a switch at the provider decides without (point 127)")
                .isEqualTo(BooleanNode.FALSE);
        assertThat(body.path("service_tier").asText()).as("the tier whose price the registry gives, as the provider's"
                + " console decides without (point 135)").isEqualTo("default");
        assertThat(body.get("max_completion_tokens").asLong()).isEqualTo(256);
        assertThat(body.get("reasoning_effort").asText()).isEqualTo("none");
        assertThat(body.get("messages")).hasSize(4);
        assertThat(body.get("messages").findValuesAsText("role")).containsExactly("system", "user", "assistant", "user");
        assertThat(body.get("messages").findValuesAsText("content")).containsExactly(PROMPT, "Hi", "Hello", "How are you?");
    }

    /**
     * Point 118: over HTTP/2 all calls share one connection, and one that a firewall forgot would take every call after it
     * and answer none. A TLS client's first message lists the protocols it speaks: here HTTP/1.1 alone, by which each call
     * has a connection of its own, and a stop closes it.
     */
    @Test
    void offersNoOtherProtocolThanHttp11ForCallsAndForChecks() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getLoopbackAddress());
                OpenAiModel secure = new OpenAiModel(ID, URI.create("https://127.0.0.1:" + server.getLocalPort() + "/v1"),
                        KEY, Options.NONE)) {
            CompletableFuture<Boolean> called = CompletableFuture.supplyAsync(() -> offersHttp11Alone(server));
            secure.generate(ask("Hi"), piece -> { });
            assertThat(called.get(10, TimeUnit.SECONDS)).as("a call offers HTTP/1.1 alone").isTrue();

            CompletableFuture<Boolean> checked = CompletableFuture.supplyAsync(() -> offersHttp11Alone(server));
            secure.checkKey(KEY, WAIT);
            assertThat(checked.get(10, TimeUnit.SECONDS)).as("a check offers HTTP/1.1 alone").isTrue();
        }
    }

    /** Reads the first TLS record of the next connection, looks for its list of protocols, and hangs up. */
    private static boolean offersHttp11Alone(ServerSocket server) {
        try (Socket client = server.accept(); DataInputStream in = new DataInputStream(client.getInputStream())) {
            in.skipNBytes(3);
            String hello = new String(in.readNBytes(in.readUnsignedShort()), StandardCharsets.ISO_8859_1);
            // The extension 16: its length, the length of the list, and the one name after its length.
            return hello.contains("\0\20\0\13\0\11\10http/1.1");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Point 118: a call takes the connection that the one before it left, and a connection that nobody takes for 5 seconds
     * is closed, as in OpenAI's Python library. A firewall may forget an idle connection after some minutes without telling
     * anyone, and each one kept until then would take a call and answer nothing.
     */
    @Test
    void anIdleConnectionServesTheNextCallAndIsClosedWithinSeconds() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getLoopbackAddress());
                OpenAiModel idle = new OpenAiModel(ID, URI.create("http://127.0.0.1:" + server.getLocalPort() + "/v1"), KEY,
                        Options.NONE)) {
            CompletableFuture<Duration> open = CompletableFuture.supplyAsync(() -> openAfterTwoAnswers(server));

            assertThat(idle.generate(ask("Hi"), piece -> { })).isInstanceOf(Completed.class);
            assertThat(idle.generate(ask("Hi"), piece -> { })).isInstanceOf(Completed.class);

            assertThat(open.get(20, TimeUnit.SECONDS)).isBetween(Duration.ofSeconds(4), Duration.ofSeconds(9));
        }
    }

    /** Takes one connection, answers two calls on it, and tells how long it stays open after them. */
    private static Duration openAfterTwoAnswers(ServerSocket server) {
        String answer = "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\",\"choices\":"
                + "[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
        try (Socket client = server.accept(); DataInputStream in = new DataInputStream(client.getInputStream())) {
            client.setSoTimeout(15_000);
            for (int call = 0; call < 2; call++) {
                StringBuilder head = new StringBuilder();
                while (head.indexOf("\r\n\r\n") < 0) {
                    head.append((char) in.readUnsignedByte());
                }
                Matcher length = Pattern.compile("(?i)content-length: (\\d+)").matcher(head);
                assertThat(length.find()).isTrue();
                in.skipNBytes(Long.parseLong(length.group(1)));
                client.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: "
                        + answer.length() + "\r\n\r\n" + answer).getBytes(StandardCharsets.US_ASCII));
            }
            long answered = System.nanoTime();
            assertThat(in.read()).as("nothing more comes on it").isEqualTo(-1);
            return since(answered);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void sendsNoOptionsAndNoTraceparentItWasNotGiven() throws Exception {
        api.then(Script.stream("ok"));

        model.generate(ask("Hi"), piece -> { });

        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.header("traceparent")).isNull();
        JsonNode body = new ObjectMapper().readTree(seen.body);
        assertThat(body.has("max_completion_tokens")).isFalse();
        assertThat(body.has("reasoning_effort")).isFalse();
    }

    @Test
    void tellsTheServiceNothingAboutThisMachine() throws Exception {
        api.then(Script.stream("ok"));

        model.generate(ask("Hi"), piece -> { });

        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.headers.keySet()).noneMatch(name -> name.startsWith("x-stainless-"));
        List<String> machine = Stream.of("os.name", "os.version", "os.arch", "java.version", "java.vm.version")
                .map(System::getProperty).toList();
        assertThat(seen.headers.values().stream().flatMap(List::stream))
                .noneMatch(value -> machine.stream().anyMatch(value::contains))
                .noneMatch(value -> value.contains(kotlin.KotlinVersion.CURRENT.toString()));
    }

    @Test
    void printsNothingEvenWhenTheEnvironmentAsksTheLibraryForItsLog() {
        assertThat(System.getenv("OPENAI_LOG")).as("set by this module's Surefire configuration").isEqualTo("debug");
        api.then(Script.stream("a private answer"));
        PrintStream stderr = System.err;
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        System.setErr(new PrintStream(printed, true, StandardCharsets.UTF_8));
        try {
            model.generate(ask("a private question"), piece -> { });
        } finally {
            System.setErr(stderr);
        }

        assertThat(printed.toString(StandardCharsets.UTF_8)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(ints = {429, 500, 503})
    void triesOnceAsOnlyTheGatewayRetries(int status) {
        api.always(Script.status(status, null, "server_error").header("Retry-After", "1").header("x-should-retry", "true"));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class,
                failed -> assertThat(failed.status()).isEqualTo(status));
        assertThat(api.exchanges()).hasSize(1);
    }

    /**
     * OkHttp, under the library, asks once more at once when a 503 says Retry-After: 0, whatever the library's retries
     * are. So such a 503 costs two requests (README, known limits).
     */
    @Test
    void okHttpAsksOnceMoreWhenA503SaysRetryAfterZero() {
        api.always(Script.status(503, null, "server_error").header("Retry-After", "0"));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR));
        assertThat(api.exchanges()).hasSize(2);
    }

    /**
     * Point 53-5-2: a 401, a 402 or a 403 is a key the service would not take, and so is each 429 that OpenAI's list of
     * error codes gives for money that has run out, by its code or by its type; a 429 of any other code is a rate limit.
     */
    static Stream<Arguments> refusals() {
        return Stream.of(
                arguments(400, "invalid_value", "invalid_request_error", Kind.REJECTED),
                arguments(401, "invalid_api_key", "invalid_request_error", Kind.KEY_REFUSED),
                arguments(402, null, "billing_error", Kind.KEY_REFUSED),
                arguments(403, null, "permission_denied", Kind.KEY_REFUSED),
                arguments(404, "model_not_found", "invalid_request_error", Kind.REJECTED),
                arguments(408, null, "timeout", Kind.MODEL_ERROR),
                arguments(422, null, "invalid_request_error", Kind.REJECTED),
                arguments(429, "rate_limit_exceeded", "requests", Kind.RATE_LIMITED),
                arguments(429, "slow_down", "rate_limit_error", Kind.RATE_LIMITED),
                arguments(429, null, "rate_limit_error", Kind.RATE_LIMITED),
                arguments(429, "insufficient_quota", "insufficient_quota", Kind.KEY_REFUSED),
                arguments(429, "insufficient_quota", "requests", Kind.KEY_REFUSED),
                arguments(429, null, "insufficient_quota", Kind.KEY_REFUSED),
                arguments(429, "rate_limit_exceeded", "insufficient_quota", Kind.KEY_REFUSED),
                arguments(429, "credit_balance_exhausted", "rate_limit_error", Kind.KEY_REFUSED),
                arguments(429, "organization_spend_limit_exceeded", "rate_limit_error", Kind.KEY_REFUSED),
                arguments(429, "project_spend_limit_exceeded", "rate_limit_error", Kind.KEY_REFUSED),
                arguments(429, "api_key_spend_limit_exceeded", "rate_limit_error", Kind.KEY_REFUSED),
                arguments(429, "organization_usage_limit_exceeded", "rate_limit_error", Kind.KEY_REFUSED),
                arguments(500, null, "server_error", Kind.MODEL_ERROR),
                arguments(502, null, "server_error", Kind.MODEL_ERROR),
                arguments(503, null, "server_error", Kind.MODEL_ERROR));
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("refusals")
    void aRefusalEndsAsItsKindUsesNothingAndNeverQuotesTheService(int status, String code, String type, Kind kind) {
        api.then(Script.status(status, code, type));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(kind);
            assertThat(failed.status()).as("the status the service answered").isEqualTo(status);
            assertThat(failed.pieces()).isZero();
            assertThat(failed.usage()).isEqualTo(new Usage(0, 0));
            assertThat(failed.reason()).contains(String.valueOf(status)).contains(type)
                    .doesNotContain("sk-fake").doesNotContain("Incorrect");
            if (code != null) {
                assertThat(failed.reason()).contains(code);
            }
        });
    }

    /** What the service sends as its codes reaches the reason only as a short word, so that it cannot break a log line. */
    @Test
    void theServicesCodesReachTheReasonOnlyAsShortWords() {
        api.then(Script.status(400, "bad\ncode", "x".repeat(100)));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> assertThat(failed.reason())
                .contains("code bad?code").contains("type " + "x".repeat(64) + "...").doesNotContain("x".repeat(65))
                .doesNotContain("\n"));
    }

    /** Point 69: a redirect would send the whole conversation to an address the adapter was never given. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(ints = {301, 302, 303, 307, 308})
    void aRedirectIsNotFollowedAndIsARequestTheServiceWouldNotTake(int status) throws IOException {
        try (FakeOpenAi elsewhere = new FakeOpenAi()) {
            elsewhere.always(Script.stream("an answer from elsewhere"));
            api.then(Script.redirect(status, URI.create(elsewhere.baseUrl() + "/chat/completions")));
            List<String> said = new ArrayList<>();

            Result result = model.generate(ask("Hi"), said::add);

            assertThat(elsewhere.exchanges()).as("what reached the other address").isEmpty();
            assertThat(said).isEmpty();
            assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
                assertThat(failed.kind()).isEqualTo(Kind.REJECTED);
                assertThat(failed.status()).isEqualTo(status);
                assertThat(failed.usage()).isEqualTo(new Usage(0, 0));
                assertThat(failed.reason()).contains("answered " + status)
                        .contains(", a redirect, which this adapter does not follow")
                        .doesNotContain(elsewhere.baseUrl().getAuthority());
            });
            assertThat(api.exchanges()).hasSize(1);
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

        assertThat(result).isEqualTo(new Cancelled(new Usage(estimated("Hi"), 2)));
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
        api.then(Script.stream("1", "2", "3", "4", "5", "6").usage(40, 14));
        AtomicBoolean cancel = new AtomicBoolean();
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> {
            said.add(piece);
            cancel.set(said.size() == 2);
        });

        assertThat(said).containsExactly("1", "2");
        assertThat(result).isEqualTo(new Cancelled(new Usage(40, 14)));
    }

    /**
     * Point 106: while the reading thread hands a piece on, as when its write hangs, the service writes on into the
     * connection and charges for it. So a call stopped meanwhile reads on what came, handing none of it on, and has what the
     * end counted, not an estimate of what it read.
     */
    @Test
    void aStopWhileAPieceIsHandedOnReadsOnToTheEndThatCame() {
        api.then(Script.stream("1", "2", "3").usage(40, 9));
        AtomicBoolean cancel = new AtomicBoolean();
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> {
            said.add(piece);
            cancel.set(true);
            try {
                Thread.sleep(OpenAiModel.DRAIN.plusMillis(300).toMillis());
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
        Duration handOn = OpenAiModel.DRAIN.plusMillis(300);
        // The end comes half a DRAIN after the hand-on: a DRAIN after the stop, but well within one after the hand-on.
        api.then(Script.stream("1", "2").delay(handOn.plus(OpenAiModel.DRAIN.dividedBy(2)).dividedBy(2)).usage(40, 9));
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
        cancelLater(() -> first.await(WAIT.toNanos(), TimeUnit.NANOSECONDS), cancel, cancelledAt);

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> first.countDown());

        assertThat(since(cancelledAt.get())).isLessThan(SOON);
        assertThat(result).isEqualTo(new Cancelled(new Usage(estimated("Hi"), 1)));
        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.awaitGone(SOON)).as("the connection closed").isTrue();
        assertThat(Duration.ofNanos(seen.goneAt() - cancelledAt.get())).isLessThan(SOON);
    }

    /**
     * Points 106 and 122: a call stopped before the last chunk counted its usage has an estimate. One piece may hold
     * several tokens, so the estimate counts those of the text, 7 for this one as OpenAI's cookbook prints, not the pieces.
     */
    @Test
    void anEstimateCountsTheTokensOfTheTextRead() throws Exception {
        api.then(Script.stream("2 + 2 = 4", "again").stallAfter(1, LONG));
        CountDownLatch first = new CountDownLatch(1);
        AtomicBoolean cancel = new AtomicBoolean();
        AtomicLong cancelledAt = new AtomicLong();
        cancelLater(() -> first.await(WAIT.toNanos(), TimeUnit.NANOSECONDS), cancel, cancelledAt);

        Result result = model.generate(ask("Hi", WAIT, cancel::get), piece -> first.countDown());

        assertThat(result).isEqualTo(new Cancelled(new Usage(estimated("Hi"), 7)));
    }

    /**
     * Point 106: the pieces read after a stop, which nothing hands on, count by their text as well: 7 for the piece handed
     * on and 6 and 8 for the others, as OpenAI's cookbook prints, not 3 for three pieces.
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
        assertThat(result).isEqualTo(new Cancelled(new Usage(estimated("Hi"), 7 + 6 + 8)));
    }

    @Test
    void aCancelWhileTheModelThinksClosesTheConnectionBeforeAnyAnswer() throws Exception {
        api.then(Script.stream("1").think(LONG));
        AtomicBoolean cancel = new AtomicBoolean();
        AtomicLong cancelledAt = new AtomicLong();
        cancelLater(() -> api.exchange(0, WAIT) != null, cancel, cancelledAt);
        List<String> said = new ArrayList<>();

        Result result = model.generate(ask("Hi", WAIT, cancel::get), said::add);

        assertThat(since(cancelledAt.get())).isLessThan(SOON);
        assertThat(result).isEqualTo(new Cancelled(new Usage(estimated("Hi"), 0)));
        assertThat(said).isEmpty();
        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.awaitGone(SOON)).as("the connection closed while the model thought").isTrue();
        assertThat(Duration.ofNanos(seen.goneAt() - cancelledAt.get())).isLessThan(SOON);
        assertThat(seen.sent()).isZero();
    }

    /** Point 84: nor can a service that sent the status of an error, and then nothing of its body, hold a call. */
    @Test
    void aCancelWhileAnErrorsBodyStallsClosesTheConnectionAtOnce() throws Exception {
        api.then(Script.json(503, "{}").delay(LONG));
        AtomicBoolean cancel = new AtomicBoolean();
        AtomicLong cancelledAt = new AtomicLong();
        cancelLater(() -> api.exchange(0, WAIT) != null, cancel, cancelledAt);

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

    /** Sets the cancel 200 ms after the condition holds, from another thread, as the engine's cancel comes. */
    private static void cancelLater(Condition after, AtomicBoolean cancel, AtomicLong cancelledAt) {
        Thread.ofVirtual().start(() -> {
            try {
                if (after.holds()) {
                    Thread.sleep(200);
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
    void aModelThatThinksPastTheTimeoutTimesOutAndHangsUp() throws Exception {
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
    void anAnswerThatStallsPastTheTimeoutTimesOut() throws Exception {
        api.then(Script.stream("1", "2").stallAfter(1, LONG));
        long started = System.nanoTime();

        Result result = model.generate(ask("Hi", Duration.ofSeconds(1), NEVER), piece -> { });

        assertThat(since(started)).isBetween(Duration.ofSeconds(1), SOON);
        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.TIMED_OUT);
            assertThat(failed.pieces()).isEqualTo(1);
            assertThat(failed.usage()).isEqualTo(new Usage(estimated("Hi"), 1));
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
            assertThat(failed.usage()).isEqualTo(new Usage(estimated("Hi"), 2));
            assertThat(failed.reason()).matches("The answer broke off: " + CLASSES_ONLY).endsWith(", after 2 piece(s)");
        });
    }

    @Test
    void anErrorInTheStreamFailsAsAModelError() {
        api.then(Script.stream("1", "2").errorAfter(1));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR);
            assertThat(failed.status()).as("no status: the failure is no answer of the service's").isNull();
            assertThat(failed.pieces()).isEqualTo(1);
            assertThat(failed.usage()).isEqualTo(new Usage(estimated("Hi"), 1));
            assertThat(failed.reason()).contains("server_error").doesNotContain("processing your request");
        });
    }

    /** The library's message quotes the word it cannot read, which the service sent, so the reason names classes only. */
    @Test
    void aChunkTheLibraryCannotReadFailsAsAModelError() {
        api.then(Script.stream("1").raw("{\"id\": privateword}"));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR);
            assertThat(failed.status()).as("no status: the failure is no answer of the service's").isNull();
            assertThat(failed.pieces()).isZero();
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
        try (OpenAiModel nowhere = new OpenAiModel(ID, URI.create("http://127.0.0.1:" + closedPort + "/v1"), KEY, Options.NONE)) {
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

    /** M3-12-1: the service's content filter refused the answer, which is a refusal and not a request it did not take. */
    @Test
    void anAnswerTheContentFilterEndedIsRefused() {
        api.then(Script.stream("1", "2").finish("content_filter").usage(30, 2));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.REFUSED);
            assertThat(failed.status()).as("no status: the failure is no answer of the service's").isNull();
            assertThat(failed.pieces()).isEqualTo(2);
            assertThat(failed.usage()).isEqualTo(new Usage(30, 2));
        });
    }

    @Test
    void anAnswerCutAtItsLengthIsComplete() {
        api.then(Script.stream("1", "2").finish("length").usage(30, 2));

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
            assertThat(failed.reason()).contains("without its end");
        });
    }

    @Test
    void anAnswerWithAnEndItDoesNotKnowFailsAsAModelError() {
        api.then(Script.stream("1").finish("abort"));

        Result result = model.generate(ask("Hi"), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR);
            assertThat(failed.reason()).contains("abort");
        });
    }

    @Test
    void aCompleteAnswerWithoutUsageGetsAnEstimate() {
        api.then(Script.stream("1", "2", "3"));

        assertThat(model.generate(ask("Hi"), piece -> { })).isEqualTo(new Completed(new Usage(estimated("Hi"), 3)));
    }

    /** Point 122: 7, 6 and 8 tokens, as OpenAI's cookbook prints, with 4 for each of the messages and 3 for the reply. */
    @Test
    void anEstimateOfTheInputCountsItsTokensAndThoseOfEachMessage() {
        assertThat(model.estimatedInput("2 + 2 = 4", List.of(new Turn(Role.USER, "antidisestablishmentarianism"),
                new Turn(Role.ASSISTANT, "お誕生日おめでとう")))).isEqualTo(7 + 6 + 8 + 3 * 4 + 3);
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
    void anAdapterNeedsAnIdOfDeploymentAndModelAPlainAddressAndAKeyWhichItNeverRepeats() {
        for (String id : List.of("gpt-test", "/gpt-test", "local/")) {
            assertThatThrownBy(() -> new OpenAiModel(id, api.baseUrl(), KEY, Options.NONE))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("deployment/model");
        }
        for (String address : List.of("ftp://127.0.0.1/v1", "http://user:" + KEY + "@127.0.0.1/v1",
                "http://127.0.0.1/v1?key=" + KEY, "http://127.0.0.1/v1#a", "/v1", "http:///v1")) {
            assertThatThrownBy(() -> new OpenAiModel(ID, URI.create(address), KEY, Options.NONE))
                    .isInstanceOf(IllegalArgumentException.class).message().doesNotContain(KEY);
        }
        for (String key : new String[] {null, "", "  "}) {
            assertThatThrownBy(() -> new OpenAiModel(ID, api.baseUrl(), key, Options.NONE))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("key");
        }
        assertThatThrownBy(() -> new OpenAiModel(ID, api.baseUrl(), KEY, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OpenAiModel(ID, null, KEY, Options.NONE))
                .isInstanceOf(IllegalArgumentException.class).message().doesNotContain(KEY);
    }

    /** M3-11-2: a region pack's options for the adapter become these, so a misspelt effort fails before the engine starts. */
    @Test
    void optionsHoldOnlyWhatTheApiTakes() {
        String efforts = "none, minimal, low, medium, high, xhigh or max";

        assertThatThrownBy(() -> new Options(0L, null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("max_completion_tokens is at least 1, not 0");
        for (String misspelt : List.of("nnoe", "NONE", " ", "")) {
            assertThatThrownBy(() -> new Options(null, misspelt)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("reasoning_effort is " + efforts + ", not " + misspelt);
        }
        for (String effort : efforts.replace(" or ", ", ").split(", ")) {
            assertThat(new Options(null, effort).reasoningEffort()).isEqualTo(effort);
        }
        assertThat(new Options(1L, "none")).isEqualTo(new Options(1L, "none"));
    }

    @Test
    void itsThreadsLetTheProcessEnd() {
        api.then(Script.stream("ok"));

        model.generate(ask("Hi"), piece -> { });

        assertThat(Thread.getAllStackTraces().keySet())
                .filteredOn(thread -> thread.getName().startsWith("openai-call-"))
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
        api.always(Script.stream("a", "b", "c").delay(Duration.ofMillis(10)).usage(5, 3));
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
