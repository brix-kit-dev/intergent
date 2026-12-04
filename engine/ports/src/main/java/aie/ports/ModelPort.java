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
     */
    record Request(String model, String instructions, List<Turn> turns, Duration timeout, Cancellation cancellation,
            String traceparent) {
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

    /** What the answer used, counted the way the model counts. */
    record Usage(long inputTokens, long outputTokens) {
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
     */
    record Failed(Kind kind, String reason, int pieces, Usage usage) implements Result {

        /** What kind of failure it was, in a word. */
        public enum Kind {
            /** No answer, or no end of it, within the call's time. */
            TIMED_OUT,
            /** The model or its service would not take the request as it was, such as an answer of 400. */
            REJECTED,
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
}
