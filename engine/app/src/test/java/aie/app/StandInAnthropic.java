package aie.app;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import tools.jackson.databind.json.JsonMapper;

/**
 * Anthropic's Messages API on a local port, for the tests that wire the engine to Claude (M3-9-3). It answers every
 * request with the same short stream and the usage it counts, and keeps what each request sent; or, for a model it is
 * told is gone, with Anthropic's 404 for a model it does not have. The adapter's own contract tests (A-9) run against a
 * fuller fake in its module.
 */
final class StandInAnthropic implements AutoCloseable {

    /** What it answers, piece by piece: one sentence, not the one the OpenAI stand-in answers. */
    static final List<String> PIECES = List.of("Hello", " from Claude.");
    static final long INPUT_TOKENS = 70;
    static final long OUTPUT_TOKENS = 4;

    /**
     * One request as the stand-in got it.
     *
     * @param authorization the Authorization header, where Anthropic's library puts the key
     * @param apiKey the X-Api-Key header, which the library leaves out
     * @param version the anthropic-version header
     */
    record Received(String method, String path, String authorization, String apiKey, String version, String body) {
    }

    private final HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();

    /** One that has every model. */
    StandInAnthropic() throws IOException {
        this(Set.of());
    }

    /** One that answers 404 for the models of these names, as Anthropic does for one it does not have. */
    StandInAnthropic(Set<String> gone) throws IOException {
        JsonMapper json = JsonMapper.builder().build();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
                received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders().getFirst("Authorization"), exchange.getRequestHeaders().getFirst("X-Api-Key"),
                        exchange.getRequestHeaders().getFirst("Anthropic-Version"), body));
                String model = json.readTree(body).path("model").asString();
                exchange.getResponseHeaders().set("request-id", "req_stand_in");
                if (gone.contains(model)) {
                    error(exchange, 404, "{\"type\":\"error\",\"error\":{\"type\":\"not_found_error\",\"message\":\"model: " + model
                            + "\"},\"request_id\":\"req_stand_in\"}");
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                event(out, "message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_stand_in\",\"type\":\"message\","
                        + "\"role\":\"assistant\",\"model\":\"" + model + "\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,"
                        + "\"usage\":{\"input_tokens\":" + INPUT_TOKENS + ",\"output_tokens\":1}}}");
                event(out, "content_block_start", "{\"type\":\"content_block_start\",\"index\":0,"
                        + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");
                for (String piece : PIECES) {
                    event(out, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,"
                            + "\"delta\":{\"type\":\"text_delta\",\"text\":\"" + piece + "\"}}");
                }
                event(out, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
                event(out, "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\","
                        + "\"stop_sequence\":null},\"usage\":{\"output_tokens\":" + OUTPUT_TOKENS + "}}");
                event(out, "message_stop", "{\"type\":\"message_stop\"}");
            }
        });
        server.start();
    }

    /** Its address, without the API's version, as an ENGINE_MODEL_..._BASE_URL setting of Anthropic's API gives it. */
    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** The requests it has had, in order. */
    List<Received> received() {
        return List.copyOf(received);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private static void error(HttpExchange exchange, int status, String error) throws IOException {
        byte[] bytes = error.getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void event(OutputStream out, String name, String data) throws IOException {
        out.write(("event: " + name + "\ndata: " + data + "\n\n").getBytes(UTF_8));
        out.flush();
    }
}
