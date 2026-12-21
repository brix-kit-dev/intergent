package aie.http;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * A request's body is at most {@link #MAX_BODY}, whoever sends it and wherever it goes (point 85). This comes before
 * every filter that answers a request, the CORS preflight's and the credential checks, so a body whose stated length is
 * over the limit is refused before any of it is read, for a request with a credential or without one. One sent without
 * its length is counted as it is read, and refused once it passes the limit, so no reader in the engine gets more than
 * one byte past it. Both get 413, invalid_request. A request whose body nothing reads, such as one without a credential,
 * is answered without it, as ever.
 *
 * <p>What nothing read of a body, such as the rest of a refused one, Tomcat reads after the answer and throws away, up to
 * its swallow size of 2 MiB, so that the client may read the answer before the connection closes; it keeps none of it.
 * A client that asks before it sends a body (Expect: 100-continue) is told to go on only once the engine reads the body
 * ({@link TomcatContinue}), so one refused before that sends none of it.
 *
 * <p>A filter that needs the whole body before Spring reads it, such as the site key's or the Idempotency-Key's, reads it
 * with {@link #read}. A reader that finds a body over the limit gets {@link TooLarge}: one in a filter after this one
 * leaves its filter, and this answers it; one under Spring's message converters comes back as a body Spring could not
 * read, and {@link ProblemAdvice} answers it. On the browser's paths the page may read the refusal as it may read the
 * others there (see {@link ApiKeyFilter}): one before the credential is known, and every one to a browser's token, but
 * none to a request a server key passed.
 *
 * <p>Tomcat reads two kinds of body itself, past every filter: a form's, when its parameters are asked for, which it
 * reads up to about the same limit, keeping no parameters of a larger one, and a multipart body, which it does not read
 * at all. No operation takes either. Both are set in application.yaml.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
class BodyLimitFilter extends OncePerRequestFilter {

    /**
     * 1 MiB: well above the largest body the contract describes, a message of 32,000 characters, each of them written
     * as a JSON escape, and small enough that the body of a request in memory never matters much on its own.
     */
    static final int MAX_BODY = 1024 * 1024;
    static final String DETAIL = "The body may be at most 1 MiB";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > MAX_BODY) {
            refuse(request, response);
            return;
        }
        try {
            chain.doFilter(new Limited(request), response);
        } catch (TooLarge tooLarge) {
            if (response.isCommitted()) {
                throw tooLarge;
            }
            refuse(request, response);
        }
    }

    /**
     * The whole body of a request, which is never more than the limit: a body that is gets {@link TooLarge} instead,
     * once the first byte over the limit is read, through this filter's count or, should that not be in place, this
     * method's own.
     */
    static byte[] read(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            throw new TooLarge();
        }
        return body;
    }

    /** Whether a failure is a body over the limit, anywhere among its causes. */
    static boolean tooLarge(@Nullable Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof TooLarge) {
                return true;
            }
        }
        return false;
    }

    private static void refuse(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (request.getAttribute(ApiKeyFilter.CALLER) == null || request.getAttribute(ApiKeyFilter.BROWSER) != null) {
            ApiKeyFilter.allowPage(request, response);
        }
        response.sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, DETAIL);
    }

    /** What a reader of a body gets once the body passes the limit. */
    static final class TooLarge extends IOException {

        TooLarge() {
            super(DETAIL);
        }
    }

    /** The request, whose body counts what is read of it and throws {@link TooLarge} once that passes the limit. */
    private static final class Limited extends HttpServletRequestWrapper {

        private @Nullable ServletInputStream body;
        private @Nullable BufferedReader reader;

        Limited(HttpServletRequest request) {
            super(request);
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (reader != null) {
                throw new IllegalStateException("The body is already being read as characters");
            }
            if (body == null) {
                body = new Counted(super.getInputStream());
            }
            return body;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            if (reader == null) {
                if (body != null) {
                    throw new IllegalStateException("The body is already being read as bytes");
                }
                String encoding = getCharacterEncoding();
                Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
                reader = new BufferedReader(new InputStreamReader(new Counted(super.getInputStream()), charset));
            }
            return reader;
        }
    }

    /**
     * The body as Tomcat gives it, read no further than one byte past the limit. Once that byte is read, every read after
     * fails as that one did, and reads nothing.
     */
    private static final class Counted extends ServletInputStream {

        private final ServletInputStream in;
        private long read;

        Counted(ServletInputStream in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            refusePastTheLimit();
            int next = in.read();
            if (next >= 0) {
                count(1);
            }
            return next;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            refusePastTheLimit();
            int got = in.read(buffer, offset, (int) Math.min(length, MAX_BODY + 1L - read));
            if (got > 0) {
                count(got);
            }
            return got;
        }

        private void count(int got) throws TooLarge {
            read += got;
            refusePastTheLimit();
        }

        private void refusePastTheLimit() throws TooLarge {
            if (read > MAX_BODY) {
                throw new TooLarge();
            }
        }

        @Override
        public int available() throws IOException {
            return in.available();
        }

        @Override
        public boolean isFinished() {
            return in.isFinished();
        }

        @Override
        public boolean isReady() {
            return in.isReady();
        }

        /** The engine reads request bodies in blocking mode only. */
        @Override
        public void setReadListener(ReadListener listener) {
            throw new UnsupportedOperationException("Request bodies are read in blocking mode");
        }
    }
}
