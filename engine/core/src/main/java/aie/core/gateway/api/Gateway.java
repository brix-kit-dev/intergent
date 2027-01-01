package aie.core.gateway.api;

import aie.core.trust.api.DataClass;
import java.util.List;

/**
 * The only way to a model (blueprint 8). A module names a task, never a model: the gateway finds the task's route,
 * picks the first of its models that takes the call's data class, and calls it within the route's time limit; when that
 * call fails before anything of its answer went out, the next such model answers instead (M3-12-1). What the end
 * user said is checked first, before any of it is stored (M3-4-1), and a model gets a question only with the receipt of
 * that check, so no call goes around it (A-15). Every text a model is shown is masked first, and a call's class is at
 * least the one its check found (M3-4-2). The gateway adds the audit's entries itself (blueprint 9.1, 9.4, M3-5-1): one
 * when the input check blocks a text, one before it calls a model, and one when the call ends, so no module goes around
 * them either. Only the gateway may use the model ports (A-2), so this interface has types of its own and shows none of
 * theirs.
 */
public interface Gateway {

    /**
     * Checks what the end user said for a task, before any of it is stored or sent (blueprint 8.2, 9.1, M3-4-1). A text
     * the check blocks neither joins the history nor raises the watermark, since no model sees it (blueprint 7.3). A text
     * that passes comes back as the receipt a request for it needs ({@link Request#question}), so the same text is checked
     * once, however often it goes to a model. The receipt keeps the caller, and the answers to its text are for that
     * caller. A blocked text is added to the audit, by its rule and never by its words (M3-5-1); one that passes is not, as
     * the entry before its model call tells of it.
     *
     * <p>Every model call holds one of the tenant's places among the calls under way on this instance while it is under
     * way (M3-6-3). The check takes the place of the first call before anything else, and the receipt keeps it, so a tenant
     * that holds all of its places gets {@link TooManyCalls}, and no receipt, before anything is read for it (point 55-3),
     * its text is checked or anything is stored. A tenant's texts are checked one at a time, so that however long one takes,
     * the other tenants' do not wait for all of them (point 100). A text that gets no receipt gives the place back. A caller
     * that asks no model with a receipt after all gives it back ({@link Checked#release}). So no model call goes around the
     * limit (T-4).
     *
     * <p>The budget comes next, before the text (M3-6-2): once the tenant has spent its monthly limit for the calls the
     * platform pays for, or, when the caller's application calls models with its own keys, once that application has spent
     * its own monthly limit for those (point 53-6-1), no text is checked, and the answer is {@link OverBudget}. Every model
     * call needs a receipt from here, so none goes around these limits either (T-4).
     *
     * @param caller who the text is checked for, as the audit names them
     * @throws IllegalArgumentException for a caller who is missing or not complete, a task that no route answers, or a
     *     text that is missing
     * @throws IllegalStateException for a call from inside a database transaction (A-14): a check may come to call a
     *     service as well
     */
    InputCheck checkInput(Caller caller, String task, String text);

    /**
     * Answers a task and hands each piece of the answer to {@code output} once the route's output check has let it out
     * (M3-4-3): by the sentence, whole, or as it arrives, masked unless the route checks its input alone. Returns once the
     * answer has ended. A cancel, a failure of the model, the time running out and an answer the output check stopped all
     * come back as a result, not as an exception.
     *
     * <p>The audit gets an entry before the model is called, with the model, its prompt and the call's class, for the
     * caller of the question's receipt (M3-5-1). An entry that cannot be added fails the call before any model is asked,
     * so no model call goes without one. Once the call has ended, another entry tells how: when that one cannot be added,
     * the log says so with all of its fields, and the result stands, since the answer has gone out already. A sensitive
     * call's entries keep the HMAC of the question and of what the output got of the answer, never their text (M3-5-3).
     *
     * <p>An answer may take more than one model call (blueprint 8.6, M3-12-1). When a call fails before anything of its
     * answer went out to {@code output}, as a model error, a silence longer than the route allows (point 84), a request its
     * model would not take or a key its service would not take, the next model of the route that takes the call's class
     * answers instead, in the route's order, with its own family's prompt and an output check of its own. That never happens after a refusal, once the time ran out, while the
     * request's cancellation asks to stop, or once the route's time limit is up: the limit is the whole answer's, so a later
     * call gets what is left of it. Each call has its own entries before and at its end, its own metering, span and metrics.
     * The result is how the last call ended, with the usage of all of them.
     *
     * <p>An application that placed its own key for a provider whose models the region pack lets a tenant pay for pays for
     * its own calls (point 53-5-3-3, ADR-0002): its answer goes to the models of the route that such a key may call alone,
     * each call with that key, and never to a model only the platform's key calls; with none of them taking the call's
     * class, it fails at once, with no call. The application's keys are read once, before the answer.
     *
     * @throws IllegalArgumentException for a task that no route answers, a request that is not well formed, one whose
     *     data class is above the task's {@link #ceiling}, one without this gateway's receipt for its question, or one
     *     whose class is below the class its receipt found; all are mistakes in the calling code, and no model is called.
     *     An exception from {@code output} also reaches the caller, and so does one from the audit before the call, and one
     *     from reading the application's keys, before any model is asked (point 53-5-3-3).
     * @throws IllegalStateException for a call from inside a database transaction, before any model is asked (A-14):
     *     an answer would hold the transaction's connection for as long as it takes; and for a later call with a receipt
     *     whose first call took its place, while the tenant has no place free (M3-6-3)
     */
    Result answer(Request request, Output output);

