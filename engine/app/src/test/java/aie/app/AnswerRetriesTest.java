package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.app.TestApi.StandInAnswers.Outcome;
import aie.core.tenancy.api.IdempotencyKeys;
import aie.core.trust.api.DataClass;
import aie.http.AnswerWait;
import aie.http.StreamLimit;
import aie.http.api.model.Message;
import aie.modules.conversation.api.Answers;
import aie.modules.conversation.api.Messages;
import aie.ports.DatabaseBusyException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * M2-10-2 and point 81 on the real web stack: a message with an Idempotency-Key, streamed or as JSON, is answered once.
 * Its key names the answer before anything is asked, and a retry gets that answer, or asks for it when it was never asked
 * for. With stand-in answers and stand-in keys that a test steers and that remember what the filter asked of them. The
 * keys on a real database are in IdempotencyKeysTest, and a retry on another instance in ApiRoleTest.
 */
@Timeout(30)
class AnswerRetriesTest {

    private static final TestApi.StandInAnswers ANSWERS = new TestApi.StandInAnswers();
    /** Conversations of browsers' end users, which a browser's request looks up before it does anything (M2-12-3). */
    private static final TestApi.StandInConversations CONVERSATIONS = new TestApi.StandInConversations();
    private static final RecordingKeys KEYS = new RecordingKeys();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String BODY = "{\"text\":\"Hi\"}";
    private static final String PATH = "/v1/conversations/conv_1/messages";

    private static ConfigurableApplicationContext context;
    private static int port;

    /** Answers each claim the way a test tells it, and remembers every call and every fingerprint. */
    static final class RecordingKeys implements IdempotencyKeys {

        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<String> fingerprints = new CopyOnWriteArrayList<>();
        volatile Claim next = new Claim.Acquired();
        /** The message the last claim was to name. */
        volatile String named;
        /** What letting a key go waits for first, as it does for a busy database (point 82). */
        volatile CountDownLatch letsGoAfter = new CountDownLatch(0);

        @Override
        public Claim claim(Key key, String fingerprint) {
            calls.add("claim for no answer " + key.value());
            return new Claim.Acquired();
        }

        @Override
        public Claim claim(Key key, String fingerprint, String messageId) {
            calls.add("claim " + key.value());
            fingerprints.add(fingerprint);
            named = messageId;
            return next;
        }

        @Override
        public void finish(Key key, int status, String body) {
            calls.add("finish " + key.value() + " " + status);
        }

        @Override
        public void refuse(Key key, String messageId, int status, String body) {
            assertThat(messageId).isEqualTo(named);
            calls.add("refuse " + key.value() + " " + status);
        }

        @Override
        public void release(Key key) {
            try {
                letsGoAfter.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            calls.add("release " + key.value());
        }
    }

