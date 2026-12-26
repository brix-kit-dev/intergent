package aie.adapters.modelopenai;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An OpenAI-compatible API on a local socket, for the adapter's contract tests (A-9). It answers each request as its
 * {@link Script} says, in plain HTTP/1.1 with a chunked event stream, as the real API streams.
 *
 * <p>It is a socket and not the JDK's HTTP server, because it must see the client hang up while it sends nothing, not even
 * its headers, as a model that still thinks does: once a request is read, the client sends nothing more, so a read that
 * ends tells that the client has gone. So does a write that fails.
 */
final class FakeOpenAi implements AutoCloseable {

    /** One request the fake took, and what became of it. */
    static final class Exchange {

        final String method;
        final String path;
        final Map<String, List<String>> headers;
        final String body;
        private final CountDownLatch gone = new CountDownLatch(1);
        private final AtomicInteger sent = new AtomicInteger();
        private volatile long goneAt;
        private volatile boolean finished;

        Exchange(String method, String path, Map<String, List<String>> headers, String body) {
            this.method = method;
            this.path = path;
            this.headers = headers;
            this.body = body;
        }

        /** The first value of a header, by its name in any case, or null. */
        String header(String name) {
            List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
            return values == null ? null : values.getFirst();
        }

        /** Whether the client hung up before the answer ended, waiting for it up to the given time. */
        boolean awaitGone(Duration within) throws InterruptedException {
            return gone.await(within.toNanos(), TimeUnit.NANOSECONDS);
        }

        boolean isGone() {
            return gone.getCount() == 0;
        }

        /** When the client hung up, as System.nanoTime; only once it has. */
        long goneAt() {
            return goneAt;
        }

        /** How many pieces the fake sent. */
        int sent() {
            return sent.get();
        }

        private void left() {
            if (!finished && gone.getCount() > 0) {
                goneAt = System.nanoTime();
                gone.countDown();
            }
        }
    }

    /** How the fake answers one request. Each setting returns the script, so that a test can chain them. */
    static final class Script {

        private int status = 200;
        private String error;
        /** Whether the answer is the body as it is, whatever its status, with no stream. */
        private boolean whole;
        /** Whether the fake hangs up on the request without a word, not even a status. */
        private boolean hangUp;
        private final Map<String, String> statusHeaders = new LinkedHashMap<>();
        private List<String> pieces = List.of();
        private Duration think = Duration.ZERO;
        private Duration delay = Duration.ZERO;
        private int stallAfter = -1;
        private Duration stall = Duration.ZERO;
        private int breakAfter = -1;
        private int errorAfter = -1;
        private String errorEvent;
        private String finish = "stop";
        private long[] usage;
        private String details = "";
        private String rawChunk;

        /** A stream of these pieces, ending as stop, with no usage unless asked for. */
        static Script stream(String... pieces) {
            Script script = new Script();
            script.pieces = List.of(pieces);
            return script;
        }

        /** An answer of this status with an error body as OpenAI writes it, with no stream. */
        static Script status(int status, String code, String type) {
            Script script = new Script();
            script.status = status;
            script.error = "{\"error\":{\"message\":\"Incorrect API key provided: sk-fake********************1234. You can"
                    + " find your API key at the usual place.\",\"type\":" + quoted(type) + ",\"param\":null,\"code\":"
                    + quoted(code) + "}}";
            return script;
        }

        /**
         * An answer of this status with this body as it is, as application/json, with no stream: a list of models, say,
         * for a check of a key. With a {@link #delay}, it waits that long after each byte of the body.
         */
        static Script json(int status, String body) {
            Script script = new Script();
            script.status = status;
            script.error = body;
            script.whole = true;
            return script;
        }

        /** A redirect of this status to there, with no body. */
        static Script redirect(int status, URI location) {
            return json(status, "").header("Location", location.toString());
        }

        /** Hangs up on the request at once, without a word, as a service that drops the connection. */
        static Script hangUp() {
            Script script = new Script();
            script.hangUp = true;
            return script;
        }

        /** Sends nothing, not even the headers, for this long first, as a model that thinks. */
        Script think(Duration time) {
            think = time;
            return this;
        }

        /** Waits this long after each piece. */
        Script delay(Duration time) {
            delay = time;
            return this;
        }