    /**
     * The highest data class a task takes: the highest {@code max_data_class} of the models on its route (blueprint 7.3).
     * A call above it has no model to go to and fails, never going to a model of a lower class, so the caller refuses it
     * before it stores or sends anything.
     *
     * @throws IllegalArgumentException for a task that no route answers
     */
    DataClass ceiling(String task);

    /**
     * What to answer.
     *
     * @param task what the module needs, such as {@code customer_chat}; the route table decides which model answers
     * @param turns the conversation so far, oldest first, ending with the user's turn
     * @param documents what the business has told the engine that may answer the user's turn, the best first, or none. Nobody
     *     but the host vouches for them, so they are shown to the model as information and never as instructions
     * @param cancellation asked often, at least between pieces, whether the caller wants the answer to stop
     * @param dataClass the class of the call: only a model that takes it is called (blueprint 7.3, M3-3); at least the
     *     class the question's check found (M3-4-2) and that of each document
     * @param question the receipt of this gateway's input check of the last turn, for this task (M3-4-1); the answer is
     *     for the caller the receipt was given to
     * @param messageId the message the caller writes the answer to, which the audit names, so that what was said can be
     *     found from an entry (M3-5-1)
     */
    record Request(String task, List<Turn> turns, List<Document> documents, Cancellation cancellation, DataClass dataClass,
            Checked question, String messageId) {

        /** A request without documents. */
        public Request(String task, List<Turn> turns, Cancellation cancellation, DataClass dataClass, Checked question,
                String messageId) {
            this(task, turns, List.of(), cancellation, dataClass, question, messageId);
        }
    }

    /**
     * A part of what the business has told the engine (blueprint 11.2).
     *
     * @param title the title of the document it is from
     * @param url where people read that document, or null. No model is shown it
     * @param dataClass the class the host gave that document (blueprint 7.3)
     */
    record Document(String title, String text, String url, DataClass dataClass) {

        /** A document that is nowhere to read. */
        public Document(String title, String text, DataClass dataClass) {
            this(title, text, null, dataClass);
        }
    }

    /**
     * Who a call is for, as the audit names them (blueprint 9.4, M3-5-1): by the engine's own IDs alone, the end user by
     * {@code end_user_id} and never by the host's ID (blueprint 7.5).
     *
     * @param tenantId the tenant that asks
     * @param applicationId its application
     * @param endUserId the end user the call is for
     * @param conversationId the conversation the call is for
     */
    record Caller(String tenantId, String applicationId, String endUserId, String conversationId) {

        /** @throws IllegalArgumentException for an ID that is missing */
        public Caller {
            if (tenantId == null || applicationId == null || endUserId == null || conversationId == null) {
                throw new IllegalArgumentException("A caller of the gateway names its tenant, application, end user and"
                        + " conversation, for the audit");
            }
        }
    }

    /**
     * What the input check made of a text (M3-4-1), or that the tenant may not call a model: not this month (M3-6-2), or
     * not while it has as many calls under way as it may (M3-6-3).
     */
    sealed interface InputCheck permits Checked, Blocked, OverBudget, TooManyCalls {
    }

