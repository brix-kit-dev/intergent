package aie.adapters.modelopenai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.modelopenai.FakeOpenAi.Exchange;
import aie.adapters.modelopenai.FakeOpenAi.Script;
import aie.adapters.modelopenai.OpenAiModel.Options;
import aie.ports.ModelPort.ApiKey;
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
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The calls that go with a key of their own, an application's (point 53-5-2), against a fake API on a local socket:
 * which key each request carries, how the service's refusal of a key ends the call, and what such calls share with the
 * platform's.
 */
class CallKeyTest {

    private static final String ID = "local/gpt-test";
    private static final String PLATFORM_KEY = "platform-key-for-the-fake-api";
    /** Keys of applications, put together when the test runs, so that the source holds nothing a scanner takes for a key. */
    private static final String KEY = "sk-" + "proj-key-of-one-application";
    private static final String OTHER_KEY = "sk-" + "proj-key-of-another-application";
    /** What the client of the calls with keys of their own holds in place of a key, which no request may carry. */
    private static final String NO_KEY_OF_ITS_OWN = "no-key-of-its-own";
    private static final String PROMPT = "Answer briefly.";
    private static final String TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final Options OPTIONS = new Options(256L, "low");
    private static final Duration WAIT = Duration.ofSeconds(10);
    /** How soon the threads of a closed adapter must end, or a stop take effect, with room for a busy machine. */
    private static final Duration SOON = Duration.ofSeconds(5);
    /** How long the fake thinks when a test stops the call long before. */
    private static final Duration LONG = Duration.ofSeconds(30);
    /** How long the library's cleaners get to close what they close once the collector has run, with room to spare. */
    private static final Duration CLEANERS = Duration.ofMillis(500);
    /** The thread the library starts for the options of each client that is given no timer, to wait between retries. */
    private static final String SLEEPER = "DefaultSleeper";

    private FakeOpenAi api;
    private OpenAiModel model;

    /** One call before the tests, whatever their order: the first in a JVM loads the HTTP client's classes. */
    @BeforeAll
    static void makeTheFirstCallOfThisJvm() throws IOException {
        try (FakeOpenAi first = new FakeOpenAi(); OpenAiModel warm = new OpenAiModel(ID, first.baseUrl(), PLATFORM_KEY, OPTIONS)) {
            first.then(Script.stream("ok"));
            assertThat(warm.generate(ask("Hi", KEY), piece -> { })).isInstanceOf(Completed.class);
        }
    }

    @BeforeEach
    void start() throws IOException {
        api = new FakeOpenAi();
        model = new OpenAiModel(ID, api.baseUrl(), PLATFORM_KEY, OPTIONS);
    }

    @AfterEach
    void stop() throws IOException {
        model.close();
        api.close();
    }

    /** A request with what the user said, going with that key of its own, or with the platform's for none. */
    private static Request ask(String said, String key) {
        return new Request(ID, PROMPT, List.of(new Turn(Role.USER, said)), WAIT, () -> false, TRACEPARENT,
                key == null ? null : ApiKey.of(key));
    }

    /** An error body as OpenAI writes it, whose message quotes the key, as OpenAI's own does in part. */
    private static String error(String code, String type) {
        return "{\"error\":{\"message\":\"Incorrect API key provided: " + KEY + ".\",\"type\":\"" + type + "\","
                + "\"param\":null,\"code\":" + (code == null ? "null" : "\"" + code + "\"") + "}}";
    }

    /** Every value of every header that the request carried. */
    private static List<String> values(Exchange exchange) {
        return exchange.headers.values().stream().flatMap(List::stream).toList();
    }

