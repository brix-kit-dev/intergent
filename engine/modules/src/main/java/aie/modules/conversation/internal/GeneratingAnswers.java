package aie.modules.conversation.internal;

import aie.core.DatabaseBusy;
import aie.core.LogContext;
import aie.core.Shares;
import aie.core.gateway.api.Gateway;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.trust.api.DataClass;
import aie.modules.conversation.api.Answers;
import aie.modules.conversation.api.Assistants;
import aie.modules.conversation.api.Conversations;
import aie.modules.conversation.api.Conversations.Conversation;
import aie.modules.conversation.api.Messages;
import aie.modules.conversation.api.Messages.Ask;
import aie.modules.conversation.api.Messages.Asked;
import aie.modules.conversation.api.Messages.CancelRequest;
import aie.modules.conversation.api.Messages.Citation;
import aie.modules.conversation.api.Messages.ErrorCode;
import aie.modules.conversation.api.Messages.Renewal;
import aie.modules.conversation.api.Messages.Role;
import aie.modules.conversation.api.Messages.Usage;
import aie.modules.conversation.api.Messages.Written;
import aie.modules.knowledge.api.Retrieval;
import aie.modules.knowledge.api.Retrieval.Passage;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * {@link Answers} with a virtual thread for each answer. An ask takes one of its tenant's places before its text is
 * checked, and one of the instance's slots before it stores anything, so a full instance stores nothing, and what one
 * tenant sends to be checked takes no slot from the others (point 100). The answer's thread reads its history, asks the
 * gateway outside any transaction (A-14), and writes each piece as a delta, then the ending, each write a short
 * transaction of its own. While it writes, the instance renews the answer's lease every 5 seconds, so that a reader ends
 * the answer only once its writer has gone (blueprint 6.4). Each renewal has a thread of its own too, so one that waits
 * holds up no other (point 83). The answer's thread and its renewals log with the request ID and trace ID of the request
 * that asked, and with the call's class; the stopping looks after every answer at once, so its line names none.
 *
 * <p>How an answer ends:
 * <ul>
 *   <li>The model completed: message.completed with its usage.
 *   <li>The output check stopped the answer: message.blocked with output_blocked and the model's usage, and what was
 *       sent of the answer is void (M3-4-3).
 *   <li>The model failed or ran out of time: error with model_failed.
 *   <li>The writer itself went wrong, for instance a write did not go through, or the instance stopped it while
 *       stopping: the model is stopped, then error with stream_interrupted is written. When even that cannot be
 *       written, the answer stays in progress until a reader ends it once the writer's lease has run out (M2-11). A write
 *       that did not go through is not thrown into the model's call, which ends as one that is stopped does: only so does
 *       the gateway learn what the model used by then, and meter it (point 82).
 *   <li>Someone asked to cancel it: on this instance the model is told to stop at once, and an instance that writes it
 *       elsewhere learns at its next write. Then message.cancelled is written, with what the log holds and the usage the
 *       model reports, which counts the pieces the log refused too. A request that came after the model ended still
 *       wins, because the database takes no other ending then; so does one that came while the instance stopped. When
 *       the model's call itself went wrong, its usage went with the failure, so nothing is written, and a reader ends the
 *       answer once the writer's lease has run out (M2-11).
 *   <li>Someone else ended the answer first: the model is stopped, and nothing more is written.
 * </ul>
 */
public final class GeneratingAnswers implements Answers, AutoCloseable {

