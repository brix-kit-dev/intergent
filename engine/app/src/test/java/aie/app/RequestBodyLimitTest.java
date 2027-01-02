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
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.multipart.MultipartResolver;

/**
 * Point 85: a request's body is at most 1 MiB, whoever sends it, with a credential or none, and wherever it goes, and no
 * reader in the engine gets more of it than that. A body whose stated length is over the limit is refused before any of
 * it comes, a CORS preflight's too, and one sent without its length is refused once it passes the limit, both with 413
 * invalid_request. A client that asks before it sends a body is refused before it sends any. Tomcat's own readers of a
 * body, past the engine's filters, are held to the limit too: a form's is read up to about the limit, and a multipart
 * body not at all.
 */
class RequestBodyLimitTest {

    private static final int LIMIT = 1024 * 1024;
    /** A page the browser's paths answer, and the stand-in site key lists. */
    private static final String PAGE = "https://shop.example.com";
    private static final String MESSAGES = "/v1/conversations/conv_1/messages";
    private static final String WITH_KEY = "Authorization: Bearer " + TestApi.KEY + "\r\n";
    private static final Pattern STATUS = Pattern.compile("^HTTP/1\\.1 (\\d{3}) ");

    private static ConfigurableApplicationContext context;
    private static int port;

    /** Who sends the request, and to where. */
    enum Sender {
        /** A host's server, the case that point 85 found: no Idempotency-Key, so only Spring reads the body. */
        SERVER_KEY("POST", MESSAGES, WITH_KEY, false, false),
        /** The same with an Idempotency-Key, whose filter reads the body first. */
        SERVER_KEY_WITH_IDEMPOTENCY_KEY("POST", MESSAGES, WITH_KEY + "Idempotency-Key: k-85\r\n", false, false),
        /**
         * A server key put in a page by mistake. The page reads a refusal that comes before the key is checked, as it
         * reads one for a bad key, but none after the key passed, as it reads no answer to a server key (S-5).
         */
        SERVER_KEY_IN_A_PAGE("POST", MESSAGES, WITH_KEY + "Idempotency-Key: k-85-page\r\nOrigin: " + PAGE + "\r\n", true,
                false),
        /** Anyone at all, with no credential. */
        NOBODY("POST", MESSAGES, "", false, false),
        /** A browser with its session token, whose page may read every answer on its paths. */
        BROWSER("POST", MESSAGES, "Authorization: Bearer " + TestApi.sessionToken("eu_85") + "\r\nOrigin: " + PAGE + "\r\n",
                true, true),
        /**
         * A browser that trades a site key for a token: its filter reads the body before any credential is known, so
         * the body may be no more than 64 KiB (point 92).
         */
        SITE_KEY("POST", "/v1/anonymous-sessions", "Origin: " + PAGE + "\r\n", false, false),
        /** A CORS preflight. A browser sends none with a body, so one that states a body is refused like any other. */
        PREFLIGHT("OPTIONS", MESSAGES, "Origin: " + PAGE + "\r\nAccess-Control-Request-Method: POST\r\n", true, false);

        final String method;
        final String path;
        final String headers;
        /** Whether the page may read a refusal that comes before the credential is checked. */
        final boolean readableBefore;
        /** Whether the page may read a refusal that comes after the credential passed. */
        final boolean readableAfter;

        Sender(String method, String path, String headers, boolean readableBefore, boolean readableAfter) {
            this.method = method;
            this.path = path;
            this.headers = headers;
            this.readableBefore = readableBefore;
            this.readableAfter = readableAfter;
        }

