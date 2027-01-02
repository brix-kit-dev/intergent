package aie.http;

import aie.modules.knowledge.api.UploadedFiles;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * A request's body is at most {@link #MAX_BODY}, whoever sends it and wherever it goes (point 85). This comes before
 * every filter that answers a request, the CORS preflight's and the credential checks, so a body whose stated length is
 * over the limit is refused before any of it is read, for a request with a credential or without one. One sent without
 * its length is counted as it is read, and refused once it passes the limit, so no reader in the engine gets more than
 * one byte past it. Both get 413, invalid_request. A request whose body nothing reads, such as one without a credential,
 * is answered without it, as ever. Before any credential is known, a body is at most {@link #ANONYMOUS_MAX_BODY}, on any
 * path and whoever in the engine reads it (point 92), Tomcat aside (below): only the trade of a site key for a token
 * reads one then, and Spring's form filter, which would read a form's on any path, is off (application.yaml).
 *
 * <p>The instance holds no more of the bodies than its {@link BodyLimits} (point 92). A body takes room for its bytes
 * as they come, past its first {@link #FREE}, and gives it back once it has been read to its end: so a request holds
 * none while it works or streams its answer, however long that is. A body a filter reads first, the site key's or the
 * Idempotency-Key's, or both, keeps its room until the request has read the last filter's copy, which then lets the
 * body go ({@link CachedBodyRequest}). A body that is refused, or not read to its end, gives its room back at the
 * latest when its request ends. A read that finds no room gets {@link TooBusy}, so the request is refused at once with
 * 429 and Retry-After. Whose room a body takes, {@link Room} says: half of it is for servers, by the tenant of
 * their server key, whomever the request acts for, and half for visitors, with browsers' tokens, a small share for each
 * tenant's, as a public site key lets anyone be a visitor; a body read before any credential takes a visitors' share of
 * its own, which no trade needs. A body that has not come within the deadline, counted from when the engine first reads
 * it, gets {@link TooSlow}, 408, at its first read after the deadline, as does one that pauses for half the deadline,
 * which is as long as Tomcat waits for the next of its bytes ({@link TomcatBodies}). Tomcat answers that one itself, as
 * soon as its wait is over, and its answer comes from {@link ProblemErrorController}. So no body holds room for long,
 * however slowly it comes: at most the deadline and half of it.
 *
 * <p>What nothing read of a body, such as the rest of a refused one, Tomcat reads after the answer and throws away, up to
 * its swallow size of 2 MiB, so that the client may read the answer before the connection closes; it keeps none of it.
 * A client that asks before it sends a body (Expect: 100-continue) is told to go on only once the engine reads the body,
 * so one refused before that sends none of it.
 *
 * <p>A filter that needs the whole body before Spring reads it, such as the site key's or the Idempotency-Key's, reads it
 * with {@link #cached}. A reader whose body is refused gets a {@link Refused}: one in a filter after this one leaves its
 * filter, and this answers it; one under Spring's message converters comes back as a body Spring could not read, and
 * {@link ProblemAdvice} answers it. On the browser's paths the page may read the refusal as it may read the others there
 * (see {@link ApiKeyFilter}): one before the credential is known, and every one to a browser's token, but none to a
 * request a server key passed.
 *
 * <p>Tomcat reads two kinds of body itself, past every filter: a form's, when its parameters are asked for, which it
 * reads up to about the same limit, keeping no parameters of a larger one, and a multipart body, which it does not read
 * at all. No operation takes either, and none asks for a form's parameters, since every operation takes JSON alone.
 * Both are set in application.yaml.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
class BodyLimitFilter extends OncePerRequestFilter {

    /**
     * 1 MiB: the longest document a host may push (ADR-0006), and above the largest other bodies the contract describes. A
     * message of 32,000 characters from a user in 200 groups, each of 255 characters, takes 997,000 bytes when every character
     * is written as a JSON escape, as 12 bytes (point 160). A search for such a user with the longest filter takes some 450,000
     * in UTF-8, and is too long only if it is all escapes (point 162). It is small enough that the body of a request in memory
     * never matters much on its own; what many documents hold at once, {@link SentMessagesFilter} counts.
     */
    static final int MAX_BODY = 1024 * 1024;
    /**
     * 64 KiB, for a body read before any credential is known: above the largest trade of a site key the contract allows,
     * about 52 KB with each of its characters written as a JSON escape, as {@link #MAX_BODY} is above the largest
     * message: its previous_token may have 4,096 characters outside the basic plane (point 43), 12 bytes each as escapes,
     * besides a site_key of 255 characters and a locale of 35.
     */
    static final int ANONYMOUS_MAX_BODY = 64 * 1024;
    /**
     * 8 KiB, the part of any body that takes no room. Tomcat reads one body at a time on a connection, as it speaks
     * HTTP/1.1 alone, so what these parts hold is bounded by the connections, as all that Tomcat holds for them is:
     * with the buffers they are read into, some tens of KiB a connection. Most bodies are smaller: every trade of a
     * site key that a client makes of the engine's own strings, about 4.5 KB, as its token, its site key and its locale
     * are ASCII, and most messages. So a share that is full refuses only the bodies past these.
     */
    static final int FREE = 8 * 1024;
    /** Bodies come within seconds, and give their room back once read. */
    static final Duration RETRY_AFTER = Duration.ofSeconds(1);

    private final BodyLimits limits;
    private final Room room;
    /** On the disk, for files. */
    private final Room disk;

    @Autowired
    BodyLimitFilter(ObjectProvider<BodyLimits> limits) {
        this(limits.getIfAvailable(() -> BodyLimits.DEFAULT));
    }

    BodyLimitFilter(BodyLimits limits) {
        this.limits = limits;
        this.room = new Room(limits.room());
        this.disk = new Room(limits.disk());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        int max = maxBody(request);
        if (request.getContentLengthLong() > max) {
            refuse(request, response, new TooLarge(max));
            return;
        }
        Limited limited = new Limited(request, max);
        try {
            chain.doFilter(limited, response);
        } catch (Refused refused) {
            // Committed, the answer is out already, or Tomcat gives it: the 408 to a body it waited too long for.
            if (!response.isCommitted()) {
                refuse(request, response, refused);
            }
        } finally {
            limited.giveBack();
        }
    }

    /** What the bodies from the tenant's servers or visitors hold now. */
    long held(Room.Holder holder) {
        return room.held(holder);
    }

    /**
     * The request with its whole body read, for a filter that looks at the body before the request reads it, and the
     * body kept until the request has read it: its room too. A filter after another reads the other's copy, and its own
     * copy takes that one's room over, so the body holds its room until the request has read the last copy. The body is
     * never more than its limit: one that is gets {@link TooLarge} instead, once the first byte over the limit is read,
     * through this filter's count or, should that not be in place, this method's own.
     */
    static CachedBodyRequest cached(HttpServletRequest request) throws IOException {
        int max = maxBody(request);
        ServletInputStream in = request.getInputStream();
        Runnable giveBack = in instanceof Counted counted ? counted.keep()
                : request instanceof CachedBodyRequest copy ? copy.handOver() : () -> { };
        byte[] body = in.readNBytes(max + 1);
        if (body.length > max) {
            throw new TooLarge(max);
        }
        return new CachedBodyRequest(request, body, giveBack);
    }

    /** Why a body was refused, anywhere among a failure's causes, or null when it was not. */
    static @Nullable Refused refused(@Nullable Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof Refused refused) {
                return refused;
            }
        }
        return null;
    }

    private static int maxBody(HttpServletRequest request) {
        if (UploadFilter.handles(request)) {
            return UploadFilter.MAX_BODY;
        }
        return SiteKeyFilter.handles(request) ? ANONYMOUS_MAX_BODY : MAX_BODY;
    }

    private static void refuse(HttpServletRequest request, HttpServletResponse response, Refused refused) throws IOException {
        if (request.getAttribute(ApiKeyFilter.CALLER) == null || request.getAttribute(ApiKeyFilter.BROWSER) != null) {
            ApiKeyFilter.allowPage(request, response);
        }
        String retryAfter = refused.retryAfter();
        if (retryAfter != null) {
            response.setHeader(HttpHeaders.RETRY_AFTER, retryAfter);
        }
        response.sendError(refused.status(), refused.getMessage());
    }

    /** What a reader of a body gets once the body is refused, and every time it reads again after. */
    abstract static sealed class Refused extends IOException permits TooLarge, TooBusy, TooSlow {

        private static final long serialVersionUID = 1L;

        Refused(String detail) {
            super(detail);
        }

        abstract int status();

        /** The seconds a caller waits before it tries again, when trying again soon may work. */
        @Nullable String retryAfter() {
            return null;
        }

        /** The answer to a request whose body this refused, with these headers besides its own. */
        ResponseEntity<Object> problem(HttpHeaders headers) {
            HttpHeaders answer = new HttpHeaders();
            answer.addAll(headers);
            String retryAfter = retryAfter();
            if (retryAfter != null) {
                answer.set(HttpHeaders.RETRY_AFTER, retryAfter);
            }
            return Problems.response(status(), getMessage(), answer);
        }
    }

    /** A body past its limit: 413. */
    static final class TooLarge extends Refused {

        private static final long serialVersionUID = 1L;

        TooLarge(int max) {
            super(max == UploadFilter.MAX_BODY ? "A file may have at most " + UploadedFiles.MAX_SIZE / MAX_BODY + " MiB"
                    : "The body may be at most " + (max % MAX_BODY == 0 ? max / MAX_BODY + " MiB" : max / 1024 + " KiB"));
        }

        @Override
        int status() {
            return HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE;
        }
    }

    /** A body the instance has no room for now: 429, to try again soon. */
    static final class TooBusy extends Refused {

        private static final long serialVersionUID = 1L;

        TooBusy() {
            super("This instance has no room for this request's body now, so try again after Retry-After");
        }

        @Override
        int status() {
            return 429;
        }

        @Override
        String retryAfter() {
            return Long.toString(RETRY_AFTER.toSeconds());
        }
    }

    /** A body that did not come in time: 408. */
    static final class TooSlow extends Refused {

        private static final long serialVersionUID = 1L;

        TooSlow(Duration deadline, Duration pause) {
            super("The body must arrive within " + words(deadline) + ", with no pause of " + words(pause));
        }

        private static String words(Duration time) {
            long millis = time.toMillis();
            if (millis % 1000 != 0) {
                return millis + " milliseconds";
            }
            return millis == 1000 ? "1 second" : millis % 60_000 == 0 && millis > 60_000 ? millis / 60_000 + " minutes" : millis / 1000 + " seconds";
        }

        @Override
        int status() {
            return HttpServletResponse.SC_REQUEST_TIMEOUT;
        }
    }

    /** The request, whose body is read through one {@link Counted} stream, as bytes or as characters. */
    private final class Limited extends HttpServletRequestWrapper {

        private final int max;
        private @Nullable Counted counted;
        private @Nullable ServletInputStream body;
        private @Nullable BufferedReader reader;

        Limited(HttpServletRequest request, int max) {
            super(request);
            this.max = max;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (reader != null) {
                throw new IllegalStateException("The body is already being read as characters");
            }
            if (body == null) {
                body = counted();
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
                reader = new BufferedReader(new InputStreamReader(counted(), charset));
            }
            return reader;
        }

        private Counted counted() throws IOException {
            counted = new Counted((HttpServletRequest) getRequest(), super.getInputStream(), max);
            return counted;
        }

        /** What room the body holds still, given back as the request ends. */
        void giveBack() {
            if (counted != null) {
                counted.giveBack();
            }
        }
    }

    /**
     * The body as Tomcat gives it, read no further than one byte past its limit, which is {@link #ANONYMOUS_MAX_BODY}
     * while the request has no caller, no later than its deadline from the first read, and only into room there is.
     * Once a read is refused, every read after fails as that one did, and reads nothing. What it reads past its first
     * {@link #FREE} bytes is held as its tenant's servers' or visitors', or, before any credential, as no tenant's, until
     * the body ends, unless a filter keeps it longer, or is refused.
     */
    private final class Counted extends ServletInputStream {

        private final HttpServletRequest request;
        private final ServletInputStream in;
        private final int max;
        private final Duration time;
        /** Where the body goes as it comes. */
        private final Room place;
        private boolean started;
        private long deadline;
        private long read;
        private boolean ended;
        private boolean kept;
        private long held;
        private Room.Holder holder = new Room.Holder(Room.Side.VISITORS, Room.BEFORE_ANY_CREDENTIAL);
        private @Nullable Refused refused;

        Counted(HttpServletRequest request, ServletInputStream in, int max) {
            this.request = request;
            this.in = in;
            this.max = max;
            boolean isFile = UploadFilter.handles(request);
            this.time = isFile ? limits.fileDeadline() : limits.deadline();
            this.place = isFile ? disk : room;
            this.kept = isFile; // It stays on the disk until its request ends.
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int got = read(one, 0, 1);
            return got <= 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (refused != null) {
                throw refused;
            }
            if (ended || length == 0) {
                return ended ? -1 : 0;
            }
            if (!started) {
                started = true;
                deadline = System.nanoTime() + time.toNanos();
            } else if (System.nanoTime() - deadline > 0) {
                throw remember(tooSlow());
            }
            int limit = request.getAttribute(ApiKeyFilter.CALLER) == null ? Math.min(max, ANONYMOUS_MAX_BODY) : max;
            int got;
            try {
                got = in.read(buffer, offset, (int) Math.min(length, Math.max(1, limit + 1L - read)));
            } catch (IOException e) {
                if (!timedOut(e)) {
                    throw e;
                }
                // Tomcat has answered 408 already, and its error page takes the failure it notes for why.
                TooSlow slow = tooSlow();
                request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, slow);
                throw remember(slow);
            }
            if (got < 0) {
                ended = true;
                if (!kept) {
                    giveBack();
                }
            } else if (got > 0) {
                read += got;
                if (read > limit) {
                    throw remember(new TooLarge(limit));
                }
                hold(got);
            }
            return got;
        }

        /**
         * Room for what was read past the body's first {@link #FREE} bytes: that of the servers of the server key's
         * tenant, or of the caller's tenant's visitors, or, before the request has a caller, the visitors' share of no
         * tenant. Whose it is, the body's first room decides.
         */
        private void hold(int got) throws Refused {
            long bytes = Math.min(got, read - FREE);
            if (bytes <= 0) {
                return;
            }
            if (held == 0) {
                holder = Room.Holder.of(request);
            }
            if (!place.take(holder, bytes)) {
                throw remember(new TooBusy());
            }
            held += bytes;
        }

        /** A refused body holds no room: its reader stops, and nothing of it is kept. */
        private Refused remember(Refused refusal) {
            refused = refusal;
            giveBack();
            return refusal;
        }

        /** {@link TomcatBodies} has Tomcat wait as long for the next bytes of any body. */
        private TooSlow tooSlow() {
            return new TooSlow(time, limits.deadline().dividedBy(2));
        }

        /** Keeps the room past the body's end, for a filter's copy of the body; what is returned gives it back. */
        Runnable keep() {
            kept = true;
            return this::giveBack;
        }

        /** Tomcat waited as long as it may for the next bytes of the body. */
        private static boolean timedOut(IOException failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof SocketTimeoutException) {
                    return true;
                }
            }
            return false;
        }

        void giveBack() {
            place.giveBack(holder, held);
            held = 0;
        }

        @Override
        public int available() throws IOException {
            return refused != null || ended ? 0 : in.available();
        }

        @Override
        public boolean isFinished() {
            return ended || in.isFinished();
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