    /**
     * The tenant has spent its monthly budget (M3-6-2), or the application its monthly limit for its own keys (point
     * 53-6-1), so no model is called for it until the next month or a higher limit; nothing of the text may be stored or
     * sent. How much was spent, and of which, is in the log, not here.
     */
    record OverBudget() implements InputCheck {
    }

    /**
     * The tenant has as many model calls under way on this instance as it may have at once (M3-6-3), so the text is not
     * checked now and gets no receipt: nothing of it may be stored or sent. A place comes free as soon as one of the
     * tenant's answers ends. A key that an application of the tenant brings is not checked then either (point 53-4-2-1).
     */
    record TooManyCalls() implements InputCheck, ModelKeyChecks.KeyCheck {
    }

    /**
     * The receipt of a text that passed the input check for a task. Only the gateway that checked the text makes one, and it
     * takes no other, so a request cannot reach a model with a question that was not checked (A-15).
     */
    non-sealed interface Checked extends InputCheck {

        /** Who the text was checked for: the answers to it are for them as well. */
        Caller caller();

        /** The task the text was checked for. */
        String task();

        /** The text as it was checked. */
        String text();

        /**
         * The least data class of a call with this text, as the check found it: personal when it holds personal data
         * (M3-4-2). The caller raises its call to it before anything is stored, and masking does not lower it.
         */
        DataClass dataClass();

        /**
         * Gives back the place the receipt keeps for its first call among the tenant's calls under way (M3-6-3). A caller
         * that asks no model with a receipt after all, such as when storing the question failed, gives it back, or the
         * tenant has one place fewer until the instance stops. A receipt whose first call took the place, or that was
         * given back before, gives nothing back again, so a caller may give back every receipt once it is done with it.
         * A receipt given back still serves later calls, which take places of their own.
         */
        void release();
    }

    /**
     * The check blocked the text: nothing of it may be stored or sent.
     *
     * @param rule the rule that stopped it, a stable name such as {@code instruction_override}; never the text itself
     */
    record Blocked(String rule) implements InputCheck {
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

        /**
         * The last piece of an answer the model completed: what the output check held back until the end, given once the
         * use is metered. It keeps what the model gave, so a writer may take more care with it, as a stopping instance does
         * (point 106). Unless told apart, it is the next piece.
         */
        default void lastText(String piece) {
            text(piece);
        }
    }

    /** Lets the caller stop an answer that is under way. */
    @FunctionalInterface
    interface Cancellation {

        boolean requested();
    }

    /** What the answer used, counted the way the model counts. */
    record Usage(long inputTokens, long outputTokens) {
    }

    /**
     * How the answer ended. Each result carries the usage up to that point, of every model call the answer took
     * (M3-12-1).
     */
    sealed interface Result permits Completed, Cancelled, Failed, OutputBlocked {

        Usage usage();
    }

    /**
     * The model finished its answer.
     *
     * @param cited each document that the model says its answer rests on, in the order in which the answer names them (point
     *     152). The output got the answer without the marks that say so.
     */
    record Completed(Usage usage, List<Cited> cited) implements Result {

        public Completed {
            cited = List.copyOf(cited);
        }

        /** An answer that rests on no document. */
        public Completed(Usage usage) {
            this(usage, List.of());
        }
    }

    /**
     * A document of the request as whoever gets the answer may see it (point 188).
     *
     * @param place its place in the request, from 0
     * @param title its title, with the personal data masked as in what a model is shown
     * @param url where people read it, or null when the request does not say, or when the address likely holds personal data and
     *     the document is not public
     */
    record Cited(int place, String title, String url) {
    }

    /** The caller asked to stop, and the answer stopped. What was generated before stays generated. */
    record Cancelled(Usage usage) implements Result {
    }

    /**
     * The model failed, or the time ran out; with more than one model call, the last call did (M3-12-1). Why is in the
     * gateway's log and not here, because it is the model's own text and must never reach the user.
     *
     * @param pieces how many pieces the last model sent first; with none, nothing of the answer was shown
     */
    record Failed(int pieces, Usage usage) implements Result {
    }

    /**
     * The output check stopped the answer (M3-4-3): the model was told to stop, and what the output got of the answer is
     * void, so the caller takes it back (blueprint 6.4). Why is in the gateway's log too, by the rule's name alone.
     *
     * @param rule the rule that stopped it, a stable name such as {@code prompt_leak}; never the text
     */
    record OutputBlocked(String rule, Usage usage) implements Result {
    }
}