        /** Sends nothing for this long after that many pieces. */
        Script stallAfter(int count, Duration time) {
            stallAfter = count;
            stall = time;
            return this;
        }

        /** Breaks off the connection after that many pieces, with no end to the stream. */
        Script breakAfter(int count) {
            breakAfter = count;
            return this;
        }

        /** Sends an error event in the stream after that many pieces, as OpenAI does for a failure under way. */
        Script errorAfter(int count) {
            errorAfter = count;
            errorEvent = "{\"error\":{\"message\":\"The server had an error while processing your request.\","
                    + "\"type\":\"server_error\",\"param\":null,\"code\":null}}";
            return this;
        }

        /** Ends the stream with this finish reason, or with none. */
        Script finish(String reason) {
            finish = reason;
            return this;
        }

        /** Sends the usage as the stream's last chunk, as stream_options.include_usage asks for. */
        Script usage(long input, long output) {
            usage = new long[] {input, output};
            return this;
        }

        /** Tells these details of the usage's input too, as they are, such as what the service's cache held of it. */
        Script inputDetails(String json) {
            details = ",\"prompt_tokens_details\":" + json;
            return this;
        }

        /** Sends this text as a chunk before the pieces, as it is. */
        Script raw(String chunk) {
            rawChunk = chunk;
            return this;
        }

        /** Adds a header to an answer of a status. */
        Script header(String name, String value) {
            statusHeaders.put(name, value);
            return this;
        }

