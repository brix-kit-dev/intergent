package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

/** A caller's trace on the real web stack. The logs are what a host lines up with its own. */
@ExtendWith(OutputCaptureExtension.class)
class TraceparentLogTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String HEADER = "00-" + TRACE + "-00f067aa0ba902b7-01";
    /** The request's ID, then a trace the engine started (M3-7-3-1): 32 hex digits, not all of them zero. */
    private static final String A_NEW_TRACE = "\\[req_[0-9A-HJKMNP-TV-Z]{26}\\] \\[(?!0{32})[0-9a-f]{32}\\] ";

    private static ConfigurableApplicationContext context;
    private static int port;

    @BeforeAll
    static void start() {
        context = TestApi.start("--server.port=0");
        port = TestApi.port(context);
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    private static HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String lineWith(CapturedOutput output, String text) {
        return output.getOut().lines().filter(line -> line.contains(text)).findFirst().orElseThrow();
    }

    @ParameterizedTest
    @CsvSource({
        "/test/log, a line from inside a request",
        "/test/filter-log, a line from inside a filter",
        "/test/fail, The request failed",
        "/test/filter-fails, The request failed"
    })
    void aLogLineCarriesTheTraceOfItsRequest(String path, String text, CapturedOutput output) throws Exception {
        send(request(path).header("traceparent", HEADER));

        assertThat(lineWith(output, text)).contains("[" + TRACE + "]");
    }

    /** M3-7-3-1: a request without a trace starts one, whose ID its lines carry. */
    @Test
    void aRequestWithoutATraceLogsANewOne(CapturedOutput output) throws Exception {
        send(request("/test/log"));

        assertThat(lineWith(output, "a line from inside a request")).containsPattern(A_NEW_TRACE).doesNotContain(TRACE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not a traceparent", "ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"})
    void anInvalidTraceDoesNotStopTheRequest(String header, CapturedOutput output) throws Exception {
        HttpResponse<String> response = send(request("/test/log").header("traceparent", header));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(lineWith(output, "a line from inside a request")).doesNotContain(header, TRACE).containsPattern(A_NEW_TRACE);
    }

    /**
     * M3-7-3-1 on the real web stack: the request's span is the child of the caller's, and holds the route as its
     * pattern and the status. It ends just after the answer has gone out, so the test waits for it a little.
     */
    @Test
    void theRequestsSpanJoinsTheCallersTrace() throws Exception {
        String trace = "0af7651916cd43dd8448eb211c80319c";

        send(request("/test/log").header("traceparent", "00-" + trace + "-b7ad6b7169203331-01"));

        List<SpanData> spans = List.of();
        for (int tries = 0; tries < 250 && spans.isEmpty(); tries++) {
            spans = TestApi.spans(context).stream().filter(span -> span.getTraceId().equals(trace)).toList();
            if (spans.isEmpty()) {
                Thread.sleep(20);
            }
        }
        assertThat(spans).singleElement().satisfies(span -> {
            assertThat(span.getParentSpanId()).isEqualTo("b7ad6b7169203331");
            assertThat(span.getName()).isEqualTo("GET");
            assertThat(span.getAttributes().get(AttributeKey.stringKey("http.route"))).isEqualTo("/test/log");
            assertThat(span.getAttributes().get(AttributeKey.longKey("http.response.status_code"))).isEqualTo(200L);
        });
    }

    /**
     * M3-7-4-2 on the real web stack: a request counts in http.server.request.duration by its method, its route's pattern
     * and its status. It counts just after the answer has gone out, so the test waits for it a little.
     */
    @Test
    void aRequestCountsInTheMetricsByItsRoutesPattern() throws Exception {
        send(request("/test/log"));

        List<HistogramPointData> points = List.of();
        for (int tries = 0; tries < 250 && points.isEmpty(); tries++) {
            points = TestApi.requests(context).stream()
                    .filter(point -> "/test/log".equals(point.getAttributes().get(AttributeKey.stringKey("http.route")))).toList();
            if (points.isEmpty()) {
                Thread.sleep(20);
            }
        }
        assertThat(points).singleElement().satisfies(point -> {
            assertThat(point.getAttributes().get(AttributeKey.stringKey("http.request.method"))).isEqualTo("GET");
            assertThat(point.getAttributes().get(AttributeKey.longKey("http.response.status_code"))).isEqualTo(200L);
            assertThat(point.getCount()).isPositive();
        });
    }

    /** M3-7-3-1: a trace ID whose digits look like a telephone number reaches the logs whole, or it would lead nowhere. */
    @Test
    void aTraceWhoseDigitsLookLikeAPhoneStaysWhole(CapturedOutput output) throws Exception {
        String trace = "1d09012345678f9e248762283872934b";

        send(request("/test/log").header("traceparent", "00-" + trace + "-00f067aa0ba902b7-01"));

        assertThat(lineWith(output, "a line from inside a request")).contains("[" + trace + "]");
    }

    @Test
    void theResponseDoesNotRepeatIt() throws Exception {
        assertThat(send(request("/healthz").header("traceparent", HEADER)).headers().firstValue("traceparent")).isEmpty();
    }

    @Test
    void twoTraceHeadersCountAsNone(CapturedOutput output) throws IOException {
        String twice = "traceparent: " + HEADER + "\r\ntraceparent: " + HEADER + "\r\n";

        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(("GET /test/log HTTP/1.1\r\nHost: x\r\nConnection: close\r\n" + twice + "\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            assertThat(new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1)).startsWith("HTTP/1.1 200");
        }

        assertThat(lineWith(output, "a line from inside a request")).doesNotContain(TRACE).containsPattern(A_NEW_TRACE);
    }
}
