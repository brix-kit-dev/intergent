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
     * The vector of a question that a search is to find passages for, or none, and then the search does without. A question that
     * comes with what was said before it has a second one, of both together, made by the same call (point 153). What an end
     * user may have said is checked before any model is shown it (blueprint 9.1): a question that the check blocks gets
     * none, and one that holds personal data is of that class at least. Nor does one of a class above {@link #ceiling()}, or
     * a tenant that has as many of these calls under way on this instance as it may.
     *
     * @throws IllegalArgumentException for a question without a tenant, an application, a class, a text or a time, or with a
     *     receipt that is not a gateway's for this text of this application
     * @throws IllegalStateException inside a database transaction (A-14)
     */
    Result ofQuestion(Question question);

    /**
     * A question to search by.
     *
     * @param dataClass the class of what it was asked in, which its own text may raise
     * @param before what was said in the conversation before it, which has been checked by then, or empty
     * @param within how long whoever asks can wait for the vector, the checks and the budget before the call included
     * @param checked the gateway's receipt for this very text, which is not checked again then (blueprint 9.1), or null
     */
    record Question(String tenantId, String applicationId, DataClass dataClass, String text, String before, Duration within,
            Gateway.Checked checked) {

        /** A question that nobody has checked. */
        public Question(String tenantId, String applicationId, DataClass dataClass, String text, Duration within) {
            this(tenantId, applicationId, dataClass, text, "", within, null);
        }

        /** What to search by: the question, and the same behind what was said before it, if anything was. */
        public List<String> texts() {
            return before.isBlank() ? List.of(text) : List.of(text, before + "\n" + text);
        }
    }

    /**
     * What to turn into vectors.
     *
     * @param dataClass the class that the host gave what the texts are from. It stands, whatever personal data is found in
     *     them: a shop's page holds its telephone number (ADR-0006). The model is shown none of that, as it is masked.
     * @param texts passages of a document, each short enough for the model. No rule against prompt injection looks at them,
     *     as a model that makes vectors follows no instructions.
     */
    record Request(String tenantId, String applicationId, DataClass dataClass, List<String> texts) {
    }

    /** What came of it. */
    sealed interface Result permits Vectors, NoVectors {
    }

    /** @param vectors one for each text, in their order, and for a question as {@link Question#texts} has them */
    record Vectors(List<float[]> vectors) implements Result {
    }

    /** No vectors now. The log tells more, and the audit when a model was asked. */
    record NoVectors(Why why) implements Result {
    }

    /** Why there are none, by what the caller may do about it. */
    enum Why {
        /**
         * The tenant has spent its budget of the month, or for a document the part of it that those may take up ({@link
         * aie.core.metering.api.Budgets#ingestion}), so no model was asked.
         */
        OVER_BUDGET,
        /**
         * The model failed, or has failed so often lately that it was not asked, or there was no time or no
         * place for the call. A later one may do.
         */
        FAILED,
        /**
         * The model would not take these texts, or may not see them. It will not the next time either.
         */
        REJECTED
    }
}
