package aie.adapters.modelanthropic;

import aie.ports.ModelPort;
import com.anthropic.backends.AnthropicBackend;
import com.anthropic.client.AnthropicClient;
import com.anthropic.client.AnthropicClientImpl;
import com.anthropic.client.okhttp.OkHttpClient;
import com.anthropic.core.ClientOptions;
import com.anthropic.core.LogLevel;
import com.anthropic.core.ObjectMappers;
import com.anthropic.core.RequestOptions;
import com.anthropic.core.http.HttpClient;
import com.anthropic.core.http.HttpResponse;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicInvalidDataException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.SseException;
import com.anthropic.models.ErrorType;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageDeltaUsage;
import com.anthropic.models.messages.RawMessageDeltaEvent;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.anthropic.models.messages.RefusalStopDetails;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlock;
import com.anthropic.models.messages.TextDelta;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.anthropic.models.messages.ThinkingConfigBetweenTools;
import com.anthropic.models.messages.ThinkingConfigDisabled;
import com.anthropic.models.models.ModelListParams;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.LockSupport;

/**
 * Claude, through Anthropic's own Messages API and Java library, as verification V-4 chose (blueprint 8.5). One adapter
 * serves one model of the registry. Its ID is "deployment/model" (blueprint 8.3), and the adapter sends the part after
 * the first slash as the model's name.
 *
 * <p>Each call streams its answer and ends as the port says:
 * <ul>
 *   <li><b>Stop:</b> a watcher looks at the cancel and the clock every {@link #LOOK}. It stops a call whose answer has not
 *       begun by cancelling its request, which ends the request at once even while the service sends nothing; and
 *       a call whose answer has begun by closing its stream. Anthropic begins its answer before the model thinks, so
 *       closing the stream also stops a model that thinks (V-4). Between pieces the reading thread looks too. Before
 *       the stream is closed, the reading thread reads on for {@link #DRAIN} what has come, handing none of it on, so
 *       that a call stopped while it was behind has what the end counted (point 106).
 *   <li><b>Time:</b> the request's timeout bounds the whole call, here and in the library, also while the call waits in
 *       the library's line, as the library sends at most 64 requests of one adapter at once. The library never retries,
 *       since only the gateway does (blueprint 8.6). Only OkHttp, under it, sends a request once more at once when a 503
 *       says Retry-After: 0, and nothing outside OkHttp can turn that off.
 *   <li><b>Failures:</b> by status code, the service's error code and the exception, into the port's kinds. A 401, a
 *       402 or a 403 is a key the service would not take, and so is the monthly spend limit, which comes as a 429 but is
 *       no rate limit (point 53-5-1). A redirect is not followed, since it would send the whole conversation elsewhere
 *       (V-4): it is a request the service would not take. A reason names the status, the error's type and code and the
 *       exception's classes, never the service's message, which may quote the request or the key.
 *   <li><b>Usage:</b> what the service counted. The input, with what the model wrote to its cache or read from it, comes
 *       with the start of the answer, before any text, so a call stopped or broken after that has it all the same; the
 *       output comes with the end. Without them, a call gets an
 *       estimate that would rather be high than low, as OpenAI's adapter makes it (M3-11): the text received as the
 *       output, counted as the input is and each piece a token at least (point 106), or the few tokens the start counted
 *       when more; and the characters of the prompt and the turns as the
 *       input, each one that is not ASCII as a token and every four that are as one, with {@link #MESSAGE_TOKENS} more for
 *       each message and {@link #REPLY_TOKENS} for the reply. A request the service refused with a status, or that never
 *       reached it, used no input.
 * </ul>
 * It also checks the keys that applications bring (point 53-4). A check asks the API for its list of models, the first
 * model alone, with the key in {@code x-api-key} and no other key: the platform's goes with the calls only. It goes
 * through the library's OkHttp client itself, synchronous, so OkHttp's call timeout bounds each check whole. A 401 or a
 * 403 refuses the key; anything else is no answer about it, a redirect too, which is not followed, since OkHttp would
 * send {@code x-api-key} on to any address.
 *
 * <p>A call may go with a key of its own instead of the platform's, an application's (point 53-5-1, ADR-0002). It goes
 * through a client of the library that has no credentials at all, with the key in {@code x-api-key}, so that the
 * platform's key cannot go with it. That client shares the OkHttp client of the platform's calls, with its connections,
 * its timer and its executors, so a call with a key of its own makes no client, connection or thread of its own. One
 * adapter made by {@link #checkingKeys}, without the platform's key, as for a deployment whose models the platform calls
 * with none of its own, checks keys and calls its model only with a key that the call goes with.
 *
 * <p>It takes nothing from the environment: the address and the key come only from here, never from {@code ANTHROPIC_*}
 * variables or a login, and the library's log is off, which would print every request and answer to stderr when
 * {@code ANTHROPIC_LOG} asks for it. Its own spans are off too, as the engine traces the call itself. And it sends nothing
 * about this machine: the library's headers of the operating system, the CPU and the runtimes say {@value #UNKNOWN}.
 */
