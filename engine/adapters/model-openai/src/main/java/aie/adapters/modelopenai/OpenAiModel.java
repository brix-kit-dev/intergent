package aie.adapters.modelopenai;

import aie.adapters.modeltokens.TokenCount;
import aie.ports.ModelPort;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientImpl;
import com.openai.client.okhttp.OkHttpClient;
import com.openai.core.ClientOptions;
import com.openai.core.LogLevel;
import com.openai.core.ObjectMappers;
import com.openai.core.RequestOptions;
import com.openai.core.http.HttpClient;
import com.openai.core.http.HttpResponse;
import com.openai.core.http.StreamResponse;
import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.errors.OpenAIServiceException;
import com.openai.errors.SseException;
import com.openai.models.ReasoningEffort;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionStreamOptions;
import com.openai.models.completions.CompletionUsage;
import com.openai.models.completions.CompletionUsage.PromptTokensDetails;
import com.openai.models.models.ModelListParams;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.Protocol;

/**
 * A model behind an OpenAI-compatible chat completions API (blueprint 8.5), called through OpenAI's own Java library,
 * as verification V-4 chose. One adapter serves one model of the registry. Its ID is "deployment/model" (blueprint
 * 8.3), and the adapter sends the part after the first slash as the model's name.
 *
 * <p>Each call streams its answer and ends as the port says:
 * <ul>
 *   <li><b>Stop:</b> a watcher looks at the cancel and the clock every {@link #LOOK}. It stops a call whose answer has not
 *       begun by cancelling its request, which closes the connection at once even while the model still thinks and
 *       sends nothing; and a call whose answer has begun by closing its stream. Between pieces the reading thread looks
 *       too. Before the stream is closed, the reading thread reads on for {@link #DRAIN} what has come, handing none of
 *       it on, so that a call stopped while it was behind has what the last chunk counted (point 106).
 *   <li><b>Time:</b> the request's timeout bounds the whole call, here and in the library, also while the call waits in
 *       the library's line, as the library waits for at most 64 answers of one adapter to begin at once. The library never
 *       retries, since only the gateway does (blueprint 8.6). Only OkHttp, under it, sends a request once more at once
 *       when a 503 says Retry-After: 0.
 *   <li><b>Failures:</b> by status code, the service's error code and the exception, into the port's kinds. A 401, a
 *       402 or a 403 is a key the service would not take, and so is a 429 that says the money behind the key has run
 *       out (point 53-5-2): the prepaid credits, a monthly spend limit of the organization, the project or the key, or
 *       the usage limit OpenAI gives the organization, none of which a retry gets past. A redirect is not followed,
 *       since it would send the whole conversation elsewhere (point 69): it is a request the service would not take. A
 *       reason names the status, the codes and the exception's classes, never the service's message, which may quote the
 *       key.
 *   <li><b>Usage:</b> what the service counted, from the stream's last chunk. A call stopped or broken before that chunk
 *       has none, so it gets an estimate: {@link TokenCount} counts the text received as the output (point 106), and the
 *       prompt and the turns as the input (point 122). A request the service refused with a status, or that never
 *       reached it, used no input.
 * </ul>
 * It also checks the keys that applications bring (point 53-4). A check asks the API for its list of models with the
 * key as the bearer token and no other key: the platform's goes only with the calls that have none of their own. It has
 * an OkHttp client of its own, synchronous, so OkHttp's call timeout bounds each check whole. A 401 or a 403 refuses the
 * key; anything else is no answer about it, a redirect too, which is not followed.
 *
 * <p>A call may go with a key of its own instead of the platform's, an application's (point 53-5-2, ADR-0002). It goes
 * through a copy of a client of the library that never had the platform's key, a copy that takes the call's key as the
 * bearer token, so that the platform's key cannot go with it. That client shares the OkHttp client of the platform's
 * calls, with its pool of connections, its timer and its executor, so a call with a key of its own makes no client, pool
 * or thread of its own. One adapter made by {@link #checkingKeys}, without the platform's key, as for a deployment whose
 * models the platform calls with none of its own, checks keys and calls its model only with a key that the call goes
 * with.
 *
 * <p>It sends nothing about this machine: the library's headers of the operating system, the CPU and the runtimes are
 * off, and so is the library's log, which would print every request and answer to stderr when the environment asks for
 * it.
 */
