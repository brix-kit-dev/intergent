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
import java.io.UncheckedIOException;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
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
 * once, with 429 and Retry-After, rather than run out of memory. A body takes room as it comes, past its first 8 KiB,
 * and gives it back once it has been read to its end, or, when a filter reads it first, once the request has read the
 * filter's copy, however long the request goes on; a body that stops coming holds what came of it until its request
 * ends: that is how these tests take room. Here the bodies may hold 1 MiB together. Half of it is the servers', with
 * server keys, and one tenant's servers hold at most half of that. Half is the visitors', with browsers' tokens, and one
 * tenant's visitors hold at most a sixteenth of the room, 64 KiB, as the bodies read before any credential do, which
 * only the trade of a site key for a token is. Nor does anyone hold more than stays free in its half, but for 4 KiB
 * (point 119). So a share that is full refuses only bodies past their first 8 KiB.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RequestBodyTotalsTest {

    private static final int KIB = 1024;
    /** The part of any body that takes no room: a body takes room for what comes of it past these. */
    private static final int FREE = 8 * KIB;
    private static final BodyLimits LIMITS = new BodyLimits(1024 * KIB, Duration.ofMinutes(1));
    private static final String MESSAGES = "/v1/conversations/conv_1/messages";
    private static final String TRADE = "/v1/anonymous-sessions";
    /** A page the stand-in site key lists. */
    private static final String PAGE = "https://shop.example.com";
    /** The headers of a request from ten_test's servers, with its server key. */
    private static final String SERVER = "Authorization: " + TestApi.AUTHORIZATION + "\r\n";
    /** The headers of a trade of the site key, from the page. */
    private static final String FROM_THE_PAGE = "Origin: " + PAGE + "\r\n";
    /** Seven tenants whose visitors, with a share each, leave one share free of the visitors' half of the room. */
    private static final List<String> SEVEN = List.of("ten_a", "ten_b", "ten_c", "ten_d", "ten_e", "ten_f", "ten_g");
    private static final String BUSY = "This instance has no room for this request's body now, so try again after Retry-After";
    private static final Pattern STARTED = Pattern.compile("\"message_id\":\"(msg_[^\"]+)\"");
    private static final TestApi.StandInAnswers ANSWERS = new TestApi.StandInAnswers();
    /** Idempotency-Keys whose retry follows an answer, as a retry of a streamed request does (M2-10-2). */
    private static final Map<String, String> JOINS = new ConcurrentHashMap<>();
    /** While there is one, a claim waits for it to open, as a claim may wait for a database connection. */
    private static volatile @Nullable CountDownLatch claimsWait;
    private static final IdempotencyKeys KEYS_THAT_JOIN = new IdempotencyKeys() {

        @Override
        public Claim claim(Key key, String fingerprint) {
            awaitClaims();
            return new Claim.Acquired();
        }

        @Override
        public Claim claim(Key key, String fingerprint, String messageId) {
            awaitClaims();
            String answer = JOINS.get(key.value());
            return answer == null ? new Claim.Acquired() : new Claim.Answer(answer);
        }

        private void awaitClaims() {
            CountDownLatch wait = claimsWait;
            if (wait != null) {
                try {
                    wait.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public void finish(Key key, int status, String body) {
        }

        @Override
        public void refuse(Key key, String messageId, int status, String body) {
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
        awaitServers("ten_test", 0);
        awaitServers("ten_lower", 0);
        awaitVisitors("ten_test", 0);
        awaitVisitors("ten_i", 0);
        for (String tenant : SEVEN) {
            awaitVisitors(tenant, 0);
        }
        awaitVisitors(null, 0);
    }

    /**
     * A tenant's visitors hold at most a sixteenth of the room: once they do, the next of them whose body takes room is
     * refused, and its page may read why, while the tenant's servers, and other tenants' visitors, still have room.
     */
    @Test
    void aTenantsVisitorsHoldASixteenthOfTheRoomAtMost() throws IOException {
        hold(asker("ten_test"), MESSAGES, FREE + 64 * KIB);
        awaitVisitors("ten_test", 64 * KIB);

        assertBusy(ask(asker("ten_test"), FREE + 1), true);
        assertThat(status(ask(asker("ten_a"), FREE + 1))).as("another tenant's visitors have room").isNotEqualTo(429);
        assertThat(status(ask(SERVER, FREE + 64 * KIB))).as("the tenant's servers have room").isNotEqualTo(429);
    }

    /**
     * Point 119: tenants whose visitors hold all they may leave some of the visitors' half to the others, half of which the
     * next one's may have, and the servers' half to the servers. What fills all of it is in RoomTest.
     */
    @Test
    void theVisitorsOfAFewTenantsLeaveRoomForTheOthers() throws IOException {
        for (String tenant : SEVEN) {
            hold(asker(tenant), MESSAGES, FREE + 64 * KIB);
        }
        for (String tenant : SEVEN) {
            awaitVisitors(tenant, 64 * KIB);
        }

        assertBusy(ask(asker("ten_i"), FREE + 32 * KIB + 1), true);
        assertThat(status(ask(asker("ten_i"), FREE + 32 * KIB))).as("another tenant's visitor").isNotEqualTo(429);
        assertThat(status(ask(asker("ten_i"), FREE))).as("a visitor's body of 8 KiB").isNotEqualTo(429);
        assertThat(status(ask(SERVER, FREE + 64 * KIB))).as("the servers have their half").isNotEqualTo(429);
    }

    /**
     * A tenant's servers hold at most half the servers' half, whichever tenant they act for: a body sent On-Behalf-Of a
     * lower tenant holds as the server key's own tenant's. Its visitors have their own room still. A page cannot read
     * the refusal of a server key's body, though the key comes from one.
     */
    @Test
    void aTenantsServersHoldAQuarterOfTheRoomAtMostWhoeverTheyActFor() throws IOException {
        for (int i = 0; i < 4; i++) {
            hold(SERVER + "On-Behalf-Of: ten_lower\r\n", MESSAGES, FREE + 64 * KIB);
        }
        awaitServers("ten_test", 256 * KIB);

        assertBusy(ask(SERVER + FROM_THE_PAGE, FREE + 1), false);
        assertThat(status(ask(SERVER, FREE))).as("a server's body of 8 KiB").isNotEqualTo(429);
        assertThat(BodyRoom.servers(context, "ten_lower")).as("the lower tenant holds nothing").isZero();
        assertThat(status(ask(asker("ten_test"), FREE + 1))).as("the tenant's visitors have room").isNotEqualTo(429);
    }

    /** A browser's body that the Idempotency-Key's filter reads is refused as any other of the browser's: readably. */
    @Test
    void aBrowsersBodyThatTheIdempotencyKeysFilterReadsIsRefusedReadably() throws IOException {
        hold(asker("ten_test"), MESSAGES, FREE + 64 * KIB);
        awaitVisitors("ten_test", 64 * KIB);

        assertBusy(ask(asker("ten_test") + "Idempotency-Key: k-92\r\n", FREE + 1), true);
    }

    /**
     * The first 8 KiB of a body take no room, whoever sends it: a connection reads one body at a time, so what these hold
     * is bounded by the connections (RequestBodyLimitTest). However many bodies stop coming at 8 KiB, more than their
     * shares would hold, the next is read: none is refused for want of room.
     */
    @Test
    void theFirst8KiBOfABodyTakeNoRoomWhoeverSendsIt() throws Exception {
        for (int i = 0; i < 40; i++) {
            hold(asker("ten_a"), MESSAGES, FREE);
            hold(SERVER, MESSAGES, FREE);
            hold(FROM_THE_PAGE, TRADE, FREE);
        }

        for (int i = 0; i < 20; i++) {
            assertThat(status(ask(asker("ten_a"), 100))).as("a visitor's body while forty stop coming").isNotEqualTo(429);
            assertThat(status(ask(SERVER, 100))).as("a server's body while forty stop coming").isNotEqualTo(429);
            assertThat(status(trade(100))).as("a trade while forty stop coming").isEqualTo(201);
            Thread.sleep(100);
        }
    }

    /**
     * What comes of a body read before any credential past its first 8 KiB takes a visitors' share of its own: when that
     * is full, such a body is refused, and a trade of 8 KiB is not, nor a visitor's body with a token. The page cannot read
     * the refusal, as no refusal of a trade's body before its site key is known (RequestBodyLimitTest).
     */
    @Test
    void bodiesReadBeforeAnyCredentialTakeAShareOfTheirOwnPastTheirFirst8KiB() throws IOException {
        hold(FROM_THE_PAGE, TRADE, FREE + 32 * KIB);
        hold(FROM_THE_PAGE, TRADE, FREE + 32 * KIB);
        awaitVisitors(null, 64 * KIB);

        assertBusy(trade(FREE + 1), false);
        assertThat(status(trade(FREE))).as("a trade of 8 KiB takes no room").isEqualTo(201);
        assertThat(status(ask(asker("ten_a"), FREE + 1))).as("a visitor with a token has room").isNotEqualTo(429);

        held.removeFirst().close();
        awaitVisitors(null, 32 * KIB);
        assertThat(status(trade(20 * KIB))).isEqualTo(201);
    }

    /**
     * A trade's body that the Idempotency-Key's filter reads after the site key's, from the site key's copy, keeps its room
     * past its first 8 KiB until the request has read the last copy: while the key's claim waits, as it may for a
     * database connection, the body holds its room still.
     */
    @Test
    void aTradesBodyThatTwoFiltersReadHoldsItsRoomUntilTheRequestReadsIt() throws Exception {
        CountDownLatch claimed = new CountDownLatch(1);
        claimsWait = claimed;
        try {
            CompletableFuture<String> traded = CompletableFuture.supplyAsync(() -> {
                try {
                    return trade("Idempotency-Key: k-92-trade\r\n", FREE + 32 * KIB);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            awaitVisitors(null, 32 * KIB);

            claimed.countDown();
            assertThat(status(traded.get(10, TimeUnit.SECONDS))).isEqualTo(201);
        } finally {
            claimsWait = null;
            claimed.countDown();
        }
        awaitVisitors(null, 0);
    }

    /** A body gives its room back once it has been read, though its request goes on: here, as its answer streams. */
    @Test
    void aBodyGivesItsRoomBackOnceItIsRead() throws IOException {
        ANSWERS.outcome = TestApi.StandInAnswers.Outcome.NEVER_ENDS;

        streamInTwoParts(null);

        awaitServers("ten_test", 0);
    }

    /**
     * A body a filter reads first, here the Idempotency-Key's, gives its room back once the request has read the filter's
     * copy; so does a retry, which follows the first request's answer for as long as that streams.
     */
    @Test
    void aBodyReadTwiceGivesItsRoomBackOnceItsCopyIsRead() throws IOException {
        ANSWERS.outcome = TestApi.StandInAnswers.Outcome.NEVER_ENDS;

        String answer = streamInTwoParts("k-92");
        awaitServers("ten_test", 0);

        JOINS.put("k-92", answer);
        assertThat(streamInTwoParts("k-92")).as("the retry follows the first answer").isEqualTo(answer);
        awaitServers("ten_test", 0);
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
            case "server" -> SERVER;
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
        hold(asker("ten_a"), MESSAGES, FREE + 64 * KIB);
        awaitVisitors("ten_a", 64 * KIB);
        assertThat(status(ask(asker("ten_a"), FREE + 1))).isEqualTo(429);

        held.removeFirst().close();

        awaitVisitors("ten_a", 0);
        assertThat(status(ask(asker("ten_a"), FREE + 1))).isNotEqualTo(429);
    }

    private static void assertBusy(String answer, boolean readable) {
        assertThat(status(answer)).as(answer).isEqualTo(429);
        assertThat(answer).contains("application/problem+json").contains("\"code\":\"rate_limited\"").contains(BUSY);
        assertThat(header(answer, "Retry-After")).isEqualTo("1");
        assertThat(header(answer, "Access-Control-Allow-Origin")).isEqualTo(readable ? PAGE : null);
    }

    /** The headers of a browser with a token for an end user of the tenant's application: one of its visitors. */
    private static String asker(String tenant) {
        String token = TestApi.SESSION_TOKENS.issue(new SessionTokens.Session(tenant, "app_" + tenant.substring(4), "eu_92",
                SessionTokens.IdentityLevel.VERIFIED, List.of(), Map.of(), null)).token();
        return "Authorization: Bearer " + token + "\r\nOrigin: " + PAGE + "\r\n";
    }

    /** A message in conv_1 with these headers, its whole body this many bytes long. */
    private static String ask(String headers, int length) throws IOException {
        return send(headers, MESSAGES, json(length));
    }

    /** A trade of the site key, from the page, its whole body this many bytes long. */
    private static String trade(int length) throws IOException {
        return trade("", length);
    }

    /** A trade of the site key, from the page with these more headers, its whole body this many bytes long. */
    private static String trade(String headers, int length) throws IOException {
        String head = "{\"site_key\":\"" + TestApi.SITE_KEY + "\"";
        byte[] body = new byte[Math.max(length, head.length() + 1)];
        Arrays.fill(body, (byte) ' ');
        System.arraycopy(head.getBytes(UTF_8), 0, body, 0, head.length());
        body[body.length - 1] = '}';
        return send(FROM_THE_PAGE + headers, TRADE, body);
    }

    /**
     * A streamed ask of the server key's in conv_1, with a body of 64 KiB sent in two parts: all but its last byte,
     * which the test waits to see held past its first 8 KiB, then the rest. Returns the ID of the answer, once its
     * stream has started; the stream stays open until the test ends.
     */
    private String streamInTwoParts(@Nullable String idempotencyKey) throws IOException {
        Socket socket = socket();
        held.add(socket);
        OutputStream out = socket.getOutputStream();
        out.write(head(SERVER + "Accept: text/event-stream\r\n"
                + (idempotencyKey == null ? "" : "Idempotency-Key: " + idempotencyKey + "\r\n"), MESSAGES,
                "Transfer-Encoding: chunked\r\n").getBytes(ISO_8859_1));
        byte[] body = new byte[64 * KIB];
        Arrays.fill(body, (byte) ' ');
        byte[] start = "{\"text\":\"Hi\"".getBytes(UTF_8);
        System.arraycopy(start, 0, body, 0, start.length);
        body[body.length - 1] = '}';
        chunk(out, Arrays.copyOf(body, body.length - 1));
        awaitServers("ten_test", body.length - 1 - FREE);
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

    /** Waits until the bodies of the tenant's servers hold this much. */
    private static void awaitServers(String tenant, long bytes) {
        awaitHeld(() -> BodyRoom.servers(context, tenant), bytes, tenant + "'s servers");
    }

    /** Waits until the bodies of the tenant's visitors hold this much, or, for none, those read before any credential. */
    private static void awaitVisitors(@Nullable String tenant, long bytes) {
        awaitHeld(() -> BodyRoom.visitors(context, tenant), bytes,
                tenant == null ? "The bodies read before any credential" : tenant + "'s visitors");
    }

    /**
     * Waits, for up to 10 seconds, until the instance holds this much of some bodies. Only then does a test ask: a request
     * made while the held bodies are still being read could take room that they need.
     */
    private static void awaitHeld(LongSupplier held, long bytes, String whose) {
        long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        long now;
        while ((now = held.getAsLong()) != bytes) {
            assertThat(System.nanoTime() - end).as("%s hold %d bytes, not %d", whose, now, bytes).isNegative();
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
