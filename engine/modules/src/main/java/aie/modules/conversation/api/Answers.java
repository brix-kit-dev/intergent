package aie.modules.conversation.api;

import aie.core.Ids;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.trust.api.DataClass;
import aie.modules.conversation.api.Messages.Asked;
import aie.modules.conversation.api.Messages.CancelRequest;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Answering what the end user says (blueprint 6.4). An ask stores the question and starts its answer, as
 * {@link Messages#ask} does. Then the answer is generated in the background: the model is called outside any
 * transaction, and each piece is written as an event in a short transaction of its own. The answer does not depend on
 * whoever asked: a caller that stops waiting does not stop it. Only a cancel does, from any instance.
 */
public interface Answers {

    /** The task this module asks the gateway to answer. The route table decides which model answers it. */
    String TASK = "customer_chat";

    /** How many answers one instance generates at once, at most; for one tenant no more than places stay free (point 119). */
    int MAX_RUNNING = 64;

    /**
     * Stores what the end user said, starts its answer and generates it in the background. Nothing is stored when the
     * conversation is out of reach, when its assistant is gone or not for its end user (point 164), when this instance already
     * generates as many answers as it may, when it is stopping, when the tenant has spent its monthly budget (M3-6-2), when the
     * input check blocks what the end user said (M3-4-1), or when no model of {@link #TASK} takes the call's data class
     * (M3-3-2). The conversation and its assistant are looked up first, so a text for one out of reach is not checked (M3-5-1);
     * then the input check comes, before anything is stored, and the same text is not checked again for the answer.
     *
     * <p>From the start, the caller's log context holds the call's class as far as it is known, under
     * {@code LogContext.DATA_CLASS}, and the answer's lines carry it too (M3-7-2-1). It stays with the caller's thread, so
     * whoever runs the request clears it when the request ends, as the request filter does.
     *
     * @param floor the least data class of the call, the higher of the application's default and the class the caller
     *     declared; the input check raises it to the class it finds, such as personal for a telephone number (M3-4-2),
     *     and {@link Messages#ask} to the conversation's watermark (M3-3)
     * @throws IllegalArgumentException for text that {@link Messages#ask} refuses
     */
    default Start ask(Owner caller, String conversationId, String text, DataClass floor) {
        return ask(caller, conversationId, text, List.of(), floor, Ids.next("msg"));
    }

    /**
     * As {@link #ask(Owner, String, String, DataClass)}, with the ID the answer gets, so that a request that comes twice
     * is answered once (point 81): when the conversation has this answer already, whichever instance started it, nothing
     * is stored or generated again.
     *
     * @param groups the host's groups that the end user is in now, whose assistants they may use, and whose documents the
     *     answer may draw on too (ADR-0007, rule 3). They are for this question alone, and no good to one whom the host has
     *     not checked
     * @return {@link Start.AlreadyAsked} too, when the answer is there
     */
    Start ask(Owner caller, String conversationId, String text, List<String> groups, DataClass floor, String answerId);

    /**
     * Asks for an answer to be cancelled (blueprint 6.4): the request is kept with the answer, as
     * {@link Messages#requestCancel} keeps it. When this instance writes the answer, its model is told to stop at once;
     * an instance that writes it elsewhere learns at its next write. The writer then ends the answer with
     * message.cancelled, which carries what its log holds and the usage the model reports.
     *
     * @return what became of the request: recorded, or the answer had ended already, or it is not found
     */
    CancelRequest cancel(Owner caller, String conversationId, String messageId);

    /** What became of an ask. */
    sealed interface Start {

        /**
         * The answer is under way.
         *
         * @param asked the question and its answer, as they were stored
         * @param ended completes once the answer's ending is written, or once its writer has given up writing it
         */
        record Started(Asked asked, CompletionStage<Void> ended) implements Start {
        }

        /**
         * This instance has no place for another answer of the tenant: it already generates as many as it may, or the tenant
         * would have more of them under way than places stay free (point 119), or the instance is stopping. Nothing was stored.
         */
        record Busy() implements Start {
        }

        /** No conversation has this ID in the caller's application. Nothing was stored. */
        record NotFound() implements Start {
        }

        /**
         * The conversation's assistant is gone, or is not for its end user now ({@link Assistants#open}). Nothing was stored.
         *
         * @param externalId the host's ID of the assistant
         */
        record NoAssistant(String externalId) implements Start {
        }

        /** The answer of this ID is there already, so it is to be followed or read. Nothing was stored. */
        record AlreadyAsked() implements Start {
        }

        /**
         * No model of the task takes the call's data class, so the call fails and goes to no model of a lower class
         * (blueprint 7.3). Nothing was stored, and the conversation's watermark stayed as it was.
         *
         * @param dataClass the class of the call, the higher of its floor and the conversation's watermark
         * @param ceiling the highest class the task's models take
         */
        record NoEligibleModel(DataClass dataClass, DataClass ceiling) implements Start {
        }

        /**
         * The input check blocked what the end user said (M3-4-1), so it goes to no model. Nothing was stored, and the
         * conversation's watermark stayed as it was: what no model was sent neither joins the history nor raises the
         * watermark (blueprint 7.3).
         *
         * @param rule the rule that stopped it, a stable name such as {@code instruction_override}
         */
        record InputBlocked(String rule) implements Start {
        }

        /**
         * The tenant has spent its monthly budget (M3-6-2), or the application its monthly limit for its own keys (point
         * 53-6-1), so no model is called for it. Nothing was stored, and the conversation's watermark stayed as it was.
         */
        record BudgetExceeded() implements Start {
        }

        /**
         * The tenant has as many answers under way on this instance as it may have at once (M3-6-3), so this one does not
         * start. Nothing was stored, and the conversation's watermark stayed as it was; a place comes free as soon as one
         * of the tenant's answers ends.
         */
        record TooManyCalls() implements Start {
        }
    }
}
