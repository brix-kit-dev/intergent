package aie.http;

import aie.core.DatabaseBusy;
import aie.core.Ids;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.Applications;
import aie.core.tenancy.api.EndUsers;
import aie.core.tenancy.api.SessionGroups;
import aie.core.tenancy.api.SessionTokens;
import aie.core.trust.api.DataClass;
import aie.core.trust.api.TaskGate;
import aie.http.api.ConversationsApi;
import aie.http.api.StreamsApi;
import aie.http.api.model.Conversation;
import aie.http.api.model.CreateConversationRequest;
import aie.http.api.model.CreateMessageRequest;
import aie.http.api.model.Message;
import aie.http.api.model.MessageList;
import aie.http.api.model.Usage;
import aie.modules.conversation.api.Answers;
import aie.modules.conversation.api.Assistants;
import aie.modules.conversation.api.Conversations;
import aie.modules.conversation.api.EventSignals;
import aie.modules.conversation.api.Messages;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/**
 * The conversation operations of the contract, and the stream of an answer's events. The generated interfaces have no
 * defaults, so every operation has to be here: starting and reading a conversation, sending a message, with or without
 * streaming, reading one message or the history a page at a time, resuming an answer's stream and cancelling an answer.
 * A browser's session token reaches only its own end user's conversations, whichever operation it calls (M2-12-2,
 * M2-12-3), so another end user's reads as missing.
 */
@RestController
class ConversationController implements ConversationsApi, StreamsApi {

    /** The contract's ConversationId: this prefix, then letters and digits, at most 64 characters in all. */
    private static final String CONVERSATION_PREFIX = "conv_";
    private static final int MAX_CONVERSATION_ID = 64;
    private static final Pattern CONVERSATION_ID = Pattern.compile(CONVERSATION_PREFIX + "[0-9A-Za-z]+");
    /** The contract's MessageId, made the same way. */
    private static final String MESSAGE_PREFIX = "msg_";
    private static final int MAX_MESSAGE_ID = 64;
    private static final Pattern MESSAGE_ID = Pattern.compile(MESSAGE_PREFIX + "[0-9A-Za-z]+");
    /**
     * An id the event stream sends: an event's number, from 1, in decimal without a sign or a leading zero. The database
     * keeps the numbers as an integer, so ten digits hold every one of them.
     */
    private static final Pattern EVENT_ID = Pattern.compile("[1-9][0-9]{0,9}");
    /** The contract's Limit: a page holds 1 to 100 messages, and 20 when the caller asks for no number. */
    private static final int MIN_PAGE = 1;
    private static final int MAX_PAGE = 100;
    private static final String LIMIT_RULE = "limit must be a whole number from " + MIN_PAGE + " to " + MAX_PAGE;
    /** A cursor is the next_cursor of a page of the same conversation: the ID of its last message (M2-13 decision 1). */
    private static final String CURSOR_RULE = "cursor must be a next_cursor of this conversation";
    /** Retry-After of a full instance: an answer takes seconds, so a slot is likely free by then. */
    static final Duration RETRY_AFTER = Duration.ofSeconds(5);
    /**
     * How long a cancel waits for the answer to end (M2-9 decision 3). A writer stops at once on this instance, and at its
     * next piece on another, so the ending comes well within it, unless the model has gone quiet.
     */
    static final Duration CANCEL_WAIT = Duration.ofSeconds(5);
    /** How often a retry that waits for an answer looks at it (point 81). */
    private static final Duration RETRY_LOOK = Duration.ofMillis(500);
    /** How many of those looks there are to each look at the answer's lease: one every 5 seconds, as a stream looks. */
    private static final int LOOKS_A_LEASE = 10;
    /** How long an answer that was waited for is tried to be read back while the database is busy (point 82). */
    private static final Duration READ_BACK = Duration.ofSeconds(10);

    private static final Logger LOG = LoggerFactory.getLogger(ConversationController.class);

    private final EndUsers endUsers;
    private final SessionGroups sessionGroups;
    private final Applications applications;
    private final Conversations conversations;
    private final Assistants assistants;
    private final Answers answers;
    private final Messages messages;
    private final Duration wait;
    private final HttpServletRequest request;
    private final EventStream stream;
    /** The retry for JSON that waits for each answer on this instance, by the answer's ID, until it is sent home (point 81). */
    private final Map<String, CompletableFuture<Void>> retries = new ConcurrentHashMap<>();
    private final StreamSlots streams;
    private final SentMessagesFilter sent;
    private final TaskGate gate;

    /**
     * The wait is the contract's 120 seconds unless a test registers a shorter one. The stream wakes on the signals the
     * role's messages ring. The slots for streams are as many as the role's limit, or 256 when none is registered.
     */
    ConversationController(EndUsers endUsers, SessionGroups sessionGroups, Applications applications, Conversations conversations,
            Assistants assistants, Answers answers, Messages messages, EventSignals signals, ObjectProvider<AnswerWait> wait,
            ObjectProvider<StreamLimit> streamLimit, SentMessagesFilter sent, TaskGate gate, HttpServletRequest request) {
        this.endUsers = endUsers;
        this.sessionGroups = sessionGroups;
        this.applications = applications;
        this.conversations = conversations;
        this.assistants = assistants;
        this.answers = answers;
        this.messages = messages;
        this.wait = wait.getIfAvailable(() -> AnswerWait.CONTRACT).limit();
        this.stream = new EventStream(messages, signals);
        this.streams = new StreamSlots(streamLimit.getIfAvailable(() -> StreamLimit.DEFAULT));
        this.sent = sent;
        this.gate = gate;
        this.request = request;
    }