    /** How long {@link #close} lets the answers under way finish before it stops them. */
    public static final Duration DRAIN = Duration.ofSeconds(10);
    /**
     * How long the answers that {@link #close} stopped have to be metered and to write their ending. Answers whose writes
     * hang on a locked table take their turns for a connection one after another once stopped: 64 of them on 10 connections,
     * each read by four streams, were all metered after about 4 seconds, so 5 would be too few on a slower machine (points
     * 106 and 112).
     */
    static final Duration STOPPING = Duration.ofSeconds(10);
    /**
     * How often the lease of each answer under way is renewed (M2 decision 3). The lease is far longer, so a renewal that
     * comes late, or fails once, costs nothing.
     */
    public static final Duration RENEWAL = Duration.ofSeconds(5);
    /**
     * How long an answer may be under way: well past the time a route gives one, 2 minutes. A writer still there then has
     * hung, so its lease is renewed no more, for a reader to end the answer, and its thread is interrupted, so that it gives
     * its places back (point 83).
     */
    static final Duration LONGEST = Duration.ofMinutes(5);
    /**
     * How many renewals wait for the database at once: as many as an api has connections, which they take in turn with
     * everything else (point 82). With fewer, a slow database would not see the 64 of a full instance within a lease. One
     * whose answer is locked holds a connection for a moment at a time only, so all of them together leave most of these.
     */
    private static final int RENEWING = 10;
    /**
     * How long an answer's last renewal may take before the next one starts all the same. One that waits for a lock is over
     * sooner; one that takes longer waits on a connection that went silent, and the next gets another.
     */
    private static final Duration RENEWAL_LOST = Duration.ofSeconds(10);

    /** How many passages of the documents a model is shown with a question, the best ones (V-5). */
    static final int PASSAGES = 10;

    private static final String WENT_WRONG = "Answer {} went wrong before its end, so it ends as interrupted";

    private static final Logger LOG = LoggerFactory.getLogger(GeneratingAnswers.class);

