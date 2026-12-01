package aie.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.telemetryotel.OtelTelemetry;
import aie.core.telemetry.internal.PortTracing;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

/**
 * What a real server cannot show: the state left on the thread once a request has ended, and the span of each request
 * (M3-7-3-1), as its exporter gets it.
 */
class TraceparentFilterTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String CALLERS_SPAN = "00f067aa0ba902b7";

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final OtelTelemetry telemetry = OtelTelemetry.exportingTo(spans);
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
}
