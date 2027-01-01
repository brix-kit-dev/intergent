package aie.app;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.EndUsers;
import aie.core.tenancy.api.SessionTokens;
import aie.core.trust.api.DataClass;
import aie.http.SentRoom;
import aie.http.api.model.MessageList;
import aie.http.api.model.Problem;
import aie.modules.conversation.api.Answers;
import aie.modules.conversation.api.Assistants;
import aie.modules.conversation.api.Messages;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.Filter;
import aie.modules.knowledge.api.Retrieval;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.coyote.AbstractProtocol;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * Point 101: an instance's requests hold no more of the conversations' messages than its room of 32 MiB, however many
 * clients ask for much and do not read it. Half of the room is for servers, a quarter for one tenant's at most, and half
 * for visitors, a sixteenth for one tenant's. A request takes room for what the messages it read, or the question it asks,
 * hold in memory, past the first 8 KiB, and is refused at once when there is none; the room comes back when its client has
 * the answer, goes away, or has read nothing for as long as Tomcat waits. The connections here have small buffers, so that an answer no one reads stays in
 * the engine, as one for a client far away does.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class UnreadMessagesTest {

    private static final int KIB = 1024;
    /** What the long message takes of the room: a sixteenth of what one tenant's servers may hold. */
    private static final int HELD = 512 * KIB;
    /** The part of what a request holds that takes no room. */
    private static final int FREE = 8 * KIB;
    /** What each message read takes besides its text. */
    private static final int MESSAGE = 1536;
    /** What one tenant's servers may hold. */
    private static final int SERVERS = 8 * 1024 * KIB;
    /** What one tenant's visitors may hold. */
    private static final int VISITORS = 2 * 1024 * KIB;
    /** Two bytes a character: read alone, it takes {@link #HELD}. */
    private static final String LONG = "a".repeat((HELD + FREE - MESSAGE) / 2);
    private static final String BUSY = "This instance has no room for so much of the tenant's messages and documents now, so try again after Retry-After,"
            + " or ask for fewer at once";
    private static final String PAGE = "https://shop.example.com";
    private static final String DOCUMENTS = "/v1/knowledge-bases/default/documents";
    private static final String FAQ = DOCUMENTS + "/faq";
    private static final String STAFF = "/v1/assistants/staff";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TestApi.StandInConversations CONVERSATIONS = new TestApi.StandInConversations();
    private static final TestApi.StandInAnswers ANSWERS = new TestApi.StandInAnswers();
    private static final Map<String, Owner> SERVER_KEYS = Map.of(serverKey("a"), new Owner("key_a", "ten_a", "app_a"),
            serverKey("b"), new Owner("key_b", "ten_b", "app_b"));

    private static ConfigurableApplicationContext context;

    private final List<Socket> unread = new ArrayList<>();

    /** A caller, by its headers, with a long message and a short one in a conversation it reaches. */
    private record Reader(String tenant, List<String> headers, String history, String longMessage, String shortMessage) {
    }

    @BeforeAll
    static void start() {
        context = startWithSmallBuffers();
    }

    private static ConfigurableApplicationContext startWithSmallBuffers(String... settings) {
        List<String> all = new ArrayList<>(List.of(settings));
        all.add("--server.port=0");
        ConfigurableApplicationContext started = TestApi.start(key -> Optional.ofNullable(SERVER_KEYS.get(key)),
                new TestApi.StandInKeys(), new TestApi.StandInEndUsers(), CONVERSATIONS, ANSWERS, all.toArray(String[]::new));
        TomcatWebServer server = (TomcatWebServer) ((ServletWebServerApplicationContext) started).getWebServer();
        assertThat(server.getTomcat().getConnector().setProperty("socket.txBufSize", Integer.toString(8 * KIB))).isTrue();
        return started;
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    @AfterEach
    void letGo() throws IOException {
        for (Socket socket : unread) {
            socket.close();
        }
        for (String tenant : List.of("ten_a", "ten_b")) {
            awaitHeld(() -> SentRoom.visitors(context, tenant) + SentRoom.servers(context, tenant), 0);
        }
    }

    private static String serverKey(String of) {
        return "aie_test_dev_" + of.repeat(40);
    }

    /** A browser with a token for an end user of the tenant's. */
    private static Reader visitor(String of) {
        String token = TestApi.SESSION_TOKENS.issue(new SessionTokens.Session("ten_" + of, "app_" + of, "eu_101",
                SessionTokens.IdentityLevel.ANONYMOUS, List.of(), Map.of(), null)).token();
        return reader(of, List.of("Authorization", "Bearer " + token, "Origin", PAGE));
    }

    private static Reader server(String of) {
        return reader(of, List.of("Authorization", "Bearer " + serverKey(of)));
    }

    private static Reader reader(String of, List<String> headers) {
        Owner owner = new Owner("key_" + of, "ten_" + of, "app_" + of);
        String conversation = CONVERSATIONS.start(owner, "eu_101", "default", null).conversationId();
        String history = "/v1/conversations/" + conversation + "/messages";
        return new Reader(owner.tenantId(), headers, history, history + "/" + asked(owner, conversation, LONG),
                history + "/" + asked(owner, conversation, "Hi"));
    }

    private static String asked(Owner owner, String conversation, String text) {
        return ((Answers.Start.Started) ANSWERS.ask(owner, conversation, text, DataClass.PUBLIC)).asked().question().messageId();
    }

    private static HttpResponse<String> get(Reader reader, String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + TestApi.port(context) + path))
                .headers(reader.headers().toArray(String[]::new)).timeout(Duration.ofSeconds(20)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** The reader asks for the path and reads nothing of the answer. */
    private void askAndReadNothing(ConfigurableApplicationContext engine, Reader reader, String path) throws IOException {
        sendAndReadNothing(engine, reader, "GET " + path, "");
    }

    private void sendAndReadNothing(ConfigurableApplicationContext engine, Reader reader, String what, String body) throws IOException {
        Socket socket = new Socket();
        unread.add(socket);
        socket.setReceiveBufferSize(4 * KIB);
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), TestApi.port(engine)), 10_000);
        StringBuilder request = new StringBuilder(what + " HTTP/1.1\r\nHost: 127.0.0.1\r\n");
        for (int i = 0; i < reader.headers().size(); i += 2) {
            request.append(reader.headers().get(i)).append(": ").append(reader.headers().get(i + 1)).append("\r\n");
        }
        if (!body.isEmpty()) {
            request.append("Content-Type: application/json\r\nContent-Length: ").append(body.length()).append("\r\n");
        }
        socket.getOutputStream().write(request.append("\r\n").append(body).toString().getBytes(ISO_8859_1));
    }

    private static void awaitHeld(LongSupplier held, long bytes) {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(held.getAsLong()).isEqualTo(bytes));
    }

    private static void assertBusy(HttpResponse<String> answer) {
        assertThat(answer.statusCode()).as(answer.body().substring(0, Math.min(300, answer.body().length()))).isEqualTo(429);
        Problem problem = JSON.readValue(answer.body(), Problem.class);
        assertThat(problem.getCode()).isEqualTo("rate_limited");
        assertThat(problem.getDetail()).isEqualTo(BUSY);
        assertThat(answer.headers().firstValue("Retry-After")).contains("1");
    }

    /** Four long messages that no one reads take all that a tenant's visitors may hold, and none of what the others may. */
    @Test
    void aTenantsVisitorsHoldASixteenthOfTheRoomAtMost() throws Exception {
        Reader visitor = visitor("a");
        for (int i = 0; i < 4; i++) {
            askAndReadNothing(context, visitor, visitor.longMessage());
        }
        awaitHeld(() -> SentRoom.visitors(context, "ten_a"), 4 * HELD);

        HttpResponse<String> refused = get(visitor, visitor.longMessage());
        assertBusy(refused);
        assertThat(refused.headers().firstValue("Access-Control-Allow-Origin")).as("the page may read why").contains(PAGE);
        assertBusy(get(visitor("a"), visitor("a").history()));
        assertThat(get(visitor, visitor.shortMessage()).statusCode()).as("a short message takes no room").isEqualTo(200);
        for (Reader other : List.of(visitor("b"), server("a"), server("b"))) {
            assertThat(get(other, other.longMessage()).statusCode()).as(other.toString().substring(0, 60)).isEqualTo(200);
        }
        assertThat(SentRoom.visitors(context, "ten_a")).as("nothing above took more").isEqualTo(4 * HELD);

        unread.removeFirst().close();

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(get(visitor, visitor.longMessage()).statusCode()).isEqualTo(200));
    }

    /**
     * What a message takes besides its text counts as well, or pages of short messages would fill the memory for nothing:
     * those that no one reads take a tenant's visitors' share too, and one more is refused.
     */
    @Test
    void pagesOfShortMessagesTakeRoomToo() throws Exception {
        Reader visitor = visitor("a");
        Owner owner = new Owner("key_a", "ten_a", "app_a");
        String conversation = CONVERSATIONS.start(owner, "eu_101", "default", null).conversationId();
        // Control characters are short in memory and long in JSON, so that the page does not fit into the connection's buffers.
        String brief = "\u0001".repeat(20);
        for (int i = 0; i < 50; i++) {
            asked(owner, conversation, brief);
        }
        String page = "/v1/conversations/" + conversation + "/messages?limit=100";
        long held = 100 * MESSAGE + 50 * 2 * (brief.length() + "Hello!".length()) - FREE;
        int fit = Math.toIntExact(VISITORS / held);
        assertThat(fit).isEqualTo(14);
        for (int i = 0; i < fit; i++) {
            askAndReadNothing(context, visitor, page);
        }
        awaitHeld(() -> SentRoom.visitors(context, "ten_a"), fit * held);

        assertBusy(get(visitor, page));
        assertThat(get(visitor, visitor.shortMessage()).statusCode()).isEqualTo(200);
    }

    /**
     * A question takes room while its answer is written and sent, as the request holds it for as long. When there is none, it
     * is refused before anything is asked; a short one takes none.
     */
    @Test
    void aQuestionTakesRoomUntilItsAnswerIsSent() throws Exception {
        Reader visitor = visitor("a");
        String longest = "b".repeat(Messages.MAX_TEXT);
        ANSWERS.outcome = TestApi.StandInAnswers.Outcome.NEVER_ENDS;
        try {
            CompletableFuture<HttpResponse<String>> answer = HttpClient.newHttpClient().sendAsync(question(visitor, longest),
                    HttpResponse.BodyHandlers.ofString());
            awaitHeld(() -> SentRoom.visitors(context, "ten_a"), 2 * Messages.MAX_TEXT - FREE);
            String conversation = visitor.history().split("/")[3];
            await().atMost(Duration.ofSeconds(20)).until(() -> ANSWERS.order.stream().map(ANSWERS.answers::get)
                    .anyMatch(started -> started != null && started.conversationId().equals(conversation)
                            && started.status() == Messages.Status.IN_PROGRESS));
            Messages.Message started = ANSWERS.order.reversed().stream().map(ANSWERS.answers::get).filter(Objects::nonNull)
                    .findFirst().orElseThrow();
            ANSWERS.cancel(new Owner("key_a", "ten_a", "app_a"), conversation, started.messageId());
            assertThat(answer.get(20, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            awaitHeld(() -> SentRoom.visitors(context, "ten_a"), 0);
        } finally {
            ANSWERS.outcome = TestApi.StandInAnswers.Outcome.COMPLETED;
        }

        for (int i = 0; i < 4; i++) {
            askAndReadNothing(context, visitor, visitor.longMessage());
        }
        awaitHeld(() -> SentRoom.visitors(context, "ten_a"), 4 * HELD);
        ANSWERS.calls.clear();

        assertBusy(HttpClient.newHttpClient().send(question(visitor, longest), HttpResponse.BodyHandlers.ofString()));
        assertThat(ANSWERS.calls).as("a question without room is not asked").isEmpty();
        assertThat(HttpClient.newHttpClient().send(question(visitor, "Hi"), HttpResponse.BodyHandlers.ofString()).statusCode())
                .isEqualTo(200);
    }

    /**
     * Point 160: the groups of a user may take more than any question, so they take room as well, whether a server names them
     * or a browser's session has them. Without room, the request is refused before anything is asked or kept. And so does the
     * filter of a search, and what is said of a document beside its text (point 162), read alone or on a page (point 163),
     * and what an assistant is set to (point 164).
     */
    @Test
    void whatComesWithAQuestionOrATextTakesRoomToo() throws Exception {
        List<String> groups = IntStream.range(0, 200).mapToObj(number -> String.format("%0255d", number)).toList();
        Owner owner = new Owner("key_a", "ten_a", "app_a");
        String user = context.getBean(EndUsers.class).resolve(owner, "user-1");
        String questions = "/v1/conversations/" + CONVERSATIONS.start(owner, user, "default", null).conversationId() + "/messages";
        TestApi.SESSION_GROUPS.keep(owner, "ses_160", groups, Instant.now().plusSeconds(60));
        List<String> browser = List.of("Authorization", "Bearer " + TestApi.SESSION_TOKENS.issue(new SessionTokens.Session("ten_a", "app_a",
                user, SessionTokens.IdentityLevel.VERIFIED, List.of(), Map.of(), null, "ses_160")).token());
        Reader server = server("a");
        Reader visitor = visitor("a");
        for (int i = 0; i < SERVERS / HELD; i++) {
            askAndReadNothing(context, server, server.longMessage());
        }
        for (int i = 0; i < VISITORS / HELD; i++) {
            askAndReadNothing(context, visitor, visitor.longMessage());
        }
        awaitHeld(() -> SentRoom.servers(context, "ten_a"), SERVERS);
        awaitHeld(() -> SentRoom.visitors(context, "ten_a"), VISITORS);
        ANSWERS.calls.clear();
        TestApi.RETRIEVAL.calls.clear();
        TestApi.DOCUMENTS.calls.clear();
        Map<String, String> bodies = Map.of(questions, "{\"text\":\"Hi\",\"groups\":%s}",
                "/v1/retrieve", "{\"query\":\"Hi\",\"external_user_id\":\"user-1\",\"groups\":%s}",
                "/v1/sessions", "{\"external_user_id\":\"user-1\",\"identity_level\":\"verified\",\"groups\":%s}",
                "/v1/conversations", "{\"external_user_id\":\"user-1\",\"groups\":%s}");

        for (Map.Entry<String, String> body : bodies.entrySet()) {
            assertBusy(post(server.headers(), body.getKey(), body.getValue().formatted(JSON.writeValueAsString(groups))));
        }
        assertBusy(post(browser, questions, "{\"text\":\"Hi\"}"));
        String filtered = "{\"query\":\"Hi\",\"filter\":{\"type\":\"in\",\"key\":\"region\",\"value\":%s}}";
        List<String> values = IntStream.range(0, 100).mapToObj(number -> String.format("%0512d", number)).toList();
        assertBusy(post(server.headers(), "/v1/retrieve", filtered.formatted(JSON.writeValueAsString(values))));
        String acl = "\"acl\":" + JSON.writeValueAsString(groups.subList(0, 100).stream().map(group -> "group:" + group).toList());
        String attributes = "\"attributes\":" + JSON.writeValueAsString(IntStream.range(0, 16).boxed()
                .collect(Collectors.toMap(number -> "name " + number, values::get)));
        String text = "\"title\":\"t\",\"content\":\"c\",";
        for (String said : List.of(acl, attributes)) {
            assertBusy(send(server.headers(), "PATCH", FAQ, "{" + said + "}"));
        }
        assertBusy(send(server.headers(), "PUT", FAQ, "{" + text + acl + "}"));
        assertBusy(send(server.headers(), "PUT", FAQ, "{" + text + "\"acl\":[\"public\"]," + attributes + "}"));
        assertThat(ANSWERS.calls).isEmpty();
        assertThat(TestApi.RETRIEVAL.calls).isEmpty();
        assertThat(TestApi.DOCUMENTS.calls).isEmpty();
        TestApi.DOCUMENTS.push(owner, "default", "faq", new Documents.Content("t", "c", null, null, DataClass.PUBLIC, List.of("public"),
                Map.of("note", "n".repeat(4 * KIB))));
        assertBusy(get(server, FAQ));
        assertBusy(get(server, DOCUMENTS));
        String assistant = "{\"knowledge_bases\":[\"default\"],\"acl\":[\"public\"],\"filter\":{\"type\":\"in\",\"key\":\"region\",\"value\":%s}}";
        TestApi.ASSISTANTS.reset();
        assertBusy(send(server.headers(), "PUT", STAFF, assistant.formatted(JSON.writeValueAsString(values))));
        assertThat(TestApi.ASSISTANTS.calls).isEmpty();
        TestApi.ASSISTANTS.put(owner, "staff", new Assistants.Settings(List.of("default"),
                new Filter.Compared(Filter.Comparison.IN, "region", List.copyOf(values)), List.of("public")));
        assertBusy(get(server, STAFF));
        assertBusy(get(server, "/v1/assistants"));
        TestApi.ASSISTANTS.reset();

        for (Map.Entry<String, String> body : bodies.entrySet()) {
            assertThat(post(server.headers(), body.getKey(), body.getValue().formatted("[\"staff\"]")).statusCode()).as(body.getKey())
                    .isBetween(200, 201);
        }
        assertThat(post(server.headers(), "/v1/retrieve", filtered.formatted("[\"jp\"]")).statusCode()).isEqualTo(200);
        assertThat(send(server.headers(), "PUT", FAQ, "{" + text + "\"acl\":[\"public\"]}").statusCode()).isBetween(200, 202);
        assertThat(send(server.headers(), "PATCH", FAQ, "{\"acl\":[\"group:staff\"]}").statusCode()).isEqualTo(200);
        assertThat(get(server, DOCUMENTS).statusCode()).isEqualTo(200);
        assertThat(send(server.headers(), "PUT", STAFF, assistant.formatted("[\"jp\"]")).statusCode()).isEqualTo(201);
        assertThat(get(server, STAFF).statusCode()).isEqualTo(200);
        assertThat(get(server, "/v1/assistants").statusCode()).isEqualTo(200);
    }

    private static HttpResponse<String> post(List<String> headers, String path, String body) throws Exception {
        return send(headers, "POST", path, body);
    }

    private static HttpResponse<String> send(List<String> headers, String method, String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + TestApi.port(context) + path))
                .headers(headers.toArray(String[]::new)).header("Content-Type", "application/json").timeout(Duration.ofSeconds(20))
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A question in the reader's conversation, whose answer comes as a stream. */
    private static HttpRequest question(Reader reader, String text) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + TestApi.port(context) + reader.history()))
                .headers(reader.headers().toArray(String[]::new)).header("Content-Type", "application/json")
                .header("Accept", "text/event-stream").timeout(Duration.ofSeconds(40))
                .POST(HttpRequest.BodyPublishers.ofString("{\"text\":\"" + text + "\"}")).build();
    }

    /** A page counts as a message does: with one that no one reads after 14 messages, the servers have no room for a 16th. */
    @Test
    void aTenantsServersHoldAQuarterOfTheRoomAtMost() throws Exception {
        Reader server = server("a");
        for (int i = 0; i < 14; i++) {
            askAndReadNothing(context, server, server.longMessage());
        }
        awaitHeld(() -> SentRoom.servers(context, "ten_a"), 14 * HELD);

        assertThat(JSON.readValue(get(server, server.history()).body(), MessageList.class).getData()).hasSize(4);
        askAndReadNothing(context, server, server.history());
        // The page's other three messages take room too, and their texts, 14 characters.
        awaitHeld(() -> SentRoom.servers(context, "ten_a"), 15 * HELD + 3 * MESSAGE + 2 * 14);

        assertBusy(get(server, server.history()));
        assertBusy(get(server, server.longMessage()));
        for (Reader other : List.of(visitor("a"), server("b"))) {
            assertThat(get(other, other.longMessage()).statusCode()).as(other.toString().substring(0, 60)).isEqualTo(200);
        }
    }

    /**
     * The passages of a search take room with their titles and addresses, which may be longer than their texts (point 146), and
     * with the attributes of their documents, which may be much longer (point 162).
     */
    @Test
    void thePassagesOfASearchTakeRoomToo() throws Exception {
        Reader server = server("a");
        String title = "t".repeat(300);
        String url = "https://shop.example/" + "p".repeat(2_000);
        Map<String, Object> attributes = new HashMap<>(Map.of("year", 2026, "open", true));
        IntStream.range(0, 14).forEach(number -> attributes.put(String.format("%064d", number), "v".repeat(512)));
        TestApi.RETRIEVAL.passages = Collections.nCopies(50,
                new Retrieval.Passage("default", "faq", title, url, null, attributes, 1, "short", DataClass.PUBLIC));
        try {
            long said = 16 * 2 * 64 + 2 * ("year2026".length() + "opentrue".length() + 14 * (64 + 512));
            long held = 50 * (MESSAGE + 2 * (title.length() + "short".length()) + 4 * url.length() + said) - FREE;
            for (int i = 0; i < 3; i++) {
                sendAndReadNothing(context, server, "POST /v1/retrieve", "{\"query\":\"q\",\"limit\":50}");
            }
            awaitHeld(() -> SentRoom.servers(context, "ten_a"), 3 * held);
        } finally {
            TestApi.RETRIEVAL.reset();
        }
    }

    /**
     * The room is taken as soon as the messages are read, before the request looks at the lease of an answer in progress,
     * which may wait for the database. And a page that is read again, as its answer was ended, holds room once.
     */
    @Test
    void theRoomIsTakenBeforeTheRequestWaitsForAnythingElse() throws Exception {
        TestApi.StandInMessages messages = (TestApi.StandInMessages) context.getBean(Messages.class);
        Reader server = server("a");
        String conversation = server.history().split("/")[3];
        ANSWERS.outcome = TestApi.StandInAnswers.Outcome.NEVER_ENDS;
        List<Long> held = new CopyOnWriteArrayList<>();
        messages.atLeaseLook = () -> held.add(SentRoom.servers(context, "ten_a"));
        try {
            String answer = ((Answers.Start.Started) ANSWERS.ask(new Owner("key_a", "ten_a", "app_a"), conversation, "Still?",
                    DataClass.PUBLIC)).asked().answer().messageId();
            // LONG, Hello!, Hi, Hello!, Still? and Hel: 5 messages and 23 characters besides the long one.
            long page = HELD + 5 * MESSAGE + 2 * 23;

            assertThat(get(server, server.history()).statusCode()).isEqualTo(200);
            assertThat(held).as("while the answer goes on").containsExactly(page);

            ANSWERS.gone.add(answer);
            assertThat(get(server, server.history()).statusCode()).isEqualTo(200);
            assertThat(held).as("while the answer is ended, and the page read again").containsExactly(page, page);
        } finally {
            messages.atLeaseLook = () -> { };
            ANSWERS.outcome = TestApi.StandInAnswers.Outcome.COMPLETED;
        }
    }

    /**
     * What a connection costs besides, whatever its client does with it, only the number of connections bounds, so Tomcat takes
     * as many as a third of the heap has room for, and 8,192 at most.
     */
    @Test
    void theHeapSaysHowManyConnectionsThereMayBe() {
        TomcatWebServer server = (TomcatWebServer) ((ServletWebServerApplicationContext) context).getWebServer();
        int most = ((AbstractProtocol<?>) server.getTomcat().getConnector().getProtocolHandler()).getMaxConnections();

        assertThat(most).isEqualTo(Math.toIntExact(Math.min(8192, Runtime.getRuntime().maxMemory() / 3 / (128 * KIB))));
    }

    /** A client that has read its answer holds nothing more, though its connection stays open. */
    @Test
    void theRoomComesBackOnceTheAnswerIsRead() throws Exception {
        Reader server = server("a");
        for (int i = 0; i < 20; i++) {
            assertThat(get(server, server.history()).statusCode()).isEqualTo(200);
        }
        awaitHeld(() -> SentRoom.servers(context, "ten_a"), 0);
    }

    /** A client that reads nothing and stays is given up after Tomcat's wait, a minute unless set, and its room comes back. */
    @Test
    void aClientThatReadsNothingIsGivenUp() throws Exception {
        try (ConfigurableApplicationContext impatient = startWithSmallBuffers("--server.tomcat.connection-timeout=1s")) {
            Reader visitor = visitor("a");
            askAndReadNothing(impatient, visitor, visitor.longMessage());
            awaitHeld(() -> SentRoom.visitors(impatient, "ten_a"), HELD);
            awaitHeld(() -> SentRoom.visitors(impatient, "ten_a"), 0);
        }
    }
}
