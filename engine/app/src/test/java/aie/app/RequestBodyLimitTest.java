package aie.app;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.multipart.MultipartResolver;

/**
 * Point 85: a request's body is at most 1 MiB, whoever sends it, with a credential or none, and wherever it goes, and no
 * layer reads more of it than that. A body whose stated length is over the limit is refused before any of it comes, and
 * one sent without its length is refused once it passes the limit, both with 413 invalid_request. Tomcat's own readers
 * of a body, past the engine's filters, keep to the limit too: a form's is read up to it, and a multipart body not at all.
 */
class RequestBodyLimitTest {

    private static final int LIMIT = 1024 * 1024;
    /** A page the browser's paths answer, and the stand-in site key lists. */
    private static final String PAGE = "https://shop.example.com";
    private static final Pattern STATUS = Pattern.compile("^HTTP/1\\.1 (\\d{3}) ");

    private static ConfigurableApplicationContext context;
    private static int port;

    /** Who sends the request, and to where. */
    enum Sender {
        /** A host's server, the case that point 85 found: no Idempotency-Key, so only Spring reads the body. */
        SERVER_KEY("/v1/conversations/conv_1/messages", "Authorization: Bearer " + TestApi.KEY + "\r\n", false),
        /** The same with an Idempotency-Key, whose filter reads the body first. */
        SERVER_KEY_WITH_IDEMPOTENCY_KEY("/v1/conversations/conv_1/messages",
                "Authorization: Bearer " + TestApi.KEY + "\r\nIdempotency-Key: k-85\r\n", false),
        /** Anyone at all, with no credential. */
        NOBODY("/v1/conversations/conv_1/messages", "", false),
        /** A browser with its session token, whose page may read every answer on its paths. */
        BROWSER("/v1/conversations/conv_1/messages",
                "Authorization: Bearer " + TestApi.sessionToken("eu_85") + "\r\nOrigin: " + PAGE + "\r\n", true),
        /** A browser that trades a site key for a token: its filter reads the body before any credential is known. */
        SITE_KEY("/v1/anonymous-sessions", "Origin: " + PAGE + "\r\n", false);

        final String path;
        final String headers;
        /** Whether the page may read the refusal. */
        final boolean readable;

        Sender(String path, String headers, boolean readable) {
            this.path = path;
            this.headers = headers;
            this.readable = readable;
        }
    }

    @BeforeAll
    static void start() {
        context = TestApi.start("--server.port=0");
        port = TestApi.port(context);
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    /** The server answers before the body comes: nothing of it is sent, and nothing waits for it. */
    @ParameterizedTest
    @EnumSource(Sender.class)
    void aStatedLengthOverTheLimitIsRefusedBeforeAnyOfTheBodyComes(Sender sender) throws IOException {
        String answer = exchange(sender, "Content-Length: " + (LIMIT + 1) + "\r\n", new byte[0], false);

        assertRefused(answer, sender);
    }

    /**
     * Counted as it is read: refused once it passes the limit, though its end never comes. A request without any
     * credential is refused before anything reads its body, so it gets 401 as ever, and the limit is not in question.
     */
    @ParameterizedTest
    @EnumSource(value = Sender.class, names = "NOBODY", mode = EnumSource.Mode.EXCLUDE)
    void aBodyWithoutItsLengthIsRefusedOnceItPassesTheLimit(Sender sender) throws IOException {
        String answer = exchange(sender, "Transfer-Encoding: chunked\r\n", chunked(text(LIMIT + 1), false), false);

        assertRefused(answer, sender);
    }

    /** The limit is the limit: a body of exactly 1 MiB, sent without its length, is read and judged on what it holds. */
    @Test
    void aBodyOfExactlyTheLimitIsRead() throws IOException {
        String answer = exchange(Sender.SERVER_KEY, "Transfer-Encoding: chunked\r\n", chunked(text(LIMIT), true), true);

        assertThat(status(answer)).isEqualTo(400);
        assertThat(answer).contains("\"code\":\"invalid_request\"").doesNotContain("1 MiB");
    }

    /** No operation takes a multipart body, so Spring has no reader for one: Tomcat would read it past the filters. */
    @Test
    void noMultipartBodyIsRead() {
        assertThat(context.getBeanProvider(MultipartResolver.class).getIfAvailable()).isNull();
    }

    /** Tomcat reads a form's body itself, when its parameters are asked for, past the filters: only up to the limit. */
    @Test
    void tomcatReadsAFormUpToTheLimit() {
        Connector connector = ((TomcatWebServer) ((ServletWebServerApplicationContext) context).getWebServer())
                .getTomcat().getConnector();

        assertThat(connector.getMaxPostSize()).isEqualTo(LIMIT);
    }

    private static void assertRefused(String answer, Sender sender) {
        assertThat(status(answer)).as(answer).isEqualTo(413);
        assertThat(answer).contains("application/problem+json").contains("\"code\":\"invalid_request\"")
                .contains("The body may be at most 1 MiB");
        if (sender.readable) {
            assertThat(header(answer, "Access-Control-Allow-Origin")).isEqualTo(PAGE);
        } else {
            assertThat(header(answer, "Access-Control-Allow-Origin")).isNull();
        }
    }

    /** A JSON body of exactly this many bytes, its text as long as the body allows. */
    private static byte[] text(int length) {
        String head = "{\"text\":\"";
        String tail = "\"}";
        byte[] body = new byte[length];
        Arrays.fill(body, (byte) 'x');
        System.arraycopy(head.getBytes(UTF_8), 0, body, 0, head.length());
        System.arraycopy(tail.getBytes(UTF_8), 0, body, length - tail.length(), tail.length());
        return body;
    }

    /** The body in chunks of 64 KiB, with or without the last chunk that ends it. */
    private static byte[] chunked(byte[] body, boolean ended) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int at = 0; at < body.length; at += 64 * 1024) {
            int size = Math.min(64 * 1024, body.length - at);
            out.writeBytes((Integer.toHexString(size) + "\r\n").getBytes(ISO_8859_1));
            out.write(body, at, size);
            out.writeBytes("\r\n".getBytes(ISO_8859_1));
        }
        if (ended) {
            out.writeBytes("0\r\n\r\n".getBytes(ISO_8859_1));
        }
        return out.toByteArray();
    }

    /**
     * Sends the request's head and what there is of its body, and reads the answer as far as its body's end. The socket
     * stays open meanwhile, unless the body is all there, so the server cannot take the end of the input for the end of
     * the body: an answer that waits for the rest of the body runs out of time here.
     */
    private static String exchange(Sender sender, String length, byte[] body, boolean whole) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST " + sender.path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n"
                    + sender.headers + length + "\r\n").getBytes(ISO_8859_1));
            out.write(body);
            out.flush();
            if (whole) {
                socket.shutdownOutput();
            }
            return answer(socket.getInputStream());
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
        Matcher status = STATUS.matcher(answer);
        assertThat(status.find()).as(answer).isTrue();
        return Integer.parseInt(status.group(1));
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