public final class AnthropicModel implements ModelPort, ModelPort.KeyChecker, AutoCloseable {

    /** How often a call's watcher looks at the cancel and the clock, which bounds how late a stop comes. */
    static final Duration LOOK = Duration.ofMillis(10);
    /**
     * How long a call stopped after its answer began reads on what has come, handing none of it on, before it closes the
     * answer: what came is soon read, and its end counts what the answer used, which the service charges for all the same
     * (point 106). A piece handed on meanwhile, as one whose write hangs, is waited for, as the service writes on into the
     * connection while it waits, and the time counts from then.
     */
    static final Duration DRAIN = Duration.ofMillis(500);
    /** The tokens an estimate adds for each message, the prompt's and each turn's. */
    static final int MESSAGE_TOKENS = 4;
    /** The tokens an estimate adds for the reply. */
    static final int REPLY_TOKENS = 3;
    /** What the headers about this machine say instead. */
    static final String UNKNOWN = "unknown";
    /** The library's headers that tell about this machine: its operating system, its CPU and its runtimes. */
    private static final List<String> MACHINE_HEADERS = List.of("X-Stainless-OS", "X-Stainless-OS-Version", "X-Stainless-Arch",
            "X-Stainless-Runtime-Version", "X-Stainless-Kotlin-Version");
    /** Events as the API streams them, which a new adapter reads once, so that the first call does not wait for that. */
    private static final List<String> SAMPLE_EVENTS = List.of(
            "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_warm_up\",\"type\":\"message\",\"role\":\"assistant\","
                    + "\"model\":\"warm-up\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,"
                    + "\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}}",
            "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}",
            "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\".\"}}",
            "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},"
                    + "\"usage\":{\"output_tokens\":1}}");
    /** The header that carries a key to check or a call's own key, the one Anthropic's API documents for its keys. */
    private static final String API_KEY = "x-api-key";
    /** The error code of the monthly spend limit, which comes with a 429 and lasts until the limit resets (V-4). */
    private static final String SPEND_LIMIT = "enforced_spend_limit_reached";
    private static final int UNAUTHORIZED = 401;
    private static final int PAYMENT_REQUIRED = 402;
    private static final int FORBIDDEN = 403;
    private static final int TOO_MANY_REQUESTS = 429;
    private static final int REQUEST_TIMEOUT = 408;
    private static final int LONGEST_WORD = 64;
    /** The kinds of thinking the API takes without a budget, as it spells them. */
    private static final List<String> THINKING = List.of("adaptive", "disabled", "between_tools");

    /**
     * What this adapter sends with each request to its model, from the model's entry in the registry.
     *
     * @param maxTokens the longest answer in tokens, sent as {@code max_tokens}, which every request to the API must give
     * @param thinking how the model thinks before it answers, sent as {@code thinking}: {@code adaptive},
     *     {@code disabled} or {@code between_tools}, the kinds that need no budget, so that a misspelt one fails when the
     *     options are made rather than at every call; or null to leave it to the model
     */
    public record Options(Long maxTokens, String thinking) {

        /** @throws IllegalArgumentException for no longest answer or one below 1 token, or a thinking the API does not know */
        public Options {
            if (maxTokens == null || maxTokens < 1) {
                throw new IllegalArgumentException("max_tokens is at least 1, and every request gives it, not " + maxTokens);
            }
            if (thinking != null && !THINKING.contains(thinking)) {
                throw new IllegalArgumentException("thinking is " + String.join(", ", THINKING.subList(0, THINKING.size() - 1))
                        + " or " + THINKING.getLast() + ", not " + thinking);
            }
        }
    }

    private final String id;
    private final String name;
    private final Options options;
    /** The client of the calls with the platform's key; null without it. */
    private final AnthropicClient client;
    /**
     * The client of the calls that go with a key of their own (point 53-5-1), with no credentials at all, on the same
     * OkHttp client, timer and executors as the platform's calls. Each such call gets a copy that adds its key, which is
     * never closed, as closing it would close what it shares; it makes nothing of its own either, so the collector
     * taking it closes nothing.
     */
    private final AnthropicClient keyless;
    /** The checks' client, with no key of its own, on the same OkHttp client without this adapter's layer. */
    private final AnthropicClient checker;
    private volatile boolean closed;

