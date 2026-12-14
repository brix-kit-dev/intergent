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
 * (point 53-4-2-1): to any key but one with {@link #REFUSED} in it, which gets Anthropic's 401, one with {@link #FAILING},
 * which gets a 500, or one with {@link #LIMITED}, which gets a 429 that asks to wait {@link #LIMITED_WAIT} seconds (point
 * 53-4-2-2). It takes every key for its models, but refuses to answer with one that it has taken (point 53-5-4-3-1): one
 * with {@link #REVOKED} in it gets Anthropic's 401, as a key revoked since, and one with {@link #SPENT} its 429 for the
 * monthly spend limit. Each of these errors quotes the key in its message, as a provider may (OpenAI's 401 quotes a part
 * of it), so that a test sees no message reach a log or an answer. The adapter's own contract tests (A-9) run against a fuller
 * fake in its module.
 */
final class StandInAnthropic implements AutoCloseable {

    /** What it answers, piece by piece: one sentence, not the one the OpenAI stand-in answers. */
    static final List<String> PIECES = List.of("Hello", " from Claude.");
    static final long INPUT_TOKENS = 70;
    static final long OUTPUT_TOKENS = 4;
    /** A key with this in it is one the stand-in refuses to list its models for. */
    static final String REFUSED = "-refused-";
    /** A key with this in it is one the stand-in fails to list its models for, as a provider with an error of its own. */
    static final String FAILING = "-failing-";
    /** A key with this in it is one the stand-in lists no models for, as a provider that limits its calls. */
    static final String LIMITED = "-limited-";
    /** The seconds the stand-in asks a key with {@link #LIMITED} in it to wait, in its Retry-After. */
    static final int LIMITED_WAIT = 23;
    /** A key with this in it is one the stand-in lists its models for, and refuses to answer with, as a revoked key. */
    static final String REVOKED = "-revoked-";
    /** A key with this in it is one the stand-in lists its models for, and answers with none, as its spend limit is hit. */
    static final String SPENT = "-spent-";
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
                    String key = String.valueOf(exchange.getRequestHeaders().getFirst("X-Api-Key"));
                    if (key.contains(REFUSED)) {
                        json(exchange, 401, error("authentication_error", "invalid x-api-key " + key));
                    } else if (key.contains(FAILING)) {
                        json(exchange, 500, error("api_error", "Internal server error while listing models for " + key));
                    } else if (key.contains(LIMITED)) {
                        exchange.getResponseHeaders().set("retry-after", Integer.toString(LIMITED_WAIT));
                        json(exchange, 429, error("rate_limit_error", "Too many requests with the key " + key));
                    } else {
                        json(exchange, 200, MODELS);
                    }
                    return;
                }
                String key = String.valueOf(exchange.getRequestHeaders().getFirst("X-Api-Key"));
                if (key.contains(REVOKED)) {
                    json(exchange, 401, error("authentication_error", "invalid x-api-key " + key));
                    return;
                }
                if (key.contains(SPENT)) {
                    json(exchange, 429, "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"The key "
                            + key + " has reached its monthly spend limit\",\"details\":{\"error_code\":"
                            + "\"enforced_spend_limit_reached\"}},\"request_id\":\"req_stand_in\"}");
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

    /** Anthropic's error of this type, with this message. */
    private static String error(String type, String message) {
        return "{\"type\":\"error\",\"error\":{\"type\":\"" + type + "\",\"message\":\"" + message
                + "\"},\"request_id\":\"req_stand_in\"}";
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
