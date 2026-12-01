package aie.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.core.LogContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.catalina.connector.ClientAbortException;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** What a real server cannot show: the state left on the thread once a request has ended. */
class RequestIdFilterTest {

    private final RequestIdFilter filter = new RequestIdFilter();
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final FilterChain failing = (unused, answer) -> {
        throw new IllegalStateException("failed");
    };

    @Test
    void theIdOnTheResponseIsTheOneInTheLogs() throws Exception {
        AtomicReference<String> logged = new AtomicReference<>();

        filter.doFilter(request, response, (unused, answer) -> logged.set(MDC.get(RequestIdFilter.LOG_KEY)));

        assertThat(logged.get()).isNotNull().isEqualTo(response.getHeader(RequestIdFilter.HEADER));
    }

    @Test
    void theLogContextEndsWithTheRequest() throws Exception {
        filter.doFilter(request, response, (unused, answer) -> { });

        assertThat(MDC.get(RequestIdFilter.LOG_KEY)).isNull();
    }

    @Test
    void theLogContextEndsWithAFailedRequestToo() throws Exception {
        filter.doFilter(request, response, failing);

        assertThat(MDC.get(RequestIdFilter.LOG_KEY)).isNull();
    }

    /** M3-7-2-1: the class a call put into the log context ends with its request, failed or not. */
    @Test
    void theCallsClassEndsWithTheRequest() throws Exception {
        FilterChain asking = (unused, answer) -> MDC.put(LogContext.DATA_CLASS, "personal");
        FilterChain askingThenFailing = (unused, answer) -> {
            MDC.put(LogContext.DATA_CLASS, "personal");
            throw new IllegalStateException("failed");
        };

        filter.doFilter(request, response, asking);
        assertThat(MDC.get(LogContext.DATA_CLASS)).isNull();
        filter.doFilter(new MockHttpServletRequest(), new MockHttpServletResponse(), askingThenFailing);
        assertThat(MDC.get(LogContext.DATA_CLASS)).isNull();
    }

    /**
     * M3-7-2-1: the error page logs after this filter has finished, so a failure takes the call's class there with the
     * request, as far as it was known. A request that never asked takes none.
     */
    @Test
    void aFailureTakesTheCallsClassToTheErrorPage() throws Exception {
        FilterChain askingThenFailing = (unused, answer) -> {
            MDC.put(LogContext.DATA_CLASS, "sensitive");
            throw new IllegalStateException("failed");
        };
        MockHttpServletRequest unasked = new MockHttpServletRequest();

        filter.doFilter(request, response, askingThenFailing);
        filter.doFilter(unasked, new MockHttpServletResponse(), failing);

        assertThat(request.getAttribute(RequestIdFilter.DATA_CLASS)).isEqualTo("sensitive");
        assertThat(unasked.getAttribute(RequestIdFilter.DATA_CLASS)).isNull();
    }

    /** Code point 31: the error page gets the failure from here, so Tomcat never logs it without the ID. */
    @Test
    void aFailureGoesToTheErrorPageWithItsCause() throws Exception {
        filter.doFilter(request, response, failing);

        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(request.getAttribute(RequestDispatcher.ERROR_EXCEPTION)).isInstanceOf(IllegalStateException.class)
                .hasFieldOrPropertyWithValue("message", "failed");
        assertThat(response.getHeader(RequestIdFilter.HEADER)).isNotNull();
    }

    /**
     * An answer that has started cannot become a problem any more (code point 34). The failure goes on to Tomcat as a
     * client that went away, which Tomcat neither logs nor sends to the error page, and it cuts the connection. The
     * failure itself is the cause, and nothing is set for the error page.
     */
    @Test
    void aFailureAfterTheAnswerStartedCutsTheConnection() {
        IllegalStateException failure = new IllegalStateException("late");
        request.addHeader(TraceparentFilter.HEADER, "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        FilterChain late = (unused, answer) -> {
            answer.flushBuffer();
            throw failure;
        };

        assertThatThrownBy(() -> filter.doFilter(request, response, late)).isInstanceOf(ClientAbortException.class)
                .hasCause(failure);
        assertThat(request.getAttribute(RequestDispatcher.ERROR_EXCEPTION)).isNull();
        assertThat(MDC.get(RequestIdFilter.LOG_KEY)).isNull();
        assertThat(MDC.get(TraceparentFilter.LOG_KEY)).isNull();
    }

    /** An I/O failure is mostly a client that went away, which Tomcat logs at debug level only. An Error stays its own. */
    @Test
    void anIoFailureOrAnErrorGoesOn() {
        FilterChain gone = (unused, answer) -> {
            throw new IOException("gone");
        };
        FilterChain broken = (unused, answer) -> {
            throw new AssertionError("broken");
        };

        assertThatThrownBy(() -> filter.doFilter(request, response, gone)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest(), new MockHttpServletResponse(), broken))
                .isInstanceOf(AssertionError.class);
        assertThat(request.getAttribute(RequestDispatcher.ERROR_EXCEPTION)).isNull();
    }
}