    /**
     * An adapter for one model, ready to call it and to check keys: the library has read its first events already.
     *
     * @param id the model's ID in the registry, "deployment/model"
     * @param baseUrl the API's address, such as {@code https://api.anthropic.com}
     * @param apiKey the platform's key, which the calls take and this adapter never writes anywhere else
     * @param options what each request to the model sends besides the conversation
     */
    public AnthropicModel(String id, URI baseUrl, String apiKey, Options options) {
        this(id, baseUrl, Optional.of(keyIn(apiKey)), require(options, "options, with max_tokens at least"));
    }

    /**
     * An adapter without the platform's key, for a model the platform calls with no key of its own (point 53-4): it
     * checks the keys that applications bring, and calls its model only with a key that the call goes with (point
     * 53-5-1).
     *
     * @param id the model's ID in the registry, "deployment/model"
     * @param baseUrl the API's address, such as {@code https://api.anthropic.com}
     * @param options what each request to the model sends besides the conversation
     */
    public static AnthropicModel checkingKeys(String id, URI baseUrl, Options options) {
        return new AnthropicModel(id, baseUrl, Optional.empty(), require(options, "options, with max_tokens at least"));
    }

    private AnthropicModel(String id, URI baseUrl, Optional<String> apiKey, Options options) {
        this.id = id;
        this.name = nameIn(id);
        this.options = options;
        // Built as AnthropicOkHttpClient builds it, which takes no HTTP client of its own, with this adapter's layer
        // around the library's OkHttp client. The backend gives the address and the key; nothing reads the environment,
        // and a backend without a key has no credentials at all. That client has no switch for HTTP/1.1, so the calls
        // share one HTTP/2 connection; it pings it every minute and closes a dead one, though not while a call waits to
        // write into it, which only the kernel's own limit ends (point 118).
        AnthropicBackend.Builder backed = AnthropicBackend.builder().baseUrl(checked(baseUrl));
        apiKey.ifPresent(backed::apiKey);
        AnthropicBackend backend = backed.build();
        OkHttpClient http = OkHttpClient.builder()
                .backend(backend)
                .dispatcherExecutorService(Executors.newCachedThreadPool(
                        Thread.ofPlatform().daemon().name("anthropic-call-", 0).factory()))
                .build();
        StoppableHttpClient stoppable = new StoppableHttpClient(http);
        // The library starts a timer thread for the options of each client that is given none, which waits for retries,
        // and no client here retries: the others take this one's, so that the adapter holds one thread of it.
        ClientOptions keyed = options(stoppable, backend.baseUrl()).build();
        this.keyless = new AnthropicClientImpl(keyed);
        if (apiKey.isPresent()) {
            ClientOptions.Builder calling = options(stoppable, backend.baseUrl()).sleeper(keyed.sleeper())
                    .completionExecutor(keyed.completionExecutor()).streamHandlerExecutor(keyed.streamHandlerExecutor());
            backend.applyCredentials(http, calling);
            this.client = new AnthropicClientImpl(calling.build());
        } else {
            this.client = null;
        }
        this.checker = new AnthropicClientImpl(options(http, backend.baseUrl()).sleeper(keyed.sleeper()).build());
        warmUp();
    }

    /**
     * @throws IllegalStateException for a call without a key of its own to an adapter without the platform's key, or
     *     once the adapter is closed
     */
    @Override
    public Result generate(Request request, Output output) {
        check(request);
        if (client == null && request.key() == null) {
            throw new IllegalStateException("This adapter of " + id + " has no key of the platform's, so it calls the model"
                    + " only with a key that the call goes with");
        }
        if (closed) {
            // The library would still send it, with no thread left to give the answer to.
            throw new IllegalStateException("This adapter of " + id + " is closed");
        }
        return new Call(request, output).run();
    }

