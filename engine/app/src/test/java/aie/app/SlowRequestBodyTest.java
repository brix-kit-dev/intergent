package aie.app;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import aie.http.BodyLimits;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.time.Duration;
import java.util.Locale;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Point 92: a request's body must have come within the deadline of its head, here 1 second, without a pause of more
 * than half that. One that has not is refused with 408, so a body that stops coming, or comes a byte at a time, holds
 * the instance's room for bodies no longer than that. A body that comes in time, in pieces, is read as ever.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SlowRequestBodyTest {

    private static final BodyLimits LIMITS = new BodyLimits(BodyLimits.DEFAULT.room(), Duration.ofSeconds(1));
    private static final String PAGE = "https://shop.example.com";
    private static final String SLOW = "The body must arrive within 1 second, with no pause of 500 milliseconds";

    private static ConfigurableApplicationContext context;
    private static int port;

    /**
     * Who sends the body, and so who reads it: Spring, the Idempotency-Key's filter or the site key's. Only a browser's
     * page, with its token, may read the refusal, as it may read every answer on its paths.
     */
    enum Sender {
        SERVER_KEY("/v1/conversations/conv_1/messages", "Authorization: Bearer " + TestApi.KEY + "\r\n", false),
        SERVER_KEY_WITH_IDEMPOTENCY_KEY("/v1/conversations/conv_1/messages",
                "Authorization: Bearer " + TestApi.KEY + "\r\nIdempotency-Key: k-92\r\n", false),
        BROWSER("/v1/conversations/conv_1/messages",
                "Authorization: Bearer " + TestApi.sessionToken("eu_92") + "\r\nOrigin: " + PAGE + "\r\n", true),
        SITE_KEY("/v1/anonymous-sessions", "Origin: " + PAGE + "\r\n", false);

        final String path;
        final String headers;
        final boolean readable;

        Sender(String path, String headers, boolean readable) {
            this.path = path;
            this.headers = headers;
            this.readable = readable;
        }
    }

    @BeforeAll
    static void start() {
        context = TestApi.start(LIMITS, "--server.port=0");
        port = TestApi.port(context);
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    /** It stops after its first piece: refused once it has paused for half the deadline. */
    @ParameterizedTest
    @EnumSource(Sender.class)
    void aBodyThatStopsComingIsRefused(Sender sender) throws IOException {
        try (Socket socket = socket()) {
            long start = System.nanoTime();
            send(socket, sender, "{\"text\":\"");

            assertSlow(answer(socket.getInputStream()), start, sender);
        }
    }

    /** A byte every tenth of a second never pauses for long, so it is the deadline that ends it. */
    @ParameterizedTest
    @EnumSource(Sender.class)
    void aBodyThatComesAByteAtATimeIsRefusedAtTheDeadline(Sender sender) throws Exception {
        try (Socket socket = socket()) {
            long start = System.nanoTime();
            send(socket, sender, "{\"text\":\"");
            Thread trickle = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Thread.sleep(100);
                        socket.getOutputStream().write("1\r\nx\r\n".getBytes(ISO_8859_1));
                        socket.getOutputStream().flush();
                    }
                } catch (IOException | InterruptedException e) {
                    // The server closed the connection, or the test ended.
                }
            });
            try {
                assertSlow(answer(socket.getInputStream()), start, sender);
            } finally {
                trickle.interrupt();
            }
        }
    }

    /** Three pieces a tenth of a second apart: in time, so it is read and judged on what it holds. */
    @ParameterizedTest
    @EnumSource(Sender.class)
    void aBodyThatComesInPiecesInTimeIsRead(Sender sender) throws Exception {
        try (Socket socket = socket()) {
            send(socket, sender, "{\"text\":");
            OutputStream out = socket.getOutputStream();
            for (String piece : new String[] {"5\r\n\"Hi\"}\r\n", "0\r\n\r\n"}) {
                Thread.sleep(100);
                out.write(piece.getBytes(ISO_8859_1));
                out.flush();
            }

            String answer = answer(socket.getInputStream());
            assertThat(status(answer)).as(answer).isNotEqualTo(408);
            assertThat(answer).doesNotContain(SLOW);
        }
    }

    private static void assertSlow(String answer, long start, Sender sender) {
        assertThat(status(answer)).as(answer).isEqualTo(408);
        assertThat(answer).contains("application/problem+json").contains("\"code\":\"invalid_request\"").contains(SLOW);
        assertThat(header(answer, "Access-Control-Allow-Origin")).as(answer).isEqualTo(sender.readable ? PAGE : null);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("refused about when the deadline passed")
                .isLessThan(Duration.ofSeconds(4));
    }

    private static Socket socket() throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(10_000);
        return socket;
    }

    /** The request's head, and the first piece of its body in a chunk of its own. */
    private static void send(Socket socket, Sender sender, String first) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(("POST " + sender.path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n" + sender.headers
                + "Transfer-Encoding: chunked\r\n\r\n").getBytes(ISO_8859_1));
        byte[] piece = first.getBytes(UTF_8);
        out.write((Integer.toHexString(piece.length) + "\r\n").getBytes(ISO_8859_1));
        out.write(piece);
        out.write("\r\n".getBytes(ISO_8859_1));
        out.flush();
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
