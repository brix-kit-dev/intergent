package aie.http;

import aie.core.DatabaseBusy;
import aie.core.LogContext;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Answers the failures that never reach Spring MVC: a filter that throws or calls sendError. The container forwards
 * those here after RequestIdFilter has finished, so the ID comes back from the response for the log line, and the
 * call's class, when the request had asked, from the attribute the filter left (M3-7-2-1).
 */
@RestController
class ProblemErrorController implements ErrorController {

    private static final Logger LOG = LoggerFactory.getLogger(ProblemErrorController.class);

    @RequestMapping("/error")
    ResponseEntity<Object> error(HttpServletRequest request, HttpServletResponse response) {
        // With no status the container did not send this here: a caller asked for /error, and nothing lives there.
        if (!(request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) instanceof Integer status)) {
            return Problems.response(HttpStatus.NOT_FOUND.value(), null, HttpHeaders.EMPTY);
        }
        Throwable failure = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION) instanceof Throwable thrown ? thrown : null;
        // A body Tomcat refused itself, one that paused too long, is the caller's doing, and the answer says why (point 92).
        BodyLimitFilter.Refused refused = BodyLimitFilter.refused(failure);
        if (refused != null) {
            return refused.problem(HttpHeaders.EMPTY);
        }
        boolean busy = DatabaseBusy.causes(failure);
        if (failure != null) {
            MDC.put(RequestIdFilter.LOG_KEY, response.getHeader(RequestIdFilter.HEADER));
            if (request.getAttribute(RequestIdFilter.DATA_CLASS) instanceof String dataClass) {
                MDC.put(LogContext.DATA_CLASS, dataClass);
            }
            try {
                if (busy) {
                    LOG.warn("The request was turned away, as the database is busy: {}", failure.toString());
                } else {
                    LOG.error("The request failed", failure);
                }
            } finally {
                MDC.remove(RequestIdFilter.LOG_KEY);
                MDC.remove(LogContext.DATA_CLASS);
            }
        }
        if (busy) {
            return Problems.busy();
        }
        String code = request.getAttribute(Problems.CODE) instanceof String given ? given : null;
        return Problems.response(status, code, detail(request, status), HttpHeaders.EMPTY);
    }

    /** A refusal may say why. What the engine got wrong itself stays in the logs. */
    private static @Nullable String detail(HttpServletRequest request, int status) {
        boolean refusal = status < HttpStatus.INTERNAL_SERVER_ERROR.value();
        return refusal && request.getAttribute(RequestDispatcher.ERROR_MESSAGE) instanceof String message && !message.isBlank()
                ? message
                : null;
    }
}