    /** See the class: a 401 or a 403 refuses the key, and anything else, a redirect too, is no answer about it. */
    @Override
    public KeyCheck checkKey(String apiKey, Duration timeout) {
        String key = keyToCheck(apiKey);
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("A check needs a timeout above zero, not " + timeout);
        }
        if (closed) {
            throw new IllegalStateException("This adapter of " + id + " is closed");
        }
        RequestOptions within = RequestOptions.builder().timeout(timeout).followRedirects(false).build();
        try {
            // The list itself is read, so that an answer of 200 that is no list of models is no answer about the key.
            checker.withOptions(options -> options.replaceHeaders(API_KEY, key)).models()
                    .list(ModelListParams.builder().limit(1L).build(), within).response().data();
            return new KeyTaken();
        } catch (AnthropicServiceException refused) {
            int status = refused.statusCode();
            String reason = "The service answered " + status + " " + codes(refused);
            if (status == UNAUTHORIZED || status == FORBIDDEN) {
                return new KeyRefused(reason);
            }
            return new KeyUnchecked(reason + (status >= 300 && status < 400 ? ", a redirect, which a check does not follow"
                    : ""), retryAfter(refused.headers().values("retry-after")));
        } catch (AnthropicException failed) {
            // The time can run out while the library reads the answer, which it then calls unreadable: the causes tell.
            if (causedBy(failed, InterruptedIOException.class)) {
                return new KeyUnchecked("No answer within " + timeout + ": " + classes(failed), null);
            }
            if (causedBy(failed, ConnectException.class) || causedBy(failed, UnknownHostException.class)) {
                return new KeyUnchecked("The service could not be reached: " + classes(failed), null);
            }
            if (failed instanceof AnthropicInvalidDataException) {
                return new KeyUnchecked("The service sent what the library cannot read: " + classes(failed), null);
            }
            return new KeyUnchecked("The check broke off: " + classes(failed), null);
        }
    }

    /** Ends the adapter's connections and threads. A call or a check after this is a mistake. */
    @Override
    public void close() {
        closed = true;
        // The clients share the OkHttp client and the timer, and those of the calls their executors too, which all close
        // more than once harmlessly; the checks' client has executors of its own.
        try {
            checker.close();
        } finally {
            try {
                keyless.close();
            } finally {
                if (client != null) {
                    client.close();
                }
            }
        }
    }

    /** The options every client has: the address, no retries, no log, no spans, and nothing about this machine. */
    private static ClientOptions.Builder options(HttpClient http, String baseUrl) {
        ClientOptions.Builder built = ClientOptions.builder()
                .httpClient(http)
                .baseUrl(baseUrl)
                .maxRetries(0)
                .logLevel(LogLevel.OFF)
                .openTelemetry(false);
        MACHINE_HEADERS.forEach(header -> built.replaceHeaders(header, UNKNOWN));
        return built;
    }

    /**
     * A key to check goes into a request header as it is, so it is printable ASCII without spaces: anything else would
     * break the header, and OkHttp's message about it would quote the key.
     */
    private static String keyToCheck(String apiKey) {
        if (apiKey == null || apiKey.isEmpty() || !apiKey.chars().allMatch(c -> c > ' ' && c < 0x7F)) {
            throw new IllegalArgumentException("A key to check is printable ASCII without spaces");
        }
        return apiKey;
    }

    /** How long the service asked to wait: the first Retry-After, in seconds; null for none or another form. */
    static Duration retryAfter(List<String> values) {
        if (values.isEmpty()) {
            return null;
        }
        String value = values.getFirst().trim();
        return value.matches("\\d{1,9}") ? Duration.ofSeconds(Long.parseLong(value)) : null;
    }

    private static String nameIn(String id) {
        int slash = require(id, "the model's ID").indexOf('/');
        if (slash <= 0 || slash == id.length() - 1) {
            throw new IllegalArgumentException("A model's ID is deployment/model (blueprint 8.3), not " + id);
        }
        return id.substring(slash + 1);
    }

    private static String checked(URI baseUrl) {
        String scheme = require(baseUrl, "the API's address").getScheme();
        if (!baseUrl.isAbsolute() || !List.of("https", "http").contains(scheme.toLowerCase(Locale.ROOT))
                || baseUrl.getHost() == null || baseUrl.getRawUserInfo() != null || baseUrl.getRawQuery() != null
                || baseUrl.getRawFragment() != null) {
            // Not the address itself: its user or its query may hold a key.
            throw new IllegalArgumentException("The API's address is http(s)://host[:port][/path], with no user, query or"
                    + " fragment");
        }
        return baseUrl.toString();
    }

    private static String keyIn(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("The API's key is missing");
        }
        return apiKey;
    }

    private static <T> T require(T value, String what) {
        if (value == null) {
            throw new IllegalArgumentException("A model behind Anthropic's API needs " + what);
        }
        return value;
    }

    /** The library reads its first events slowly, as it loads Kotlin's reflection then (V-4), so that happens here. */
    private static void warmUp() {
        JsonMapper json = ObjectMappers.jsonMapper();
        try {
            json.writeValueAsString(MessageCreateParams.builder().model("warm-up").maxTokens(1).system(".")
                    .addUserMessage(".").build()._body());
            for (String sample : SAMPLE_EVENTS) {
                RawMessageStreamEvent event = json.readValue(sample, RawMessageStreamEvent.class);
                event.messageStart().ifPresent(start -> start.message().usage().inputTokens());
                event.contentBlockStart().ifPresent(start -> start.contentBlock().text());
                event.contentBlockDelta().ifPresent(delta -> delta.delta().text().map(TextDelta::text));
                event.messageDelta().ifPresent(delta -> delta.delta().stopReason().map(StopReason::value));
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Anthropic's library cannot read an event of its own API", e);
        }
    }

    private void check(Request request) {
        if (!id.equals(request.model())) {
            throw new IllegalArgumentException("This adapter calls " + id + ", not " + request.model());
        }
        if (request.timeout() == null || request.timeout().isNegative() || request.timeout().isZero()) {
            throw new IllegalArgumentException("A request needs a timeout above zero, not " + request.timeout());
        }
        if (request.cancellation() == null) {
            throw new IllegalArgumentException("A request needs a cancellation, even one that never asks to stop");
        }
        if (request.instructions() == null) {
            throw new IllegalArgumentException("A request needs its instructions, the prompt of the task");
        }
        List<Turn> turns = request.turns();
        if (turns == null || turns.isEmpty() || turns.stream().anyMatch(turn -> turn == null || turn.role() == null
                || turn.text() == null) || turns.getLast().role() != Role.USER) {
            throw new IllegalArgumentException("A request has turns with a role and a text, ending with the user's turn");
        }
    }

    /** What the request asks the API for. */
    private MessageCreateParams params(Request request) {
        MessageCreateParams.Builder params = MessageCreateParams.builder()
                .model(name)
                .maxTokens(options.maxTokens())
                .system(request.instructions());
        for (Turn turn : request.turns()) {
            switch (turn.role()) {
                case USER -> params.addUserMessage(turn.text());
                case ASSISTANT -> params.addAssistantMessage(turn.text());
            }
        }
        if (options.thinking() != null) {
            switch (options.thinking()) {
                case "adaptive" -> params.thinking(ThinkingConfigAdaptive.builder().build());
                case "disabled" -> params.thinking(ThinkingConfigDisabled.builder().build());
                case "between_tools" -> params.thinking(ThinkingConfigBetweenTools.builder().build());
                default -> throw new IllegalStateException("The options let through the thinking " + options.thinking());
            }
        }
        if (request.traceparent() != null) {
            params.putAdditionalHeader("traceparent", request.traceparent());
        }
        return params.build();
    }

    /**
     * The input of a request as an estimate that would rather be high than low: each character that is not ASCII as a
     * token, every four that are as one, and {@link #MESSAGE_TOKENS} for each message and {@link #REPLY_TOKENS} more.
     */
    @Override
    public long estimatedInput(String instructions, List<Turn> turns) {
        List<String> texts = new ArrayList<>();
        texts.add(instructions);
        turns.forEach(turn -> texts.add(turn.text()));
        long ascii = 0;
        long other = 0;
        for (String text : texts) {
            for (int i = 0; i < text.length(); ) {
                int point = text.codePointAt(i);
                if (point < 0x80) {
                    ascii++;
                } else {
                    other++;
                }
                i += Character.charCount(point);
            }
        }
        return other + (ascii + 3) / 4 + (long) MESSAGE_TOKENS * texts.size() + REPLY_TOKENS;
    }

    /**
     * The tokens of a piece of the output as an estimate that would rather be high than low, counted as
     * {@link #estimatedInput} counts the input: each character that is not ASCII as a token, and every four that are as
     * one, so a piece is a token at least (point 106).
     */
    static long estimatedTokens(String piece) {
        long ascii = 0;
        long other = 0;
        for (int i = 0; i < piece.length(); ) {
            int c = piece.codePointAt(i);
            if (c < 0x80) {
                ascii++;
            } else {
                other++;
            }
            i += Character.charCount(c);
        }
        return other + (ascii + 3) / 4;
    }

    /**
     * The kind of a status the service answered with, by the status and the service's error code. A 401, a 402 or a 403
     * is a key the service would not take (point 53-5-1), and so is the monthly spend limit: no call with the key goes
     * through before someone sees to its account, or the limit resets. A redirect is a request the service would not take
     * here.
     */
    static Failed.Kind kind(int status, String code) {
        if (status == TOO_MANY_REQUESTS) {
            return SPEND_LIMIT.equals(code) ? Failed.Kind.KEY_REFUSED : Failed.Kind.MODEL_ERROR;
        }
        if (status == UNAUTHORIZED || status == PAYMENT_REQUIRED || status == FORBIDDEN) {
            return Failed.Kind.KEY_REFUSED;
        }
        if (status >= 300 && status < 500 && status != REQUEST_TIMEOUT) {
            return Failed.Kind.REJECTED;
        }
        return Failed.Kind.MODEL_ERROR;
    }

    /** Why a call stopped before its answer ended by itself. */
    private enum Reason { CANCELLED, TIMED_OUT }

    /**
     * One call's stop: why, once it is stopped, and what there is to stop. The call's watcher or reading thread stops it,
     * from either thread; the library hands it the request's future through {@link StoppableHttpClient}.
     */
    private static final class Stop implements StoppableHttpClient.Tracker {

        private CompletableFuture<?> request;
        /** What closes the answer once there is one: first the response as it came, then the stream the library made of it. */
        private Runnable closing;
        /** Whether the answer's stream has begun, which a stop then lets the reading thread read on for a while. */
        private boolean begun;
        private Reason reason;
        /** Whether the reading thread hands a piece on now. */
        private boolean handing;
        /** Since when, by {@link System#nanoTime}, the stopped answer has been read on: the stop, or the piece handed on after it. */
        private long readOnSince;
        /** Whether the stop has closed or cancelled what there was, so that nothing is left for it to close. */
        private boolean closed;

        @Override
        public void track(CompletableFuture<?> sent) {
            boolean stopped;
            synchronized (this) {
                request = sent;
                stopped = reason != null;
            }
            if (stopped) {
                sent.cancel(true);
            }
        }

        @Override
        public void answered(HttpResponse response) {
            if (!closesWith(response::close)) {
                response.close();
            }
        }

        /** The answer's stream has begun. False when the call was stopped already, so that nobody reads it. */
        synchronized boolean began(StreamResponse<?> stream) {
            begun = true;
            return closesWith(stream::close);
        }

        private synchronized boolean closesWith(Runnable close) {
            closing = close;
            return reason == null;
        }

        /**
         * Stops the call: at once while its answer has not begun; once it has, the reading thread reads on what has come,
         * and {@link #closesOnceReadOn} closes the answer (point 106).
         */
        void stop(Reason why) {
            CompletableFuture<?> sent;
            Runnable close;
            synchronized (this) {
                if (reason != null) {
                    return;
                }
                reason = why;
                readOnSince = System.nanoTime();
                if (begun) {
                    return;
                }
                closed = true;
                sent = request;
                close = closing;
            }
            if (close != null) {
                close.run();
            } else if (sent != null) {
                sent.cancel(true);
            }
        }

        /** The reading thread starts or ends handing a piece on. */
        synchronized void handing(boolean now) {
            handing = now;
            if (!now && reason != null) {
                readOnSince = System.nanoTime();
            }
        }

        /**
         * Closes the answer of a stopped call once it has been read on for {@link #DRAIN}, though not while a piece is
         * handed on. True once it is closed, or once there is nothing to close.
         */
        boolean closesOnceReadOn() {
            Runnable close;
            synchronized (this) {
                if (closed) {
                    return true;
                }
                if (reason == null || handing || System.nanoTime() - readOnSince < DRAIN.toNanos()) {
                    return false;
                }
                closed = true;
                close = closing;
            }
            close.run();
            return true;
        }

        synchronized Reason reason() {
            return reason;
        }
    }

    /** An exception from the output, which the call hands on as it is. */
    private static final class FromOutput extends RuntimeException {

        private static final long serialVersionUID = 1L;

        FromOutput(RuntimeException cause) {
            super(null, cause, false, false);
        }
    }

    /** One call of {@link #generate}: what it read so far, and how it ends. */
    private final class Call {

        private final Request request;
        private final Output output;
        private final Stop stop = new Stop();
        /** Set once the call has ended, so that its watcher ends too. */
        private volatile boolean ended;
        private final long deadline;
        private int pieces;
        /** The output read, handed on or not, as {@link #estimatedTokens} counts it (point 106). */
        private long tokensRead;
        /**
         * The input the service counted, which comes with the start of the answer and may come again with its end; null
         * before it. What the model wrote to its cache or read from it, which the service counts apart, is input too.
         */
        private Long inputTokens;
        private long cacheWrites;
        private long cacheReads;
        /** The output the service counted at the start of the answer, a few tokens. */
        private long outputTokensAtStart;
        /** The output the service counted, which comes with the end of the answer; null before it. */
        private Long outputTokens;
        private StopReason finish;
        private RefusalStopDetails refusal;

        Call(Request request, Output output) {
            this.request = request;
            this.output = output;
            this.deadline = System.nanoTime() + request.timeout().toNanos();
        }

        Result run() {
            MessageCreateParams params = params(request);
            // A redirect would send the whole conversation to another address, so it is not followed (V-4).
            RequestOptions within = RequestOptions.builder().timeout(request.timeout()).followRedirects(false).build();
            // A call with a key of its own goes through the client without credentials, which gets the key alone.
            AnthropicClient calling = request.key() == null ? client
                    : keyless.withOptions(given -> given.replaceHeaders(API_KEY, request.key().reveal()));
            Thread watcher = Thread.ofVirtual().name("anthropic-watch").start(this::watch);
            try {
                StreamResponse<RawMessageStreamEvent> answer = StoppableHttpClient.tracked(stop,
                        () -> calling.messages().createStreaming(params, within));
                try (answer) {
                    if (stop.began(answer)) {
                        read(answer);
                    }
                }
                return ending(null);
            } catch (FromOutput failed) {
                throw (RuntimeException) failed.getCause();
            } catch (RuntimeException failed) {
                // Once the call is stopped, whatever the library throws comes of the stop.
                if (stop.reason() != null || Thread.currentThread().isInterrupted() || failed instanceof AnthropicException) {
                    return ending(failed);
                }
                throw failed;
            } finally {
                ended = true;
                LockSupport.unpark(watcher);
            }
        }

        /**
         * Stops the call once the caller asks or the time is up, whatever the reading thread waits for, and closes its answer
         * once that has been read on for a while. Nothing interrupts it, as it may be writing to a connection that other
         * calls share: a virtual thread interrupted while its write to a socket waits closes the socket (point 106).
         */
        private void watch() {
            while (!ended && !(stopsHere() && stop.closesOnceReadOn())) {
                long left = stop.reason() != null ? LOOK.toNanos() : Math.min(deadline - System.nanoTime(), LOOK.toNanos());
                LockSupport.parkNanos(Math.max(1, left));
            }
        }

        /** Whether the call stops now: it was stopped, or the caller asks it to, or the time is up. */
        private boolean stopsHere() {
            if (stop.reason() == null) {
                if (request.cancellation().requested()) {
                    stop.stop(Reason.CANCELLED);
                } else if (System.nanoTime() - deadline >= 0) {
                    stop.stop(Reason.TIMED_OUT);
                }
            }
            return stop.reason() != null;
        }

        /** Reads the answer's events: the input at the start, the text of each block, and the end with the output. */
        private void read(StreamResponse<RawMessageStreamEvent> answer) {
            Iterator<RawMessageStreamEvent> events = answer.stream().iterator();
            while (events.hasNext()) {
                RawMessageStreamEvent event = events.next();
                if (event.messageStart().isPresent()) {
                    var counted = event.messageStart().get().message().usage();
                    inputTokens = counted.inputTokens();
                    cacheWrites = counted.cacheCreationInputTokens().orElse(0L);
                    cacheReads = counted.cacheReadInputTokens().orElse(0L);
                    outputTokensAtStart = counted.outputTokens();
                } else if (event.contentBlockStart().isPresent()) {
                    // A text block starts empty as the API sends it; should it not, its text comes first.
                    piece(event.contentBlockStart().get().contentBlock().text().map(TextBlock::text).orElse(""));
                } else if (event.contentBlockDelta().isPresent()) {
                    // Only text is the answer: a thinking model's thoughts and signatures are not.
                    piece(event.contentBlockDelta().get().delta().text().map(TextDelta::text).orElse(""));
                } else if (event.messageDelta().isPresent()) {
                    ended(event.messageDelta().get());
                }
            }
        }

        /** Hands on a piece of the answer, unless it is empty; once the call is stopped, only counts it (point 106). */
        private void piece(String text) {
            if (text.isEmpty()) {
                return;
            }
            tokensRead += estimatedTokens(text);
            if (stopsHere()) {
                return;
            }
            stop.handing(true);
            try {
                output.text(text);
            } catch (RuntimeException e) {
                throw new FromOutput(e);
            } finally {
                stop.handing(false);
            }
            pieces++;
        }

        /**
         * The end of the answer: why it ended, and what the service counted. Its counts are the call's totals, so each
         * one it gives replaces the start's, and the start's stand for those it leaves out.
         */
        private void ended(RawMessageDeltaEvent end) {
            end.delta().stopReason().ifPresent(reason -> finish = reason);
            end.delta().stopDetails().ifPresent(details -> refusal = details);
            MessageDeltaUsage counted = end.usage();
            outputTokens = counted.outputTokens();
            counted.inputTokens().ifPresent(input -> inputTokens = input);
            counted.cacheCreationInputTokens().ifPresent(written -> cacheWrites = written);
            counted.cacheReadInputTokens().ifPresent(read -> cacheReads = read);
        }

        /** How the call ends, after the failure that ended it, or null when its stream ended or was stopped. */
        private Result ending(RuntimeException failure) {
            Reason reason = stop.reason();
            if (reason == Reason.CANCELLED) {
                return new Cancelled(spent(true));
            }
            if (reason == Reason.TIMED_OUT) {
                return failed(Failed.Kind.TIMED_OUT, "No answer, or no end of it, within " + request.timeout(), true);
            }
            if (Thread.currentThread().isInterrupted()) {
                return failed(Failed.Kind.INTERRUPTED, "The call was interrupted on this side", true);
            }
            if (failure != null) {
                return failedBy(failure);
            }
            if (finish == null) {
                return failed(Failed.Kind.MODEL_ERROR, "The answer ended without its end", true);
            }
            return switch (finish.value()) {
                case END_TURN, MAX_TOKENS, MODEL_CONTEXT_WINDOW_EXCEEDED -> new Completed(spent(true));
                case REFUSAL -> failed(Failed.Kind.REFUSED, "The model declined to answer (category " + word(refusal == null
                        ? "none" : refusal.category().map(RefusalStopDetails.Category::asString).orElse("none")) + ")", true);
                case STOP_SEQUENCE, TOOL_USE, PAUSE_TURN, _UNKNOWN -> failed(Failed.Kind.MODEL_ERROR, "The answer ended as "
                        + word(finish.asString()) + ", which this adapter does not ask for", true);
            };
        }

        private Failed failedBy(RuntimeException failure) {
            if (failure instanceof SseException inStream) {
                return failed(Failed.Kind.MODEL_ERROR, "The service sent an error in the answer: " + codes(inStream), true);
            }
            if (failure instanceof AnthropicServiceException refused) {
                int status = refused.statusCode();
                return failed(kind(status, refused.errorCode().orElse(null)), "The service answered " + status + " "
                        + codes(refused) + (status >= 300 && status < 400 ? ", a redirect, which this adapter does not follow"
                        : ""), false, status);
            }
            if (failure instanceof AnthropicInvalidDataException unreadable) {
                return failed(Failed.Kind.MODEL_ERROR, "The service sent what the library cannot read: " + classes(unreadable),
                        true);
            }
            if (causedBy(failure, InterruptedIOException.class)) {
                return failed(Failed.Kind.TIMED_OUT, "No answer, or no end of it, within " + request.timeout() + ": "
                        + classes(failure), true);
            }
            if (causedBy(failure, ConnectException.class) || causedBy(failure, UnknownHostException.class)
                    || causedBy(failure, NoRouteToHostException.class)) {
                return failed(Failed.Kind.MODEL_ERROR, "The service could not be reached: " + classes(failure), false);
            }
            return failed(Failed.Kind.MODEL_ERROR, "The answer broke off: " + classes(failure), true);
        }

        private Failed failed(Failed.Kind kind, String reason, boolean reached) {
            return failed(kind, reason, reached, null);
        }

        /**
         * @param status the status the service answered with, when that answer is the failure (point 53-5-4); or
         *     null
         */
        private Failed failed(Failed.Kind kind, String reason, boolean reached, Integer status) {
            return new Failed(kind, reason + ", after " + pieces + " piece(s)", pieces, spent(reached), status);
        }

        /**
         * What the call used: as counted, or an estimate. A request that never reached the model, or that the service
         * refused with a status, used no input.
         */
        private Usage spent(boolean reached) {
            long input = inputTokens != null ? inputTokens + cacheWrites + cacheReads
                    : reached ? estimatedInput(request.instructions(), request.turns()) : 0;
            long output = outputTokens != null ? outputTokens : Math.max(tokensRead, outputTokensAtStart);
            return new Usage(input, output);
        }
    }

    private static boolean causedBy(Throwable failure, Class<? extends Throwable> kind) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (kind.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    /** The classes of a failure and its causes, outermost first: what went wrong, without anything it quotes. */
    private static String classes(Throwable failure) {
        List<String> names = new ArrayList<>();
        for (Throwable cause = failure; cause != null && names.size() < 5; cause = cause.getCause()) {
            names.add(cause.getClass().getName());
        }
        return String.join(" < ", names);
    }

    /** The service's error type and code, never its message, which may quote the request. */
    private static String codes(AnthropicServiceException refused) {
        return "(type " + word(refused.type().map(ErrorType::asString).orElse("none")) + ", code "
                + word(refused.errorCode().orElse("none")) + ")";
    }

    /** A word the service sent, kept to letters, digits and {@code _.-}, so that it cannot break a log line. */
    private static String word(String said) {
        String kept = said.replaceAll("[^A-Za-z0-9_.-]", "?");
        return kept.length() <= LONGEST_WORD ? kept : kept.substring(0, LONGEST_WORD) + "...";
    }
}
