package aie.core.gateway.api;

import aie.core.trust.api.DataClass;
import java.time.Duration;
import java.util.List;

/**
 * Vectors of texts, for a search by meaning (blueprint 8.8 and 11.1, point 148). A module asks here and never a model
 * itself (A-2). Every call is masked, counted against its tenant's budget with the platform, metered and audited, as an
 * answer's are (A-15); the platform pays for it, whoever pays for the application's answers (ADR-0006).
 */
public interface Embeddings {

    /** The task by which a region's pack names the model, and the audit and the metering the calls. */
    String TASK = "text_embedding";
    /** The most texts one call takes. */
    int MOST_TEXTS = 128;

    /**
     * The space the vectors are in: the model and their length, such as {@code openai/text-embedding-3-large/1024}. Vectors
     * of two spaces say nothing about each other, so each is kept with its space's name (blueprint 8.8).
     */
    String space();

    /** The highest class the model takes. */
    DataClass ceiling();

    /**
     * One vector for each text, or none at all. It makes one call of the model at most: when to ask again is the caller's
     * to say.
     *
     * @throws IllegalArgumentException for a request without a tenant, an application or a class, with a class above {@link
     *     #ceiling()}, or with no text, an empty one, or more than {@link #MOST_TEXTS}
     * @throws IllegalStateException inside a database transaction (A-14)
     */
    Result embed(Request request);

    /**
     * What to turn into vectors.
     *
     * @param dataClass the class that the host gave what the texts are from. It stands, whatever personal data is found in
     *     them: a shop's page holds its telephone number (ADR-0006). The model is shown none of that, as it is masked.
     * @param texts passages of a document, each short enough for the model. No rule against prompt injection looks at them,
     *     as a model that makes vectors follows no instructions.
     * @param within the longest the model may take, if that is less than the region's pack gives it; with less than a
     *     millisecond left none is asked
     */
    record Request(String tenantId, String applicationId, DataClass dataClass, List<String> texts, Duration within) {
    }

    /** What came of it. */
    sealed interface Result permits Vectors, NoVectors {
    }

    /** @param vectors one for each text, in their order */
    record Vectors(List<float[]> vectors) implements Result {
    }

    /** No vectors now. The log tells more, and the audit when a model was asked. */
    record NoVectors(Why why) implements Result {
    }

    /** Why there are none, by what the caller may do about it. */
    enum Why {
        /** The tenant has spent its budget of the month, so no model was asked. */
        OVER_BUDGET,
        /** The model failed, or has failed so often lately that it was not asked, or there was no time. A later call may do. */
        FAILED,
        /** The model would not take these texts. It will not take them the next time either. */
        REJECTED
    }
}