public final class OpenAiModel implements ModelPort, ModelPort.KeyChecker, AutoCloseable {

    /** How often a call's watcher looks at the cancel and the clock, which bounds how late a stop comes. */
    static final Duration LOOK = Duration.ofMillis(10);
    /**
     * How long a call stopped after its answer began reads on what has come, handing none of it on, before it closes the
     * answer: what came is soon read, and its end counts what the answer used, which the service charges for all the same
     * (point 106). A piece handed on meanwhile, as one whose write hangs, is waited for, as the service writes on into the
     * connection while it waits, and the time counts from then.
     */
    static final Duration DRAIN = Duration.ofMillis(500);
    /** A chunk as the API streams it, which a new adapter reads once, so that the first call does not wait for that. */
    private static final String SAMPLE_CHUNK = "{\"id\":\"warm-up\",\"object\":\"chat.completion.chunk\",\"created\":0,"
            + "\"model\":\"warm-up\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\".\"},"
            + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
    /**
     * The checks' client and that of the calls with keys of their own take no key of their own, but the library will not
     * make a client without: this stands in for it, and each check or call puts its key in its place.
     */
    private static final String NO_KEY_OF_ITS_OWN = "no-key-of-its-own";
    /** The type of the 429s that say the money behind the key has run out, whatever their codes say (point 53-5-2). */
    private static final String QUOTA_USED_UP = "insufficient_quota";
    /**
     * The codes of the 429s that say the money behind the key has run out, as OpenAI's list of error codes gives them:
     * the quota used up, as of old; the prepaid credits; the monthly spend limit of the organization, the project or the
     * key; and the usage limit OpenAI gives the organization. A retry gets past none of them (point 53-5-2).
     */
    private static final Set<String> OUT_OF_MONEY = Set.of(QUOTA_USED_UP, "credit_balance_exhausted",
            "organization_spend_limit_exceeded", "project_spend_limit_exceeded", "api_key_spend_limit_exceeded",
            "organization_usage_limit_exceeded");
    private static final int UNAUTHORIZED = 401;
    private static final int PAYMENT_REQUIRED = 402;
    private static final int FORBIDDEN = 403;
    private static final int TOO_MANY_REQUESTS = 429;
    private static final int REQUEST_TIMEOUT = 408;
    private static final int LONGEST_WORD = 64;

    /**
     * What this adapter sends with each request to its model, from the model's entry in the registry.
     *
     * @param maxCompletionTokens the longest answer in tokens, sent as {@code max_completion_tokens}; or null to leave
     *     it to the service
     * @param reasoningEffort how hard a reasoning model thinks, sent as {@code reasoning_effort}: one of the efforts the
     *     library knows, such as {@code none}, so that a misspelt one fails when the options are made rather than at every
     *     call; or null to leave it to the model
     */
    public record Options(Long maxCompletionTokens, String reasoningEffort) {

        /** Nothing more than the conversation. */
        public static final Options NONE = new Options(null, null);
        /** The efforts the library knows, as the API spells them. */
        private static final List<String> EFFORTS = Arrays.stream(ReasoningEffort.Known.values())
                .map(effort -> effort.name().toLowerCase(Locale.ROOT)).toList();

        /** @throws IllegalArgumentException for a longest answer below 1 token, or an effort the library does not know */
        public Options {
            if (maxCompletionTokens != null && maxCompletionTokens < 1) {
                throw new IllegalArgumentException("max_completion_tokens is at least 1, not " + maxCompletionTokens);
            }
            if (reasoningEffort != null && !ReasoningEffort.of(reasoningEffort).isValid()) {
                throw new IllegalArgumentException("reasoning_effort is " + String.join(", ", EFFORTS.subList(0, EFFORTS.size() - 1))
                        + " or " + EFFORTS.getLast() + ", not " + reasoningEffort);
            }
        }
    }

    private final String id;
    private final String name;
    private final Options options;
    /** The client of the calls with the platform's key, a copy of {@link #keyless} that adds it; null without it. */
    private final OpenAIClient client;
    /**
     * The client of the calls that go with a key of their own (point 53-5-2), which never had the platform's key. Each
     * such call gets a copy that puts its key in place of none, on the same OkHttp client, timer and executor. The copy
     * is never closed, as closing it would close what it shares; it makes nothing of its own either, so the collector
     * taking it closes nothing.
     */
    private final OpenAIClient keyless;
    /** The checks' client, on an OkHttp client of its own. */
    private final OpenAIClient checker;

