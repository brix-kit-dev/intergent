package aie.adapters.modelanthropic;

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
 * Anthropic's Messages API on a local socket, for the adapter's contract tests (A-9). It answers each request as its
 * {@link Script} says, with an event stream of named events as the real API streams, but in plain HTTP/1.1, where the
 * library speaks HTTP/2 to the real one.
 *
 * <p>It is a socket and not the JDK's HTTP server, because it must see the client hang up while it sends nothing, not even
 * its headers, as a service that keeps a request waiting: once a request is read, the client sends nothing more, so a
 * read that ends tells that the client has gone. So does a write that fails.
 */
final class FakeAnthropic implements AutoCloseable {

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
        private String finish = "end_turn";
        private String stopDetails;
        private long input = 11;
        private long outputAtStart = 1;
        private Long output;
        private String deltaUsage;
        private String startUsage;
        private final List<String[]> raw = new ArrayList<>();

        /** A stream of these pieces, ending as end_turn, with 11 tokens in and as many out as there are pieces. */
        static Script stream(String... pieces) {
            Script script = new Script();
            script.pieces = List.of(pieces);
            return script;
        }

        /** An answer of this status with an error body as Anthropic writes it, with no stream. */
        static Script status(int status, String type, String code) {
            Script script = new Script();
            script.status = status;
            script.error = "{\"type\":\"error\",\"error\":{\"type\":" + quoted(type) + ",\"message\":\"messages.0: the private"
                    + " question 'a private question' is not allowed\"" + (code == null ? ""
                    : ",\"details\":{\"error_code\":" + quoted(code) + "}") + "},\"request_id\":\"req_fake\"}";
            return script;
        }

        /** A redirect of this status to that address, with no body, as a service that moved would answer. */
        static Script redirect(int status, URI location) {
            Script script = new Script();
            script.status = status;
            script.error = "";
            script.statusHeaders.put("Location", location.toString());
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

        /** Hangs up on the request at once, without a word, as a service that drops the connection. */
        static Script hangUp() {
            Script script = new Script();
            script.hangUp = true;
            return script;
        }

        /** Sends nothing, not even the headers, for this long first, as a service that keeps the request waiting. */
        Script think(Duration time) {
            think = time;
            return this;
        }

        /** Waits this long after each piece. */
        Script delay(Duration time) {
            delay = time;
            return this;
        }

        /**
         * Sends nothing for this long after that many pieces. After none, the answer has begun and the model thinks, as
         * Anthropic's models do: the headers and the start have come, and nothing more for a while.
         */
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

        /** Sends an error event in the stream after that many pieces, as Anthropic does for a failure under way. */
        Script errorAfter(int count) {
            errorAfter = count;
            return this;
        }

        /** Ends the answer with this stop reason; with none, the stream ends without the answer's end. */
        Script finish(String reason) {
            finish = reason;
            return this;
        }

        /** Ends the answer as a refusal of this category, as Claude declines. */
        Script refusal(String category) {
            finish = "refusal";
            stopDetails = "{\"type\":\"refusal\",\"category\":" + quoted(category) + ",\"explanation\":\"The private reason"
                    + " the model gave\"}";
            return this;
        }

        /** The tokens the start counts, in and out, and those the end counts out. */
        Script usage(long input, long outputAtStart, long output) {
            this.input = input;
            this.outputAtStart = outputAtStart;
            this.output = output;
            return this;
        }

        /** The usage of the start as it is, in place of the one the script makes. */
        Script startUsage(String usage) {
            startUsage = usage;
            return this;
        }

        /** The usage of the end as it is, in place of the one the script makes. */
        Script deltaUsage(String usage) {
            deltaUsage = usage;
            return this;
        }

        /** Sends this event as it is, before the pieces. */
        Script raw(String event, String data) {
            raw.add(new String[] {event, data});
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
                        + "Content-Length: " + body.length + "\r\nrequest-id: req_fake\r\nConnection: close\r\n");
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
                    + "request-id: req_fake\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            event(out, "message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_fake\",\"type\":\"message\","
                    + "\"role\":\"assistant\",\"model\":\"claude-test\",\"content\":[],\"stop_reason\":null,"
                    + "\"stop_sequence\":null,\"usage\":" + (startUsage != null ? startUsage : "{\"input_tokens\":" + input
                    + ",\"output_tokens\":" + outputAtStart + ",\"inference_geo\":\"fake\"}") + "}}");
            for (String[] event : raw) {
                event(out, event[0], event[1]);
            }
            event(out, "content_block_start", "{\"type\":\"content_block_start\",\"index\":0,"
                    + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");
            event(out, "ping", "{\"type\":\"ping\"}");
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
                    event(out, "error", "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"The"
                            + " private question was too much\"},\"request_id\":\"req_fake\"}");
                    end(out);
                    return;
                }
                if (i == pieces.size()) {
                    break;
                }
                event(out, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":" + quoted(pieces.get(i)) + "}}");
                exchange.sent.incrementAndGet();
                if (!delay.isZero() && exchange.awaitGone(delay)) {
                    return;
                }
            }
            exchange.finished = true;
            event(out, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
            if (finish != null) {
                event(out, "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":" + quoted(finish)
                        + ",\"stop_sequence\":null" + (stopDetails != null ? ",\"stop_details\":" + stopDetails : "") + "},"
                        + "\"usage\":" + (deltaUsage != null ? deltaUsage : "{\"output_tokens\":"
                        + (output != null ? output : pieces.size()) + "}") + "}");
                event(out, "message_stop", "{\"type\":\"message_stop\"}");
            }
            end(out);
        }

        private static void event(OutputStream out, String name, String data) throws IOException {
            byte[] bytes = ("event: " + name + "\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8);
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

    FakeAnthropic() throws IOException {
        server = new ServerSocket(0, 200, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().name("fake-anthropic").start(this::accept);
    }

    /** The API's address, as the adapter takes it. */
    URI baseUrl() {
        return URI.create("http://127.0.0.1:" + server.getLocalPort());
    }

    /** Answers the next request this way, after the ones already given. */
    FakeAnthropic then(Script script) {
        scripts.add(script);
        return this;
    }

    /** Answers every request this way once the scripts given one by one are used up. */
    FakeAnthropic always(Script script) {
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
                Thread.ofVirtual().name("fake-anthropic-call").start(() -> serve(socket));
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
            Thread.ofVirtual().name("fake-anthropic-ear").start(() -> listen(in, taken));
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

    static String quoted(String text) {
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
