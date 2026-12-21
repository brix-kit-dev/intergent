package aie.app;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import aie.core.tenancy.api.IdempotencyKeys;
import aie.core.tenancy.api.SessionTokens;
import aie.http.BodyLimits;
import aie.http.BodyRoom;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Point 92: an instance holds no more of the request bodies than its limits, and refuses a body it has no room for at
 * once, with 429 and Retry-After, rather than run out of memory. A body takes room as it comes, and gives it back once it
 * has been read to its end, or, when a filter reads it first, once the request has read the filter's copy, however long
 * the request goes on; a body that stops coming holds what came of it until its request ends: that is how these tests
 * take room. Here the bodies may hold 256 KiB together, one tenant's half of that. A body read before any credential,
 * which only the trade of a site key for a token is, takes none for its first 8 KiB, more than a trade needs, and what
 * comes past them takes room of its own, an eighth of the callers': 32 KiB here.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RequestBodyTotalsTest {

    private static final int KIB = 1024;
    private static final BodyLimits LIMITS = new BodyLimits(256 * KIB, Duration.ofMinutes(1));
    private static final String MESSAGES = "/v1/conversations/conv_1/messages";
    private static final String TRADE = "/v1/anonymous-sessions";
    /** A page the stand-in site key lists. */
    private static final String PAGE = "https://shop.example.com";
    private static final String BUSY = "This instance holds as many request bodies as it may, so try again after Retry-After";
    private static final Pattern STARTED = Pattern.compile("\"message_id\":\"(msg_[^\"]+)\"");
    private static final TestApi.StandInAnswers ANSWERS = new TestApi.StandInAnswers();
    /** Idempotency-Keys whose retry follows an answer, as a retry of a streamed request does (M2-10-2). */
    private static final Map<String, String> JOINS = new ConcurrentHashMap<>();
    private static final IdempotencyKeys KEYS_THAT_JOIN = new IdempotencyKeys() {

        @Override
        public Claim claim(Key key, String fingerprint) {
            String answer = JOINS.get(key.value());
            return answer == null ? new Claim.Acquired() : new Claim.Streamed(answer);
        }

        @Override
        public void finish(Key key, int status, String body) {
        }

        @Override
        public void finishStreamed(Key key, String messageId) {
        }

        @Override
        public void release(Key key) {
        }
    };

    private static ConfigurableApplicationContext context;
    private static int port;

    /** The connections a test keeps open, each with a body that stopped coming or an answer that goes on. */
    private final List<Socket> held = new ArrayList<>();
    /** The answers a test left in progress. */
    private final List<String> going = new ArrayList<>();

    @BeforeAll
    static void start() {
        context = TestApi.start(LIMITS, ANSWERS, KEYS_THAT_JOIN, "--server.port=0");
        port = TestApi.port(context);
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    @BeforeEach
    void answersEndAtOnce() {
        ANSWERS.outcome = TestApi.StandInAnswers.Outcome.COMPLETED;
        JOINS.clear();
    }

    /** The bodies a test held end with their connections, and give their room back for the next test. */
    @AfterEach
    void letGo() throws IOException {
        for (String answer : going) {
            ANSWERS.cancel(TestApi.OWNER, "conv_1", answer);
        }
        going.clear();
        for (Socket socket : held) {
            socket.close();
        }
        held.clear();
        awaitHeld("ten_a", 0);
        awaitHeld("ten_b", 0);
        awaitHeld("ten_test", 0);
        awaitHeld(null, 0);
    }

    @Test
    void aTenantHoldsAtMostHalfOfTheCallersRoom() throws IOException {
        hold(asker("ten_a"), MESSAGES, 64 * KIB);
        hold(asker("ten_a"), MESSAGES, 64 * KIB);
        awaitHeld("ten_a", 128 * KIB);

        assertBusy(ask("ten_a", KIB), true);
        assertThat(status(ask("ten_b", KIB))).as("another tenant has room").isNotEqualTo(429);
    }

    @Test
    void theCallersHoldNoMoreThanTheirRoomTogether() throws IOException {
        for (String tenant : List.of("ten_a", "ten_a", "ten_b", "ten_b")) {
            hold(asker(tenant), MESSAGES, 64 * KIB);
        }
        awaitHeld("ten_a", 128 * KIB);
        awaitHeld("ten_b", 128 * KIB);

        assertBusy(ask("ten_c", KIB), true);
    }

    /**
     * The first 8 KiB of a body read before any credential is known take no room, so however many such bodies stop
     * coming, the next is read: none is refused for want of room, as none could take room from the callers.
     */
    @Test
    void theFirst8KiBOfABodyReadBeforeAnyCredentialTakeNoRoom() throws Exception {
        for (int i = 0; i < 10; i++) {
            hold("Origin: " + PAGE + "\r\n", TRADE, 8 * KIB - 1);
        }

        for (int i = 0; i < 20; i++) {
            assertThat(status(trade(100))).as("a trade while ten stop coming").isEqualTo(201);
            Thread.sleep(100);
        }
    }

    /**
     * What comes of a body read before any credential past its first 8 KiB takes room of its own: when that is full, such
     * a body is refused, and a trade of 8 KiB is not, nor a body of the callers'. The page cannot read the refusal, as no
     * refusal of a trade's body before its site key is known (RequestBodyLimitTest).
     */
    @Test
    void bodiesReadBeforeAnyCredentialTakeRoomOfTheirOwnPastTheirFirst8KiB() throws IOException {
        hold("Origin: " + PAGE + "\r\n", TRADE, 20 * KIB);
        hold("Origin: " + PAGE + "\r\n", TRADE, 20 * KIB);
        awaitHeld(null, 24 * KIB);

        assertBusy(trade(20 * KIB), false);
        assertThat(status(trade(8 * KIB))).as("a trade of 8 KiB takes no room").isEqualTo(201);
        assertThat(status(ask("ten_a", 64 * KIB))).as("the callers have their room").isNotEqualTo(429);

        held.removeFirst().close();
        awaitHeld(null, 12 * KIB);
        assertThat(status(trade(20 * KIB))).isEqualTo(201);
    }

    /** A body gives its room back once it has been read, though its request goes on: here, as its answer streams. */
    @Test
    void aBodyGivesItsRoomBackOnceItIsRead() throws IOException {
        ANSWERS.outcome = TestApi.StandInAnswers.Outcome.NEVER_ENDS;

        streamInTwoParts(null);

        awaitHeld("ten_test", 0);
    }

    /**
     * A body a filter reads first, here the Idempotency-Key's, gives its room back once the request has read the filter's
     * copy; so does a retry, which follows the first request's answer for as long as that streams.
     */
    @Test
    void aBodyReadTwiceGivesItsRoomBackOnceItsCopyIsRead() throws IOException {
        ANSWERS.outcome = TestApi.StandInAnswers.Outcome.NEVER_ENDS;

        String answer = streamInTwoParts("k-92");
        awaitHeld("ten_test", 0);

        JOINS.put("k-92", answer);
        assertThat(streamInTwoParts("k-92")).as("the retry follows the first answer").isEqualTo(answer);
        awaitHeld("ten_test", 0);
    }

    /**
     * No operation takes a form, so nothing reads one, with a credential or without: no operation, as each takes JSON
     * alone, and not Spring, for the parameters of a PUT. Each is answered at once, though its body has not ended.
     */
    @ParameterizedTest
    @CsvSource({"POST /v1/conversations/conv_1/messages, browser, 415", "PUT /v1/conversations/conv_1, server, 405",
        "PUT /anything, none, 404"})
    void nothingReadsAForm(String request, String credential, int status) throws IOException {
        String headers = switch (credential) {
            case "browser" -> asker("ten_a");
            case "server" -> "Authorization: " + TestApi.AUTHORIZATION + "\r\n";
            default -> "";
        };
        for (String framing : List.of("Transfer-Encoding: chunked\r\n", "Content-Length: 1000\r\n")) {
            try (Socket socket = socket()) {
                socket.setSoTimeout(5_000);
                OutputStream out = socket.getOutputStream();
                out.write((request + " HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/x-www-form-urlencoded\r\n"
                        + headers + framing + "\r\n").getBytes(ISO_8859_1));
                out.write((framing.startsWith("Transfer") ? "3\r\nk=v\r\n" : "k=v").getBytes(ISO_8859_1));
                out.flush();

                String answer = answer(socket.getInputStream());
                assertThat(status(answer)).as(framing + answer).isEqualTo(status);
            }
        }
    }

    /** A body holds its room until its request ends: here, as its connection closes. */
    @Test
    void theRoomComesBackWhenTheRequestEnds() throws IOException {
        hold(asker("ten_a"), MESSAGES, 64 * KIB);
        hold(asker("ten_a"), MESSAGES, 64 * KIB);
        awaitHeld("ten_a", 128 * KIB);
        assertThat(status(ask("ten_a", KIB))).isEqualTo(429);

        held.removeFirst().close();

        awaitHeld("ten_a", 64 * KIB);
        assertThat(status(ask("ten_a", KIB))).isNotEqualTo(429);
    }

    private static void assertBusy(String answer, boolean readable) {
        assertThat(status(answer)).as(answer).isEqualTo(429);
        assertThat(answer).contains("application/problem+json").contains("\"code\":\"rate_limited\"").contains(BUSY);
        assertThat(header(answer, "Retry-After")).isEqualTo("1");
        assertThat(header(answer, "Access-Control-Allow-Origin")).isEqualTo(readable ? PAGE : null);
    }

    /** A browser's token for an end user of the tenant's application: it holds as that tenant. */
    private static String asker(String tenant) {
        String token = TestApi.SESSION_TOKENS.issue(new SessionTokens.Session(tenant, "app_" + tenant.substring(4), "eu_92",
                SessionTokens.IdentityLevel.VERIFIED, List.of(), Map.of(), null)).token();
        return "Authorization: Bearer " + token + "\r\nOrigin: " + PAGE + "\r\n";
    }

    /** A message of the tenant's whole body, this many bytes long. */
    private static String ask(String tenant, int length) throws IOException {
        return send(asker(tenant), MESSAGES, json(length));
    }

    /** A trade of the site key, its whole body this many bytes long. */
    private static String trade(int length) throws IOException {
        String head = "{\"site_key\":\"" + TestApi.SITE_KEY + "\"";
        byte[] body = new byte[Math.max(length, head.length() + 1)];
        Arrays.fill(body, (byte) ' ');
        System.arraycopy(head.getBytes(UTF_8), 0, body, 0, head.length());
        body[body.length - 1] = '}';
        return send("Origin: " + PAGE + "\r\n", TRADE, body);
    }

    /**
     * A streamed ask of the server key's in conv_1, with a body of 64 KiB sent in two parts: all but its last byte, which
     * the test waits to see held, then the rest. Returns the ID of the answer, once its stream has started; the stream
     * stays open until the test ends.
     */
    private String streamInTwoParts(@Nullable String idempotencyKey) throws IOException {
        Socket socket = socket();
        held.add(socket);
        OutputStream out = socket.getOutputStream();
        out.write(head("Authorization: " + TestApi.AUTHORIZATION + "\r\nAccept: text/event-stream\r\n"
                + (idempotencyKey == null ? "" : "Idempotency-Key: " + idempotencyKey + "\r\n"), MESSAGES,
                "Transfer-Encoding: chunked\r\n").getBytes(ISO_8859_1));
        byte[] body = new byte[64 * KIB];
        Arrays.fill(body, (byte) ' ');
        byte[] start = "{\"text\":\"Hi\"".getBytes(UTF_8);
        System.arraycopy(start, 0, body, 0, start.length);
        body[body.length - 1] = '}';
        chunk(out, Arrays.copyOf(body, body.length - 1));
        awaitHeld("ten_test", body.length - 1);
        chunk(out, new byte[] {'}'});
        out.write("0\r\n\r\n".getBytes(ISO_8859_1));
        out.flush();

        InputStream in = socket.getInputStream();
        StringBuilder seen = new StringBuilder();
        Matcher started = STARTED.matcher(seen);
        while (!started.reset().find()) {
            int next = in.read();
            if (next < 0) {
                throw new IOException("The answer ended before its stream named the answer: " + seen);
            }
            seen.append((char) next);
        }
        assertThat(status(seen.toString())).as(seen.toString()).isEqualTo(200);
        going.add(started.group(1));
        return started.group(1);
    }

    private static void chunk(OutputStream out, byte[] part) throws IOException {
        out.write((Integer.toHexString(part.length) + "\r\n").getBytes(ISO_8859_1));
        out.write(part);
        out.write("\r\n".getBytes(ISO_8859_1));
        out.flush();
    }

    /**
     * Sends this much of a body without its length, and keeps the connection open, so its request waits for the rest. The
     * JSON is left open too, as a reader of a whole JSON object need not wait for the body's end.
     */
    private void hold(String headers, String path, int length) throws IOException {
        Socket socket = socket();
        held.add(socket);
        OutputStream out = socket.getOutputStream();
        out.write(head(headers, path, "Transfer-Encoding: chunked\r\n").getBytes(ISO_8859_1));
        byte[] part = json(length);
        part[length - 2] = 'x';
        part[length - 1] = 'x';
        out.write((Integer.toHexString(part.length) + "\r\n").getBytes(ISO_8859_1));
        out.write(part);
        out.write("\r\n".getBytes(ISO_8859_1));
        out.flush();
    }

    private static String send(String headers, String path, byte[] body) throws IOException {
        try (Socket socket = socket()) {
            OutputStream out = socket.getOutputStream();
            out.write(head(headers, path, "Content-Length: " + body.length + "\r\n").getBytes(ISO_8859_1));
            out.write(body);
            out.flush();
            return answer(socket.getInputStream());
        }
    }

    private static Socket socket() throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(10_000);
        return socket;
    }

    private static String head(String headers, String path, String framing) {
        return "POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n" + headers + framing + "\r\n";
    }

    /** The start of a JSON message of this many bytes, whose text goes on to its end. */
    private static byte[] json(int length) {
        byte[] body = new byte[length];
        Arrays.fill(body, (byte) 'x');
        byte[] start = "{\"text\":\"".getBytes(UTF_8);
        System.arraycopy(start, 0, body, 0, start.length);
        if (length > start.length + 2) {
            body[length - 2] = '"';
            body[length - 1] = '}';
        }
        return body;
    }

    /**
     * Waits, for up to 10 seconds, until the instance holds this much of the tenant's bodies, or, for none, of the bodies
     * read before any credential. Only then does a test ask: a request made while the held bodies are still being read
     * could take room that they need.
     */
    private static void awaitHeld(@Nullable String tenant, long bytes) {
        long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        long now;
        while ((now = BodyRoom.held(context, tenant)) != bytes) {
            assertThat(System.nanoTime() - end).as("%s holds %d bytes, not %d",
                    tenant == null ? "Before any credential, the instance" : tenant, now, bytes).isNegative();
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    /** The answer's head and its body, by its Content-Length or its chunks. */
    private static String answer(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        while (!head.toString(ISO_8859_1).endsWith("\r\n\r\n")) {
            int next = in.read();
            if (next < 0) {
                throw new IOException("The answer ended inside its head: " + head.toString(ISO_8859_1));
            }
            head.write(next);
        }
        String text = head.toString(ISO_8859_1);
        String length = header(text, "Content-Length");
        if (length != null) {
            return text + new String(in.readNBytes(Integer.parseInt(length)), UTF_8);
        }
        if (!"chunked".equals(header(text, "Transfer-Encoding"))) {
            return text;
        }
        StringBuilder body = new StringBuilder();
        for (int size = chunkSize(in); size > 0; size = chunkSize(in)) {
            body.append(new String(in.readNBytes(size), UTF_8));
            in.readNBytes(2);
        }
        return text + body;
    }

    private static int chunkSize(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int next = in.read(); next != '\n'; next = in.read()) {
            if (next < 0) {
                throw new IOException("The answer ended inside a chunk's size");
            }
            line.append((char) next);
        }
        return Integer.parseInt(line.toString().strip(), 16);
    }

    private static int status(String answer) {
        return Integer.parseInt(answer.substring("HTTP/1.1 ".length(), "HTTP/1.1 ".length() + 3));
    }

    private static String header(String answer, String name) {
        for (String line : answer.substring(0, answer.indexOf("\r\n\r\n")).split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).toLowerCase(Locale.ROOT).equals(name.toLowerCase(Locale.ROOT))) {
                return line.substring(colon + 1).strip();
            }
        }
        return null;
    }
}
