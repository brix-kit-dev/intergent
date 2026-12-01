package aie.http;

import static org.assertj.core.api.Assertions.assertThat;

import aie.core.LogContext;
import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** What a real server cannot show: the state the error page leaves on the thread once it has logged a failure. */
class ProblemErrorControllerTest {

    /**
     * M3-7-2-1: the error page puts the request's ID and the call's class back for its one line, and takes them away
     * again, so a thread that serves another request next carries neither into that request's lines.
     */
    @Test
    void theErrorPageLeavesNothingInTheLogContext() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 500);
        request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, new IllegalStateException("failed"));
        request.setAttribute(RequestIdFilter.DATA_CLASS, "sensitive");
        response.setHeader(RequestIdFilter.HEADER, "req_error_page");
        MDC.clear();

        assertThat(new ProblemErrorController().error(request, response).getStatusCode().value()).isEqualTo(500);

        assertThat(MDC.get(RequestIdFilter.LOG_KEY)).isNull();
        assertThat(MDC.get(LogContext.DATA_CLASS)).isNull();
    }
}