    private final Messages messages;
    private final Conversations conversations;
    private final Assistants assistants;
    private final Retrieval retrieval;
    private final Gateway gateway;
    private final int maxRunning;
    private final Duration drain;
    private final Duration longest;
    /** The places for answers under way, all of which {@link #close} takes. {@link #shares} says who gets one. */
    private final Semaphore slots;
    /** The same places by the tenant: none has more than stay free, but for its first (point 119). */
    private final Shares shares;
    private final Semaphore renewing = new Semaphore(RENEWING, true);
    /** The answers under way, by their message ID. */
    private final Map<String, Answer> running = new ConcurrentHashMap<>();
    private final ExecutorService threads;
    private final ExecutorService renewals = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("lease-", 0).factory());
    /** Starts the renewals, round after round, and waits for none of them. */
    private final ScheduledExecutorService rounds =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("leases").factory());
    private final AtomicBoolean closing = new AtomicBoolean();
    /** Set once {@link #close} stops the answers under way, so that one that starts even later stops too. */
    private volatile boolean stopping;

    /**
     * @param messages where the questions and the answers are written
     * @param conversations where an ask finds its conversation's end user first, whom the gateway's audit names
     * @param assistants where an ask finds what the conversation's assistant answers from
     * @param retrieval where an ask finds what the business has said on its question
     * @param gateway the only way to a model
     */
    public GeneratingAnswers(Messages messages, Conversations conversations, Assistants assistants, Retrieval retrieval,
            Gateway gateway) {
        this(messages, conversations, assistants, retrieval, gateway, MAX_RUNNING, DRAIN);
    }

    /** With another limit and drain, so that a test needs neither 64 answers nor 10 seconds. */
    public GeneratingAnswers(Messages messages, Conversations conversations, Assistants assistants, Retrieval retrieval,
            Gateway gateway, int maxRunning, Duration drain) {
        this(messages, conversations, assistants, retrieval, gateway, maxRunning, drain, RENEWAL);
    }

    /** With another renewal too, so that a test need not wait 5 seconds for one. It must be far inside the lease. */
    public GeneratingAnswers(Messages messages, Conversations conversations, Assistants assistants, Retrieval retrieval,
            Gateway gateway, int maxRunning, Duration drain, Duration renewal) {
        this(messages, conversations, assistants, retrieval, gateway, maxRunning, drain, renewal, LONGEST);
    }

    /** With another time that an answer may be under way too, so that a test need not wait 5 minutes for one that hangs. */
    public GeneratingAnswers(Messages messages, Conversations conversations, Assistants assistants, Retrieval retrieval,
            Gateway gateway, int maxRunning, Duration drain, Duration renewal, Duration longest) {
        this(messages, conversations, assistants, retrieval, gateway, maxRunning, drain, renewal, longest,
                Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("answer-", 0).factory()));
    }

    /** With other threads for the answers too, so that a test can have one that does not start. */
    public GeneratingAnswers(Messages messages, Conversations conversations, Assistants assistants, Retrieval retrieval,
            Gateway gateway, int maxRunning, Duration drain, Duration renewal, Duration longest, ExecutorService threads) {
        if (maxRunning < 1) {
            throw new IllegalArgumentException("At least one answer must be able to run, not " + maxRunning);
        }
        if (drain == null || drain.isNegative()) {
            throw new IllegalArgumentException("The drain is a time of 0 or more, not " + drain);
        }
        if (renewal == null || renewal.isNegative() || renewal.isZero() || renewal.compareTo(Messages.LEASE.dividedBy(2)) > 0) {
            throw new IllegalArgumentException("A renewal comes in less than half the lease, not every " + renewal);
        }
        this.messages = Objects.requireNonNull(messages, "Answers are written through Messages");
        this.conversations = Objects.requireNonNull(conversations, "An ask finds its conversation through Conversations");
        this.assistants = Objects.requireNonNull(assistants, "An assistant says what its answers rest on");
        this.retrieval = Objects.requireNonNull(retrieval, "Answers rest on what the documents say");
        this.gateway = Objects.requireNonNull(gateway, "Answers come from the gateway");
        this.maxRunning = maxRunning;
        this.drain = drain;
        this.longest = longest;
        this.threads = threads;
        this.slots = new Semaphore(maxRunning);
        this.shares = new Shares(maxRunning, maxRunning, 1);
        rounds.scheduleWithFixedDelay(this::renewAll, renewal.toNanos(), renewal.toNanos(), TimeUnit.NANOSECONDS);
    }

    /**
     * The conversation is looked up first, so that the gateway knows the end user it checks for and its audit can name
     * them (M3-5-1); a conversation out of reach is NotFound, and its text is not checked. The gateway checks the monthly
     * limit of whoever pays, the tenant's budget or the application's own for its keys (point 53-6-1), and what the
     * end user said before anything is stored, outside any transaction, so a question over that limit stores nothing
     * (M3-6-2), and its receipt goes with the answer, so the text is checked once
     * (M3-4-1). The receipt holds one of the tenant's places among the calls under way on this instance, taken before the
     * check, so a tenant without a free place stores nothing either (M3-6-3). The instance's slot comes last, so that a text
     * takes none while it is checked, however long that is (point 100); an instance that has none free for the tenant says
     * so before it reads anything, though. Both go back here unless
     * the answer's thread has started, whatever came of the ask, an error included (point 83); that thread gives them back
     * when the answer ends. Should the thread not start, as after {@link #close} has given up waiting, the answer stays in
     * progress until a reader ends it; if it runs after all, as it may once a machine that had no thread left has one, it
     * does nothing (point 119). An answer that starts while the instance stops is told to stop at once. The class the check
     * found raises the floor, such as personal for a telephone number (M3-4-2).
     *
     * <p>What the documents say on the question is searched for next, once the slot is there, as a search asks a model too
     * (point 151). Each passage raises the floor to its own class, before anything is stored (blueprint 7.3). A search that
     * cannot be made, as while the database is busy, fails the ask, which has stored nothing: an answer that knew nothing
     * of the documents would say so of what they do tell. The storage measures the call's class
     * against the gateway's ceiling for the task while it holds the conversation's turn, so a call no model takes stores
     * nothing.
     *
     * <p>The asking thread's log context holds the class as far as it is known (M3-7-2-1): the floor at once, the class
     * the check found once checked, and the call's class once the storage has measured it, so a line of the request
     * tells how it is to be handled even when the request fails on the way. The answer's thread gets that context.
     */
    @Override
    public Start ask(Owner caller, String conversationId, String text, List<String> groups, DataClass floor, String answerId) {
        MDC.put(LogContext.DATA_CLASS, floor.wireName());
        // A full instance says so before it reads anything. It is asked again once the text is checked, as it may fill up.
        if (closing.get() || !shares.mayTake(caller.tenantId(), 1)) {
            return new Start.Busy();
        }
        Gateway.Checked question = null;
        boolean slot = false;
        boolean started = false;
        try {
            Optional<Conversation> conversation = conversations.find(caller, conversationId);
            if (conversation.isEmpty()) {
                return new Start.NotFound();
            }
            Optional<Assistants.Settings> assistant = assistants.open(
                    caller, conversation.get().assistant(), conversation.get().endUserId(), groups);
            if (assistant.isEmpty()) {
                return new Start.NoAssistant(conversation.get().assistant());
            }
            Gateway.Caller asking = new Gateway.Caller(
                    caller.tenantId(), caller.applicationId(), conversation.get().endUserId(), conversationId);
            switch (gateway.checkInput(asking, TASK, text)) {
                case Gateway.Checked checked -> question = checked;
                case Gateway.Blocked blocked -> {
                    return new Start.InputBlocked(blocked.rule());
                }
                case Gateway.OverBudget spent -> {
                    return new Start.BudgetExceeded();
                }
                case Gateway.TooManyCalls many -> {
                    return new Start.TooManyCalls();
                }
            }
            slot = takeSlot(caller.tenantId());
            if (!slot) {
                return new Start.Busy();
            }
            DataClass ceiling = gateway.ceiling(TASK);
            DataClass least = higher(question.dataClass(), floor);
            List<Passage> passages = passages(caller, conversation.get(), assistant.get(), groups, question,
                    higher(least, conversation.get().watermark()), ceiling);
            for (Passage passage : passages) {
                least = higher(least, passage.dataClass());
            }
            MDC.put(LogContext.DATA_CLASS, least.wireName());
            Asked asked;
            switch (messages.ask(caller, conversationId, text, least, ceiling, answerId)) {
                case Asked stored -> asked = stored;
                case Ask.AlreadyAsked before -> {
                    return new Start.AlreadyAsked();
                }
                case Ask.NotFound missing -> {
                    return new Start.NotFound();
                }
                case Ask.AboveCeiling above -> {
                    MDC.put(LogContext.DATA_CLASS, above.dataClass().wireName());
                    return new Start.NoEligibleModel(above.dataClass(), ceiling);
                }
            }
            MDC.put(LogContext.DATA_CLASS, asked.dataClass().wireName());
            Answer answer = new Answer(caller, conversationId, asked, question, passages, MDC.getCopyOfContextMap());
            Start start = new Start.Started(asked, answer.ended.minimalCompletionStage());
            running.put(answer.id(), answer);
            if (stopping) {
                answer.stop();
            }
            try {
                threads.execute(() -> generate(answer));
                started = true;
            } finally {
                // A thread that could not be started may run all the same, so whoever is first gives back what the answer holds.
                started = started || !answer.begun.compareAndSet(false, true);
                if (!started) {
                    running.remove(answer.id());
                }
            }
            return start;
        } finally {
            if (!started) {
                if (question != null) {
                    question.release();
                }
                if (slot) {
                    giveBackSlot(caller.tenantId());
                }
            }
        }
    }

    /**
     * What the documents say on the question that the conversation's end user may see, in these groups, and that the assistant
     * answers from. None for a call that no model takes, as its question may go to the model of the search no more than to one
     * that answers, nor for a question of spaces alone, which there is nothing to search by.
     */
    private List<Passage> passages(Owner caller, Conversation conversation, Assistants.Settings assistant, List<String> groups,
            Gateway.Checked question, DataClass dataClass, DataClass ceiling) {
        if (dataClass.compareTo(ceiling) > 0 || question.text().isBlank()) {
            return List.of();
        }
        Optional<Messages.Said> before = messages.lastSaid(caller, conversation.conversationId());
        DataClass whole = before.map(said -> higher(said.dataClass(), dataClass)).orElse(dataClass);
        return whole.compareTo(ceiling) > 0 ? List.of()
                : retrieval.find(caller, assistant.knowledgeBases(), conversation.endUserId(), groups, assistant.filter(), question,
                        before.map(Messages.Said::text).orElse(""), whole, PASSAGES);
    }

    private static DataClass higher(DataClass one, DataClass other) {
        return one.compareTo(other) > 0 ? one : other;
    }

    /** Takes one of the instance's slots, unless the tenant may have no more of them now or a closed instance keeps them all. */
    private boolean takeSlot(String tenantId) {
        return shares.take(tenantId, 1) && slots.tryAcquire();
    }

    private void giveBackSlot(String tenantId) {
        slots.release();
        shares.giveBack(tenantId, 1);
    }

    /**
     * On the answer's own thread, with the log context the asking thread had (point 38): the request ID and the trace ID
     * of the request that asked, and the call's class (M3-7-2-1), are in every line the writer and the gateway log for the
     * answer, as they are in the request's own lines. Whatever happens, the slot goes back and the waiters learn that the
     * answer is over. The gateway gives the receipt's place back when its call ends; one that never got as far gives it
     * back here (M3-6-3).
     */
    private void generate(Answer answer) {
        if (!answer.begun.compareAndSet(false, true)) {
            return;
        }
        try {
            answer.writer = Thread.currentThread();
            answer.logAs();
            Gateway.Result result = gateway.answer(new Gateway.Request(TASK, turns(answer), documents(answer), answer::stopRequested,
                    answer.asked.dataClass(), answer.question, answer.id()), answer);
            if (answer.unwritten != null) {
                LOG.error(WENT_WRONG, answer.id(), answer.unwritten);
                answer.interrupt(result);
            } else if (!answer.endedElsewhere) {
                answer.end(result);
            }
        } catch (RuntimeException | Error e) {
            LOG.error(WENT_WRONG, answer.id(), e);
            answer.interrupt(null);
        } finally {
            running.remove(answer.id());
            answer.question.release();
            giveBackSlot(answer.caller.tenantId());
            answer.ended.complete(null);
            MDC.clear();
        }
    }

    /**
     * The request goes to the database first, so every instance learns of it. Only a request that was kept stops the
     * model here: one for an answer that had ended changes nothing.
     */
    @Override
    public CancelRequest cancel(Owner caller, String conversationId, String messageId) {
        CancelRequest request = messages.requestCancel(caller, conversationId, messageId);
        if (request instanceof CancelRequest.Recorded) {
            Answer local = running.get(messageId);
            if (local != null) {
                local.cancel();
            }
        }
        return request;
    }

    /**
     * Starts to renew the lease of every answer under way, each on a thread of its own, and waits for none: a renewal that
     * waits, for its answer's lock or for the database, holds up no other (point 83). An answer whose last renewal still
     * waits gets no second one, unless that one is lost. One that has been under way for longer than any may has hung: it is
     * renewed no more, and its thread is interrupted. Nothing thrown leaves this round, not even what logging it throws,
     * since the scheduler would start no other after it.
     */
    private void renewAll() {
        try {
            for (Answer answer : running.values()) {
                if (answer.age().compareTo(longest) > 0) {
                    answer.interruptWriter();
                } else if (answer.mayRenew()) {
                    startRenewal(answer);
                }
            }
        } catch (RuntimeException | Error e) {
            quietly(() -> LOG.warn("A round of renewals broke off, so the next one tries again", e));
        }
    }

    private void startRenewal(Answer answer) {
        try {
            renewals.execute(() -> renew(answer));
        } catch (RuntimeException | Error e) {
            answer.renewed();
            quietly(() -> notRenewed(answer, e));
        }
    }

    /**
     * Renews the lease of an answer. A renewal that learns of a request to cancel stops the model, so that one which
     * writes nothing for a while still stops within a renewal; one that finds the answer ended, as a reader ends it once a
     * lease ran out, stops the model and writes nothing more. A failure or an error costs only this round for this answer,
     * since the lease is far longer: the next round tries again.
     */
    private void renew(Answer answer) {
        boolean permitted = false;
        try {
            answer.logAs();
            renewing.acquire();
            permitted = true;
            switch (messages.renew(answer.caller, answer.conversationId, answer.id())) {
                case Renewal.Renewed renewed when renewed.cancelRequested() -> answer.cancel();
                case Renewal.Renewed renewed -> {
                }
                default -> answer.learnEndedElsewhere();
            }
        } catch (InterruptedException stopped) {
            // The instance has stopped, and renews no more.
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error e) {
            // A renewal that the stopping instance broke off in the middle failed of that, and is no failure to tell of.
            if (!closing.get() || !Thread.currentThread().isInterrupted()) {
                notRenewed(answer, e);
            }
        } finally {
            if (permitted) {
                renewing.release();
            }
            answer.renewed();
            MDC.clear();
        }
    }

    /** While the database is busy every answer's renewals fail, so each leaves one line that says why (point 82). */
    private static void notRenewed(Answer answer, Throwable why) {
        String line = "The lease of answer {} could not be renewed this time, so the next renewal tries again";
        if (DatabaseBusy.causes(why)) {
            LOG.warn(line + ": {}", answer.id(), why.getMessage());
        } else {
            LOG.warn(line, answer.id(), why);
        }
    }

    /** Runs what only tells of a failure, and lets nothing it throws in turn take the failure's place. */
    private static void quietly(Runnable telling) {
        try {
            telling.run();
        } catch (RuntimeException | Error untold) {
            // With no memory left even for a line of the log, the next round is what matters.
        }
    }

    /** What the model is shown of the documents: what the search found on the question. */
    private static List<Gateway.Document> documents(Answer answer) {
        return answer.passages.stream().map(passage -> new Gateway.Document(passage.title(), passage.text(), passage.url(),
                passage.dataClass())).toList();
    }

    /** What the model is shown: the history before the answer, which ends with its question. */
    private List<Gateway.Turn> turns(Answer answer) {
        return messages.historyFor(answer.caller, answer.conversationId, answer.id()).stream()
                .map(message -> new Gateway.Turn(
                        message.role() == Role.USER ? Gateway.Role.USER : Gateway.Role.ASSISTANT, message.text()))
                .toList();
    }

    /**
     * Takes no more asks, lets the answers under way finish for as long as the drain, then stops the rest, which end as
     * interrupted, and waits a little for them to write that. Their leases are renewed until then, and no more after.
     * Calling it again does nothing.
     */
    @Override
    public void close() {
        close(() -> { });
    }

    /**
     * Closes as {@link #close()} does, and runs this as it stops the answers left after the drain. The application tells
     * the database there to wait no longer than it must (point 106): answers whose writes hang on a lock then end after the
     * try at hand, so their models are stopped and what they used is metered before the instance goes. Before, each write
     * went on trying for 25 seconds, the instance went first, and what the models used was neither metered nor logged.
     */
    public void close(Runnable stoppingAnswers) {
        Objects.requireNonNull(stoppingAnswers, "Say what stopping the answers also does, if only nothing");
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        try {
            if (!slots.tryAcquire(maxRunning, drain.toNanos(), TimeUnit.NANOSECONDS)) {
                stopping = true;
                running.values().forEach(Answer::stop);
                stoppingAnswers.run();
                if (!slots.tryAcquire(maxRunning, STOPPING.toNanos(), TimeUnit.NANOSECONDS)) {
                    LOG.warn("{} answer(s) did not end in time, so they stay in progress until a reader ends them",
                            running.size());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            threads.shutdown();
            rounds.shutdownNow();
            renewals.shutdownNow();
        }
    }

    /** One answer under way, and what its writer knows of it; the gateway hands it the answer's text. */
    private final class Answer implements Gateway.Output {

        private final Owner caller;
        private final String conversationId;
        private final Asked asked;
        /** The gateway's receipt for the question, which the answer's request carries. */
        private final Gateway.Checked question;
        /** What the documents say on the question, the best first. */
        private final List<Passage> passages;
        /** The log context of the thread that asked, or null when it had none. */
        private final Map<String, String> logContext;
        private final CompletableFuture<Void> ended = new CompletableFuture<>();
        private final long startedAt = System.nanoTime();
        /** When its last renewal started, by {@link System#nanoTime}, while that one is under way; empty when none is. */
        private final AtomicReference<Long> renewalStarted = new AtomicReference<>();
        /** Set by the answer's thread as it begins, or by an ask that could not start it: only the first goes on. */
        private final AtomicBoolean begun = new AtomicBoolean();
        /** The answer's own thread, once it runs. */
        private volatile Thread writer;
        /** Set while the instance stops, so that the model stops at its next look. */
        private volatile boolean stopped;
        /** Set once a write learned that the answer had ended already. */
        private volatile boolean endedElsewhere;
        /** Set once someone asked to cancel the answer, here or on another instance, so that the model stops too. */
        private volatile boolean cancelRequested;
        /**
         * Why a piece could not be written, once one could not. The model is stopped for it, and reads on what has come of
         * its answer, which its provider went on writing and charging for while a write hung, so that its end says what it
         * used (point 106).
         */
        private volatile RuntimeException unwritten;

        Answer(Owner caller, String conversationId, Asked asked, Gateway.Checked question, List<Passage> passages,
                Map<String, String> logContext) {
            this.caller = caller;
            this.conversationId = conversationId;
            this.asked = asked;
            this.question = question;
            this.passages = passages;
            this.logContext = logContext;
        }

        /** Gives the current thread, one of the answer's own, the log context of the request that asked. */
        void logAs() {
            if (logContext != null) {
                MDC.setContextMap(logContext);
            }
        }

        Duration age() {
            return Duration.ofNanos(System.nanoTime() - startedAt);
        }

        /** Whether a renewal may start now, which then is under way until {@link #renewed}. */
        boolean mayRenew() {
            Long last = renewalStarted.get();
            long now = System.nanoTime();
            return (last == null || now - last > RENEWAL_LOST.toNanos()) && renewalStarted.compareAndSet(last, now);
        }

        void renewed() {
            renewalStarted.set(null);
        }

        /** Its writer has hung: whatever it waits for ends, so that it ends the answer if it can and gives its places back. */
        void interruptWriter() {
            stop();
            Thread hung = writer;
            LOG.error("Answer {} has been under way for {} and should have ended long ago, so its writer is interrupted and its"
                    + " lease renewed no more", id(), age());
            if (hung != null) {
                hung.interrupt();
            }
        }

        String id() {
            return asked.answer().messageId();
        }

        boolean stopRequested() {
            return stopped || endedElsewhere || cancelRequested || unwritten != null;
        }

        void stop() {
            stopped = true;
        }

        void cancel() {
            cancelRequested = true;
        }

        void learnEndedElsewhere() {
            endedElsewhere = true;
        }

        @Override
        public void text(String piece) {
            write(piece, false);
        }

        /** The last piece of an answer the model completed keeps what the model gave, as the ending does (point 106). */
        @Override
        public void lastText(String piece) {
            write(piece, true);
        }

        /**
         * The next piece, as a delta. An empty piece adds nothing, and the database takes no empty delta. A delta refused
         * for a cancel request tells this writer of the request. After one that could not be written, the answer has a gap,
         * so no other follows.
         */
        private void write(String piece, boolean last) {
            if (piece.isEmpty() || endedElsewhere || unwritten != null) {
                return;
            }
            try {
                switch (last ? messages.addLastDelta(caller, conversationId, id(), piece)
                        : messages.addDelta(caller, conversationId, id(), piece)) {
                    case Written.Added added -> {
                    }
                    case Written.CancelRequested refused -> cancelRequested = true;
                    default -> endedElsewhere = true;
                }
            } catch (RuntimeException failure) {
                unwritten = failure;
                // An interrupt that ended a hung write has done its work, and an interrupted thread meters nothing.
                Thread.interrupted();
            }
        }

        /**
         * The ending the model's result calls for. A model that completed keeps its answer whole, even while the instance
         * stops, and a blocked answer is void whatever stopped. Any other result of a stopped answer is the instance's
         * doing, not the model's. An answer someone asked to cancel ends as cancelled, whatever the model did, with the
         * usage it reports; so does one whose request only shows when its ending is refused.
         */
        void end(Gateway.Result result) {
            Usage usage = usage(result.usage());
            Written ending = cancelRequested ? new Written.CancelRequested() : switch (result) {
                case Gateway.Completed done -> messages.complete(caller, conversationId, id(), usage, citations(done.cited()));
                case Gateway.OutputBlocked blocked -> messages.block(caller, conversationId, id(), usage);
                case Gateway.Failed failed when !stopped -> messages.fail(caller, conversationId, id(), ErrorCode.MODEL_FAILED);
                default -> messages.fail(caller, conversationId, id(), ErrorCode.STREAM_INTERRUPTED);
            };
            if (ending instanceof Written.CancelRequested) {
                messages.cancel(caller, conversationId, id(), usage);
            }
        }

        /**
         * The writer went wrong: the model stops if it still runs, and the answer ends as interrupted if it can. What the
         * output check stopped is void all the same. An answer to be cancelled takes no such ending: it ends as cancelled
         * with what its model used, or, when that went with the failure, is left to a reader.
         *
         * @param result how the model's call ended, or null when the call itself went wrong
         */
        void interrupt(Gateway.Result result) {
            stopped = true;
            // An interrupt that ended a hung wait has done its work, and an interrupted thread reaches no database.
            Thread.interrupted();
            try {
                Written ending = result instanceof Gateway.OutputBlocked blocked
                        ? messages.block(caller, conversationId, id(), usage(blocked.usage()))
                        : messages.fail(caller, conversationId, id(), ErrorCode.STREAM_INTERRUPTED);
                if (!(ending instanceof Written.CancelRequested)) {
                    return;
                }
                if (result == null) {
                    LOG.error("Answer {} was to be cancelled, but its writer went wrong and lost the model's usage, so it stays"
                            + " in progress until a reader ends it", id());
                } else {
                    messages.cancel(caller, conversationId, id(), usage(result.usage()));
                }
            } catch (RuntimeException | Error e) {
                LOG.error("Answer {} could not be ended either, so it stays in progress until a reader ends it", id(), e);
            }
        }

        /** The documents that the answer rests on, each once, though several of its passages may bear it out. */
        private List<Citation> citations(List<Gateway.Cited> cited) {
            Map<List<String>, Citation> documents = new LinkedHashMap<>();
            for (Gateway.Cited source : cited) {
                Passage passage = passages.get(source.place());
                // The title and the address are the gateway's, as the passage's own may hold what this reader must not see.
                documents.putIfAbsent(List.of(passage.knowledgeBase(), passage.externalId()), new Citation(passage.knowledgeBase(),
                        passage.externalId(), source.title(), source.url()));
            }
            return List.copyOf(documents.values());
        }

        private static Usage usage(Gateway.Usage usage) {
            return new Usage(usage.inputTokens(), usage.outputTokens());
        }
    }
}