    /**
     * A conversation for an end user of the caller's application. A server key names no user, so external_user_id is
     * required, and the end user is made the first time the ID is seen; it is the one whom the host has checked
     * (ADR-0005). For On-Behalf-Of, the caller is already the lower tenant's application. A browser's session token names its
     * own end user and has their groups, so it may send neither, and its language is the conversation's when the body gives
     * none (M2-12-2). The body is checked before anything is made. Finding the end user, asking whether the assistant is for
     * them and starting the conversation are transactions of their own, as none spans two modules (A-4). An end user left
     * behind by a start that failed does no harm, because the same ID finds it again.
     */
    @Override
    public ResponseEntity<Conversation> createConversation(CreateConversationRequest body, @Nullable String idempotencyKey,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        SessionTokens.Session browser = browser();
        if (browser != null && body.getExternalUserId() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "A session token names its own end user, so leave external_user_id out");
        }
        requireNoGroups(browser, body.getGroups());
        String externalId = browser == null ? externalId(body.getExternalUserId()) : null;
        List<String> named = SessionRequests.groups(body.getGroups());
        String assistant = body.getAssistant() == null ? Assistants.DEFAULT : HostIds.inBody("assistant", body.getAssistant());
        String locale = SessionRequests.locale(body.getLocale());
        sent.hold(request, "", named);
        Owner caller = caller();
        String endUserId = browser == null ? endUsers.resolve(caller, externalId) : browser.endUserId();
        List<String> groups = browser == null ? named : groups(caller, browser);
        sent.hold(request, "", groups);
        if (assistants.open(caller, assistant, endUserId, groups).isEmpty()) {
            throw noAssistant(assistant);
        }
        Conversations.Conversation started = conversations.start(caller, endUserId, assistant,
                locale == null && browser != null ? browser.locale() : locale);
        return ResponseEntity.status(HttpStatus.CREATED).body(answer(started));
    }

    /**
     * A conversation of the caller's application. One of another application or another tenant reads as missing, the
     * same as one that does not exist, so a 404 tells nothing about other callers. For On-Behalf-Of, the caller is
     * already the lower tenant's application. A browser reaches only its own end user's conversations, so another end
     * user's reads as missing too (blueprint 6.3).
     */
    @Override
    public ResponseEntity<Conversation> getConversation(String conversationId, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        Conversations.Conversation found = conversations.find(caller(), conversationId(conversationId))
                .filter(this::reachable)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok(answer(found));
    }

    /**
     * Stores what the end user said and starts the answer. A caller that names text/event-stream gets the answer as a
     * stream of its events, from the first to the ending. Any other caller waits for it to end, for as long as the wait
     * at most, and gets it as it is then: whole once it ended, or in progress with its text so far, and it goes on. A
     * failed answer is a 200 with its code, or an error event, since the answer was stored before the model was asked.
     *
     * <p>Everything about the request is checked before anything is stored, and a refusal is a plain problem, before
     * any stream starts. A full instance answers 429 and stores nothing, so the same Idempotency-Key may come back
     * after Retry-After; so does a tenant with as many answers under way on this instance as it may have (M3-6-3). An
     * Idempotency-Key names the answer's message before anything is asked, and the answer is asked for under that ID,
     * which works once: so a retry with the key gets the same answer, however the first request went, and asks for it
     * only when the first never did (point 81). A stream sends its events again, from the first, and follows it while
     * it is written (M2-10-2); JSON waits for it to end, as the first request does. A visitor with as many streams open
     * as it may have gets 429 before anything is asked or sent again, and so does a retry that streams with no stream
     * slot free for it; a new question's own stream takes no slot ({@link StreamSlots}, points 40 and 86). A browser speaks only in its own end user's conversations, so another end user's is missing, before
     * anything is asked or sent again (M2-12-3). The locale is checked but not used yet. The call's data class starts
     * at the application's default, and data_class can only raise it (blueprint 7.3, M3-3-1); the answer raises it
     * further to the conversation's watermark, and both messages keep the result. A call that no model of its task
     * takes is 422 no_eligible_model before any stream starts, and nothing is stored (M3-3-2). So is a text that the
     * input check blocks, as 422 input_blocked (M3-4-1). The gate stands after identity and before the data class
     * (blueprint 9.1): where this deployment does not offer the task, the request is 403 forbidden, asks nothing and
     * sends nothing again, not even an earlier answer under its Idempotency-Key (M3-4-4).
     */
    @Override
    public ResponseEntity<Message> createMessage(String conversationId, CreateMessageRequest body,
            @Nullable String idempotencyKey, @Nullable String engineVersion, @Nullable String traceparent,
            @Nullable String onBehalfOf) {
        List<MediaType> accepted = accepted();
        boolean streamed = StreamedRequests.wanted(accepted);
        if (!streamed) {
            takesJson(accepted, "The answer comes as application/json, or as text/event-stream when Accept names it");
        }
        String conversation = conversationId(conversationId);
        String text = messageText(body.getText());
        SessionRequests.locale(body.getLocale());
        requireNoGroups(browser(), body.getGroups());
        List<String> named = SessionRequests.groups(body.getGroups());
        sent.hold(request, text, named);
        Owner caller = caller();
        requireReachable(caller, conversation);
        if (!gate.opens(Answers.TASK)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This deployment does not offer the task " + Answers.TASK);
        }
        IdempotencyFilter.Named key = request.getAttribute(IdempotencyFilter.ANSWER) instanceof IdempotencyFilter.Named given
                ? given : null;
        Messages.Message before = key != null && key.retry()
                ? messages.find(caller, conversation, key.messageId()).orElse(null) : null;
        if (before != null) {
            return follow(caller, conversation, key.messageId(), streamed, before);
        }
        String answerId = key == null ? Ids.next("msg") : key.messageId();
        List<String> groups = groups(caller, conversation, named);
        // A browser's are those of its session, which are read only now.
        sent.hold(request, text, groups);
        DataClass floor = floor(caller, body.getDataClass());
        if (streamed) {
            boolean asked = streams.ask(opener(), () -> {
                Answers.Start.Started started = started(answers.ask(caller, conversation, text, groups, floor, answerId));
                if (started != null) {
                    sendNew(caller, conversation, answerId);
                }
                return started != null;
            });
            return asked ? null : follow(caller, conversation, answerId, true, null);
        }
        Answers.Start.Started started = started(answers.ask(caller, conversation, text, groups, floor, answerId));
        return started == null ? follow(caller, conversation, answerId, false, null)
                : ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(answered(caller, conversation, started));
    }

    /**
     * The groups that a question is asked with (ADR-0007, rule 3): those that the host gave the browser's session, or those
     * that its server names with the question, for a user whom it has checked.
     */
    private List<String> groups(Owner caller, String conversationId, List<String> named) {
        SessionTokens.Session browser = browser();
        if (browser != null) {
            return groups(caller, browser);
        }
        if (!named.isEmpty() && conversations.find(caller, conversationId)
                .filter(conversation -> endUsers.externalId(caller, conversation.endUserId()).isEmpty()).isPresent()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "groups needs a conversation of a user whom the host has verified, and this one is of another");
        }
        return named;
    }

    private List<String> groups(Owner caller, SessionTokens.Session browser) {
        return browser.sessionId() == null ? List.of() : sessionGroups.of(caller, browser.sessionId());
    }

    private static void requireNoGroups(SessionTokens.@Nullable Session browser, @Nullable List<String> named) {
        if (browser != null && named != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "A session token has the groups that the host gave it, so leave groups out");
        }
    }

    /** It does not tell which of the two it is, so that no one learns of an assistant that is not for them. */
    private static ResponseStatusException noAssistant(String assistant) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND,
                "There is no assistant " + assistant + ", or it is not for this user");
    }

    /**
     * The answer that an ask started, or null when the same request asked for it before, as a retry at the same moment may
     * have (point 81). Anything else refuses the request, with nothing stored.
     */
    private static Answers.Start.@Nullable Started started(Answers.Start start) {
        return switch (start) {
            case Answers.Start.Started started -> started;
            case Answers.Start.AlreadyAsked before -> null;
            case Answers.Start.Busy busy -> throw full();
            case Answers.Start.NotFound missing -> throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            case Answers.Start.NoAssistant closed -> throw noAssistant(closed.externalId());
            case Answers.Start.NoEligibleModel refused -> throw new NoEligibleModel(refused);
            case Answers.Start.InputBlocked blocked -> throw new InputBlocked(blocked);
            case Answers.Start.BudgetExceeded spent -> throw new BudgetExceeded();
            case Answers.Start.TooManyCalls many -> throw tenantFull();
        };
    }

    /**
     * An answer that the same request asked for before, whichever instance writes it (point 81): the stream of its events
     * from the first, or the message once it ended, waited for no longer than the first request would. Nothing is asked.
     *
     * @param found the answer as it was just read, or null when it is still to be read
     */
    private @Nullable ResponseEntity<Message> follow(Owner caller, String conversationId, String answerId, boolean streamed,
            Messages.@Nullable Message found) {
        if (streamed) {
            if (found != null) {
                requireLog(caller, conversationId, found);
            }
            return streams.follow(opener(), () -> {
                send(caller, conversationId, answerId, 0, eventStream(unbuffered()));
                return null;
            });
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .body(message(awaitRetried(caller, found != null ? found : found(caller, conversationId, answerId))));
    }

    /**
     * Waits for an answer that another request writes or waits for, for as long as the first request would, and gives it as
     * it is then. A retry whose client has gone does not learn of it, as it sends nothing while it waits. So one retry waits
     * for an answer on each instance: a later one sends it home, with the answer as it is by then, and waits in its place.
     * Thus however often clients come back, no more retries wait than answers are under way, and they take no stream slot.
     */
    private Messages.Message awaitRetried(Owner caller, Messages.Message found) {
        Messages.Message now = current(caller, found);
        if (now.status() != Messages.Status.IN_PROGRESS) {
            return now;
        }
        CompletableFuture<Void> sentHome = new CompletableFuture<>();
        CompletableFuture<Void> before = retries.put(now.messageId(), sentHome);
        if (before != null) {
            before.complete(null);
        }
        long deadline = System.nanoTime() + wait.toNanos();
        try {
            for (int looks = 1; now.status() == Messages.Status.IN_PROGRESS; looks++) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return now;
                }
                try {
                    sentHome.get(Math.min(left, RETRY_LOOK.toNanos()), TimeUnit.NANOSECONDS);
                    return now;
                } catch (TimeoutException stillWaiting) {
                    Messages.Message read = again(caller, now, looks % LOOKS_A_LEASE == 0);
                    if (read == null) {
                        return now;
                    }
                    now = read;
                }
            }
            return now;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return now;
        } catch (ExecutionException e) {
            throw new IllegalStateException("A retry is sent home, and nothing else", e);
        } finally {
            retries.remove(now.messageId(), sentHome);
        }
    }

    /**
     * The answer as it is now, and as a reader should see it when its writer's lease is looked at too, which takes the lease's
     * lock, so a stream does it every 5 seconds alone (point 81). While the database is busy, it is as it was before (point
     * 82); after any other failure, null: the retry gets what it has, as the first request does.
     */
    private Messages.@Nullable Message again(Owner caller, Messages.Message before, boolean lease) {
        try {
            Messages.Message found = found(caller, before.conversationId(), before.messageId());
            return lease ? current(caller, found) : found;
        } catch (RuntimeException failure) {
            if (DatabaseBusy.causes(failure)) {
                return before;
            }
            LOG.error("Answer {} could not be read for a retry that waits for it, so the retry gets it as it was",
                    before.messageId(), failure);
            return null;
        }
    }

    /**
     * A call that no model of its task takes (blueprint 7.3): the request fails, and its data goes to no model of a lower
     * class. The detail names the call's class and the highest one the models take, which only the caller's own
     * conversation and application decided.
     */
    @ExceptionHandler(NoEligibleModel.class)
    ResponseEntity<Object> noEligibleModel(NoEligibleModel refused) {
        return Problems.response(HttpStatus.UNPROCESSABLE_CONTENT.value(), "no_eligible_model", refused.getMessage(),
                HttpHeaders.EMPTY);
    }

    /**
     * A text the input check blocked (M3-4-1): the request fails before anything is stored or sent, and before any stream
     * starts (blueprint 6.4). The detail names the rule, never the text.
     */
    @ExceptionHandler(InputBlocked.class)
    ResponseEntity<Object> inputBlocked(InputBlocked blocked) {
        return Problems.response(HttpStatus.UNPROCESSABLE_CONTENT.value(), "input_blocked", blocked.getMessage(),
                HttpHeaders.EMPTY);
    }

    /**
     * A question over its monthly limit, the tenant's budget or the application's own for its keys (M3-6-2, point
     * 53-6-1): the request fails before anything is stored or sent, and before any stream starts. Trying again does
     * not help this month (blueprint 6.10), so the product decides what to do, such as taking a message instead. The
     * detail tells no sum, nor which of the two limits it is: a browser's request reads it too.
     */
    @ExceptionHandler(BudgetExceeded.class)
    ResponseEntity<Object> budgetExceeded(BudgetExceeded spent) {
        return Problems.response(HttpStatus.PAYMENT_REQUIRED.value(), "budget_exceeded", spent.getMessage(), HttpHeaders.EMPTY);
    }

    /**
     * The least data class of a call (blueprint 7.3): the application's default, or the class the caller declared when
     * that is higher, since a declared class can only raise it, as the contract says.
     */
    private DataClass floor(Owner caller, CreateMessageRequest.@Nullable DataClassEnum declared) {
        DataClass least = applications.defaultDataClass(caller);
        if (declared == null) {
            return least;
        }
        DataClass named = DataClass.fromWireName(declared.getValue()).orElseThrow();
        return named.compareTo(least) > 0 ? named : least;
    }

    /**
     * A message of a conversation (M2-13-1): what the end user said, or an answer as it is now. An answer still being
     * written comes in progress, with its text so far. Its writer may have gone, as when its instance died, so a reader
     * looks at the writer's lease, and once the lease has run out it ends the answer for the writer first (M2-11-3), and
     * reads it as it ended. Only an answer in progress has a lease to look at, so any other message takes one read.
     *
     * <p>Everything is checked before anything is read. A message of another conversation is as missing as an unknown
     * one, one of another application and one of another tenant; so is, for a browser, one in another end user's
     * conversation (M2-12-3).
     */
    @Override
    public ResponseEntity<Message> getMessage(String conversationId, String messageId, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        takesJson(accepted(), "The message comes as application/json");
        String conversation = conversationId(conversationId);
        String id = messageId(messageId);
        Owner caller = caller();
        requireReachable(caller, conversation);
        Messages.Message found = messages.find(caller, conversation, id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        sent.hold(request, List.of(found));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(message(current(caller, found)));
    }

    /**
     * The history of a conversation (M2-13-3), a page at a time, oldest first: at most limit messages, and fewer when their
     * texts are long ({@link Messages#MAX_PAGE_TEXT}, point 101), from the first, or after the cursor. The cursor is the
     * ID of the last message of the page before, as its next_cursor gave it (M2-13 decision 1), so a client passes it back
     * as it is, and the database's own number never leaves the engine. The last page has a next_cursor of null. Answers in
     * progress come as getMessage reads them: one whose writer's lease has run out is ended for the writer first
     * (M2-11-3), and then the page is read again.
     *
     * <p>Everything is checked before anything is read. A cursor that is no message of this conversation is refused as
     * one written wrong is, for a client can only have it from somewhere else. A conversation of another application or
     * tenant is missing, whatever the cursor, and so is, for a browser, one of another end user (M2-12-3).
     */
    @Override
    public ResponseEntity<MessageList> listMessages(String conversationId, Integer limit, @Nullable String cursor,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        takesJson(accepted(), "The messages come as application/json");
        String conversation = conversationId(conversationId);
        int size = pageSize(limit);
        String after = cursor(cursor);
        Owner caller = caller();
        requireReachable(caller, conversation);
        Messages.Page.Found page = page(caller, conversation, after, size);
        if (endExpired(caller, page.messages())) {
            page = page(caller, conversation, after, size);
        }
        MessageList history = new MessageList(page.messages().stream().map(ConversationController::message).toList(),
                page.more() ? page.messages().getLast().messageId() : null);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(history);
    }

    /**
     * A limit that is not a whole number never reaches listMessages, since Spring cannot make it an Integer. It gets the
     * limit's own rule, as a number out of range does, and not Spring's words. Of this controller's parameters only the
     * limit is not text, so only it can fail so.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Object> notAWholeNumber(MethodArgumentTypeMismatchException mismatch) {
        return Problems.response(HttpStatus.BAD_REQUEST.value(), LIMIT_RULE, HttpHeaders.EMPTY);
    }

    /**
     * Stops the generation of an answer (blueprint 6.4), whichever instance writes it, and returns the answer. The request
     * is kept with the answer, so its writer stops: at once on this instance, at its next piece on another. This call then
     * waits for the ending, for as long as the cancel wait at most (M2-9 decision 3), and returns the answer as it is
     * then: cancelled with what was generated and its usage, or still in progress when its writer has not ended it yet,
     * which it will. A writer that has gone ends nothing, so the wait looks at its lease too: once the lease has run out,
     * the answer ends as cancelled at once, with no tokens counted (M2-11-3). An answer that had ended comes back as it
     * ended, unchanged, so the call is safe to repeat.
     *
     * <p>Everything is checked before the request is kept, and a refusal is a plain problem. A user message is no answer,
     * so it is as missing as an unknown message, one of another application and one of another tenant; so is, for a
     * browser, one in another end user's conversation (M2-12-3). A retry with the same Idempotency-Key gets the first
     * answer, as for any POST.
     */
    @Override
    public ResponseEntity<Message> cancelMessage(String conversationId, String messageId, @Nullable String idempotencyKey,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        takesJson(accepted(), "The answer comes as application/json");
        String conversation = conversationId(conversationId);
        String answer = messageId(messageId);
        Owner caller = caller();
        requireReachable(caller, conversation);
        Messages.Message before = messages.find(caller, conversation, answer)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        Messages.Message now = switch (answers.cancel(caller, conversation, answer)) {
            case Messages.CancelRequest.NotFound missing -> throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            case Messages.CancelRequest.AlreadyEnded ended -> found(caller, conversation, answer);
            case Messages.CancelRequest.Recorded recorded -> awaitEnding(caller, conversation, before);
        };
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(message(now));
    }

    /**
     * Resumes an answer's stream (blueprint 6.4): its events after the one the caller got last, until the ending, as
     * Server-Sent Events. Without Last-Event-ID the stream starts from the first event, so an answer that ended is sent
     * again whole. The log is in the database and its numbers never go back, so every instance sends the same events,
     * with none repeated or missed. An instance other than the writer's finds each new event at its next look, within
     * 200 milliseconds. When the writer has gone, the stream ends the answer for it once its lease has run out (M2-11-3).
     *
     * <p>Everything is checked before the stream starts, and a refusal is a plain problem. A user message has no events,
     * so it is as missing as an unknown message, one of another application and one of another tenant; so is, for a
     * browser, one in another end user's conversation (M2-12-3). Last-Event-ID
     * must be an id the stream sent (M2-8 decision 1), and an empty one is none, as the SSE standard's last event ID is
     * empty until the first event came. A caller that already has the ending gets the headers and nothing else (M2-8
     * decision 2), and so does HEAD, which has no body to wait for. An answer whose events are no longer kept is 410
     * stream_expired (point 155). Only a stream that sends events takes one of the
     * instance's stream slots, before it starts; with none free for the caller it is 429 ({@link StreamSlots}, points 40
     * and 86).
     */
    @Override
    public @Nullable ResponseEntity<String> streamMessageEvents(String conversationId, String messageId,
            @Nullable String lastEventID, @Nullable String engineVersion, @Nullable String traceparent,
            @Nullable String onBehalfOf) {
        takesEvents(accepted());
        String conversation = conversationId(conversationId);
        String answer = messageId(messageId);
        long after = lastEventId(lastEventID);
        Owner caller = caller();
        requireReachable(caller, conversation);
        Messages.Message found = messages.find(caller, conversation, answer)
                .filter(message -> message.role() == Messages.Role.ASSISTANT)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        requireLog(caller, conversation, found);
        boolean hasEnding = after > 0 && hasEnding(caller, conversation, found, after);
        if (hasEnding || HttpMethod.HEAD.matches(request.getMethod())) {
            eventStream(currentResponse());
            return null;
        }
        return streams.follow(opener(), () -> {
            send(caller, conversation, answer, after, eventStream(currentResponse()));
            return null;
        });
    }

    /**
     * Refuses to send an answer again whose events are gone, as they are some days after its ending (point 155): its log has
     * at least two events until then. The caller reads the message instead (blueprint 6.10).
     */
    private void requireLog(Owner caller, String conversationId, Messages.Message answer) {
        if (answer.status() != Messages.Status.IN_PROGRESS
                && messages.eventsAfter(caller, conversationId, answer.messageId(), 0, 1).isEmpty()) {
            throw new StreamExpired();
        }
    }

    /** An answer whose events are no longer kept. */
    @ExceptionHandler(StreamExpired.class)
    ResponseEntity<Object> streamExpired(StreamExpired gone) {
        return Problems.response(HttpStatus.GONE.value(), "stream_expired", gone.getMessage(), HttpHeaders.EMPTY);
    }

    private List<MediaType> accepted() {
        try {
            return MediaType.parseMediaTypes(Collections.list(request.getHeaders(HttpHeaders.ACCEPT)));
        } catch (InvalidMediaTypeException e) {
            throw new ResponseStatusException(HttpStatus.NOT_ACCEPTABLE, "Accept is not a list of media types");
        }
    }

    /**
     * Otherwise the answer is JSON. Spring turns away an Accept that none of the operation's types meet, but text/* meets
     * the stream's, so that one is turned away here, before anything is asked. The answer then says application/json
     * itself: left to Spring, an Accept that names the stream first would pick it, and fail to write the answer only
     * after it was generated.
     */
    private static void takesJson(List<MediaType> accepted, String detail) {
        if (!accepted.isEmpty() && accepted.stream().noneMatch(type -> type.isCompatibleWith(MediaType.APPLICATION_JSON))) {
            throw new ResponseStatusException(HttpStatus.NOT_ACCEPTABLE, detail);
        }
    }

    /**
     * The events come as text/event-stream. Spring turns away an Accept that none of the operation's types meet, but
     * application/problem+json alone meets one, so the stream's own type is checked here, and a quality of 0 refuses it.
     */
    private static void takesEvents(List<MediaType> accepted) {
        if (!accepted.isEmpty() && accepted.stream().noneMatch(type -> type.getQualityValue() > 0
                && type.isCompatibleWith(MediaType.TEXT_EVENT_STREAM))) {
            throw new ResponseStatusException(HttpStatus.NOT_ACCEPTABLE, "The events come as text/event-stream");
        }
    }

    /**
     * Sends the events of an answer just asked for, from the first. Its question is stored, so the stream starts before the
     * log is read: a failure from here on breaks it off, and cannot tell the caller that nothing was done (point 82).
     */
    private void sendNew(Owner caller, String conversationId, String answerId) {
        HttpServletResponse response = eventStream(unbuffered());
        try {
            // The question is stored, so the stream starts before the log is read (point 82): a failure from here on breaks
            // it off, and cannot tell the caller that nothing was done, who has the ID to go on by.
            response.getOutputStream().write(EventStream.started(answerId));
            response.flushBuffer();
        } catch (IOException gone) {
            // The caller went away before the first event; the answer goes on.
            return;
        }
        send(caller, conversationId, answerId, 1, response);
    }

    /** The response to stream through: past the buffer that an Idempotency-Key puts in the way of other answers (M2-10-2). */
    private HttpServletResponse unbuffered() {
        return request.getAttribute(IdempotencyFilter.STREAMING) instanceof IdempotencyFilter.Streaming streaming
                ? streaming.start() : currentResponse();
    }

    /** The response of this request, as Spring MVC holds it. */
    private static HttpServletResponse currentResponse() {
        return Objects.requireNonNull(((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getResponse(),
                "A request in Spring MVC has its response");
    }

    /**
     * Starts the response as Server-Sent Events. It says that it streams before the first event goes out, and asks
     * proxies not to hold it back.
     */
    private static HttpServletResponse eventStream(HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        return response;
    }

    /**
     * Sends an answer's events after number {@code after}, until its ending, on this request's own thread. A caller that
     * goes away stops the sending, not the answer. A failure from here on cannot become a problem: it leaves through
     * ProblemAdvice to RequestIdFilter, which logs it once and cuts the connection (code point 34).
     */
    private void send(Owner caller, String conversationId, String answerId, long after, HttpServletResponse response) {
        try {
            stream.send(caller, conversationId, answerId, after, response.getOutputStream());
        } catch (IOException gone) {
            // The caller went away before the first event; the answer goes on.
        }
    }

    /**
     * The number of the event the caller got last, or 0 for none. Only an id the stream sent passes, so an id written
     * another way, such as 05 for 5, is refused rather than read as a number.
     */
    private static long lastEventId(@Nullable String lastEventId) {
        if (lastEventId == null || lastEventId.isEmpty()) {
            return 0;
        }
        if (!EVENT_ID.matcher(lastEventId).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Last-Event-ID must be the id of an event the stream sent, a number from 1");
        }
        return Long.parseLong(lastEventId);
    }

    /**
     * Whether the caller has the answer's ending already: whether the event it got last is the ending, after which
     * nothing comes. The numbers never go back, so a log that has not come as far as the id never sent it, and a stream
     * after it would wait for a number that never comes. When content is withdrawn, its deltas go and the ending stays
     * (blueprint 6.4), so an event the caller got may be gone while a later one is still to come.
     */
    private boolean hasEnding(Owner caller, String conversationId, Messages.Message answer, long received) {
        List<Messages.Event> next = messages.eventsAfter(caller, conversationId, answer.messageId(), received - 1, 1);
        if (next.isEmpty()) {
            // The events may have gone since they were looked for.
            requireLog(caller, conversationId, answer);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Last-Event-ID names no event of this answer");
        }
        Messages.Event event = next.getFirst();
        return event.seq() == received && EventStream.ending(event.type());
    }

    /** What the end user said, as the contract's CreateMessageRequest.text allows it and the database can store it. */
    private static String messageText(@Nullable String text) {
        if (text == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "text is required");
        }
        if (text.isEmpty() || text.codePointCount(0, text.length()) > Messages.MAX_TEXT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "text must have 1 to " + Messages.MAX_TEXT + " characters");
        }
        if (text.indexOf('\0') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "text cannot hold a NUL character");
        }
        return text;
    }

    /** An answer that can be read, and no longer streamed. */
    private static final class StreamExpired extends RuntimeException {

        private static final long serialVersionUID = 1L;

        StreamExpired() {
            super("The events of this answer are no longer kept, so read the message instead", null, false, false);
        }
    }

    /** A refused call, before anything was stored or written, so that its handler can still answer with a problem. */
    private static final class NoEligibleModel extends RuntimeException {

        private static final long serialVersionUID = 1L;

        NoEligibleModel(Answers.Start.NoEligibleModel refused) {
            super("The call's data is " + refused.dataClass().wireName() + ", but the models that may answer it take data up to "
                    + refused.ceiling().wireName() + ", so nothing was sent or stored", null, false, false);
        }
    }

    /** A blocked text, before anything was stored or written, so that its handler can still answer with a problem. */
    private static final class InputBlocked extends RuntimeException {

        private static final long serialVersionUID = 1L;

        InputBlocked(Answers.Start.InputBlocked blocked) {
            super("The input check blocked the text by its rule " + blocked.rule() + ", so nothing was sent or stored", null,
                    false, false);
        }
    }

    /** A tenant's spent budget, before anything was stored or written, so that its handler can still answer with a problem. */
    private static final class BudgetExceeded extends RuntimeException {

        private static final long serialVersionUID = 1L;

        BudgetExceeded() {
            super("This month's budget is spent, the tenant's or the application's own for its model keys, so nothing was"
                    + " sent or stored", null, false, false);
        }
    }

    /**
     * The instance has no place for another answer of the tenant ({@code Answers.Start.Busy}). Nothing was stored, so the
     * same Idempotency-Key may come back.
     */
    private static ErrorResponseException full() {
        ErrorResponseException full = new ErrorResponseException(HttpStatus.TOO_MANY_REQUESTS, ProblemDetail.forStatusAndDetail(
                HttpStatus.TOO_MANY_REQUESTS, "This instance has no place for another answer of the tenant now, so try again after"
                        + " Retry-After"), null);
        full.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(RETRY_AFTER.toSeconds()));
        return full;
    }

    /**
     * The tenant has as many answers under way on this instance as it may (M3-6-3). Nothing was stored, so the same
     * Idempotency-Key may come back, once one of its answers ended; an answer takes seconds, as for a full instance.
     */
    private static ErrorResponseException tenantFull() {
        ErrorResponseException full = new ErrorResponseException(HttpStatus.TOO_MANY_REQUESTS, ProblemDetail.forStatusAndDetail(
                HttpStatus.TOO_MANY_REQUESTS, "The tenant has as many questions and answers under way as it may have at once, so"
                        + " try again after Retry-After"), null);
        full.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(RETRY_AFTER.toSeconds()));
        return full;
    }

    /**
     * Waits for the answer to end, for as long as the wait at most, then reads the answer as it is now. The question is
     * stored, so from here on no failure makes the request look as if it had done nothing (point 82): turned away with 503,
     * the caller would come again with the same key, be answered twice and pay twice. While the database is busy the read is
     * tried again, for {@link #READ_BACK}, and no longer than the answer itself was waited for. What cannot be read then
     * comes back as it was stored, in progress, with the ID to read it by.
     */
    private Message answered(Owner caller, String conversationId, Answers.Start.Started started) {
        try {
            started.ended().toCompletableFuture().get(wait.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException stillGoing) {
            // The answer goes on without this caller, and comes back in progress.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            throw new IllegalStateException("The end of an answer does not fail", e);
        }
        String answerId = started.asked().answer().messageId();
        long trying = Math.min(READ_BACK.toNanos(), wait.toNanos());
        long asked = System.nanoTime();
        while (true) {
            try {
                return message(messages.find(caller, conversationId, answerId)
                        .orElseThrow(() -> new IllegalStateException("Answer " + answerId + " was started, yet it cannot be found")));
            } catch (RuntimeException failure) {
                boolean busy = DatabaseBusy.causes(failure);
                if (busy && System.nanoTime() - asked < trying && paused()) {
                    continue;
                }
                if (busy) {
                    LOG.warn("The answer {} cannot be read back, so its caller gets it in progress: {}", answerId, failure.getMessage());
                } else {
                    LOG.error("The answer {} cannot be read back, so its caller gets it in progress", answerId, failure);
                }
                return message(started.asked().answer());
            }
        }
    }

    /** Waits as long as a stream does between two looks, and says whether it could: not once the thread is interrupted. */
    private static boolean paused() {
        try {
            Thread.sleep(EventStream.POLL);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Waits for a cancelled answer to end, for as long as the cancel wait at most, and returns it as it is then. It looks
     * every 200 milliseconds, as the event stream does, so an ending is seen as soon after as on any instance. Before each
     * look it looks at the writer's lease too: a writer whose lease has run out has gone, and its answer ends as cancelled
     * at once, with no tokens known (M2-11-3). The request to cancel is kept, so a look that fails finds nothing new, and
     * does not make it seem that nothing was done (point 82).
     *
     * @param before the answer as it was found before the request to cancel was kept
     */
    private Messages.Message awaitEnding(Owner caller, String conversationId, Messages.Message before) {
        String answerId = before.messageId();
        Messages.Message now = before;
        long deadline = System.nanoTime() + CANCEL_WAIT.toNanos();
        while (true) {
            try {
                messages.endIfExpired(caller, conversationId, answerId);
                now = found(caller, conversationId, answerId);
            } catch (RuntimeException failure) {
                if (!DatabaseBusy.causes(failure)) {
                    LOG.error("The cancelled answer {} cannot be read, so its caller gets it as it was", answerId, failure);
                    return now;
                }
            }
            long left = deadline - System.nanoTime();
            if (now.status() != Messages.Status.IN_PROGRESS || left <= 0) {
                return now;
            }
            try {
                Thread.sleep(Duration.ofNanos(Math.min(left, EventStream.POLL.toNanos())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return now;
            }
        }
    }

    /** A message the database has just said is there, as cancelling or reading it found it. */
    private Messages.Message found(Owner caller, String conversationId, String messageId) {
        return messages.find(caller, conversationId, messageId).orElseThrow(() -> new IllegalStateException(
                "Message " + messageId + " was there a moment ago, yet it cannot be found"));
    }

    /**
     * The message as a reader should see it. An answer in progress whose writer's lease has run out is ended for the
     * writer, and read again as it ended (M2-11-3). One that ended between the two looks comes back as it was found, as a
     * read a moment earlier would have.
     */
    private Messages.Message current(Owner caller, Messages.Message message) {
        return endExpired(caller, List.of(message)) ? found(caller, message.conversationId(), message.messageId()) : message;
    }

    /**
     * Ends, for their writers, the answers in progress among these messages whose leases have run out (M2-11-3), and
     * says whether it ended any. Only an answer in progress has a lease, so the others cost nothing.
     */
    private boolean endExpired(Owner caller, List<Messages.Message> read) {
        boolean ended = false;
        for (Messages.Message message : read) {
            if (message.status() == Messages.Status.IN_PROGRESS && messages.endIfExpired(
                    caller, message.conversationId(), message.messageId()) instanceof Messages.Expiry.Ended) {
                ended = true;
            }
        }
        return ended;
    }

    /**
     * A page of the conversation, with room for it as long as the request holds it (point 101), or the refusal the caller
     * earns: a cursor of no message here, no conversation, or no room.
     */
    private Messages.Page.Found page(Owner caller, String conversationId, @Nullable String after, int size) {
        return switch (messages.page(caller, conversationId, after, size)) {
            case Messages.Page.Found found -> {
                sent.hold(request, found.messages());
                yield found;
            }
            case Messages.Page.NoSuchPosition none -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, CURSOR_RULE);
            case Messages.Page.NotFound missing -> throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        };
    }

    private static Message message(Messages.Message message) {
        Message answer = new Message(message.messageId(), message.conversationId(),
                        message.role().name().toLowerCase(Locale.ROOT), message.status().name().toLowerCase(Locale.ROOT),
                        message.text(), message.createdAt().atOffset(ZoneOffset.UTC))
                .code(message.code() == null ? null : message.code().wireName())
                .completedAt(message.completedAt() == null ? null : message.completedAt().atOffset(ZoneOffset.UTC))
                .citations(message.citations().stream().map(EventStream::citation).toList());
        return message.usage() == null ? answer
                : answer.usage(new Usage(message.usage().inputTokens(), message.usage().outputTokens()));
    }

    private static String externalId(@Nullable String externalId) {
        if (externalId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "external_user_id is required with a server key");
        }
        return SessionRequests.externalUserId(externalId);
    }

    /**
     * The conversation ID of the path, as the contract's ConversationId allows it. The whole ID has to match, so a line
     * break at its end does not pass either.
     */
    private static String conversationId(String conversationId) {
        if (!CONVERSATION_ID.matcher(conversationId).matches() || conversationId.length() > MAX_CONVERSATION_ID) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "conversation_id must be " + CONVERSATION_PREFIX
                    + " followed by 1 to " + (MAX_CONVERSATION_ID - CONVERSATION_PREFIX.length()) + " letters or digits");
        }
        return conversationId;
    }

    /**
     * The page size the caller asked for, as the contract's Limit allows it. Spring gives the contract's 20 when the
     * caller names no number.
     */
    private static int pageSize(Integer limit) {
        if (limit < MIN_PAGE || limit > MAX_PAGE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, LIMIT_RULE);
        }
        return limit;
    }

    /**
     * The cursor, which must be written as a next_cursor is: a message ID. None starts at the first message. An empty one
     * is refused, so that a client that sends a null next_cursor as empty is not sent back to the first page for ever.
     */
    private static @Nullable String cursor(@Nullable String cursor) {
        if (cursor != null && (!MESSAGE_ID.matcher(cursor).matches() || cursor.length() > MAX_MESSAGE_ID)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, CURSOR_RULE);
        }
        return cursor;
    }

    /** The message ID of the path, as the contract's MessageId allows it. The whole ID has to match here too. */
    private static String messageId(String messageId) {
        if (!MESSAGE_ID.matcher(messageId).matches() || messageId.length() > MAX_MESSAGE_ID) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "message_id must be " + MESSAGE_PREFIX
                    + " followed by 1 to " + (MAX_MESSAGE_ID - MESSAGE_PREFIX.length()) + " letters or digits");
        }
        return messageId;
    }

    private static Conversation answer(Conversations.Conversation conversation) {
        return new Conversation(conversation.conversationId(), conversation.endUserId(), conversation.assistant(),
                        conversation.createdAt().atOffset(ZoneOffset.UTC))
                .locale(conversation.locale());
    }

    /** ApiKeyFilter has put the caller here before any /v1 request reaches a controller. */
    private Owner caller() {
        return Objects.requireNonNull((Owner) request.getAttribute(ApiKeyFilter.CALLER), "No caller on a /v1 request");
    }

    /** The session of a request made with a browser's token, or null for one made with a server key. */
    private SessionTokens.@Nullable Session browser() {
        return request.getAttribute(ApiKeyFilter.BROWSER) instanceof SessionTokens.Session session ? session : null;
    }

    /** Who opens this request's stream: a browser's end user, or the tenant whose server key it is (point 86). */
    private StreamSlots.Opener opener() {
        SessionTokens.Session browser = browser();
        return browser != null ? new StreamSlots.Opener.Visitor(browser.tenantId(), browser.endUserId(),
                        browser.identityLevel() == SessionTokens.IdentityLevel.ANONYMOUS)
                : new StreamSlots.Opener.Servers(Objects.requireNonNull(
                        (String) request.getAttribute(ApiKeyFilter.SERVER_TENANT), "No server key's tenant on a server's request"));
    }

    /**
     * Turns a browser away from a conversation it may not reach, as if the conversation were not there (M2-12-3). Every
     * message, its events and its cancel are found through their conversation, so this one look covers them. A server
     * key's reach is its application, which the module's own queries keep, so it costs no extra read.
     */
    private void requireReachable(Owner caller, String conversationId) {
        if (browser() != null && conversations.find(caller, conversationId).filter(this::reachable).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    /**
     * Whether the caller may reach the conversation. A server key reaches every one of its application, a browser only
     * those of its own end user. Who a conversation is for never changes, so the answer holds for the whole request.
     */
    private boolean reachable(Conversations.Conversation conversation) {
        SessionTokens.Session browser = browser();
        return browser == null || browser.endUserId().equals(conversation.endUserId());
    }
}
