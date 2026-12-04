package aie.app;

import static java.nio.charset.StandardCharsets.UTF_8;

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
 * An OpenAI-compatible chat completions API on a local port, for the tests that wire the engine to one (M3-11-2). It
 * answers every request with the same short stream and the usage it counts, and keeps what each request sent; or, for a
 * model it is told is gone, with OpenAI's 404 for a model it does not have (M3-12-1). The adapter's own contract tests
 * (A-9) run against a fuller fake in its module.
 */
final class StandInOpenAi implements AutoCloseable {

    /** What it answers, piece by piece: one sentence. */
    static final List<String> PIECES = List.of("Hello", " there.");
    static final long INPUT_TOKENS = 60;
    static final long OUTPUT_TOKENS = 3;

    /** One request as the stand-in got it. */
    record Received(String method, String path, String authorization, String body) {
    }

    /** What OpenAI answers, with 404, for a model it does not have. */
    private static final String MODEL_NOT_FOUND = "{\"error\":{\"message\":\"The model does not exist or you do not have access to it.\","
            + "\"type\":\"invalid_request_error\",\"param\":null,\"code\":\"model_not_found\"}}";

    private final HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();

    /** One that has every model. */
    StandInOpenAi() throws IOException {
        this(Set.of());
    }

    /** One that answers 404 for the models of these names, as OpenAI does for one it does not have (M3-12-1). */
    StandInOpenAi(Set<String> gone) throws IOException {
        JsonMapper json = JsonMapper.builder().build();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
                received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders().getFirst("Authorization"), body));
                if (gone.contains(json.readTree(body).path("model").asString())) {
                    byte[] error = MODEL_NOT_FOUND.getBytes(UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(404, error.length);
                    exchange.getResponseBody().write(error);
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
                        + ",\"total_tokens\":" + (INPUT_TOKENS + OUTPUT_TOKENS) + "}}");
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

    private static String chunk(String delta, String finishReason) {
        return "{\"id\":\"chatcmpl-stand-in\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\","
                + "\"choices\":[{\"index\":0,\"delta\":" + delta + ",\"finish_reason\":" + finishReason + "}]}";
    }

    private static void event(OutputStream out, String data) throws IOException {
        out.write(("data: " + data + "\n\n").getBytes(UTF_8));
        out.flush();
    }
}