    @BeforeAll
    static void start() {
        context = TestApi.start(TestApi.LOOKUP, new TestApi.StandInKeys(), new TestApi.StandInEndUsers(),
                CONVERSATIONS, ANSWERS, KEYS, "--server.port=0");
        port = TestApi.port(context);
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    @BeforeEach
    void forgetEarlierCalls() {
        ANSWERS.calls.clear();
        ANSWERS.answers.clear();
        ANSWERS.questions.clear();
        ANSWERS.events.clear();
        ANSWERS.outcome = Outcome.COMPLETED;
        KEYS.calls.clear();
        KEYS.fingerprints.clear();
        KEYS.next = new IdempotencyKeys.Claim.Acquired();
        KEYS.named = null;
        messages().findsLeft.set(-1);
        messages().readsLeft.set(-1);
        messages().findFailure = new DatabaseBusyException("No connection came free in time", null);
    }

    private static TestApi.StandInMessages messages() {
        return (TestApi.StandInMessages) context.getBean(Messages.class);
    }

    /** POST .../messages of conv_1 with BODY, the test's server key and any further headers, in pairs. */
    private static HttpResponse<String> send(String... headers) throws Exception {
        return sendTo(PATH, headers);
    }

    /** The same, to another conversation's messages. */
    private static HttpResponse<String> sendTo(String path, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", TestApi.AUTHORIZATION).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(20)).POST(BodyPublishers.ofString(BODY));
        for (int i = 0; i < headers.length; i += 2) {
            request.setHeader(headers[i], headers[i + 1]);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A streamed request with the key s-1. */
    private static HttpResponse<String> streamed() throws Exception {
        return send("Accept", "text/event-stream", "Idempotency-Key", "s-1");
    }

    private static String events(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("text/event-stream"));
        return response.body();
    }

    /** The SSE of an answer the stand-in completed: started, "Hello!" and completed. */
    private static String completed(String answer) {
        return "id: 1\nevent: message.started\ndata: {\"message_id\":\"" + answer + "\"}\n\n"
                + "id: 2\nevent: message.delta\ndata: {\"message_id\":\"" + answer + "\",\"text\":\"Hello!\"}\n\n"
                + "id: 3\nevent: message.completed\ndata: {\"message_id\":\"" + answer
                + "\",\"usage\":{\"input_tokens\":6,\"output_tokens\":2}}\n\n";
    }

    /** The one answer the stand-in made in this test; its number goes on from test to test. */
    private static String theAnswer() {
        assertThat(ANSWERS.answers).hasSize(1);
        return ANSWERS.answers.keySet().iterator().next();
    }

    /** The messages path of a new conversation of this browser end user. */
    private static String messagesOf(String endUserId) {
        return "/v1/conversations/" + CONVERSATIONS.start(TestApi.OWNER, endUserId, "default", null).conversationId() + "/messages";
    }

    /**
     * A browser's request names its end user in its fingerprint (M2-12 decision 2), so another end user's request with
     * the same key and body is another request.
     */
    @Test
    void aBrowsersFingerprintNamesItsEndUser() throws Exception {
        String path = messagesOf("eu_browser1");

        events(sendTo(path, "Authorization", "Bearer " + TestApi.sessionToken("eu_browser1"), "Accept", "text/event-stream",
                "Idempotency-Key", "s-1"));

        assertThat(KEYS.fingerprints).containsExactly(sha256("end user eu_browser1\nstream\nPOST " + path + "\n" + BODY));
    }

    /**
     * A resend goes through a browser's check too (M2-12-3): were another end user's key ever to name a streamed answer, a
     * conversation that is not the browser's own is missing, and none of its events go out.
     */
    @Test
    void aResendIntoAnotherEndUsersConversationIsMissing() throws Exception {
        String path = messagesOf("eu_browser1");
        String conversation = path.split("/")[3];
        String answer = ((Answers.Start.Started) ANSWERS.ask(TestApi.OWNER, conversation, "Hi", DataClass.PUBLIC)).asked().answer().messageId();
        ANSWERS.calls.clear();
        KEYS.next = new IdempotencyKeys.Claim.Answer(answer);

        HttpResponse<String> response = sendTo(path, "Authorization", "Bearer " + TestApi.sessionToken("eu_browser2"),
                "Accept", "text/event-stream", "Idempotency-Key", "s-1");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
        assertThat(response.body()).doesNotContain(answer);
        assertThat(ANSWERS.calls).isEmpty();
    }

    private static String sha256(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    /** The answer is asked for under the ID its key names, streamed or as JSON, and nothing of it is stored with the key. */
    @Test
    void anAnswerIsAskedForUnderTheIdItsKeyNames() throws Exception {
        String body = events(streamed());

        assertThat(body).isEqualTo(completed(KEYS.named));
        assertThat(theAnswer()).isEqualTo(KEYS.named);
        ANSWERS.answers.clear();
        String json = json(asJson()).getId();

        assertThat(json).isEqualTo(KEYS.named).isEqualTo(theAnswer());
        assertThat(KEYS.calls).containsExactly("claim s-1", "claim s-1");
        assertThat(ANSWERS.calls).containsExactly("ten_test/app_test asks in conv_1: Hi", "ten_test/app_test asks in conv_1: Hi");
    }

    /** JSON with the key s-1. */
    private static HttpResponse<String> asJson() throws Exception {
        return send("Idempotency-Key", "s-1");
    }

    private static Message json(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
        return JSON.readValue(response.body(), Message.class);
    }

    /** An answer that an earlier request with the key asked for, here or on another instance. */
    private static String askedBefore() {
        String kept = ((Answers.Start.Started) ANSWERS.ask(TestApi.OWNER, "conv_1", "Hi", DataClass.PUBLIC)).asked().answer().messageId();
        ANSWERS.calls.clear();
        KEYS.next = new IdempotencyKeys.Claim.Answer(kept);
        return kept;
    }

    /** A retry as JSON gets the message of the answer that ended, and asks nothing. */
    @Test
    void aJsonRetryGetsTheAnswerThatEnded() throws Exception {
        String kept = askedBefore();

        Message again = json(asJson());

        assertThat(again.getId()).isEqualTo(kept);
        assertThat(again.getStatus()).isEqualTo("completed");
        assertThat(again.getText()).isEqualTo("Hello!");
        assertThat(ANSWERS.calls).as("a retry asks nothing").isEmpty();
        assertThat(KEYS.calls).containsExactly("claim s-1");
    }

    /** A retry as JSON while the first request still waits gets no 409: it waits for the same answer (point 81). */
    @Test
    void aJsonRetryWaitsForAnAnswerStillWritten() throws Exception {
        ANSWERS.outcome = Outcome.COMPLETES_SOON;
        String kept = askedBefore();

        Message again = json(asJson());

        assertThat(again.getId()).isEqualTo(kept);
        assertThat(again.getStatus()).isEqualTo("completed");
        assertThat(ANSWERS.calls).isEmpty();
    }

    /** A retry reads the answer it follows once before it waits, not again (point 81). */
    @Test
    void aRetryReadsTheAnswerItFollowsOnce() throws Exception {
        String kept = askedBefore();
        messages().findFailure = new IllegalStateException("The stand-in's database went away");
        messages().findsLeft.set(1);

        Message again = json(asJson());

        assertThat(again.getId()).isEqualTo(kept);
        assertThat(again.getStatus()).isEqualTo("completed");
    }

    /**
     * A retry that waits looks at the answer every half second, and at its writer's lease, which takes the lease's lock, only
     * every 5 seconds, as a stream does (point 81). An answer that cannot be read then goes home as it was, as the first
     * request's does, and not as a failure.
     */
    @Test
    void aRetryThatWaitsSeldomLooksAtTheLeaseAndGivesWhatItHas() throws Exception {
        TestApi.StandInAnswers answers = new TestApi.StandInAnswers();
        RecordingKeys keys = new RecordingKeys();
        try (ConfigurableApplicationContext api = TestApi.start(TestApi.LOOKUP, new TestApi.StandInKeys(), new TestApi.StandInEndUsers(),
                new TestApi.StandInConversations(), answers, keys, StreamLimit.DEFAULT, new AnswerWait(Duration.ofSeconds(15)),
                "--server.port=0")) {
            TestApi.StandInMessages read = (TestApi.StandInMessages) api.getBean(Messages.class);
            answers.outcome = Outcome.NEVER_ENDS;
            String kept = ((Answers.Start.Started) answers.ask(TestApi.OWNER, "conv_1", "Hi", DataClass.PUBLIC)).asked().answer().messageId();
            keys.next = new IdempotencyKeys.Claim.Answer(kept);
            HttpRequest retry = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + TestApi.port(api) + PATH))
                    .header("Authorization", TestApi.AUTHORIZATION).header("Content-Type", "application/json")
                    .header("Idempotency-Key", "s-1").timeout(Duration.ofSeconds(20)).POST(BodyPublishers.ofString(BODY)).build();

            CompletableFuture<HttpResponse<String>> waiting = HttpClient.newHttpClient().sendAsync(retry, HttpResponse.BodyHandlers.ofString());
            Thread.sleep(2_700);
            assertThat(waiting).as("it waits for the answer").isNotDone();
            assertThat(read.leaseLooks).as("one look at the lease, before it waits").containsExactly(kept);
            read.findFailure = new IllegalStateException("The stand-in's database went away");
            read.findsLeft.set(0);

            Message asItWas = json(waiting.get(5, TimeUnit.SECONDS));
            assertThat(asItWas.getId()).isEqualTo(kept);
            assertThat(asItWas.getStatus()).isEqualTo("in_progress");
            assertThat(asItWas.getText()).isEqualTo("Hel");
        }
    }

    /** It waits no longer than the first request does, and gets the answer as it is then. */
    @Test
    void aJsonRetryWaitsNoLongerThanTheFirstRequest() throws Exception {
        ANSWERS.outcome = Outcome.NEVER_ENDS;
        String kept = askedBefore();

        long asked = System.nanoTime();
        Message again = json(asJson());

        assertThat(Duration.ofNanos(System.nanoTime() - asked)).isBetween(TestApi.WAIT.limit(), Duration.ofSeconds(5));
        assertThat(again.getId()).isEqualTo(kept);
        assertThat(again.getStatus()).isEqualTo("in_progress");
        assertThat(again.getText()).isEqualTo("Hel");
    }

    /**
     * A client that gives up after a while and sends its request again leaves a retry behind that waits for nobody. So a
     * later retry sends the one before it home, with the answer as it is then, and waits in its place: however often a
     * client comes back, one retry waits for an answer.
     */
    @Test
    void aLaterRetrySendsTheOneBeforeItHome() throws Exception {
        TestApi.StandInAnswers answers = new TestApi.StandInAnswers();
        RecordingKeys keys = new RecordingKeys();
        try (ConfigurableApplicationContext api = TestApi.start(TestApi.LOOKUP, new TestApi.StandInKeys(), new TestApi.StandInEndUsers(),
                new TestApi.StandInConversations(), answers, keys, StreamLimit.DEFAULT, new AnswerWait(Duration.ofSeconds(15)),
                "--server.port=0")) {
            answers.outcome = Outcome.NEVER_ENDS;
            String kept = ((Answers.Start.Started) answers.ask(TestApi.OWNER, "conv_1", "Hi", DataClass.PUBLIC)).asked().answer().messageId();
            keys.next = new IdempotencyKeys.Claim.Answer(kept);
            HttpRequest retry = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + TestApi.port(api) + PATH))
                    .header("Authorization", TestApi.AUTHORIZATION).header("Content-Type", "application/json")
                    .header("Idempotency-Key", "s-1").timeout(Duration.ofSeconds(20)).POST(BodyPublishers.ofString(BODY)).build();
            HttpClient client = HttpClient.newHttpClient();

            CompletableFuture<HttpResponse<String>> first = client.sendAsync(retry, HttpResponse.BodyHandlers.ofString());
            Thread.sleep(1_000);
            assertThat(first).as("it waits for the answer").isNotDone();
            CompletableFuture<HttpResponse<String>> second = client.sendAsync(retry, HttpResponse.BodyHandlers.ofString());

            Message sentHome = json(first.get(5, TimeUnit.SECONDS));
            assertThat(sentHome.getId()).isEqualTo(kept);
            assertThat(sentHome.getStatus()).isEqualTo("in_progress");
            assertThat(second).as("it waits in the first one's place").isNotDone();
            answers.cancel(TestApi.OWNER, "conv_1", kept);
            Message ended = json(second.get(5, TimeUnit.SECONDS));
            assertThat(ended.getId()).isEqualTo(kept);
            assertThat(ended.getStatus()).isEqualTo("cancelled");
        }
    }