        private void play(Exchange exchange, OutputStream out) throws IOException, InterruptedException {
            if (hangUp) {
                exchange.finished = true;
                return;
            }
            if (!think.isZero() && exchange.awaitGone(think)) {
                return;
            }
            if (status != 200 || whole) {
                // A body that trickles is not finished until its last byte, so that the fake hears the client hang up.
                boolean trickles = whole && !delay.isZero();
                exchange.finished = !trickles;
                byte[] body = error.getBytes(StandardCharsets.UTF_8);
                StringBuilder head = new StringBuilder("HTTP/1.1 " + status + " Fake\r\nContent-Type: application/json\r\n"
                        + "Content-Length: " + body.length + "\r\nConnection: close\r\n");
                statusHeaders.forEach((name, value) -> head.append(name).append(": ").append(value).append("\r\n"));
                out.write(head.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
                if (!trickles) {
                    out.write(body);
                    out.flush();
                    return;
                }
                for (byte b : body) {
                    out.write(b);
                    out.flush();
                    if (exchange.awaitGone(delay)) {
                        return;
                    }
                }
                exchange.finished = true;
                return;
            }
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nTransfer-Encoding: chunked\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            if (rawChunk != null) {
                event(out, rawChunk);
            }
            for (int i = 0; i <= pieces.size(); i++) {
                if (i == stallAfter && exchange.awaitGone(stall)) {
                    return;
                }
                if (i == breakAfter) {
                    exchange.finished = true;
                    return;
                }
                if (i == errorAfter) {
                    exchange.finished = true;
                    event(out, errorEvent);
                    end(out);
                    return;
                }
                if (i == pieces.size()) {
                    break;
                }
                event(out, chunk("{\"content\":" + quoted(pieces.get(i)) + "}", null));
                exchange.sent.incrementAndGet();
                if (!delay.isZero() && exchange.awaitGone(delay)) {
                    return;
                }
            }
            exchange.finished = true;
            if (finish != null) {
                event(out, chunk("{}", finish));
            }
            if (usage != null) {
                event(out, "{\"id\":\"chatcmpl-fake\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-test\","
                        + "\"choices\":[],\"usage\":{\"prompt_tokens\":" + usage[0] + ",\"completion_tokens\":" + usage[1]
                        + ",\"total_tokens\":" + (usage[0] + usage[1]) + details + "}}");
            }
            event(out, "[DONE]");
            end(out);
        }

        private static String chunk(String delta, String finishReason) {
            return "{\"id\":\"chatcmpl-fake\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-test\","
                    + "\"choices\":[{\"index\":0,\"delta\":" + delta + ",\"finish_reason\":" + quoted(finishReason) + "}]}";
        }

        private static void event(OutputStream out, String data) throws IOException {
            byte[] bytes = ("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8);
            out.write((Integer.toHexString(bytes.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(bytes);
            out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }

        private static void end(OutputStream out) throws IOException {
            out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
    }

    private final ServerSocket server;
    private final BlockingQueue<Script> scripts = new LinkedBlockingQueue<>();
    private final List<Exchange> exchanges = new CopyOnWriteArrayList<>();
    private volatile Script always;

    FakeOpenAi() throws IOException {
        server = new ServerSocket(0, 200, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().name("fake-openai").start(this::accept);
    }

    /** The API's address, as the adapter takes it. */
    URI baseUrl() {
        return URI.create("http://127.0.0.1:" + server.getLocalPort() + "/v1");
    }

    /** Answers the next request this way, after the ones already given. */
    FakeOpenAi then(Script script) {
        scripts.add(script);
        return this;
    }

    /** Answers every request this way once the scripts given one by one are used up. */
    FakeOpenAi always(Script script) {
        always = script;
        return this;
    }

    /** The requests so far, in the order they came. */
    List<Exchange> exchanges() {
        return List.copyOf(exchanges);
    }

    /** Waits for the request of that number, counting from 0. */
    Exchange exchange(int number, Duration within) throws InterruptedException {
        long until = System.nanoTime() + within.toNanos();
        while (exchanges.size() <= number) {
            if (System.nanoTime() - until >= 0) {
                throw new AssertionError("The fake API had " + exchanges.size() + " request(s), not " + (number + 1));
            }
            Thread.sleep(5);
        }
        return exchanges.get(number);
    }

    @Override
    public void close() throws IOException {
        server.close();
    }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                Thread.ofVirtual().name("fake-openai-call").start(() -> serve(socket));
            } catch (IOException closed) {
                return;
            }
        }
    }

    private void serve(Socket socket) {
        Exchange exchange = null;
        try {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            String[] start = line(in).split(" ");
            Map<String, List<String>> headers = new LinkedHashMap<>();
            for (String header = line(in); !header.isEmpty(); header = line(in)) {
                int colon = header.indexOf(':');
                headers.computeIfAbsent(header.substring(0, colon).trim().toLowerCase(Locale.ROOT), name -> new ArrayList<>())
                        .add(header.substring(colon + 1).trim());
            }
            List<String> length = headers.getOrDefault("content-length", List.of("0"));
            String body = new String(in.readNBytes(Integer.parseInt(length.getFirst())), StandardCharsets.UTF_8);
            Exchange taken = new Exchange(start[0], start[1], headers, body);
            exchange = taken;
            exchanges.add(taken);
            Thread.ofVirtual().name("fake-openai-ear").start(() -> listen(in, taken));
            Script script = scripts.poll();
            (script != null ? script : always).play(taken, socket.getOutputStream());
        } catch (IOException hungUp) {
            // A write failed, so the client has gone, whether or not the ear has heard it yet: on a busy machine the
            // write can fail first, and the finally below would then hide the hang-up from the ear.
            if (exchange != null) {
                exchange.left();
            }
        } catch (InterruptedException | RuntimeException ended) {
            // The test ended: nothing more to send.
        } finally {
            // Finished before the socket closes, so that the fake's own close does not count as the client's.
            if (exchange != null) {
                exchange.finished = true;
            }
            try {
                socket.close();
            } catch (IOException ignored) {
                // Closed already.
            }
        }
    }

    /** Waits for the client to hang up: once a request is read, it sends nothing more, so a read only ends when it goes. */
    private static void listen(InputStream in, Exchange exchange) {
        try {
            while (in.read() >= 0) {
                // A client never sends more after its request, but should it, the fake reads past it.
            }
        } catch (IOException closed) {
            // Closed by the client, or by the fake once its answer ended; finished tells which.
        }
        exchange.left();
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int read = in.read(); read != '\n'; read = in.read()) {
            if (read < 0) {
                throw new IOException("The client left in the middle of its request");
            }
            if (read != '\r') {
                bytes.write(read);
            }
        }
        return bytes.toString(StandardCharsets.US_ASCII);
    }

    private static String quoted(String text) {
        if (text == null) {
            return "null";
        }
        StringBuilder quoted = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            switch (c) {
                case '"' -> quoted.append("\\\"");
                case '\\' -> quoted.append("\\\\");
                case '\n' -> quoted.append("\\n");
                default -> {
                    if (c < 0x20) {
                        quoted.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        quoted.append(c);
                    }
                }
            }
        }
        return quoted.append('"').toString();
    }
}
