package aie.ports;

import java.time.Duration;
import java.util.List;

/**
 * Text generation by a model, streamed (blueprint 4.1). Only the gateway uses this port (A-2), and it names no vendor:
 * each adapter maps it to its own model's API. Every type of the call lives inside this interface, so that the A-2
 * rule, which matches this name, covers them all.
 */
public interface ModelPort {

    /**
     * Generates an answer and hands each piece of it to {@code output} as it arrives. Returns once the answer has ended.
     * A failure of the model, the time running out and a cancel all come back as a result, not as an exception. An
     * exception means a mistake in the request, or comes from {@code output} itself.
     */
    Result generate(Request request, Output output);

    /**
     * How many tokens a call's input comes to, as an estimate made before the model is asked: the call counts with it until
     * the model's own count is known, and for good when that never comes (point 120). It would rather be high than low, as
     * this one is, which takes each character for a token. An adapter that knows how its model counts comes closer. What
     * of it a cache will hold nobody knows yet, so all of it costs what plain input does (point 137).
     *
     * @param instructions the task's prompt, as {@link Request} holds it
     * @param turns the conversation so far, as {@link Request} holds it
     */
    default long estimatedInput(String instructions, List<Turn> turns) {
        return instructions.length() + turns.stream().mapToLong(turn -> turn.text().length()).sum();
    }

    /**
     * What to generate.
     *
     * @param model the model's ID in the gateway's registry
     * @param instructions the task's prompt for this model's family, as the gateway chose it after the model (M3-2); an
     *     adapter sends it as the system prompt
     * @param turns the conversation so far, oldest first, ending with the user's turn
     * @param timeout the longest this call may take, its whole answer included: what is left of the time the gateway's
     *     route gives one answer, which may take more than one call (M3-12-1)
     * @param cancellation asked often, at least between pieces, whether the caller wants the answer to stop
     * @param traceparent the span of this model call as a W3C traceparent header (M3-7-3-3), which an adapter sends on
     *     with its request wherever its service takes W3C Trace Context, so that the service's spans join the engine's
     *     trace; or null. It names a trace and a span, and holds nothing of what anyone said.
     * @param key the key this call goes with, an application's own at the model's provider (point 53-5, ADR-0002),
     *     which the adapter sends in place of any key of its own and with no other; or null for the adapter's own key,
     *     the platform's
     */
    record Request(String model, String instructions, List<Turn> turns, Duration timeout, Cancellation cancellation,
            String traceparent, ApiKey key) {

        /** A request that goes with the adapter's own key, the platform's. */
        public Request(String model, String instructions, List<Turn> turns, Duration timeout, Cancellation cancellation,
                String traceparent) {
            this(model, instructions, turns, timeout, cancellation, traceparent, null);
        }
    }

    /**
     * A key that one call goes with in place of the adapter's own: an application's own key at the model's provider
     * (point 53-5, ADR-0002). It prints as {@code <masked>} wherever it goes, a request's own text included, so it reaches
     * no log, trace or message by accident (S-6). Only {@link #reveal} gives the key, for the header of the request.
     */
    final class ApiKey {

        private final String key;

        private ApiKey(String key) {
            this.key = key;
        }

        /**
         * @throws IllegalArgumentException for a key that is missing or empty, or that holds a space or a character that is
         *     not printable ASCII, since it goes into a request header as it is; the message never holds the key
         */
        public static ApiKey of(String key) {
            if (key == null || key.isEmpty() || !key.chars().allMatch(c -> c > ' ' && c < 0x7F)) {
                throw new IllegalArgumentException("A key that a call goes with is printable ASCII without spaces");
            }
            return new ApiKey(key);
        }

        /** The key itself, for the header of the request to the model's service and nothing else. */
        public String reveal() {
            return key;
        }

        /** Never the key. */
        @Override
        public String toString() {
            return "<masked>";
        }
    }

    /** One turn of the conversation. */
    record Turn(Role role, String text) {
    }

    /** Who said a turn. */
    enum Role {
        USER,
        ASSISTANT
    }

    /** Receives the answer while it is generated. */
    @FunctionalInterface
    interface Output {

        /** The next piece of text, in order. */
        void text(String piece);
    }

    /** Lets the caller stop an answer that is under way. */
    @FunctionalInterface
    interface Cancellation {

        boolean requested();
    }

    /**
     * What the answer used, counted the way the model counts.
     *
     * @param inputTokens all the tokens the model was sent, with the next two among them
     * @param cacheRead the tokens of the input that the service had in its cache from a call before (point 137)
     * @param cacheWritten the tokens of the input that the service put into its cache for calls to come (point 137)
     */
    record Usage(long inputTokens, long outputTokens, long cacheRead, long cacheWritten) {

        /** An input of which the service told of no cache. */
        public Usage(long inputTokens, long outputTokens) {
            this(inputTokens, outputTokens, 0, 0);
        }
    }

    /** How the answer ended. Each result carries the usage up to that point. */
    sealed interface Result permits Completed, Cancelled, Failed {

        Usage usage();
    }

    /** The model finished its answer. */
    record Completed(Usage usage) implements Result {
    }

    /** The caller asked to stop, and the answer stopped. What was generated before stays generated. */
    record Cancelled(Usage usage) implements Result {
    }