    /**
     * The first request died after its key named the answer and before it asked for it: the retry asks for it, under the
     * same ID, so should the first be alive after all, only one of them does.
     */
    @Test
    void aRetryAsksForAnAnswerThatWasNeverAskedFor() throws Exception {
        KEYS.next = new IdempotencyKeys.Claim.Answer("msg_never");

        assertThat(events(streamed())).isEqualTo(completed("msg_never"));
        ANSWERS.answers.clear();
        assertThat(json(asJson()).getId()).isEqualTo("msg_never");

        assertThat(ANSWERS.calls).hasSize(2);
        assertThat(KEYS.calls).containsExactly("claim s-1", "claim s-1");
    }

    /** Two requests ask for the answer at the same moment, and the other one was first: this one follows it. */
    @Test
    void aRequestThatComesSecondFollowsTheFirst() throws Exception {
        ANSWERS.outcome = Outcome.ASKED_MEANWHILE;

        assertThat(events(streamed())).isEqualTo(completed(KEYS.named));
        ANSWERS.answers.clear();
        KEYS.next = new IdempotencyKeys.Claim.Answer("msg_both");
        assertThat(json(asJson()).getId()).isEqualTo("msg_both");

        assertThat(KEYS.calls).containsExactly("claim s-1", "claim s-1");
    }

