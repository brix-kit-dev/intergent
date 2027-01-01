package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.IdempotencyKeys;
import aie.core.tenancy.api.SessionTokens;
import aie.core.trust.api.DataClass;
import aie.http.StreamLimit;
import aie.http.api.model.Message;
import aie.http.api.model.MessageStartedEvent;
import aie.http.api.model.Problem;
import aie.modules.conversation.api.Answers;
import aie.modules.conversation.api.Messages;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * Points 40 and 86: who may have how many event streams open on an instance at once. A visitor, the end user of a
 * browser's token, has at most 5, whatever they are for. The streams that follow an answer again, resumes and streamed
 * retries, take a slot each, and the instance has 24 here: half of them are the anonymous visitors', and half the
 * servers' and signed-in users', by the tenant whose key or token it is; one tenant has at most half of each half, 6, and
 * no more than stay free in that half, but for its first (point 119). The stream of a new question takes no slot, since the answers an instance writes at once bound those: it opens however full
 * the slots are. A stream that may not open is 429 with Retry-After and has asked nothing, and a slot comes back however
 * its stream ends. On the real web stack with stand-ins, whose answers stay in progress until a test ends them.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StreamLimitTest {

    /** The slots a tenant has at most in each half: a quarter of the instance's. */
    private static final int SHARE = 6;
    private static final StreamLimit LIMIT = new StreamLimit(4 * SHARE);
    private static final String VISITOR_FULL = "This end user has as many event streams open as it may have at once, so try"
            + " again after Retry-After";
    private static final String ANONYMOUS_FULL = "The tenant's anonymous visitors have as many event streams open on this"
            + " instance as they may, so try again after Retry-After";
    private static final String KNOWN_FULL = "The tenant's servers and signed-in users have as many event streams open on this"
            + " instance as they may, so try again after Retry-After";
    private static final String ALL_ANONYMOUS_FULL = "This instance has as many event streams open for anonymous visitors as it"
            + " may, so try again after Retry-After";
    private static final String ALL_KNOWN_FULL = "This instance has as many event streams open for servers and signed-in users"
            + " as it may, so try again after Retry-After";
    private static final String PAGE = "https://shop.example.com";
    /** The server keys of three tenants. */
    private static final Map<String, Owner> SERVER_KEYS = Map.of(TestApi.KEY, TestApi.OWNER,
            serverKey("a"), new Owner("key_a", "ten_a", "app_a"), serverKey("b"), new Owner("key_b", "ten_b", "app_b"));

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TestApi.StandInConversations CONVERSATIONS = new TestApi.StandInConversations();
    private static final TestApi.StandInAnswers ANSWERS = new TestApi.StandInAnswers();
    /** Idempotency-Keys whose retry joins an answer's stream, as a retry of a streamed request does (M2-10-2). */
    private static final Map<String, String> JOINS = new ConcurrentHashMap<>();
    private static final List<String> RELEASED = new CopyOnWriteArrayList<>();
    private static final IdempotencyKeys KEYS_THAT_JOIN = new IdempotencyKeys() {

        @Override
        public Claim claim(Key key, String fingerprint) {
            return new Claim.Acquired();
        }

        @Override
        public Claim claim(Key key, String fingerprint, String messageId) {
            String answer = JOINS.get(key.value());
            return answer == null ? new Claim.Acquired() : new Claim.Answer(answer);
        }

        @Override
        public void finish(Key key, int status, String body) {
        }

        @Override
        public void refuse(Key key, String messageId, int status, String body) {
        }

        @Override
        public void release(Key key) {
            RELEASED.add(key.value());
        }
    };

    private static ConfigurableApplicationContext context;
    private static TestApi.StandInMessages messages;
    private static int port;

    /** The streams a test opened, so that each ends whatever the test leaves open. */
    private final List<OpenStream> opened = new ArrayList<>();

    /** Who calls: whose conversations it reaches, for which end user, and the headers that say so. */
    record Caller(Owner owner, String endUserId, List<String> headers) {

        /** A conversation of this caller's own. */
        String conversation() {
            return CONVERSATIONS.start(owner, endUserId, "default", null).conversationId();
        }
    }

    /** An answer in progress and its caller, whose stream the caller may follow. */
    record Running(Caller caller, String conversationId, String answerId) {
    }

    /** A stream as it is being read: the answer it sends and what is left of its body. */
    record OpenStream(Running answer, BufferedReader body) {
    }

    @BeforeAll
    static void start() {
        context = TestApi.start(key -> Optional.ofNullable(SERVER_KEYS.get(key)), new TestApi.StandInKeys(),
                new TestApi.StandInEndUsers(), CONVERSATIONS, ANSWERS, KEYS_THAT_JOIN, LIMIT, "--server.port=0");
        messages = (TestApi.StandInMessages) context.getBean(Messages.class);
        port = TestApi.port(context);
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    @BeforeEach
    void answersStayInProgress() {
        ANSWERS.outcome = TestApi.StandInAnswers.Outcome.NEVER_ENDS;
        ANSWERS.cancelling = TestApi.StandInAnswers.Cancelling.AT_ONCE;
        ANSWERS.calls.clear();
        JOINS.clear();
        RELEASED.clear();
        messages.readsLeft.set(-1);
    }

    /** Every stream a test left open ends, so that the next test finds every slot free. */
    @AfterEach
    void endTheStreams() throws IOException {
        for (OpenStream stream : List.copyOf(opened)) {
            end(stream);
        }
    }

    /** A server key of the format a real lookup takes. */
    private static String serverKey(String tenant) {
        return "aie_test_dev_" + tenant.repeat(40);
    }

    /** An anonymous visitor of the tenant's application, as a page trades its site key for one. */
    private static Caller visitor(String tenant, String endUserId) {
        return browser(new SessionTokens.Session(tenant, "app_" + tenant.substring("ten_".length()), endUserId,
                SessionTokens.IdentityLevel.ANONYMOUS, List.of(), Map.of(), null));
    }

    /** A user of the tenant's application whom its servers signed in. */
    private static Caller signedIn(String tenant, String endUserId) {
        return browser(new SessionTokens.Session(tenant, "app_" + tenant.substring("ten_".length()), endUserId,
                SessionTokens.IdentityLevel.VERIFIED, List.of(), Map.of(), null));
    }

    private static Caller browser(SessionTokens.Session session) {
        return new Caller(new Owner(session.endUserId(), session.tenantId(), session.applicationId()), session.endUserId(),
                List.of("Authorization", "Bearer " + TestApi.SESSION_TOKENS.issue(session).token(), "Origin", PAGE));
    }

    /** ten_test's servers, with its server key. */
    private static Caller server() {
        return new Caller(TestApi.OWNER, "eu_host", List.of("Authorization", TestApi.AUTHORIZATION));
    }

    /** Another tenant's servers: ten_a's or ten_b's. */
    private static Caller server(String tenant) {
        String key = serverKey(tenant.substring("ten_".length()));
        return new Caller(SERVER_KEYS.get(key), "eu_host", List.of("Authorization", "Bearer " + key));
    }

    /** ten_test's servers as they act for its lower tenant. */
    private static Caller serverForTheLowerTenant() {
        return new Caller(new Owner(TestApi.OWNER.keyId(), "ten_lower", "app_lowertest"), "eu_host",
                List.of("Authorization", TestApi.AUTHORIZATION, "On-Behalf-Of", "ten_lower"));
    }

    private static HttpRequest.Builder at(Caller caller, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).headers(caller.headers().toArray(String[]::new));
    }

    private static HttpRequest ask(Caller caller, String conversationId, String accept, String... headers) {
        HttpRequest.Builder request = at(caller, "/v1/conversations/" + conversationId + "/messages").header("Accept", accept)
                .header("Content-Type", "application/json").POST(BodyPublishers.ofString("{\"text\":\"Hi\"}"));
        return headers.length == 0 ? request.build() : request.headers(headers).build();
    }

    private static HttpRequest follow(Running answer) {
        return at(answer.caller(), "/v1/conversations/" + answer.conversationId() + "/messages/" + answer.answerId() + "/events")
                .GET().build();
    }

    /** An answer of the caller's in progress, which no stream sends yet. */
    private static Running running(Caller caller) {
        String conversation = caller.conversation();
        Answers.Start start = ANSWERS.ask(caller.owner(), conversation, "Hi", DataClass.PUBLIC);
        return new Running(caller, conversation, ((Answers.Start.Started) start).asked().answer().messageId());
    }

    /** The caller asks a new question and gets its stream: the first event names the answer, the rest stays to be read. */
    private OpenStream asks(Caller caller) throws Exception {
        String conversation = caller.conversation();
        HttpResponse<InputStream> response = send(ask(caller, conversation, "text/event-stream"));
        assertThat(response.statusCode()).as("a new question's stream opens").isEqualTo(200);
        BufferedReader body = reader(response);
        OpenStream stream = new OpenStream(new Running(caller, conversation, started(body)), body);
        opened.add(stream);
        return stream;
    }

    /** The caller follows a running answer of its own, and the stream opens. */
    private OpenStream follows(Caller caller) throws Exception {
        return follows(running(caller));
    }

    private OpenStream follows(Running answer) throws Exception {
        HttpResponse<InputStream> response = send(follow(answer));
        assertThat(response.statusCode()).as("the stream opens").isEqualTo(200);
        BufferedReader body = reader(response);
        assertThat(started(body)).isEqualTo(answer.answerId());
        OpenStream stream = new OpenStream(answer, body);
        opened.add(stream);
        return stream;
    }

    /** So many streams of the caller's, each following an answer of its own. */
    private void followsTimes(int times, Caller caller) throws Exception {
        for (int i = 0; i < times; i++) {
            follows(caller);
        }
    }

    /** Its answer ends as cancelled, so the stream sends that and ends, and its slot comes back before the body ends. */
    private void end(OpenStream stream) throws IOException {
        opened.remove(stream);
        ANSWERS.cancel(stream.answer().caller().owner(), stream.answer().conversationId(), stream.answer().answerId());
        while (stream.body().readLine() != null) {
            // The rest of the stream, up to its end.
        }
        stream.body().close();
    }

    private static HttpResponse<InputStream> send(HttpRequest request) throws Exception {
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    private static BufferedReader reader(HttpResponse<InputStream> response) {
        return new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
    }

    /** The answer that the stream's first event names. */
    private static String started(BufferedReader body) throws IOException {
        String event = nextEvent(body);
        assertThat(event).contains("event: message.started");
        String data = event.lines().filter(line -> line.startsWith("data: ")).findFirst().orElseThrow();
        return JSON.readValue(data.substring("data: ".length()), MessageStartedEvent.class).getMessageId();
    }

    /** The next event of a stream that stays open, without its blank line, or null once it has ended. */
    private static String nextEvent(BufferedReader body) throws IOException {
        StringBuilder event = new StringBuilder();
        for (String line = body.readLine(); line != null; line = body.readLine()) {
            if (!line.isEmpty()) {
                if (!line.startsWith(":")) {
                    event.append(event.isEmpty() ? "" : "\n").append(line);
                }
            } else if (!event.isEmpty()) {
                return event.toString();
            }
        }
        return event.isEmpty() ? null : event.toString();
    }

    /** The request gets 429 with this detail, and a page reads it only when it was the page's own token. */
    private static void assertFull(HttpRequest request, String detail) throws Exception {
        HttpResponse<InputStream> response = send(request);
        try (InputStream body = response.body()) {
            assertThat(response.statusCode()).as("the stream may not open").isEqualTo(429);
            assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
            assertThat(response.headers().firstValue("Retry-After")).contains("5");
            assertThat(response.headers().firstValue("Access-Control-Allow-Origin"))
                    .isEqualTo(request.headers().firstValue("Origin"));
            Problem problem = JSON.readValue(body.readAllBytes(), Problem.class);
            assertThat(problem.getCode()).isEqualTo("rate_limited");
            assertThat(problem.getDetail()).isEqualTo(detail);
        }
    }

    /**
     * A visitor has 5 streams open at most, new questions' and followed answers' together. The next, whatever it is for,
     * asks nothing, reads nothing and keeps its Idempotency-Key, until one of the five ends. Another visitor of the same
     * tenant is not held up.
     */
    @Test
    void aVisitorHasFiveStreamsOpenAtMost() throws Exception {
        Caller visitor = visitor("ten_test", "eu_1");
        OpenStream first = asks(visitor);
        asks(visitor);
        followsTimes(3, visitor);
        Running unread = running(visitor);
        JOINS.put("retry-1", first.answer().answerId());
        ANSWERS.calls.clear();

        assertFull(ask(visitor, visitor.conversation(), "text/event-stream"), VISITOR_FULL);
        assertThat(ANSWERS.calls).as("nothing is asked for a stream that may not open").isEmpty();
        assertFull(follow(unread), VISITOR_FULL);
        assertThat(messages.reads(unread.answerId())).as("a stream that may not open reads nothing").isZero();
        assertFull(ask(visitor, first.answer().conversationId(), "text/event-stream", "Idempotency-Key", "retry-1"), VISITOR_FULL);
        assertThat(RELEASED).as("the key still names the answer, so a later retry joins it").isEmpty();

        Caller other = visitor("ten_test", "eu_2");
        asks(other);
        follows(other);

        end(first);
        assertThat(follows(unread).answer()).isEqualTo(unread);
        assertFull(ask(visitor, visitor.conversation(), "text/event-stream"), VISITOR_FULL);
    }

    /** A visitor is the same one whichever token it uses: another token for the same end user opens no sixth stream. */
    @Test
    void anotherTokenOfTheSameVisitorOpensNoMoreStreams() throws Exception {
        followsTimes(5, visitor("ten_test", "eu_1"));

        Caller again = browser(new SessionTokens.Session("ten_test", "app_test", "eu_1", SessionTokens.IdentityLevel.UNVERIFIED,
                List.of(), Map.of("order", "A-1"), "ja-JP"));
        assertFull(follow(running(again)), VISITOR_FULL);
        assertFull(ask(again, again.conversation(), "text/event-stream"), VISITOR_FULL);
    }

    /**
     * One tenant's anonymous visitors follow answers in a quarter of the slots at most, however many they are. The next of
     * them waits, and still asks new questions; other tenants' visitors, and the tenant's own signed-in users and servers,
     * have their slots.
     */
    @Test
    void aTenantsAnonymousVisitorsTakeAQuarterOfTheSlotsAtMost() throws Exception {
        followsTimes(5, visitor("ten_test", "eu_1"));
        followsTimes(1, visitor("ten_test", "eu_2"));

        Caller third = visitor("ten_test", "eu_3");
        assertFull(follow(running(third)), ANONYMOUS_FULL);
        asks(third);
        follows(visitor("ten_a", "eu_4"));
        follows(signedIn("ten_test", "eu_5"));
        follows(server());
    }

    /**
     * The anonymous visitors of all tenants together follow answers in half the slots at most, so that public site keys,
     * which let anyone be one, never take what the servers and the signed-in users need; and a visitor still asks new
     * questions then. Point 119: a few tenants whose visitors open all the streams they can, one after another, leave some
     * for the next.
     */
    @Test
    void theAnonymousVisitorsTakeHalfTheSlotsAtMostAndAFewTenantsLessThanThat() throws Exception {
        List<Integer> each = new ArrayList<>();
        for (String tenant : List.of("ten_a", "ten_b", "ten_c", "ten_d", "ten_e", "ten_f")) {
            int streams = 0;
            for (int visitor = 1; opensAnother(visitor(tenant, "eu_" + tenant.substring("ten_".length()) + visitor)); visitor++) {
                streams++;
            }
            each.add(streams);
        }
        assertThat(each).containsExactly(SHARE, 3, 1, 1, 1, 0);

        Caller other = visitor("ten_f", "eu_5");
        assertFull(follow(running(other)), ALL_ANONYMOUS_FULL);
        assertFull(follow(running(visitor("ten_b", "eu_6"))), ANONYMOUS_FULL);
        asks(other);
        follows(signedIn("ten_b", "eu_7"));
        follows(server("ten_b"));
    }

    /**
     * A tenant's servers and signed-in users follow answers in a quarter of the slots at most, whichever tenant the
     * servers act for: a stream they open On-Behalf-Of a lower tenant is their own tenant's. They still ask, and the
     * tenant's anonymous visitors, the lower tenant's users and other tenants' servers have their slots.
     */
    @Test
    void aTenantsServersAndSignedInUsersTakeAQuarterOfTheSlotsAtMost() throws Exception {
        followsTimes(2, server());
        followsTimes(2, serverForTheLowerTenant());
        followsTimes(2, signedIn("ten_test", "eu_1"));

        assertFull(follow(running(server())), KNOWN_FULL);
        assertFull(follow(running(serverForTheLowerTenant())), KNOWN_FULL);
        assertFull(follow(running(signedIn("ten_test", "eu_2"))), KNOWN_FULL);
        asks(server());
        asks(serverForTheLowerTenant());
        asks(signedIn("ten_test", "eu_2"));
        follows(visitor("ten_test", "eu_3"));
        follows(signedIn("ten_lower", "eu_4"));
        follows(server("ten_a"));
    }

    /** The servers and signed-in users of all tenants together have half the slots, so anonymous visitors keep theirs. */
    @Test
    void theServersAndSignedInUsersTakeHalfTheSlotsAtMostTogether() throws Exception {
        followsTimes(SHARE, server());
        followsTimes(3, server("ten_a"));
        assertFull(follow(running(server("ten_a"))), KNOWN_FULL);
        for (String tenant : List.of("ten_c", "ten_d", "ten_e")) {
            follows(signedIn(tenant, "eu_3"));
        }

        assertFull(follow(running(server("ten_b"))), ALL_KNOWN_FULL);
        assertFull(follow(running(signedIn("ten_b", "eu_1"))), ALL_KNOWN_FULL);
        asks(server("ten_b"));
        follows(visitor("ten_b", "eu_2"));
    }

    /** Whether a caller could follow one more answer. */
    private boolean opensAnother(Caller caller) throws Exception {
        Running answer = running(caller);
        HttpResponse<InputStream> response = send(follow(answer));
        if (response.statusCode() != 200) {
            response.body().close();
            return false;
        }
        BufferedReader body = reader(response);
        assertThat(started(body)).isEqualTo(answer.answerId());
        opened.add(new OpenStream(answer, body));
        return true;
    }

    /**
     * A stream that may not open counts nowhere: a visitor refused over and over, as its tenant's slots are taken, still
     * has none of its own five.
     */
    @Test
    void aRefusedStreamCountsNowhere() throws Exception {
        followsTimes(5, visitor("ten_test", "eu_1"));
        followsTimes(1, visitor("ten_test", "eu_2"));
        Caller waiting = visitor("ten_test", "eu_3");
        Running answer = running(waiting);

        for (int i = 0; i < 6; i++) {
            assertFull(follow(answer), ANONYMOUS_FULL);
        }

        for (int i = 0; i < 5; i++) {
            asks(waiting);
        }
        assertFull(ask(waiting, waiting.conversation(), "text/event-stream"), VISITOR_FULL);
    }

    /** A streamed retry that joins its answer's stream takes a slot, as a resume does, and the key stays for later. */
    @Test
    void aStreamedRetryTakesASlotAndKeepsItsKey() throws Exception {
        followsTimes(SHARE - 1, server());
        Running answer = running(server());
        JOINS.put("retry-1", answer.answerId());
        HttpRequest retry = ask(server(), answer.conversationId(), "text/event-stream", "Idempotency-Key", "retry-1");
        ANSWERS.calls.clear();

        HttpResponse<InputStream> joined = send(retry);
        assertThat(joined.statusCode()).isEqualTo(200);
        BufferedReader body = reader(joined);
        assertThat(started(body)).isEqualTo(answer.answerId());
        opened.add(new OpenStream(answer, body));

        assertFull(retry, KNOWN_FULL);
        assertThat(ANSWERS.calls).as("a retry asks nothing").isEmpty();
        assertThat(RELEASED).as("the key still names the answer, so a later retry joins it").isEmpty();
    }

    /**
     * Point 81: a retry that wants JSON is no stream, and at most one waits for an answer, so it takes no slot: however full
     * they are, it waits, and gets the answer as it is then, or as it ended. It never asks.
     */
    @Test
    void aRetryForJsonTakesNoSlot() throws Exception {
        followsTimes(SHARE, server());
        Running answer = running(server());
        JOINS.put("retry-1", answer.answerId());
        HttpRequest retry = ask(server(), answer.conversationId(), "application/json", "Idempotency-Key", "retry-1");
        ANSWERS.calls.clear();

        try (InputStream body = send(retry).body()) {
            assertThat(JSON.readValue(body.readAllBytes(), Message.class)).returns(answer.answerId(), Message::getId)
                    .returns("in_progress", Message::getStatus);
        }
        assertThat(ANSWERS.calls).as("a retry asks nothing").isEmpty();
        assertThat(RELEASED).as("the key still names the answer, so a later retry gets it").isEmpty();

        ANSWERS.cancel(answer.caller().owner(), answer.conversationId(), answer.answerId());
        HttpResponse<InputStream> answered = send(retry);
        try (InputStream body = answered.body()) {
            assertThat(answered.statusCode()).isEqualTo(200);
            Message message = JSON.readValue(body.readAllBytes(), Message.class);
            assertThat(message.getId()).isEqualTo(answer.answerId());
            assertThat(message.getStatus()).isEqualTo("cancelled");
        }
    }

    /**
     * Only a stream counts: a call that wants JSON, HEAD of the events, and a resume by a caller that has the ending
     * already, go through for a visitor with every stream it may have, and however full the slots are.
     */
    @Test
    void whatSendsNoStreamCountsAsNone() throws Exception {
        Caller visitor = visitor("ten_test", "eu_1");
        Running ended = running(visitor);
        ANSWERS.cancel(visitor.owner(), ended.conversationId(), ended.answerId());
        followsTimes(5, visitor);
        Running followed = opened.getLast().answer();
        followsTimes(1, visitor("ten_test", "eu_2"));

        assertThat(status(ask(visitor, visitor.conversation(), "application/json"))).isEqualTo(200);
        assertThat(status(at(visitor, "/v1/conversations/" + followed.conversationId() + "/messages/" + followed.answerId()
                + "/events").method("HEAD", BodyPublishers.noBody()).build())).isEqualTo(200);
        assertThat(status(at(visitor, "/v1/conversations/" + ended.conversationId() + "/messages/" + ended.answerId()
                + "/events").header("Last-Event-ID", "3").GET().build())).isEqualTo(200);
    }

    /**
     * A caller that went away gives its slot back once its stream finds that out, as it writes the next events: its answer
     * goes on, so nothing else ends the stream.
     */
    @Test
    void aStreamWhoseCallerWentAwayGivesItsSlotBack() throws Exception {
        followsTimes(SHARE, server());
        OpenStream gone = opened.removeLast();
        gone.body().close();
        String answer = gone.answer().answerId();

        Running next = running(server());
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        HttpResponse<InputStream> response = send(follow(next));
        while (response.statusCode() == 429 && System.nanoTime() < until) {
            response.body().close();
            List<Messages.Event> log = ANSWERS.events.get(answer);
            log.add(new Messages.Event(answer, log.size() + 1, Messages.EventType.MESSAGE_DELTA, "lo", null, null,
                    TestApi.StandInAnswers.ASKED_AT));
            Thread.sleep(300);
            response = send(follow(next));
        }
        assertThat(ANSWERS.answers.get(answer).status()).isEqualTo(Messages.Status.IN_PROGRESS);
        assertThat(response.statusCode()).as("a stream opens once the slot is back").isEqualTo(200);
        opened.add(new OpenStream(next, reader(response)));
        assertFull(follow(running(server())), KNOWN_FULL);
        ANSWERS.cancel(TestApi.OWNER, gone.answer().conversationId(), answer);
    }

    /**
     * A stream whose log cannot be read is cut (code point 34), and gives its slot back all the same: every slot of the
     * tenant's servers is free again afterwards. Its first read works and its second fails; no other stream reads
     * meanwhile.
     */
    @Test
    void aStreamThatFailsGivesItsSlotBack() throws Exception {
        messages.readsLeft.set(1);
        HttpResponse<InputStream> failing = send(follow(running(server())));
        try (InputStream body = failing.body()) {
            body.readAllBytes();
        } catch (IOException cut) {
            // The connection was cut, as it is for a failure after the response started.
        }
        messages.readsLeft.set(-1);

        followsTimes(SHARE, server());
        assertFull(follow(running(server())), KNOWN_FULL);
    }

    /** Many streams at once take exactly the slots there are, and every one comes back: the counts are never off. */
    @Test
    void manyStreamsAtOnceTakeExactlyWhatTheyMay() throws Exception {
        for (Caller caller : List.of(server(), visitor("ten_test", "eu_1"), server())) {
            int most = caller.owner().equals(TestApi.OWNER) ? SHARE : 5;
            List<Running> answers = Stream.generate(() -> running(caller)).limit(20).toList();
            List<CompletableFuture<HttpResponse<InputStream>>> asked = answers.stream().map(answer -> HttpClient.newHttpClient()
                    .sendAsync(follow(answer), HttpResponse.BodyHandlers.ofInputStream())).toList();
            int refused = 0;
            for (int i = 0; i < asked.size(); i++) {
                HttpResponse<InputStream> response = asked.get(i).get(30, TimeUnit.SECONDS);
                if (response.statusCode() == 200) {
                    opened.add(new OpenStream(answers.get(i), reader(response)));
                } else {
                    assertThat(response.statusCode()).isEqualTo(429);
                    response.body().close();
                    refused++;
                }
            }

            assertThat(opened).hasSize(most);
            assertThat(refused).isEqualTo(20 - most);
            endTheStreams();
        }
    }

    /** With fewer slots one visitor's five streams would fill a tenant's share; more would keep the database busy. */
    @Test
    void anInstanceHas24To1000Slots() {
        assertThat(new StreamLimit(24).max()).isEqualTo(24);
        assertThat(new StreamLimit(1000).max()).isEqualTo(1000);
        assertThatThrownBy(() -> new StreamLimit(23)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamLimit(1001)).isInstanceOf(IllegalArgumentException.class);
        assertThat(StreamLimit.DEFAULT.max()).isEqualTo(256);
    }

    private static int status(HttpRequest request) throws Exception {
        HttpResponse<InputStream> response = send(request);
        response.body().close();
        return response.statusCode();
    }
}