    /**
     * The model failed, or the time ran out. The reason is for the logs, never for the caller, and only for a call whose
     * class lets its text into the logs: it may quote what the model was told. The kind says what happened without any
     * text, so it goes into the logs of every call (M3-7-2-2).
     *
     * @param pieces how many pieces reached the output first, which the gateway's log tells; whether another model may
     *     answer instead, the gateway judges by what it let out to its own caller (M3-12-1)
     * @param status the status the model's service answered with, when that answer is the failure, such as 401 or
     *     529; or null when there is none, as for a service that could not be reached, no answer within the time, an
     *     error in the answer's stream, or a model that is no service's. It is no text, so it may be told of any call.
     *     A key the service would not take always comes with it, for the application to be told how its key was
     *     refused (point 53-5-4).
     */
    record Failed(Kind kind, String reason, int pieces, Usage usage, Integer status) implements Result {

        /** @throws IllegalArgumentException for a key the service would not take, without the status it answered */
        public Failed {
            if (kind == Kind.KEY_REFUSED && status == null) {
                throw new IllegalArgumentException(
                        "A key that the model's service would not take comes with the status it answered");
            }
        }

        /**
         * A failure with no status: the service answered none, or none that is the failure.
         *
         * @throws IllegalArgumentException for a key the service would not take, which comes with its status
         */
        public Failed(Kind kind, String reason, int pieces, Usage usage) {
            this(kind, reason, pieces, usage, null);
        }

        /** What kind of failure it was, in a word. */
        public enum Kind {
            /** No answer, or no end of it, within the call's time. */
            TIMED_OUT,
            /**
             * The model sent nothing for longer than its route allows, before its first piece or between two, so the
             * gateway stopped the call (point 84). An adapter never says so: to it, the caller cancelled.
             */
            SILENT,
            /** The model or its service would not take the request as it was, such as an answer of 400. */
            REJECTED,
            /**
             * The model's service would not take the key that the call went with: it answered 401, 402 or 403, or the
             * key's account has reached a spend limit, which lasts until someone at the provider sees to it. It is kept
             * apart from {@link #REJECTED} so that the gateway can tell an application that the provider refused its key
             * (point 53-5), and its failure always has the status the service answered with (point 53-5-4).
             */
            KEY_REFUSED,
            /**
             * The model's service took no more requests of the key just now, as it had reached a limit of requests or tokens
             * in a time: it answered 429. The service is there, and takes others by the next moment, so this is kept apart
             * from {@link #MODEL_ERROR}: the gateway does not hold it against the model (point 123). A 429 that says the
             * key's money has run out is {@link #KEY_REFUSED}.
             */
            RATE_LIMITED,
            /**
             * The model or its service would not answer what it was asked, such as when its content filter ended the
             * answer. It is kept apart from {@link #REJECTED} because the gateway asks no other model then: a refusal is
             * an answer of its own (blueprint 8.6, M3-12-1).
             */
            REFUSED,
            /** The model or its service failed on its own side, or could not be reached. */
            MODEL_ERROR,
            /** The call was cut short on this side before the model ended, such as when the instance stops. */
            INTERRUPTED
        }
    }

    /**
     * Asks a model's service whether it takes an API key that an application brings, before the engine keeps the key
     * (point 53-4, ADR-0002), with the service's call that lists its models, which costs nothing. It is an interface of
     * its own beside the port, which stays one call: an adapter of a service that takes such keys implements both.
     */
    @FunctionalInterface
    interface KeyChecker {

        /**
         * Sends the service's call that lists its models, with this key alone, to the adapter's address; any key of the
         * adapter's own stays out of it. A check never throws for what the service did, or for a service that gives no
         * answer: that comes back as the result. An exception means a mistake in the call, and neither it nor a reason
         * holds anything of the key.
         *
         * @param apiKey the key, printable ASCII without spaces, as it goes into a request header as it is
         * @param timeout the longest the whole check may take
         * @throws IllegalArgumentException for a key that is missing or holds a space or a character that is not printable
         *     ASCII, or for a timeout that is not above zero
         * @throws IllegalStateException once the adapter is closed
         */
        KeyCheck checkKey(String apiKey, Duration timeout);
    }

    /** What a model's service said about a key. */
    sealed interface KeyCheck permits KeyTaken, KeyRefused, KeyUnchecked {
    }

    /** The service listed its models for the key: it takes the key. */
    record KeyTaken() implements KeyCheck {
    }

    /**
     * The service would not take the key: it answered 401 or 403.
     *
     * @param reason what the service said, for the logs: its status and its codes, never its message, which may quote
     *     the key
     */
    record KeyRefused(String reason) implements KeyCheck {
    }

    /**
     * The service said nothing about the key, so the key may be good: it failed or was busy, answered a status that is
     * about something other than the key, redirected the request, sent what the adapter cannot read, could not be reached,
     * or gave no answer within the time.
     *
     * @param reason what happened, for the logs: the status and the service's codes, or the exception's classes, never a
     *     message
     * @param retryAfter how long the service asked to wait before the next try, from its Retry-After in seconds; or null
     */
    record KeyUnchecked(String reason, Duration retryAfter) implements KeyCheck {
    }
}