    /** A retry asks nothing: it sends the kept answer's events again, from the first. */
    @Test
    void aRetrySendsTheKeptAnswerAgain() throws Exception {
        String kept = ((Answers.Start.Started) ANSWERS.ask(TestApi.OWNER, "conv_1", "Hi", DataClass.PUBLIC)).asked().answer().messageId();
        ANSWERS.calls.clear();
        KEYS.next = new IdempotencyKeys.Claim.Answer(kept);

        String body = events(streamed());

        assertThat(body).isEqualTo(completed(kept));
        assertThat(ANSWERS.calls).as("a retry asks nothing").isEmpty();
        assertThat(KEYS.calls).containsExactly("claim s-1");
    }

    /** Point 155: a retry that comes once the events are gone asks nothing either, and its key stays as it is. */
    @Test
    void aRetryForAStreamThatIsGoneSaysSo() throws Exception {
        String kept = ((Answers.Start.Started) ANSWERS.ask(TestApi.OWNER, "conv_1", "Hi", DataClass.PUBLIC)).asked().answer().messageId();
        ANSWERS.calls.clear();
        ANSWERS.events.put(kept, List.of());
        KEYS.next = new IdempotencyKeys.Claim.Answer(kept);

        HttpResponse<String> response = streamed();

        assertThat(response.statusCode()).isEqualTo(410);
        assertThat(response.body()).contains("\"code\":\"stream_expired\"");
        assertThat(ANSWERS.calls).as("a retry asks nothing").isEmpty();
        assertThat(KEYS.calls).containsExactly("claim s-1");
    }

