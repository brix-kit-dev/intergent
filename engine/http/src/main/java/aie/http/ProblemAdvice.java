package aie.http;

import aie.core.DatabaseBusy;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Turns every failure inside a controller or Spring MVC into a problem. A failure on the engine's side is logged here,
 * while the log context still holds the Request-Id, and the caller learns nothing about it but that ID.
 */
@RestControllerAdvice
class ProblemAdvice extends ResponseEntityExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ProblemAdvice.class);

    @Override
    protected @Nullable ResponseEntity<Object> handleExceptionInternal(
            Exception failure, @Nullable Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        if (status.is5xxServerError()) {
            return internalError(failure);
        }
        // On a 404 of its own, Spring's detail only talks about static resources, which mean nothing to a caller.
        String detail = status.value() == HttpStatus.NOT_FOUND.value() && !(failure instanceof ResponseStatusException) ? null
                : detail(failure, body);
        return logged(failure, Problems.response(status.value(), detail, headers));
    }

    /**
     * Spring's own detail here is only "Failed to read request", so this one says which field is wrong. A body refused
     * while it was read is refused for that rather than unreadable: too large (point 85), with no room for it now, or
     * not come in time (point 92).
     */
    @Override
    protected @Nullable ResponseEntity<Object> handleHttpMessageNotReadable(
            HttpMessageNotReadableException failure, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        BodyLimitFilter.Refused refused = BodyLimitFilter.refused(failure);
        return logged(failure, refused != null ? refused.problem(headers)
                : Problems.response(status.value(), UnreadableBodies.detail(failure.getCause()), headers));
    }

    /**
     * Says at DEBUG why a request was refused, by the classes of the exceptions alone: their messages quote the request, so
     * Spring's own line, which holds them, never reaches the log (point 113).
     */
    private static ResponseEntity<Object> logged(Exception failure, ResponseEntity<Object> answer) {
        Throwable cause = failure.getCause();
        LOG.debug("Refused with {}: {}{}", answer.getStatusCode().value(), failure.getClass().getName(),
                cause == null ? "" : ", caused by " + cause.getClass().getName());
        return answer;
    }

    /** Spring writes these for the caller, so they say what is wrong with the request and nothing about the engine. */
    private static @Nullable String detail(Exception failure, @Nullable Object body) {
        if (body instanceof ProblemDetail problem) {
            return problem.getDetail();
        }
        return failure instanceof ErrorResponse response ? response.getBody().getDetail() : null;
    }

    /**
     * Once the answer has started, no problem can follow it, so the failure leaves Spring as it came: RequestIdFilter
     * logs it once and cuts the connection (code point 34).
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> failed(Exception failure, HttpServletResponse response) throws Exception {
        if (response.isCommitted()) {
            throw failure;
        }
        return internalError(failure);
    }

    /**
     * A busy database is no fault of the engine's, and under load many requests meet it, so each leaves one line and no
     * stack trace (point 82).
     */
    private static ResponseEntity<Object> internalError(Exception failure) {
        if (DatabaseBusy.causes(failure)) {
            LOG.warn("The request was turned away, as the database is busy: {}", failure.toString());
            return Problems.busy();
        }
        LOG.error("The request failed", failure);
        return Problems.response(HttpStatus.INTERNAL_SERVER_ERROR.value(), null, HttpHeaders.EMPTY);
    }
}
