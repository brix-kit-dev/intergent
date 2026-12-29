package aie.ports;

import java.time.Duration;
import java.util.List;

/**
 * Turns texts into vectors by a model, so that texts of like meaning have vectors close to each other (blueprint 4.1, point
 * 148). Only the gateway uses this port (A-2), and it names no vendor. An adapter serves one model. Vectors compare only
 * with those of the same model and the same length.
 */
public interface EmbeddingPort {

    /** How many numbers each vector has. */
    int dimensions();

    /**
     * One vector for each text, in their order. A failure of the model and the time running out come back as a result, not
     * as an exception, which means a mistake in the request.
     */
    Result embed(Request request);

    /**
     * How many tokens these texts come to, as an estimate made before the model is asked, which the call counts with until
     * the model's own count is known (point 120). It would rather be high than low, as this one is.
     */
    default long estimatedInput(List<String> texts) {
        return texts.stream().mapToLong(String::length).sum();
    }

    /**
     * What to turn into vectors.
     *
     * @param texts one or more, none of them empty
     * @param timeout the longest the whole call may take
     * @param traceparent the span of this call, as {@link ModelPort.Request} has it, or null
     */
    record Request(List<String> texts, Duration timeout, String traceparent) {
    }

    /** How the call ended. */
    sealed interface Result permits Embedded, Failed {

        /** The tokens the model was sent, as it counted them, or an estimate where it did not say. */
        long inputTokens();
    }

    /** @param vectors one for each text, in their order, each as long as {@link #dimensions()} says */
    record Embedded(List<float[]> vectors, long inputTokens) implements Result {
    }

    /**
     * No vectors, of any of the texts.
     *
     * @param reason for the logs: statuses, codes and classes, never a text nor a key
     */
    record Failed(ModelPort.Failed.Kind kind, String reason, long inputTokens) implements Result {
    }
}