    /**
     * An adapter for one model, ready to call it and to check keys: the library has read its first chunk already.
     *
     * @param id the model's ID in the registry, "deployment/model"
     * @param baseUrl the API's address up to the version, such as {@code https://api.openai.com/v1}
     * @param apiKey the platform's key, which the calls take as a bearer token and this adapter never writes anywhere else
     * @param options what each request to the model sends besides the conversation
     */
    public OpenAiModel(String id, URI baseUrl, String apiKey, Options options) {
        this(id, baseUrl, Optional.of(keyIn(apiKey)), require(options, "options, even Options.NONE"));
    }

    /**
     * An adapter without the platform's key, for a model the platform calls with no key of its own (point 53-4): it
     * checks the keys that applications bring, and calls its model only with a key that the call goes with (point
     * 53-5-2).
     *
     * @param id the model's ID in the registry, "deployment/model"
     * @param baseUrl the API's address up to the version, such as {@code https://api.openai.com/v1}
     * @param options what each request to the model sends besides the conversation
     */
    public static OpenAiModel checkingKeys(String id, URI baseUrl, Options options) {
        return new OpenAiModel(id, baseUrl, Optional.empty(), require(options, "options, even Options.NONE"));
    }

    private OpenAiModel(String id, URI baseUrl, Optional<String> apiKey, Options options) {
        this.id = id;
        this.name = nameIn(id);
        this.options = options;
        String address = checked(baseUrl);
        // The library starts a timer thread for the options of each client that is given none, which waits for retries,
        // and no client here retries; and it wraps the HTTP client it is given in one that closes it once nothing holds
        // the wrapper. A copy of the options shares the timer, the executor and the wrapper, so the platform's client
        // is a copy of the keyless one, and the checks' client takes the same timer: the adapter holds one thread of it.
        ClientOptions shared = options(new StoppableHttpClient(http("openai-call-")), address).apiKey(NO_KEY_OF_ITS_OWN)
                .build();
        this.keyless = new OpenAIClientImpl(shared);
        this.client = apiKey.isPresent() ? new OpenAIClientImpl(shared.toBuilder().apiKey(apiKey.get()).build()) : null;
        this.checker = new OpenAIClientImpl(options(http("openai-check-"), address).apiKey(NO_KEY_OF_ITS_OWN)
                .sleeper(shared.sleeper()).build());
        warmUp();
    }