    /** A retry while the answer is still being written follows it to its ending. */
    @Test
    void aRetryFollowsAnAnswerStillWritten() throws Exception {
        ANSWERS.outcome = Outcome.COMPLETES_SOON;
        String kept = ((Answers.Start.Started) ANSWERS.ask(TestApi.OWNER, "conv_1", "Hi", DataClass.PUBLIC)).asked().answer().messageId();
        KEYS.next = new IdempotencyKeys.Claim.Answer(kept);

        assertThat(events(streamed())).isEqualTo(completed(kept));
    }

    /**
     * M2-10 decision 1: a request that asks for a stream is another request than the same one asking for JSON, so its
     * fingerprint differs; that of a request asking for JSON is the one the keys stored before streams took a key.
     */
    @Test
    void aStreamIsAnotherRequestThanTheSameAskingForJson() throws Exception {
        send("Idempotency-Key", "s-1");
        send("Accept", "text/event-stream", "Idempotency-Key", "s-1");
        send("Accept", "text/event-stream;q=0, application/json", "Idempotency-Key", "s-1");

        String json = sha256("POST " + PATH + "\n" + BODY);
        assertThat(KEYS.fingerprints).containsExactly(json, sha256("stream\nPOST " + PATH + "\n" + BODY), json);
    }

    /** What is refused before the stream is stored as any answer is, and a retry gets it again. */
    @Test
    void aRefusalBeforeTheStreamIsStoredAsAnyAnswer() throws Exception {
        ANSWERS.outcome = Outcome.MISSING;

        HttpResponse<String> response = streamed();

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(asJson().statusCode()).isEqualTo(404);
        assertThat(KEYS.calls).containsExactly("claim s-1", "refuse s-1 404", "claim s-1", "refuse s-1 404");
    }

