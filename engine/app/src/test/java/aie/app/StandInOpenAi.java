package aie.app;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * An OpenAI-compatible chat completions API on a local port, for the tests that wire the engine to one (M3-11-2). It
 * answers every request with the same short stream and the usage it counts, and keeps what each request sent; or, for a
 * model it is told is gone, with OpenAI's 404 for a model it does not have (M3-12-1); or, for the first requests for a
 * model it is told is busy, with a 503 (M3-12-2). Asked for vectors, it answers with as many as it got texts, each as long
 * as it was asked for (point 148). The adapter's own contract tests (A-9) run against a fuller fake in its
 * module.
 */
final class StandInOpenAi implements AutoCloseable {

    /** What it answers, piece by piece: one sentence. */
    static final List<String> PIECES = List.of("Hello", " there.");
    static final long INPUT_TOKENS = 60;
    /** Those of the input that it says it read from its cache, and those it wrote there (point 137). */
    static final long CACHE_READ = 20;
    static final long CACHE_WRITTEN = 30;
    static final long OUTPUT_TOKENS = 3;

    /** One request as the stand-in got it. */
    record Received(String method, String path, String authorization, String body) {
    }

    /** What OpenAI answers, with 404, for a model it does not have. */
    private static final String MODEL_NOT_FOUND = "{\"error\":{\"message\":\"The model does not exist or you do not have access to it.\","
            + "\"type\":\"invalid_request_error\",\"param\":null,\"code\":\"model_not_found\"}}";

    /**
     * What OpenAI answers, with 503, when it cannot take a request for a while. It sends no Retry-After, as one of 0 would
     * have OkHttp send the request again at once by itself.
     */
    private static final String OVERLOADED = "{\"error\":{\"message\":\"The server is overloaded or not ready yet.\","
            + "\"type\":\"server_error\",\"param\":null,\"code\":null}}";

    private final HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    /** How many requests for each busy model it still answers with 503. */
    private final Map<String, Integer> busyFor = new ConcurrentHashMap<>();

    /** One that has every model. */
    StandInOpenAi() throws IOException {
        this(Set.of());
    }

    /** One that answers 404 for the models of these names, as OpenAI does for one it does not have (M3-12-1). */
    StandInOpenAi(Set<String> gone) throws IOException {
        this(gone, Map.of());
    }

    /**
     * One that answers 404 for the models of the names gone, and 503 for as many of the first requests for each busy
     * model as it says, as OpenAI does while it cannot take them (M3-12-2).
     */
    StandInOpenAi(Set<String> gone, Map<String, Integer> busy) throws IOException {
        busyFor.putAll(busy);
        JsonMapper json = JsonMapper.builder().build();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
                received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders().getFirst("Authorization"), body));
                String model = json.readTree(body).path("model").asString();
                if (gone.contains(model)) {
                    byte[] error = MODEL_NOT_FOUND.getBytes(UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(404, error.length);
                    exchange.getResponseBody().write(error);
                    return;
                }
                if (busyFor.computeIfPresent(model, (name, count) -> count - 1) instanceof Integer left && left >= 0) {
                    byte[] error = OVERLOADED.getBytes(UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(503, error.length);
                    exchange.getResponseBody().write(error);
                    return;
                }
                if (exchange.getRequestURI().getPath().endsWith("/embeddings")) {
                    byte[] vectors = vectors(json.readTree(body)).getBytes(UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, vectors.length);
                    exchange.getResponseBody().write(vectors);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                for (String piece : PIECES) {
                    event(out, chunk("{\"content\":\"" + piece + "\"}", "null"));
                }
                event(out, chunk("{}", "\"stop\""));
                event(out, "{\"id\":\"chatcmpl-stand-in\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\","
                        + "\"choices\":[],\"usage\":{\"prompt_tokens\":" + INPUT_TOKENS + ",\"completion_tokens\":" + OUTPUT_TOKENS
                        + ",\"total_tokens\":" + (INPUT_TOKENS + OUTPUT_TOKENS) + ",\"prompt_tokens_details\":{\"cached_tokens\":"
                        + CACHE_READ + ",\"cache_write_tokens\":" + CACHE_WRITTEN + "}}}");
                event(out, "[DONE]");
            }
        });
        server.start();
    }

    /** Its address up to the API's version, as an ENGINE_MODEL_..._BASE_URL setting gives it. */
    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    /** The requests it has had, in order. */
    List<Received> received() {
        return List.copyOf(received);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    /** A vector for each text of a request, whose first number tells which text it is of. */
    private static String vectors(JsonNode request) {
        String others = ",0".repeat(request.path("dimensions").asInt() - 1);
        List<String> vectors = new ArrayList<>();
        for (int i = 0; i < request.path("input").size(); i++) {
            vectors.add("{\"object\":\"embedding\",\"index\":" + i + ",\"embedding\":[" + (i + 1) + others + "]}");
        }
        return "{\"object\":\"list\",\"model\":\"m\",\"data\":[" + String.join(",", vectors) + "],\"usage\":{\"prompt_tokens\":"
                + INPUT_TOKENS + ",\"total_tokens\":" + INPUT_TOKENS + "}}";
    }

    private static String chunk(String delta, String finishReason) {
        return "{\"id\":\"chatcmpl-stand-in\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\","
                + "\"choices\":[{\"index\":0,\"delta\":" + delta + ",\"finish_reason\":" + finishReason + "}]}";
    }

    private static void event(OutputStream out, String data) throws IOException {
        out.write(("data: " + data + "\n\n").getBytes(UTF_8));
        out.flush();
    }
}