    /**
     * @throws IllegalStateException for a call without a key of its own to an adapter without the platform's key, or
     *     once the adapter is closed, when the library's OkHttp client refuses the call before sending it
     */
    @Override
    public Result generate(Request request, Output output) {
        check(request);
        if (client == null && request.key() == null) {
            throw new IllegalStateException("This adapter of " + id + " has no key of the platform's, so it calls the model"
                    + " only with a key that the call goes with");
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
        // Once the adapter is closed, the library's OkHttp client refuses the request itself, before sending it.
        try {
            // The list itself is read, so that an answer of 200 that is no list of models is no answer about the key.
            checker.withOptions(options -> options.apiKey(key)).models()
                    .list(ModelListParams.none(), RequestOptions.builder().timeout(timeout).build()).response().data();
            return new KeyTaken();
        } catch (OpenAIServiceException refused) {
            int status = refused.statusCode();
            String reason = "The service answered " + status + " " + codes(refused);
            if (status == UNAUTHORIZED || status == FORBIDDEN) {
                return new KeyRefused(reason);
            }
            return new KeyUnchecked(reason + (status >= 300 && status < 400 ? ", a redirect, which a check does not follow"
                    : ""), retryAfter(refused.headers().values("retry-after")));
        } catch (OpenAIException failed) {
            // The time can run out while the library reads the answer, which it then calls unreadable: the causes tell.
            if (causedBy(failed, InterruptedIOException.class)) {
                return new KeyUnchecked("No answer within " + timeout + ": " + classes(failed), null);
            }
            if (causedBy(failed, ConnectException.class) || causedBy(failed, UnknownHostException.class)) {
                return new KeyUnchecked("The service could not be reached: " + classes(failed), null);
            }
            if (failed instanceof OpenAIInvalidDataException) {
                return new KeyUnchecked("The service sent what the library cannot read: " + classes(failed), null);
            }
            return new KeyUnchecked("The check broke off: " + classes(failed), null);
        }
    }

    /** Ends the adapter's threads and the connections that no call uses. A call or a check after this fails. */
    @Override
    public void close() {
        // The clients of the calls share the OkHttp client, the timer and the executor, and the checks' the timer, which
        // all close more than once harmlessly; the checks' client has its own OkHttp client and executor.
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

    /**
     * An HTTP client for the library, on daemon threads of its own named so, that follows no redirect: one would send the
     * whole conversation to an address this adapter was never given (point 69). The builder of the library's own client
     * keeps its switch for that to itself, so the OkHttp client under it is built here, with the library's other choices:
     * OkHttp does not send a request again when the connection fails, and may send as many at once to one host as to all.
     * It speaks HTTP/1.1 alone, as OpenAI's Python library does unless told otherwise, so each call has a connection of its
     * own, which a stop closes. Over HTTP/2 all calls would share one, and one that a firewall forgot would take every
     * call after it and answer none; a ping would not find that out while a call waits to write into it (point 118). For
     * the next calls it keeps as many idle connections as that library, for as long: a firewall may forget one that is
     * idle for minutes without telling anyone, and each such one would take a call too.
     * The library marks its constructor for such a client as internal, so a new version of it may not compile here.
     */
    static OkHttpClient http(String threads) {
        Dispatcher dispatcher = new Dispatcher(Executors.newCachedThreadPool(
                Thread.ofPlatform().daemon().name(threads, 0).factory()));
        dispatcher.setMaxRequestsPerHost(dispatcher.getMaxRequests());
        return new OkHttpClient(new okhttp3.OkHttpClient.Builder()
                .followRedirects(false)
                .retryOnConnectionFailure(false)
                .protocols(List.of(Protocol.HTTP_1_1))
                .connectionPool(new ConnectionPool(100, 5, TimeUnit.SECONDS))
                .dispatcher(dispatcher)
                .build());
    }

    /** The options both clients share: the address, no retries, no log and nothing about this machine. */
    static ClientOptions.Builder options(HttpClient http, String address) {
        return ClientOptions.builder()
                .httpClient(http)
                .baseUrl(address)
                .maxRetries(0)
                .logLevel(LogLevel.OFF)
                .disableTelemetry(true);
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

    static String nameIn(String id) {
        int slash = require(id, "the model's ID").indexOf('/');
        if (slash <= 0 || slash == id.length() - 1) {
            throw new IllegalArgumentException("A model's ID is deployment/model (blueprint 8.3), not " + id);
        }
        return id.substring(slash + 1);
    }

    static String checked(URI baseUrl) {
        String scheme = require(baseUrl, "the API's address").getScheme();
        if (!baseUrl.isAbsolute() || !List.of("https", "http").contains(scheme.toLowerCase(Locale.ROOT))
                || baseUrl.getHost() == null || baseUrl.getRawUserInfo() != null || baseUrl.getRawQuery() != null
                || baseUrl.getRawFragment() != null) {
            // Not the address itself: its user or its query may hold a key.
            throw new IllegalArgumentException("The API's address is http(s)://host[:port]/path, with no user, query or"
                    + " fragment");
        }
        return baseUrl.toString();
    }

    static String keyIn(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("The API's key is missing");
        }
        return apiKey;
    }

    private static <T> T require(T value, String what) {
        if (value == null) {
            throw new IllegalArgumentException("An OpenAI-compatible model needs " + what);
        }
        return value;
    }

    /**
     * The library reads its first chunk slowly, as it loads Kotlin's reflection then (V-4), and the first count of tokens
     * loads the vocabulary, so both happen here.
     */
    private static void warmUp() {
        TokenCount.of(".");
        JsonMapper json = ObjectMappers.jsonMapper();
        try {
            json.writeValueAsString(ChatCompletionCreateParams.builder().model("warm-up").addUserMessage(".").build()._body());
            json.readValue(SAMPLE_CHUNK, ChatCompletionChunk.class).validate();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("OpenAI's library cannot read a chunk of its own API", e);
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

    /**
     * What the request asks the API for. It says that the answer is not to be stored (point 127), and that it is served at
     * the standard tier, whose price the registry gives (point 135): a request that says nothing leaves both to the
     * settings in the provider's console, which anyone with access to it may change.
     */
    private ChatCompletionCreateParams params(Request request) {
        ChatCompletionCreateParams.Builder params = ChatCompletionCreateParams.builder()
                .model(name)
                .store(false)
                .serviceTier(ChatCompletionCreateParams.ServiceTier.DEFAULT)
                .addSystemMessage(request.instructions())
                .streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build());
        for (Turn turn : request.turns()) {
            switch (turn.role()) {
                case USER -> params.addUserMessage(turn.text());
                case ASSISTANT -> params.addAssistantMessage(turn.text());
            }
        }
        if (options.maxCompletionTokens() != null) {
            params.maxCompletionTokens(options.maxCompletionTokens());
        }
        if (options.reasoningEffort() != null) {
            params.reasoningEffort(ReasoningEffort.of(options.reasoningEffort()));
        }
        if (request.traceparent() != null) {
            params.putAdditionalHeader("traceparent", request.traceparent());
        }
        return params.build();
    }

    /** {@inheritDoc} It counts by the vocabulary that OpenAI has published for its models (point 122). */
    @Override
    public long estimatedInput(String instructions, List<Turn> turns) {
        return TokenCount.ofInput(instructions, turns);
    }

    /**
     * The kind of a status the service answered with, by the status and the service's error code or type. A 401, a 402
     * or a 403 is a key the service would not take (point 53-5-2), and so is a 429 that says the money behind the key has
     * run out: no call with the key goes through before someone sees to its account, or the limit resets. Any other 429
     * is a rate limit (point 123). A redirect is a request the service would not take here (point 69).
     */
    static Failed.Kind kind(int status, String code, String type) {
        if (status == TOO_MANY_REQUESTS) {
            return (code != null && OUT_OF_MONEY.contains(code)) || QUOTA_USED_UP.equals(type) ? Failed.Kind.KEY_REFUSED
                    : Failed.Kind.RATE_LIMITED;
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
        /** The tokens of the output read, handed on or not, as {@link TokenCount} counts them (point 106). */
        private long tokensRead;
        private Usage counted;
        private ChatCompletionChunk.Choice.FinishReason finish;

        Call(Request request, Output output) {
            this.request = request;
            this.output = output;
            this.deadline = System.nanoTime() + request.timeout().toNanos();
        }

        Result run() {
            ChatCompletionCreateParams params = params(request);
            RequestOptions within = RequestOptions.builder().timeout(request.timeout()).build();
            // A call with a key of its own goes through a copy of the client that never had the platform's key.
            OpenAIClient calling = request.key() == null ? client
                    : keyless.withOptions(given -> given.apiKey(request.key().reveal()));
            Thread watcher = Thread.ofVirtual().name("openai-watch").start(this::watch);
            try {
                StreamResponse<ChatCompletionChunk> answer = StoppableHttpClient.tracked(stop,
                        () -> calling.chat().completions().createStreaming(params, within));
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
                if (stop.reason() != null || Thread.currentThread().isInterrupted() || failed instanceof OpenAIException) {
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
         * once that has been read on for a while.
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

        private void read(StreamResponse<ChatCompletionChunk> answer) {
            Iterator<ChatCompletionChunk> chunks = answer.stream().iterator();
            while (chunks.hasNext()) {
                ChatCompletionChunk chunk = chunks.next();
                chunk.usage().ifPresent(told -> counted = counts(told));
                for (ChatCompletionChunk.Choice choice : chunk.choices()) {
                    if (choice.index() != 0) {
                        continue;
                    }
                    String piece = choice.delta().content().orElse("");
                    if (!piece.isEmpty()) {
                        tokensRead += TokenCount.of(piece);
                    }
                    if (piece.isEmpty() || stopsHere()) {
                        // Nothing to hand on, or the call is stopped and a piece is only counted (point 106).
                    } else {
                        stop.handing(true);
                        try {
                            output.text(piece);
                        } catch (RuntimeException e) {
                            throw new FromOutput(e);
                        } finally {
                            stop.handing(false);
                        }
                        pieces++;
                    }
                    choice.finishReason().ifPresent(reason -> finish = reason);
                }
            }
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
                case STOP, LENGTH -> new Completed(spent(true));
                case CONTENT_FILTER -> failed(Failed.Kind.REFUSED, "The service's content filter ended the answer", true);
                case TOOL_CALLS, FUNCTION_CALL, _UNKNOWN -> failed(Failed.Kind.MODEL_ERROR, "The answer ended as "
                        + word(finish.asString()) + ", which this adapter does not ask for", true);
            };
        }

        private Failed failedBy(RuntimeException thrown) {
            Failure failure = failure(thrown, request.timeout());
            return failed(failure.kind(), failure.reason(), failure.reached(), failure.status());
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

        /** What the call used: as counted, or an estimate. A request that never reached the model used no input. */
        private Usage spent(boolean reached) {
            return counted != null ? counted
                    : new Usage(reached ? estimatedInput(request.instructions(), request.turns()) : 0, tokensRead);
        }
    }

    /**
     * What the service counted, or null when one of its counts is below zero or is no number. Of the input it tells apart
     * what it read from its cache and what it wrote there (point 137), which is held to the input here. So a call has a
     * price whatever a service tells.
     */
    private static Usage counts(CompletionUsage told) {
        try {
            long input = told.promptTokens();
            long output = told.completionTokens();
            if (input < 0 || output < 0) {
                return null;
            }
            Optional<PromptTokensDetails> details = told.promptTokensDetails();
            long read = Math.clamp(details.flatMap(PromptTokensDetails::cachedTokens).orElse(0L), 0, input);
            long written = Math.clamp(details.flatMap(PromptTokensDetails::cacheWriteTokens).orElse(0L), 0, input - read);
            return new Usage(input, output, read, written);
        } catch (OpenAIInvalidDataException unreadable) {
            return null;
        }
    }

    /**
     * What a request to the API came to that threw this, in the port's words.
     *
     * @param reason the status, the codes and the exception's classes, never the service's message
     * @param reached whether the model may have read the request
     * @param status the status the service answered with, when that answer is the failure, or null
     */
    record Failure(Failed.Kind kind, String reason, boolean reached, Integer status) {
    }

    /** @param timeout how long the request was given */
    static Failure failure(RuntimeException thrown, Duration timeout) {
        if (thrown instanceof SseException inStream) {
            return new Failure(Failed.Kind.MODEL_ERROR, "The service sent an error in the answer: " + codes(inStream), true, null);
        }
        if (thrown instanceof OpenAIServiceException refused) {
            int status = refused.statusCode();
            return new Failure(kind(status, refused.code().orElse(null), refused.type().orElse(null)),
                    "The service answered " + status + " " + codes(refused) + (status >= 300 && status < 400
                            ? ", a redirect, which this adapter does not follow" : ""), false, status);
        }
        // First, as the library calls an answer unreadable too when the time ran out while it read it.
        if (causedBy(thrown, InterruptedIOException.class)) {
            return new Failure(Failed.Kind.TIMED_OUT, "No answer, or no end of it, within " + timeout + ": " + classes(thrown),
                    true, null);
        }
        if (thrown instanceof OpenAIInvalidDataException unreadable) {
            return new Failure(Failed.Kind.MODEL_ERROR, "The service sent what the library cannot read: " + classes(unreadable),
                    true, null);
        }
        if (causedBy(thrown, ConnectException.class) || causedBy(thrown, UnknownHostException.class)
                || causedBy(thrown, NoRouteToHostException.class)) {
            return new Failure(Failed.Kind.MODEL_ERROR, "The service could not be reached: " + classes(thrown), false, null);
        }
        return new Failure(Failed.Kind.MODEL_ERROR, "The answer broke off: " + classes(thrown), true, null);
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

    /** The service's error code, type and parameter, never its message, which may quote the key. */
    private static String codes(OpenAIServiceException refused) {
        return "(code " + word(refused.code().orElse("none")) + ", type " + word(refused.type().orElse("none"))
                + ", param " + word(refused.param().orElse("none")) + ")";
    }

    /** A word the service sent, kept to letters, digits and {@code _.-}, so that it cannot break a log line. */
    private static String word(String said) {
        String kept = said.replaceAll("[^A-Za-z0-9_.-]", "?");
        return kept.length() <= LONGEST_WORD ? kept : kept.substring(0, LONGEST_WORD) + "...";
    }
}