    @Test
    void aCallWithAKeyOfItsOwnGoesWithThatKeyAloneAndOneWithNoneGoesWithThePlatforms() throws Exception {
        api.then(Script.stream("Hello")).then(Script.stream("Hello")).then(Script.stream("Hello"));

        assertThat(model.generate(ask("Hi", KEY), piece -> { })).isInstanceOf(Completed.class);
        assertThat(model.generate(ask("Hi", null), piece -> { })).isInstanceOf(Completed.class);
        assertThat(model.generate(ask("Hi", OTHER_KEY), piece -> { })).isInstanceOf(Completed.class);

        Exchange first = api.exchange(0, WAIT);
        Exchange platforms = api.exchange(1, WAIT);
        Exchange other = api.exchange(2, WAIT);
        assertThat(first.headers.get("authorization")).as("the call's key, once").containsExactly("Bearer " + KEY);
        assertThat(values(first)).noneMatch(value -> value.contains(PLATFORM_KEY) || value.contains(NO_KEY_OF_ITS_OWN));
        assertThat(platforms.headers.get("authorization")).as("the platform's key, as before")
                .containsExactly("Bearer " + PLATFORM_KEY);
        assertThat(values(platforms)).as("nothing of the call before it")
                .noneMatch(value -> value.contains(KEY) || value.contains(NO_KEY_OF_ITS_OWN));
        assertThat(other.headers.get("authorization")).as("its own key, not the first call's")
                .containsExactly("Bearer " + OTHER_KEY);
        assertThat(values(other)).noneMatch(value -> value.contains(PLATFORM_KEY) || value.contains(KEY)
                || value.contains(NO_KEY_OF_ITS_OWN));
        for (Exchange keyed : List.of(first, other)) {
            assertThat(keyed.method + " " + keyed.path).isEqualTo(platforms.method + " " + platforms.path);
            assertThat(keyed.body).as("the same request as the platform's").isEqualTo(platforms.body);
            assertThat(keyed.headers.keySet()).as("the platform's headers").isEqualTo(platforms.headers.keySet());
            assertThat(keyed.header("traceparent")).isEqualTo(TRACEPARENT);
            assertThat(keyed.headers.keySet()).as("nothing about this machine").noneMatch(name -> name.startsWith("x-stainless-"));
        }
    }

    @Test
    void callsAtOnceEachGoWithTheirOwnKey() throws Exception {
        api.always(Script.stream("ok"));
        List<String> keys = IntStream.range(0, 12).mapToObj(i -> i % 3 == 0 ? null : "sk-" + "proj-key-number-" + i).toList();

        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Result>> results = new ArrayList<>();
            for (int i = 0; i < keys.size(); i++) {
                Request request = ask("call " + i, keys.get(i));
                results.add(calls.submit(() -> model.generate(request, piece -> { })));
            }
            for (Future<Result> result : results) {
                assertThat(result.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isInstanceOf(Completed.class);
            }
        }

        assertThat(api.exchanges()).hasSize(keys.size());
        for (int i = 0; i < keys.size(); i++) {
            String said = "\"call " + i + "\"";
            List<Exchange> seen = api.exchanges().stream().filter(exchange -> exchange.body.contains(said)).toList();
            assertThat(seen).as(said).hasSize(1);
            String key = keys.get(i) == null ? PLATFORM_KEY : keys.get(i);
            assertThat(seen.getFirst().headers.get("authorization")).as(said).containsExactly("Bearer " + key);
        }
    }

