package aie.adapters.modelanthropic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.modelanthropic.AnthropicModel.Options;
import aie.adapters.modelanthropic.FakeAnthropic.Exchange;
import aie.adapters.modelanthropic.FakeAnthropic.Script;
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
import java.util.HashSet;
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
 * The calls that go with a key of their own, an application's (point 53-5-1), against a fake API on a local socket:
 * which key each request carries, how the service's refusal of a key ends the call, and what such calls share with the
 * platform's.
 */
class CallKeyTest {

    private static final String ID = "local/claude-test";
    private static final String PLATFORM_KEY = "platform-key-for-the-fake-api";
    /** Keys of applications, put together when the test runs, so that the source holds nothing a scanner takes for a key. */
    private static final String KEY = "sk-" + "ant-key-of-one-application";
    private static final String OTHER_KEY = "sk-" + "ant-key-of-another-application";
    private static final String PROMPT = "Answer briefly.";
    private static final String TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final Options OPTIONS = new Options(1024L, null);
    private static final Duration WAIT = Duration.ofSeconds(10);
    /** How soon the threads of a closed adapter must end, or a stop take effect, with room for a busy machine. */
    private static final Duration SOON = Duration.ofSeconds(5);
    /** How long the fake thinks when a test stops the call long before. */
    private static final Duration LONG = Duration.ofSeconds(30);
    /** How long the library's cleaners get to close what they close once the collector has run, with room to spare. */
    private static final Duration CLEANERS = Duration.ofMillis(500);
    /** The thread the library starts for the options of each client that is given no timer, to wait between retries. */
    private static final String SLEEPER = "DefaultSleeper";
    /** The library's headers that would tell about this machine, as the fake sees their names. */
    private static final List<String> MACHINE_HEADERS = List.of("x-stainless-os", "x-stainless-os-version",
            "x-stainless-arch", "x-stainless-runtime-version", "x-stainless-kotlin-version");

    private FakeAnthropic api;
    private AnthropicModel model;

