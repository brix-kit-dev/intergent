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
 * told is gone, with Anthropic's 404 for a model it does not have. It lists its models too, for a check of a tenant's key
 * (point 53-4-2-1): to any key but one with {@link #REFUSED} in it, which gets Anthropic's 401. The adapter's own contract
 * tests (A-9) run against a fuller fake in its module.
 */
final class StandInAnthropic implements AutoCloseable {

    /** What it answers, piece by piece: one sentence, not the one the OpenAI stand-in answers. */
    static final List<String> PIECES = List.of("Hello", " from Claude.");
    static final long INPUT_TOKENS = 70;
    static final long OUTPUT_TOKENS = 4;
    /** A key with this in it is one the stand-in refuses to list its models for. */
    static final String REFUSED = "-refused-";
    /** Its list of models, the first of them, as Anthropic's API lists them. */
    private static final String MODELS = "{\"data\":[{\"type\":\"model\",\"id\":\"claude-haiku-5-5\",\"display_name\":"
            + "\"Claude Haiku 5.5\",\"created_at\":\"2026-01-01T00:00:00Z\"}],\"has_more\":true,"
            + "\"first_id\":\"claude-haiku-5-5\",\"last_id\":\"claude-haiku-5-5\"}";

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
        JsonMapper mapper = JsonMapper.builder().build();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
                received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders().getFirst("Authorization"), exchange.getRequestHeaders().getFirst("X-Api-Key"),
                        exchange.getRequestHeaders().getFirst("Anthropic-Version"), body));
                exchange.getResponseHeaders().set("request-id", "req_stand_in");
                if (exchange.getRequestMethod().equals("GET") && exchange.getRequestURI().getPath().equals("/v1/models")) {
                    String key = exchange.getRequestHeaders().getFirst("X-Api-Key");
                    if (key != null && key.contains(REFUSED)) {
                        json(exchange, 401, "{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\","
                                + "\"message\":\"invalid x-api-key\"},\"request_id\":\"req_stand_in\"}");
                    } else {
                        json(exchange, 200, MODELS);
                    }
                    return;
                }
                String model = mapper.readTree(body).path("model").asString();
                if (gone.contains(model)) {
                    json(exchange, 404, "{\"type\":\"error\",\"error\":{\"type\":\"not_found_error\",\"message\":\"model: " + model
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

    /** An answer of JSON: an error, or the list of models. */
    private static void json(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void event(OutputStream out, String name, String data) throws IOException {
        out.write(("event: " + name + "\ndata: " + data + "\n\n").getBytes(UTF_8));
        out.flush();
    }
}
