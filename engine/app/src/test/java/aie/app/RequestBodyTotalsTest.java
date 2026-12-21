package aie.app;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Point 92: an instance holds no more of the request bodies than its limits, and refuses a body it has no room for at
 * once, with 429 and Retry-After, rather than run out of memory. A body's bytes count from when they are read until its
 * request ends, so a body that stops coming holds what came of it: that is how these tests take room. Here the callers'
 * bodies may hold 256 KiB together, one tenant's half of that, and the bodies read before any credential, which only the
 * trade of a site key for a token is, 64 KiB.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RequestBodyTotalsTest {

    private static final int KIB = 1024;
    private static final BodyLimits LIMITS = new BodyLimits(256 * KIB, 64 * KIB, Duration.ofMinutes(1));
    private static final String MESSAGES = "/v1/conversations/conv_1/messages";
    private static final String TRADE = "/v1/anonymous-sessions";
    /** A page the stand-in site key lists. */
    private static final String PAGE = "https://shop.example.com";
    private static final String BUSY = "This instance holds as many request bodies as it may, so try again after Retry-After";

    private static ConfigurableApplicationContext context;
    private static int port;

    /** The connections a test keeps open, each with a body that stopped coming. */
    private final List<Socket> held = new ArrayList<>();

    @BeforeAll
    static void start() {
        context = TestApi.start(LIMITS, "--server.port=0");
        port = TestApi.port(context);
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    /** The bodies a test held end with their connections, and give their room back for the next test. */
    @AfterEach
    void letGo() throws IOException {
        for (Socket socket : held) {
            socket.close();
        }
        held.clear();
        awaitHeld("ten_a", 0);
        awaitHeld("ten_b", 0);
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

    /** No one can take the callers' room before any credential is known: those bodies have their own. */
    @Test
    void bodiesReadBeforeAnyCredentialHoldNoMoreThanTheirOwnRoom() throws IOException {
        hold("Origin: " + PAGE + "\r\n", TRADE, 32 * KIB - 1);
        hold("Origin: " + PAGE + "\r\n", TRADE, 32 * KIB - 1);
        awaitHeld(null, 64 * KIB - 2);

        assertBusy(trade(100), false);
        assertThat(status(ask("ten_a", KIB))).as("the callers have their room").isNotEqualTo(429);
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
     * Waits, for up to 10 seconds, until the instance holds this much of the tenant's bodies, or of those read before any
     * credential when it is null. Only then does a test ask: a request made while the held bodies are still being read
     * could take room that they need.
     */
    private static void awaitHeld(@Nullable String tenant, long bytes) {
        long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        long now;
        while ((now = BodyRoom.held(context, tenant)) != bytes) {
            assertThat(System.nanoTime() - end).as("%s holds %d bytes, not %d", tenant, now, bytes).isNegative();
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