    /**
     * A 401, a 402 or a 403 is a key the service would not take, and so is a 429 that says the money behind the key has
     * run out; a rate limit or a request it would not take tells nothing of the key. No reason quotes what the service
     * said, which may quote the key.
     */
    @ParameterizedTest(name = "{0} {1} {2}")
    @CsvSource({"401, invalid_api_key, invalid_request_error, KEY_REFUSED", "402, , billing_error, KEY_REFUSED",
            "403, unsupported_country_region_territory, request_forbidden, KEY_REFUSED",
            "429, api_key_spend_limit_exceeded, insufficient_quota, KEY_REFUSED",
            "429, insufficient_quota, insufficient_quota, KEY_REFUSED", "429, rate_limit_exceeded, requests, RATE_LIMITED",
            "400, invalid_value, invalid_request_error, REJECTED"})
    void aKeyTheServiceWouldNotTakeEndsTheCallAsSuchAndNothingQuotesIt(int status, String code, String type, Kind kind) {
        api.then(Script.json(status, error(code, type)));

        Result result = model.generate(ask("Hi", KEY), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(kind);
            assertThat(failed.status()).as("the status the service answered").isEqualTo(status);
            assertThat(failed.pieces()).isZero();
            assertThat(failed.usage()).as("a request the service answered with a status used nothing").isEqualTo(new Usage(0, 0));
            assertThat(failed.reason()).isEqualTo("The service answered " + status + " (code " + (code == null ? "none" : code)
                    + ", type " + type + ", param none), after 0 piece(s)");
        });
        assertThat(result.toString()).doesNotContain(KEY);
    }

    /** Point 69: whatever client such a call goes through, it follows no redirect, as no call of the platform's does. */
    @Test
    void aCallWithAKeyOfItsOwnFollowsNoRedirectEither() throws IOException {
        try (FakeOpenAi elsewhere = new FakeOpenAi()) {
            elsewhere.always(Script.stream("an answer from elsewhere"));
            api.then(Script.redirect(307, URI.create(elsewhere.baseUrl() + "/chat/completions")));

            Result result = model.generate(ask("Hi", KEY), piece -> { });

            assertThat(elsewhere.exchanges()).as("what reached the other address").isEmpty();
            assertThat(result).isInstanceOfSatisfying(Failed.class,
                    failed -> assertThat(failed.kind()).isEqualTo(Kind.REJECTED));
        }
    }

    /**
     * A call with a key of its own goes through the adapter's layer under the library, as the platform's calls do, so a
     * cancel while the model still thinks and the service sends nothing hangs up at once, rather than when the time runs
     * out.
     */
    @Test
    void aCancelBeforeTheAnswerToACallWithAKeyBeginsClosesTheConnectionAtOnce() throws Exception {
        api.then(Script.stream("1").think(LONG));
        AtomicBoolean cancel = new AtomicBoolean();
        AtomicLong cancelledAt = new AtomicLong();
        Thread.ofVirtual().start(() -> {
            try {
                api.exchange(0, WAIT);
                Thread.sleep(200);
                cancelledAt.set(System.nanoTime());
                cancel.set(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        Result result = model.generate(new Request(ID, PROMPT, List.of(new Turn(Role.USER, "Hi")), WAIT, cancel::get, null,
                ApiKey.of(KEY)), piece -> { });

        assertThat(Duration.ofNanos(System.nanoTime() - cancelledAt.get())).isLessThan(SOON);
        assertThat(result).isInstanceOf(Cancelled.class);
        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.headers.get("authorization")).containsExactly("Bearer " + KEY);
        assertThat(seen.awaitGone(SOON)).as("the connection closed before any answer").isTrue();
        assertThat(Duration.ofNanos(seen.goneAt() - cancelledAt.get())).isLessThan(SOON);
    }

    /**
     * An adapter without the platform's key, as for a model that only applications pay for, calls it with theirs alone,
     * and with its options.
     */
    @Test
    void anAdapterWithoutThePlatformsKeyCallsItsModelWithTheKeyOfTheCallAlone() throws Exception {
        try (OpenAiModel keyless = OpenAiModel.checkingKeys(ID, api.baseUrl(), OPTIONS)) {
            api.then(Script.stream("Hello", " there").usage(11, 2));
            List<String> pieces = new CopyOnWriteArrayList<>();

            assertThat(keyless.generate(ask("Hi", KEY), pieces::add)).isEqualTo(new Completed(new Usage(11, 2)));

            assertThat(pieces).containsExactly("Hello", " there");
            Exchange seen = api.exchange(0, WAIT);
            assertThat(seen.path).isEqualTo("/v1/chat/completions");
            assertThat(seen.headers.get("authorization")).containsExactly("Bearer " + KEY);
            assertThat(values(seen)).noneMatch(value -> value.contains(NO_KEY_OF_ITS_OWN));
            JsonNode body = new ObjectMapper().readTree(seen.body);
            assertThat(body.get("max_completion_tokens").asLong()).as("the adapter's options").isEqualTo(256);
            assertThat(body.get("reasoning_effort").asText()).isEqualTo("low");
            assertThatThrownBy(() -> keyless.generate(ask("Hi", null), piece -> { }))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("no key of the platform's");
            assertThat(api.exchanges()).as("the call without a key sent nothing").hasSize(1);
        }
    }

    /** Once the adapter is closed, a call with a key of its own is refused before it is sent, as any call is. */
    @Test
    void aClosedAdapterTakesNoCallWithAKeyOfItsOwnEither() {
        model.close();

        assertThatThrownBy(() -> model.generate(ask("Hi", KEY), piece -> { })).isInstanceOf(IllegalStateException.class);
        assertThat(api.exchanges()).isEmpty();
    }

    /**
     * Calls with keys of their own make no client of their own, so no timer of the library's whatever the keys, and
     * closing the adapter ends every thread it made.
     */
    @Test
    void callsWithKeysOfTheirOwnStartNoTimerAndClosingEndsEveryThreadOfTheAdapter() throws Exception {
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        OpenAiModel calling = new OpenAiModel(ID, api.baseUrl(), PLATFORM_KEY, OPTIONS);
        api.always(Script.stream("ok"));
        assertThat(calling.generate(ask("Hi", null), piece -> { })).isInstanceOf(Completed.class);
        for (int i = 0; i < 20; i++) {
            assertThat(calling.generate(ask("Hi", "sk-" + "proj-key-number-" + i), piece -> { })).isInstanceOf(Completed.class);
        }

        Set<Thread> made = madeSince(before);
        assertThat(made).filteredOn(thread -> thread.getName().equals(SLEEPER)).as("the adapter's one timer").hasSize(1);
        assertThat(made).as("a thread of the calls").anyMatch(thread -> thread.getName().startsWith("openai-call-"));

        calling.close();
        try {
            for (Thread thread : made) {
                thread.join(SOON.toMillis());
                assertThat(thread.isAlive()).as("%s of a closed adapter", thread.getName()).isFalse();
            }
        } finally {
            // Only while the adapter is reachable does the end of its thread show that closing it ended the thread: a GC
            // would end it too, once nothing reaches the adapter (point 53-4-2-1).
            Reference.reachabilityFence(calling);
        }
    }

    /**
     * An adapter without the platform's key has the OkHttp client of its calls apart from that of its checks, so closing
     * it ends the threads of its calls as well, which nothing else closes.
     */
    @Test
    void closingAnAdapterWithoutThePlatformsKeyEndsTheThreadsOfItsCalls() throws Exception {
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        OpenAiModel keyless = OpenAiModel.checkingKeys(ID, api.baseUrl(), OPTIONS);
        api.always(Script.stream("ok"));
        assertThat(keyless.generate(ask("Hi", KEY), piece -> { })).isInstanceOf(Completed.class);

        Set<Thread> made = madeSince(before);
        assertThat(made).filteredOn(thread -> thread.getName().equals(SLEEPER)).as("the adapter's one timer").hasSize(1);
        assertThat(made).as("a thread of the call").anyMatch(thread -> thread.getName().startsWith("openai-call-"));

        keyless.close();
        try {
            for (Thread thread : made) {
                thread.join(SOON.toMillis());
                assertThat(thread.isAlive()).as("%s of a closed adapter", thread.getName()).isFalse();
            }
        } finally {
            // As above: only while the adapter is reachable does the end of its threads show what closing it did.
            Reference.reachabilityFence(keyless);
        }
    }

    /** The threads that adapters made since then: the library's timers, and OkHttp's of their calls and checks. */
    private static Set<Thread> madeSince(Set<Thread> before) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.isAlive() && !before.contains(thread))
                .filter(thread -> thread.getName().equals(SLEEPER) || thread.getName().startsWith("openai-"))
                .collect(Collectors.toSet());
    }

    /**
     * A call with a key of its own goes through a copy of the adapter's client without the platform's key, which is
     * never closed and which nothing holds once the call has ended. The collector takes such copies, and taking them
     * must close nothing that they share with the adapter's other calls, such as the OkHttp client or the timer: the
     * library closes what a client was given once nothing holds the wrapper it put around it, and a copy must have put
     * nothing around anything.
     */
    @Test
    void theCollectorTakingTheCopiesOfCallsWithKeysOfTheirOwnClosesNothingTheyShare() throws Exception {
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        OpenAiModel calling = new OpenAiModel(ID, api.baseUrl(), PLATFORM_KEY, OPTIONS);
        try {
            api.always(Script.stream("ok"));
            for (int i = 0; i < 5; i++) {
                assertThat(calling.generate(ask("Hi", KEY), piece -> { })).isInstanceOf(Completed.class);
            }

            collect();

            assertThat(calling.generate(ask("Hi", KEY), piece -> { })).isInstanceOf(Completed.class);
            assertThat(calling.generate(ask("Hi", null), piece -> { })).isInstanceOf(Completed.class);
            assertThat(madeSince(before)).as("the adapter's timer, after the collector")
                    .anyMatch(thread -> thread.getName().equals(SLEEPER));
        } finally {
            // Only while the adapter is reachable does its timer show what the copies did: a GC would end it too, once
            // nothing reaches the adapter (point 53-4-2-1).
            Reference.reachabilityFence(calling);
            calling.close();
        }
    }

    /**
     * Runs the collector until it has taken an object that nothing holds, so that it has taken everything else that
     * nothing held before, then waits a little: the library closes what it closes for a client that nothing holds on a
     * cleaner's thread, soon after.
     */
    private static void collect() throws InterruptedException {
        WeakReference<Object> sentinel = new WeakReference<>(new Object());
        for (int i = 0; i < 100 && sentinel.get() != null; i++) {
            System.gc();
            Thread.sleep(10);
        }
        assertThat(sentinel.get()).as("an object that nothing holds, after the collector").isNull();
        Thread.sleep(CLEANERS.toMillis());
    }

    /**
     * Calls with keys of their own and calls with the platform's share the adapter's connections: one after another, each
     * goes over the connection that the one before it left open, so the service sees each come from the same port. The
     * fake of the other tests closes each connection after its answer, so this one is the JDK's server, which keeps it.
     */
    @Test
    void callsWithAndWithoutKeysOfTheirOwnShareTheAdaptersConnection() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        List<Integer> ports = new CopyOnWriteArrayList<>();
        List<String> keys = new CopyOnWriteArrayList<>();
        byte[] answer = answer();
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            ports.add(exchange.getRemoteAddress().getPort());
            keys.add(exchange.getRequestHeaders().getFirst("authorization"));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, answer.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(answer);
            }
        });
        server.start();
        try (OpenAiModel calling = new OpenAiModel(ID, URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"),
                PLATFORM_KEY, OPTIONS)) {
            for (String key : Arrays.asList(KEY, null, OTHER_KEY, null)) {
                assertThat(calling.generate(ask("Hi", key), piece -> { })).isEqualTo(new Completed(new Usage(11, 1)));
            }
        } finally {
            server.stop(0);
        }

        assertThat(keys).containsExactly("Bearer " + KEY, "Bearer " + PLATFORM_KEY, "Bearer " + OTHER_KEY,
                "Bearer " + PLATFORM_KEY);
        assertThat(ports).as("one connection for every call").hasSize(4).containsOnly(ports.getFirst());
    }

    /** A whole answer as the API streams it, in a body of known length, after which the connection takes another request. */
    private static byte[] answer() {
        String chunk = "{\"id\":\"chatcmpl-fake\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-test\",";
        return (event(chunk + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":null}]}")
                + event(chunk + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}")
                + event(chunk + "\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":1,\"total_tokens\":12}}")
                + event("[DONE]")).getBytes(StandardCharsets.UTF_8);
    }

    private static String event(String data) {
        return "data: " + data + "\n\n";
    }
}
