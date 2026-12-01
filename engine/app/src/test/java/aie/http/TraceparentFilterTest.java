package aie.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.telemetryotel.OtelTelemetry;
import aie.core.telemetry.internal.PortTracing;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

/**
 * What a real server cannot show: the state left on the thread once a request has ended, the span of each request
 * (M3-7-3-1), as its exporter gets it, and each request's count in the metrics (M3-7-4-2).
 */
class TraceparentFilterTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String CALLERS_SPAN = "00f067aa0ba902b7";

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final InMemoryMetricReader metrics = InMemoryMetricReader.create();
    private final OtelTelemetry telemetry = OtelTelemetry.exportingTo(spans, metrics);
    private final TraceparentFilter filter = new TraceparentFilter(new PortTracing(telemetry));
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @AfterEach
    void closeTheTracing() {
        telemetry.close();
    }

    private static MockHttpServletRequest traced(String flags) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/conversations/conv_1/messages");
        request.addHeader(TraceparentFilter.HEADER, "00-" + TRACE + "-" + CALLERS_SPAN + "-" + flags);
        return request;
    }

    private static MockHttpServletRequest traced() {
        return traced("01");
    }

    /** The data points of http.server.request.duration so far, none before the first request has ended. */
    private List<HistogramPointData> requests() {
        return metrics.collectAllMetrics().stream().filter(metric -> metric.getName().equals("http.server.request.duration"))
                .map(MetricData::getHistogramData).flatMap(data -> data.getPoints().stream()).toList();
    }

    @Test
    void theTraceIsInTheLogsDuringTheRequest() throws Exception {
        AtomicReference<String> logged = new AtomicReference<>();

        filter.doFilter(traced(), response, (request, unused) -> logged.set(MDC.get(TraceparentFilter.LOG_KEY)));

        assertThat(logged).hasValue(TRACE);
    }

    @Test
    void theLogContextEndsWithTheRequest() throws Exception {
        filter.doFilter(traced(), response, (request, unused) -> { });

        assertThat(MDC.get(TraceparentFilter.LOG_KEY)).isNull();
    }

    @Test
    void theLogContextEndsWithAFailedRequestToo() {
        FilterChain failing = (request, unused) -> {
            throw new IllegalStateException("failed");
        };

        assertThatThrownBy(() -> filter.doFilter(traced(), response, failing)).isInstanceOf(IllegalStateException.class);
        assertThat(MDC.get(TraceparentFilter.LOG_KEY)).isNull();
    }

    /**
     * The caller's span is the parent of the request's, which holds the method, the route as its pattern and the status:
     * nothing else, and none of the IDs of the path.
     */
    @Test
    void aRequestsSpanIsTheChildOfTheCallersAndHoldsMetadataOnly() throws Exception {
        filter.doFilter(traced(), response, (request, unused) -> request.setAttribute(
                HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/v1/conversations/{conversation_id}/messages"));

        assertThat(spans.getFinishedSpanItems()).singleElement().satisfies(span -> {
            assertThat(span.getTraceId()).isEqualTo(TRACE);
            assertThat(span.getParentSpanId()).isEqualTo(CALLERS_SPAN);
            assertThat(span.getKind()).isEqualTo(SpanKind.SERVER);
            assertThat(span.getName()).isEqualTo("POST");
            assertThat(span.getAttributes().size()).isEqualTo(3);
            assertThat(span.getAttributes().get(AttributeKey.stringKey("http.request.method"))).isEqualTo("POST");
            assertThat(span.getAttributes().get(AttributeKey.stringKey("http.route")))
                    .isEqualTo("/v1/conversations/{conversation_id}/messages");
            assertThat(span.getAttributes().get(AttributeKey.longKey("http.response.status_code"))).isEqualTo(200L);
        });
    }

    /** Without a trace, or with one that is not valid, a request starts a new one, whose ID its lines carry. */
    @Test
    void aRequestWithoutATraceStartsOne() throws Exception {
        MockHttpServletRequest invalid = new MockHttpServletRequest("GET", "/healthz");
        invalid.addHeader(TraceparentFilter.HEADER, "ff-" + TRACE + "-" + CALLERS_SPAN + "-01");
        AtomicReference<String> logged = new AtomicReference<>();

        filter.doFilter(new MockHttpServletRequest("GET", "/healthz"), response, (request, unused) -> { });
        filter.doFilter(invalid, new MockHttpServletResponse(), (request, unused) -> logged.set(MDC.get(TraceparentFilter.LOG_KEY)));

        assertThat(spans.getFinishedSpanItems()).hasSize(2).allSatisfy(span -> {
            assertThat(span.getParentSpanContext().isValid()).isFalse();
            assertThat(span.getTraceId()).matches("[0-9a-f]{32}").isNotEqualTo("0".repeat(32)).isNotEqualTo(TRACE);
        });
        assertThat(logged).hasValue(spans.getFinishedSpanItems().get(1).getTraceId());
        assertThat(invalid.getAttribute(TraceparentFilter.TRACE_ID)).isEqualTo(logged.get());
    }

    /** A request that fails names the failure by its class, never its message, and leaves the status to the error page. */
    @Test
    void aFailedRequestsSpanNamesTheFailureByItsClass() {
        FilterChain failing = (request, unused) -> {
            throw new IllegalStateException("what someone said");
        };

        assertThatThrownBy(() -> filter.doFilter(traced(), response, failing)).isInstanceOf(IllegalStateException.class);

        SpanData span = spans.getFinishedSpanItems().getFirst();
        assertThat(span.getAttributes().get(AttributeKey.stringKey("error.type"))).isEqualTo("java.lang.IllegalStateException");
        assertThat(span.getAttributes().get(AttributeKey.longKey("http.response.status_code"))).isNull();
        assertThat(span.getAttributes().toString()).doesNotContain("what someone said");
        assertThat(span.getEvents()).isEmpty();
    }

    /** The error page logs after the request's span has ended: its line takes that request's trace, and no span starts. */
    @Test
    void theErrorPageTakesTheTraceOfItsRequest() throws Exception {
        MockHttpServletRequest request = traced();
        filter.doFilter(request, response, (unused, answer) -> { });
        MockHttpServletRequest errorPage = new MockHttpServletRequest("GET", "/error");
        errorPage.setDispatcherType(DispatcherType.ERROR);
        errorPage.setAttribute(TraceparentFilter.TRACE_ID, request.getAttribute(TraceparentFilter.TRACE_ID));
        AtomicReference<String> logged = new AtomicReference<>();

        filter.doFilter(errorPage, new MockHttpServletResponse(), (unused, answer) -> logged.set(MDC.get(TraceparentFilter.LOG_KEY)));

        assertThat(logged).hasValue(TRACE);
        assertThat(spans.getFinishedSpanItems()).hasSize(1);
    }

    /** A later version of the header, with a field after the four it shares with the first, is followed as well. */
    @Test
    void aLaterVersionOfTheHeaderIsFollowedToo() throws Exception {
        MockHttpServletRequest later = new MockHttpServletRequest("GET", "/healthz");
        later.addHeader(TraceparentFilter.HEADER, "cc-" + TRACE + "-" + CALLERS_SPAN + "-01-what-comes-later");

        filter.doFilter(later, response, (request, unused) -> { });

        assertThat(spans.getFinishedSpanItems()).singleElement().satisfies(span -> {
            assertThat(span.getTraceId()).isEqualTo(TRACE);
            assertThat(span.getParentSpanId()).isEqualTo(CALLERS_SPAN);
        });
    }

    /** A caller that says not to sample is followed: no span is recorded, and the lines carry its trace all the same. */
    @Test
    void aCallerThatSaysNotToSampleIsFollowed() throws Exception {
        AtomicReference<String> logged = new AtomicReference<>();

        filter.doFilter(traced("00"), response, (request, unused) -> logged.set(MDC.get(TraceparentFilter.LOG_KEY)));

        assertThat(logged).hasValue(TRACE);
        assertThat(spans.getFinishedSpanItems()).isEmpty();
    }

    /**
     * M3-7-4-2: a request counts in http.server.request.duration once, by its method, its route's pattern and its
     * status, with how long it took.
     */
    @Test
    void aRequestCountsInTheMetricsByItsMethodRouteAndStatus() throws Exception {
        filter.doFilter(traced(), response, (request, answer) -> {
            request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/v1/conversations/{conversation_id}/messages");
            ((HttpServletResponse) answer).setStatus(201);
            pause(30);
        });

        assertThat(requests()).singleElement().satisfies(point -> {
            assertThat(point.getAttributes()).isEqualTo(Attributes.builder().put("http.request.method", "POST")
                    .put("http.route", "/v1/conversations/{conversation_id}/messages").put("http.response.status_code", 201L)
                    .build());
            assertThat(point.getCount()).isEqualTo(1);
            assertThat(point.getSum()).isGreaterThanOrEqualTo(0.03);
        });
    }

    /**
     * M3-7-4-2: a request that a failure leaves counts by the failure's class and no status, which the error page sets
     * later; the error page's dispatch counts nothing more.
     */
    @Test
    void aFailedRequestCountsByTheFailuresClassAndItsErrorPageNotAgain() {
        MockHttpServletRequest request = traced();
        FilterChain failing = (unused, answer) -> {
            throw new IllegalStateException("what someone said");
        };
        assertThatThrownBy(() -> filter.doFilter(request, response, failing)).isInstanceOf(IllegalStateException.class);
        MockHttpServletRequest errorPage = new MockHttpServletRequest("GET", "/error");
        errorPage.setDispatcherType(DispatcherType.ERROR);
        errorPage.setAttribute(TraceparentFilter.TRACE_ID, request.getAttribute(TraceparentFilter.TRACE_ID));

        assertThatCode(() -> filter.doFilter(errorPage, new MockHttpServletResponse(), (unused, answer) -> { }))
                .doesNotThrowAnyException();

        assertThat(requests()).singleElement().satisfies(point -> {
            assertThat(point.getAttributes()).isEqualTo(Attributes.builder().put("http.request.method", "POST")
                    .put("error.type", "java.lang.IllegalStateException").build());
            assertThat(point.getCount()).isEqualTo(1);
        });
    }

    /** M3-7-4-2: a request whose caller says not to sample has no span, and counts all the same. */
    @Test
    void aRequestNotToSampleCountsAllTheSame() throws Exception {
        filter.doFilter(traced("00"), response, (request, unused) -> { });

        assertThat(spans.getFinishedSpanItems()).isEmpty();
        assertThat(requests()).extracting(HistogramPointData::getCount).containsExactly(1L);
    }

    /** M3-7-4-2: a method HTTP does not define counts as _OTHER, so a client cannot add series without bound. */
    @Test
    void aMethodHttpDoesNotDefineCountsAsOther() throws Exception {
        filter.doFilter(new MockHttpServletRequest("FOO", "/healthz"), response, (request, unused) -> { });
        filter.doFilter(new MockHttpServletRequest("BAR", "/healthz"), new MockHttpServletResponse(), (request, unused) -> { });

        assertThat(requests()).singleElement().satisfies(point -> {
            assertThat(point.getAttributes().get(AttributeKey.stringKey("http.request.method"))).isEqualTo("_OTHER");
            assertThat(point.getCount()).isEqualTo(2);
        });
    }

    /** Waits on the request's thread, as a slow request takes its time. */
    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