        /** The largest body it may send, as the refusal says it. */
        String limit() {
            return this == SITE_KEY ? "64 KiB" : "1 MiB";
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

    /** The server answers before the body comes: none of it has been sent. */
    @ParameterizedTest
    @EnumSource(Sender.class)
    void aStatedLengthOverTheLimitIsRefusedBeforeAnyOfTheBodyComes(Sender sender) throws IOException {
        String answer = exchange(sender, "Content-Length: " + (LIMIT + 1) + "\r\n", new byte[0], false);

        assertRefused(answer, sender, sender.readableBefore);
    }

    /**
     * Counted as it is read: refused once it passes the limit, though its end never comes. Nothing reads the body of a
     * request without any credential, or of a preflight: each is answered without it, as ever.
     */
    @ParameterizedTest
    @EnumSource(value = Sender.class, names = {"NOBODY", "PREFLIGHT"}, mode = EnumSource.Mode.EXCLUDE)
    void aBodyWithoutItsLengthIsRefusedOnceItPassesTheLimit(Sender sender) throws IOException {
        String answer = exchange(sender, "Transfer-Encoding: chunked\r\n", chunked(text(LIMIT + 1), false), false);

        assertRefused(answer, sender, sender.readableAfter);
    }

    /** The limit is the limit: a body of exactly 1 MiB, with its length or without, is read and judged on what it holds. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBodyOfExactlyTheLimitIsRead(boolean stated) throws IOException {
        String answer = stated
                ? exchange(Sender.SERVER_KEY, "Content-Length: " + LIMIT + "\r\n", text(LIMIT), true)
                : exchange(Sender.SERVER_KEY, "Transfer-Encoding: chunked\r\n", chunked(text(LIMIT), true), true);

        assertThat(status(answer)).isEqualTo(400);
        assertThat(answer).contains("\"code\":\"invalid_request\"").doesNotContain("1 MiB");
    }

    /** The trade of a site key takes a body of 64 KiB, with its length or without, and refuses one byte more (point 92). */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTradeOfASiteKeyTakesABodyOf64KiBAtMost(boolean stated) throws IOException {
        int limit = 64 * 1024;
        String read = stated
                ? exchange(Sender.SITE_KEY, "Content-Length: " + limit + "\r\n", trade(limit), true)
                : exchange(Sender.SITE_KEY, "Transfer-Encoding: chunked\r\n", chunked(trade(limit), true), true);
        String refused = stated
                ? exchange(Sender.SITE_KEY, "Content-Length: " + (limit + 1) + "\r\n", new byte[0], false)
                : exchange(Sender.SITE_KEY, "Transfer-Encoding: chunked\r\n", chunked(trade(limit + 1), false), false);

        assertThat(status(read)).as(read).isEqualTo(201);
        assertRefused(refused, Sender.SITE_KEY, false);
    }

    /**
     * A client may ask before it sends a body (Expect: 100-continue). It is told to go on only once the engine reads the
     * body, so a body over the limit is refused before the client sends any of it, and is never asked for.
     */
    @Test
    void aClientThatAsksFirstIsRefusedBeforeItSendsTheBody() throws IOException {
        try (Socket socket = socket()) {
            send(socket, Sender.SERVER_KEY, "Expect: 100-continue\r\nContent-Length: " + (LIMIT + 1) + "\r\n");

            assertRefused(answer(socket.getInputStream()), Sender.SERVER_KEY, false);
        }
    }

    /** One whose body the engine reads is told to go on, and its body is read as ever. */
    @Test
    void aClientThatAsksFirstIsToldToGoOnOnceItsBodyIsRead() throws IOException {
        byte[] body = "{\"text\":[]}".getBytes(UTF_8);
        try (Socket socket = socket()) {
            send(socket, Sender.SERVER_KEY, "Expect: 100-continue\r\nContent-Length: " + body.length + "\r\n");
            assertThat(status(answer(socket.getInputStream()))).isEqualTo(100);
            socket.getOutputStream().write(body);

            String answer = answer(socket.getInputStream());
            assertThat(status(answer)).as(answer).isEqualTo(400);
            assertThat(answer).contains("text");
        }
    }

    /** Tomcat would read a multipart body past the filters, so Spring has no reader for one. UploadFilter reads that of a file. */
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

    /**
     * Tomcat holds at most 8,192 connections, its own default, set so that it stays, and reads one request at a time on
     * each, as it speaks HTTP/1.1 alone, with no upgrade to HTTP/2, whose streams would read many: so the connections
     * bound the first 8 KiB of the bodies, which take no room (point 92).
     */
    @Test
    void tomcatHoldsAtMost8192ConnectionsEachReadingOneBodyAtATime() {
        Connector connector = ((TomcatWebServer) ((ServletWebServerApplicationContext) context).getWebServer())
                .getTomcat().getConnector();

        assertThat(connector.getProperty("maxConnections")).isEqualTo(8192);
        assertThat(connector.getProtocolHandler()).isInstanceOf(AbstractHttp11Protocol.class);
        assertThat(connector.findUpgradeProtocols()).isEmpty();
    }

    private static void assertRefused(String answer, Sender sender, boolean readable) {
        assertThat(status(answer)).as(answer).isEqualTo(413);
        assertThat(answer).contains("application/problem+json").contains("\"code\":\"invalid_request\"")
                .contains("The body may be at most " + sender.limit());
        if (readable) {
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

    /** A trade of the site key, in a JSON body of exactly this many bytes, padded with spaces. */
    private static byte[] trade(int length) {
        byte[] start = ("{\"site_key\":\"" + TestApi.SITE_KEY + "\"").getBytes(UTF_8);
        byte[] body = new byte[length];
        Arrays.fill(body, (byte) ' ');
        System.arraycopy(start, 0, body, 0, start.length);
        body[length - 1] = '}';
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
    private static String exchange(Sender sender, String framing, byte[] body, boolean whole) throws IOException {
        try (Socket socket = socket()) {
            send(socket, sender, framing);
            OutputStream out = socket.getOutputStream();
            out.write(body);
            out.flush();
            if (whole) {
                socket.shutdownOutput();
            }
            return answer(socket.getInputStream());
        }
    }

    private static Socket socket() throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(10_000);
        return socket;
    }

    /** The request's head, with how its body is framed. */
    private static void send(Socket socket, Sender sender, String framing) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write((sender.method + " " + sender.path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n"
                + sender.headers + framing + "\r\n").getBytes(ISO_8859_1));
        out.flush();
    }

    /** The next answer's head and its body, by its Content-Length or its chunks. An interim answer and 204 have no body. */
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
        if (status(text) < 200 || status(text) == 204) {
            return text;
        }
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
