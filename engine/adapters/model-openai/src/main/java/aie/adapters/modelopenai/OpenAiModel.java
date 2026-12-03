package aie.adapters.modelopenai;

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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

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
 *       too.
 *   <li><b>Time:</b> the request's timeout bounds the whole call, here and in the library, also while the call waits in
 *       the library's line, as the library sends at most 64 requests of one adapter at once. The library never retries,
 *       since only the gateway does (blueprint 8.6). Only OkHttp, under it, sends a request once more at once when a 503
 *       says Retry-After: 0, and nothing outside OkHttp can turn that off.
 *   <li><b>Failures:</b> by status code, the service's error code and the exception, into the port's four kinds. A reason
 *       names the status, the codes and the exception's classes, never the service's message, which may quote the key.
 *   <li><b>Usage:</b> what the service counted, from the stream's last chunk. A call stopped or broken before that chunk
 *       has none, so it gets an estimate that would rather be high than low: the pieces received as the output, and the
 *       characters of the prompt and the turns as the input, each one that is not ASCII as a token and every four that
 *       are as one, with {@link #MESSAGE_TOKENS} more for each message and {@link #REPLY_TOKENS} for the reply. A request
 *       the service refused with a status, or that never reached it, used no input.
 * </ul>
 * It sends nothing about this machine: the library's headers of the operating system, the CPU and the runtimes are off,
 * and so is the library's log, which would print every request and answer to stderr when the environment asks for it.
 */
public final class OpenAiModel implements ModelPort, AutoCloseable {

    /** How often a call's watcher looks at the cancel and the clock, which bounds how late a stop comes. */
    static final Duration LOOK = Duration.ofMillis(10);
    /** The tokens an estimate adds for each message, the prompt's and each turn's. */
    static final int MESSAGE_TOKENS = 4;
    /** The tokens an estimate adds for the reply. */
    static final int REPLY_TOKENS = 3;
    /** A chunk as the API streams it, which a new adapter reads once, so that the first call does not wait for that. */
    private static final String SAMPLE_CHUNK = "{\"id\":\"warm-up\",\"object\":\"chat.completion.chunk\",\"created\":0,"
            + "\"model\":\"warm-up\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\".\"},"
            + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
    private static final String QUOTA_USED_UP = "insufficient_quota";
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
    private final OpenAIClient client;

    /**
     * An adapter for one model, ready to call it: the library has read its first chunk already.
     *
     * @param id the model's ID in the registry, "deployment/model"
     * @param baseUrl the API's address up to the version, such as {@code https://api.openai.com/v1}
     * @param apiKey the key the API takes as a bearer token, which this adapter never writes anywhere else
     * @param options what each request to the model sends besides the conversation
     */
    public OpenAiModel(String id, URI baseUrl, String apiKey, Options options) {
        this.id = id;
        this.name = nameIn(id);
        this.options = require(options, "options, even Options.NONE");
        OkHttpClient http = OkHttpClient.builder()
                .dispatcherExecutorService(Executors.newCachedThreadPool(
                        Thread.ofPlatform().daemon().name("openai-call-", 0).factory()))
                .build();
        this.client = new OpenAIClientImpl(ClientOptions.builder()
                .httpClient(new StoppableHttpClient(http))
                .baseUrl(checked(baseUrl))
                .apiKey(keyIn(apiKey))
                .maxRetries(0)
                .logLevel(LogLevel.OFF)
                .disableTelemetry(true)
                .build());
        warmUp();
    }

    @Override
    public Result generate(Request request, Output output) {
        check(request);
        return new Call(request, output).run();
    }

    /** Ends the adapter's connections and threads. A call after this fails. */
    @Override
    public void close() {
        client.close();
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
            throw new IllegalArgumentException("The API's address is http(s)://host[:port]/path, with no user, query or"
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
            throw new IllegalArgumentException("An OpenAI-compatible model needs " + what);
        }
        return value;
    }

    /** The library reads its first chunk slowly, as it loads Kotlin's reflection then (V-4), so that happens here. */
    private static void warmUp() {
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

    /** What the request asks the API for. */
    private ChatCompletionCreateParams params(Request request) {
        ChatCompletionCreateParams.Builder params = ChatCompletionCreateParams.builder()
                .model(name)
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

    /**
     * The input of a request as an estimate that would rather be high than low: each character that is not ASCII as a
     * token, every four that are as one, and {@link #MESSAGE_TOKENS} for each message and {@link #REPLY_TOKENS} more.
     */
    static long estimatedInput(String instructions, List<Turn> turns) {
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

    /** The kind of a status the service answered with, by the status and the service's error code or type. */
    static Failed.Kind kind(int status, String code, String type) {
        if (status == TOO_MANY_REQUESTS) {
            return QUOTA_USED_UP.equals(code) || QUOTA_USED_UP.equals(type) ? Failed.Kind.REJECTED : Failed.Kind.MODEL_ERROR;
        }
        if (status >= 400 && status < 500 && status != REQUEST_TIMEOUT) {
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
        private StreamResponse<?> answer;
        private Reason reason;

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

        /** The answer has begun. False when the call was stopped already, so that nobody reads it. */
        synchronized boolean began(StreamResponse<?> begun) {
            answer = begun;
            return reason == null;
        }

        void stop(Reason why) {
            CompletableFuture<?> sent;
            StreamResponse<?> begun;
            synchronized (this) {
                if (reason != null) {
                    return;
                }
                reason = why;
                sent = request;
                begun = answer;
            }
            if (begun != null) {
                begun.close();
            } else if (sent != null) {
                sent.cancel(true);
            }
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
        private final long deadline;
        private int pieces;
        private CompletionUsage usage;
        private ChatCompletionChunk.Choice.FinishReason finish;

        Call(Request request, Output output) {
            this.request = request;
            this.output = output;
            this.deadline = System.nanoTime() + request.timeout().toNanos();
        }

        Result run() {
            ChatCompletionCreateParams params = params(request);
            RequestOptions within = RequestOptions.builder().timeout(request.timeout()).build();
            Thread watcher = Thread.ofVirtual().name("openai-watch").start(this::watch);
            try {
                StreamResponse<ChatCompletionChunk> answer = StoppableHttpClient.tracked(stop,
                        () -> client.chat().completions().createStreaming(params, within));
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
                watcher.interrupt();
            }
        }

        /** Stops the call once the caller asks or the time is up, whatever the reading thread waits for. */
        private void watch() {
            try {
                while (!stopsHere()) {
                    long left = deadline - System.nanoTime();
                    Thread.sleep(Duration.ofNanos(Math.max(1, Math.min(left, LOOK.toNanos()))));
                }
            } catch (InterruptedException ended) {
                // The call has ended.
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
                chunk.usage().ifPresent(counted -> usage = counted);
                for (ChatCompletionChunk.Choice choice : chunk.choices()) {
                    if (choice.index() != 0) {
                        continue;
                    }
                    String piece = choice.delta().content().orElse("");
                    if (!piece.isEmpty()) {
                        if (stopsHere()) {
                            return;
                        }
                        try {
                            output.text(piece);
                        } catch (RuntimeException e) {
                            throw new FromOutput(e);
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
                case CONTENT_FILTER -> failed(Failed.Kind.REJECTED, "The service's content filter ended the answer", true);
                case TOOL_CALLS, FUNCTION_CALL, _UNKNOWN -> failed(Failed.Kind.MODEL_ERROR, "The answer ended as "
                        + word(finish.asString()) + ", which this adapter does not ask for", true);
            };
        }

        private Failed failedBy(RuntimeException failure) {
            if (failure instanceof SseException inStream) {
                return failed(Failed.Kind.MODEL_ERROR, "The service sent an error in the answer: " + codes(inStream), true);
            }
            if (failure instanceof OpenAIServiceException refused) {
                return failed(kind(refused.statusCode(), refused.code().orElse(null), refused.type().orElse(null)),
                        "The service answered " + refused.statusCode() + " " + codes(refused), false);
            }
            if (failure instanceof OpenAIInvalidDataException unreadable) {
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
            return new Failed(kind, reason + ", after " + pieces + " piece(s)", pieces, spent(reached));
        }

        /** What the call used: as counted, or an estimate. A request that never reached the model used no input. */
        private Usage spent(boolean reached) {
            if (usage != null) {
                return new Usage(usage.promptTokens(), usage.completionTokens());
            }
            return new Usage(reached ? estimatedInput(request.instructions(), request.turns()) : 0, pieces);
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