    /** One call before the tests, whatever their order: the first in a JVM loads the HTTP client's classes. */
    @BeforeAll
    static void makeTheFirstCallOfThisJvm() throws IOException {
        try (FakeAnthropic first = new FakeAnthropic();
                AnthropicModel warm = new AnthropicModel(ID, first.baseUrl(), PLATFORM_KEY, OPTIONS)) {
            first.then(Script.stream("ok"));
            assertThat(warm.generate(ask("Hi", KEY), piece -> { })).isInstanceOf(Completed.class);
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

    /** A request with what the user said, going with that key of its own, or with the platform's for none. */
    private static Request ask(String said, String key) {
        return new Request(ID, PROMPT, List.of(new Turn(Role.USER, said)), WAIT, () -> false, TRACEPARENT,
                key == null ? null : ApiKey.of(key));
    }

    /** An error body as Anthropic writes it, whose message quotes the key, as a service's message may. */
    private static String error(String type, String code) {
        return "{\"type\":\"error\",\"error\":{\"type\":\"" + type + "\",\"message\":\"invalid x-api-key " + KEY + "\""
                + (code == null ? "" : ",\"details\":{\"error_code\":\"" + code + "\"}") + "},\"request_id\":\"req_fake\"}";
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
        assertThat(first.headers.get("x-api-key")).as("the call's key, once").containsExactly(KEY);
        assertThat(first.headers).as("no bearer token, so no key of the platform's").doesNotContainKey("authorization");
        assertThat(values(first)).noneMatch(value -> value.contains(PLATFORM_KEY));
        assertThat(platforms.headers.get("authorization")).as("the platform's key, as before")
                .containsExactly("Bearer " + PLATFORM_KEY);
        assertThat(platforms.headers).as("nothing of the call before it").doesNotContainKey("x-api-key");
        assertThat(other.headers.get("x-api-key")).as("its own key, not the first call's").containsExactly(OTHER_KEY);
        assertThat(values(other)).noneMatch(value -> value.contains(PLATFORM_KEY) || value.contains(KEY));
        for (Exchange keyed : List.of(first, other)) {
            assertThat(keyed.method + " " + keyed.path).isEqualTo(platforms.method + " " + platforms.path);
            assertThat(keyed.body).as("the same request as the platform's").isEqualTo(platforms.body);
            Set<String> names = new HashSet<>(keyed.headers.keySet());
            names.remove("x-api-key");
            names.add("authorization");
            assertThat(names).as("the platform's headers, but for the key").isEqualTo(platforms.headers.keySet());
            assertThat(keyed.header("traceparent")).isEqualTo(TRACEPARENT);
            for (String header : MACHINE_HEADERS) {
                assertThat(keyed.headers.get(header)).as(header).containsExactly(AnthropicModel.UNKNOWN);
            }
        }
    }

    @Test
    void callsAtOnceEachGoWithTheirOwnKey() throws Exception {
        api.always(Script.stream("ok"));
        List<String> keys = IntStream.range(0, 12).mapToObj(i -> i % 3 == 0 ? null : "sk-" + "ant-key-number-" + i).toList();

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
            if (keys.get(i) == null) {
                assertThat(seen.getFirst().headers.get("authorization")).as(said).containsExactly("Bearer " + PLATFORM_KEY);
                assertThat(seen.getFirst().headers).as(said).doesNotContainKey("x-api-key");
            } else {
                assertThat(seen.getFirst().headers.get("x-api-key")).as(said).containsExactly(keys.get(i));
                assertThat(seen.getFirst().headers).as(said).doesNotContainKey("authorization");
            }
        }
    }

    /**
     * A 401, a 402 or a 403, and the monthly spend limit, are a key the service would not take; a busy service or a
     * request it would not take tells nothing of the key. No reason quotes what the service said, which may quote the key.
     */
    @ParameterizedTest(name = "{0} {1} {2}")
    @CsvSource({"401, authentication_error, , KEY_REFUSED", "402, billing_error, , KEY_REFUSED",
            "403, permission_error, , KEY_REFUSED", "429, rate_limit_error, enforced_spend_limit_reached, KEY_REFUSED",
            "429, rate_limit_error, , RATE_LIMITED", "400, invalid_request_error, , REJECTED"})
    void aKeyTheServiceWouldNotTakeEndsTheCallAsSuchAndNothingQuotesIt(int status, String type, String code, Kind kind) {
        api.then(Script.json(status, error(type, code)));

        Result result = model.generate(ask("Hi", KEY), piece -> { });

        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(kind);
            assertThat(failed.status()).as("the status the service answered").isEqualTo(status);
            assertThat(failed.pieces()).isZero();
            assertThat(failed.usage()).as("a request the service answered with a status used nothing").isEqualTo(new Usage(0, 0));
            assertThat(failed.reason()).isEqualTo("The service answered " + status + " (type " + type + ", code "
                    + (code == null ? "none" : code) + "), after 0 piece(s)");
        });
        assertThat(result.toString()).doesNotContain(KEY);
    }

    /**
     * A call with a key of its own goes through the adapter's layer under the library, as the platform's calls do, so a
     * cancel while the service has not begun its answer hangs up at once, rather than when the time runs out.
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
        assertThat(seen.headers.get("x-api-key")).containsExactly(KEY);
        assertThat(seen.awaitGone(SOON)).as("the connection closed before any answer").isTrue();
        assertThat(Duration.ofNanos(seen.goneAt() - cancelledAt.get())).isLessThan(SOON);
    }

    /** An adapter without the platform's key, as for a model that only applications pay for, calls it with theirs alone. */
    @Test
    void anAdapterWithoutThePlatformsKeyCallsItsModelWithTheKeyOfTheCallAlone() throws Exception {
        try (AnthropicModel keyless = AnthropicModel.checkingKeys(ID, api.baseUrl(), OPTIONS)) {
            api.then(Script.stream("Hello", " there"));
            List<String> pieces = new CopyOnWriteArrayList<>();

            assertThat(keyless.generate(ask("Hi", KEY), pieces::add)).isEqualTo(new Completed(new Usage(11, 2)));

            assertThat(pieces).containsExactly("Hello", " there");
            Exchange seen = api.exchange(0, WAIT);
            assertThat(seen.path).isEqualTo("/v1/messages");
            assertThat(seen.headers.get("x-api-key")).containsExactly(KEY);
            assertThat(seen.headers).doesNotContainKey("authorization");
            assertThatThrownBy(() -> keyless.generate(ask("Hi", null), piece -> { }))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("no key of the platform's");
            assertThat(api.exchanges()).as("the call without a key sent nothing").hasSize(1);
        }
    }

    /** A key goes into a request header as it is, and prints masked, as does the request it goes with (S-6). */
    @Test
    void aKeyIsPrintableAsciiWithoutSpacesAndPrintsMasked() {
        assertThat(ApiKey.of(KEY).reveal()).isEqualTo(KEY);
        assertThat(ApiKey.of(KEY)).hasToString("<masked>");
        assertThat(ask("Hi", KEY).toString()).contains("<masked>").doesNotContain(KEY);
        for (String wrong : Arrays.asList(null, "", " ", "sk-ant key", "sk-ant-key\n", "sk-ant-key\r", "sk-ant-clé",
                "sk-ant-\u0000", "sk-ant-\u007f")) {
            assertThatThrownBy(() -> ApiKey.of(wrong)).isInstanceOf(IllegalArgumentException.class)
                    .message().doesNotContain("sk-ant");
        }
    }

    /**
     * The gateway tells an application how the service refused its key by the status the service answered (point
     * 53-5-4), so no failure of a key the service would not take comes without one. Any other failure may have none.
     */
    @Test
    void aKeyTheServiceWouldNotTakeAlwaysComesWithItsStatus() {
        assertThatThrownBy(() -> new Failed(Kind.KEY_REFUSED, "refused", 0, new Usage(0, 0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A key that the model's service would not take comes with the status it answered");
        assertThatThrownBy(() -> new Failed(Kind.KEY_REFUSED, "refused", 0, new Usage(0, 0), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new Failed(Kind.KEY_REFUSED, "refused", 0, new Usage(0, 0), 401).status()).isEqualTo(401);
        for (Kind kind : Kind.values()) {
            if (kind != Kind.KEY_REFUSED) {
                assertThat(new Failed(kind, "failed", 0, new Usage(0, 0)).status()).as(kind.name()).isNull();
                assertThat(new Failed(kind, "failed", 0, new Usage(0, 0), 500).status()).as(kind.name()).isEqualTo(500);
            }
        }
    }

    /**
     * Calls with keys of their own make no client of their own, so no timer of the library's whatever the keys, and
     * closing the adapter ends every thread it made.
     */
    @Test
    void callsWithKeysOfTheirOwnStartNoTimerAndClosingEndsEveryThreadOfTheAdapter() throws Exception {
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        AnthropicModel calling = new AnthropicModel(ID, api.baseUrl(), PLATFORM_KEY, OPTIONS);
        api.always(Script.stream("ok"));
        assertThat(calling.generate(ask("Hi", null), piece -> { })).isInstanceOf(Completed.class);
        for (int i = 0; i < 20; i++) {
            assertThat(calling.generate(ask("Hi", "sk-" + "ant-key-number-" + i), piece -> { })).isInstanceOf(Completed.class);
        }

        Set<Thread> made = madeSince(before);
        assertThat(made).filteredOn(thread -> thread.getName().equals(SLEEPER)).as("the adapter's one timer").hasSize(1);
        assertThat(made).as("a thread of the calls").anyMatch(thread -> thread.getName().startsWith("anthropic-call-"));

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

    /** The threads that adapters made since then: the library's timers, and OkHttp's of their calls. */
    private static Set<Thread> madeSince(Set<Thread> before) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.isAlive() && !before.contains(thread))
                .filter(thread -> thread.getName().equals(SLEEPER) || thread.getName().startsWith("anthropic-"))
                .collect(Collectors.toSet());
    }

    /**
     * A call with a key of its own goes through a copy of the adapter's client without credentials, which is never closed
     * and which nothing holds once the call has ended. The collector takes such copies, and taking them must close nothing
     * that they share with the adapter's other calls, such as the OkHttp client or the timer: the library closes what a
     * client made for itself once nothing holds that client, and a copy must have made nothing for itself.
     */
    @Test
    void theCollectorTakingTheCopiesOfCallsWithKeysOfTheirOwnClosesNothingTheyShare() throws Exception {
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        AnthropicModel calling = new AnthropicModel(ID, api.baseUrl(), PLATFORM_KEY, OPTIONS);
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
        server.createContext("/v1/messages", exchange -> {
            exchange.getRequestBody().readAllBytes();
            ports.add(exchange.getRemoteAddress().getPort());
            String key = exchange.getRequestHeaders().getFirst("x-api-key");
            keys.add(key != null ? key : exchange.getRequestHeaders().getFirst("authorization"));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, answer.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(answer);
            }
        });
        server.start();
        try (AnthropicModel calling = new AnthropicModel(ID, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                PLATFORM_KEY, OPTIONS)) {
            for (String key : Arrays.asList(KEY, null, OTHER_KEY, null)) {
                assertThat(calling.generate(ask("Hi", key), piece -> { })).isEqualTo(new Completed(new Usage(11, 1)));
            }
        } finally {
            server.stop(0);
        }

        assertThat(keys).containsExactly(KEY, "Bearer " + PLATFORM_KEY, OTHER_KEY, "Bearer " + PLATFORM_KEY);
        assertThat(ports).as("one connection for every call").hasSize(4).containsOnly(ports.getFirst());
    }

    /** A whole answer as the API streams it, in a body of known length, after which the connection takes another request. */
    private static byte[] answer() {
        return (event("message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_fake\",\"type\":\"message\","
                + "\"role\":\"assistant\",\"model\":\"claude-test\",\"content\":[],\"stop_reason\":null,"
                + "\"stop_sequence\":null,\"usage\":{\"input_tokens\":11,\"output_tokens\":1}}}")
                + event("content_block_start", "{\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                + event("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}")
                + event("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}")
                + event("message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\","
                + "\"stop_sequence\":null},\"usage\":{\"output_tokens\":1}}")
                + event("message_stop", "{\"type\":\"message_stop\"}")).getBytes(StandardCharsets.UTF_8);
    }

    private static String event(String name, String data) {
        return "event: " + name + "\ndata: " + data + "\n\n";
    }
}