    /**
     * A full instance did nothing, nor did a tenant whose budget is spent (point 111, ADR-0005), and the key goes on naming
     * the answer that is still to be asked for: the same request asks for it after Retry-After, or once there is a budget
     * again. A retry that is turned away or refused leaves the key as it is too, since the first request may still be on
     * its way.
     */
    @ParameterizedTest
    @CsvSource({"BUSY, 429", "OVER_BUDGET, 402"})
    void aRequestTurnedAwayKeepsItsKey(Outcome outcome, int status) throws Exception {
        ANSWERS.outcome = outcome;
        assertThat(streamed().statusCode()).isEqualTo(status);
        assertThat(asJson().statusCode()).isEqualTo(status);

        KEYS.next = new IdempotencyKeys.Claim.Answer("msg_later");
        assertThat(asJson().statusCode()).isEqualTo(status);
        ANSWERS.outcome = Outcome.MISSING;
        assertThat(asJson().statusCode()).isEqualTo(404);
        assertThat(KEYS.calls).containsOnly("claim s-1");

        ANSWERS.outcome = Outcome.COMPLETED;
        assertThat(json(asJson()).getId()).isEqualTo("msg_later");
    }

    /**
     * Point 82: a caller is turned away first, and its key is let go after that. Letting it go may wait for the database that
     * turned the caller away. Only a key that names no answer is let go, such as that of a cancel.
     */
    @Test
    void theCallerIsTurnedAwayBeforeItsKeyIsLetGo() throws Exception {
        messages().findsLeft.set(0);
        CountDownLatch free = new CountDownLatch(1);
        KEYS.letsGoAfter = free;

        long asked = System.nanoTime();
        HttpClient oneConnection = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        HttpResponse<String> response = oneConnection.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PATH
                        + "/msg_1/cancel")).header("Authorization", TestApi.AUTHORIZATION).header("Idempotency-Key", "s-1")
                .timeout(Duration.ofSeconds(20)).POST(BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(oneConnection.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/healthz")).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode()).as("the next request on the connection waits for nothing").isEqualTo(200);
        Duration took = Duration.ofNanos(System.nanoTime() - asked);
        List<String> before = List.copyOf(KEYS.calls);
        free.countDown();

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.headers().firstValue("Retry-After")).contains("5");
        assertThat(response.body()).contains("internal_error");
        assertThat(took).isLessThan(Duration.ofSeconds(5));
        assertThat(before).containsExactly("claim for no answer s-1");
        for (int look = 0; look < 100 && KEYS.calls.size() < 2; look++) {
            Thread.sleep(20);
        }
        assertThat(KEYS.calls).containsExactly("claim for no answer s-1", "release s-1");
    }

    /**
     * Point 82: once the question is stored, no busy database makes the request look as if it had done nothing: the answer
     * comes back as it was stored, in progress, with the ID to read it by. Turned away with 503, a caller without a key would
     * come again, be answered twice and pay twice.
     */
    @Test
    void anAnswerThatCannotBeReadBackComesInProgress() throws Exception {
        messages().findsLeft.set(0);

        HttpResponse<String> response = send();

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.body()).contains("\"id\":\"" + theAnswer() + "\"", "\"status\":\"in_progress\"");
        assertThat(ANSWERS.calls).filteredOn(call -> call.contains(" asks ")).hasSize(1);
    }

    /**
     * The same for a stream: it has started once the question is stored, so a log that cannot be read then breaks the stream
     * off, and tells nobody that nothing was done. Its caller has the answer's ID by then, to follow it by.
     */
    @Test
    void aStreamHasStartedOnceItsQuestionIsStored() throws Exception {
        messages().readsLeft.set(0);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PATH))
                .header("Authorization", TestApi.AUTHORIZATION).header("Content-Type", "application/json")
                .header("Accept", "text/event-stream").timeout(Duration.ofSeconds(20)).POST(BodyPublishers.ofString(BODY)).build();

        HttpResponse<InputStream> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
        StringBuilder got = new StringBuilder();
        try (InputStream body = response.body()) {
            assertThatThrownBy(() -> {
                for (int next = body.read(); next >= 0; next = body.read()) {
                    got.append((char) next);
                }
            }).isInstanceOf(IOException.class);
        }

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(got.toString()).isEqualTo("id: 1\nevent: message.started\ndata: {\"message_id\":\"" + theAnswer() + "\"}\n\n");
        assertThat(ANSWERS.calls).filteredOn(call -> call.contains(" asks ")).hasSize(1);
    }

    @Test
    void aStreamWithoutAKeyTouchesNoKey() throws Exception {
        assertThat(events(send("Accept", "text/event-stream"))).isEqualTo(completed(theAnswer()));

        assertThat(KEYS.calls).isEmpty();
    }

}
