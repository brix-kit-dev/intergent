package aie.http;

import aie.core.Ids;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.IdempotencyKeys.Claim;
import aie.core.tenancy.api.IdempotencyKeys.Key;
import aie.http.UploadFilter.Received;
import aie.core.tenancy.api.IdempotencyKeys;
import aie.core.tenancy.api.SessionTokens;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Idempotency-Key of blueprint 6.2 on every POST of the public API that changes something. The same key with the same request gets the
 * first answer again, whatever it was but for those below, so the work runs once; a retry that should run again takes
 * a new key. The same key with a different request is refused. This runs after the key and version checks, so it knows the tenant and the
 * application, and a request those checks refuse leaves the key free. A browser's request is told apart by its end user
 * too, so one end user's key never brings back another's answer.
 *
 * <p>A 429 says that nothing ran and that the caller should come back after Retry-After, and so does a 503, when the
 * database is busy (point 82). A 402 and a 403 say that nothing ran either, and what they say changes with a setting, such
 * as a raised budget (ADR-0005). A 401 comes this late only for a server key that was revoked while its request came in,
 * and the application may send that again with another (point 89). So none of them is stored, and the key is let go: a
 * retry with the same key runs the request.
 *
 * <p>The answer is stored after the controller has given it. A process that dies in between, or a request that ends
 * in an exception no controller turned into an answer, leaves the key claimed until its lease runs out; then a retry
 * runs the request again (see {@link IdempotencyKeys}).
 *
 * <p>A request that asks a model is answered once whatever happens (point 81). Its key names the answer's message from
 * the moment it is taken, before anything is asked, and {@link #ANSWER} tells the controller that ID, to ask under it. A
 * retry gets the same ID, whether the first request is still waiting, was answered or died on the way: the controller
 * follows that message, or asks for it when it was never asked for, which only one request can do. So nothing of the
 * answer is stored here, however it goes out; only a refusal made before anything was asked is, for a retry to get it
 * again. A stream goes out unbuffered, through {@link #STREAMING}. A request that asks for a stream is another request
 * than the same one asking for JSON (M2-10-2), so the same key on both is refused.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 7)
class IdempotencyFilter extends OncePerRequestFilter {

    static final String HEADER = "Idempotency-Key";
    /** The contract allows 1 to 255 characters. */
    static final int MAX_KEY = 255;
    /** The answers of a request that did nothing and may fare otherwise when it comes again, so they are never replayed. */
    static final Set<Integer> COME_AGAIN = Set.of(401, 402, 403, 429, 503);
    /**
     * A request attribute a controller sets to the top-level fields of its JSON answer that must not be stored, such as
     * a new key's secret. A replay then leaves them out, so no secret is kept for the 24 hours of a key.
     */
    static final String NOT_STORED = "aie.http.idempotency.not-stored";
    /**
     * A request attribute this filter sets to a {@link Streaming} for each request whose key it took. A controller that
     * streams its answer calls it before the first event.
     */
    static final String STREAMING = "aie.http.idempotency.streaming";
    /**
     * A request attribute this filter sets to the {@link Named} answer of a request that asks for one: the message its key
     * names (point 81).
     */
    static final String ANSWER = "aie.http.idempotency.answer";
    /** The operation that asks a model: POST .../messages of a conversation. */
    private static final Pattern ASKS = Pattern.compile("/v1/conversations/[^/]+/messages");

    /**
     * The message that is the answer to a request with a key.
     *
     * @param retry whether the same request came before, so that the message may be there already
     */
    record Named(String messageId, boolean retry) {
    }

    /** The POST that only reads. Its answer is made anew each time, so no copy outlives a document that is removed (point 146). */
    private static final String READS = "/v1/retrieve";

    /** How long a caller who is turned away waits for its key to be let go: a few milliseconds do, unless the database is busy. */
    private static final Duration A_MOMENT = Duration.ofMillis(200);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Logger LOG = LoggerFactory.getLogger(IdempotencyFilter.class);

    private final IdempotencyKeys keys;

    IdempotencyFilter(IdempotencyKeys keys) {
        this.keys = keys;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !PublicApi.contains(request) || !HttpMethod.POST.matches(request.getMethod()) || request.getHeader(HEADER) == null
                || READS.equals(request.getServletPath());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        List<String> values = Collections.list(request.getHeaders(HEADER));
        if (values.size() != 1 || values.getFirst().isEmpty() || values.getFirst().length() > MAX_KEY) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Send one " + HEADER + " of 1 to " + MAX_KEY + " characters");
            return;
        }
        // The fingerprint covers the whole body, so the body is read into memory: no more than any body may be (point 85).
        // The request reads it from there, and the copy goes once it has (point 92).
        // A file has gone to the disk by now, and what it holds stands for it.
        Received file = UploadFilter.received(request);
        CachedBodyRequest cached = file == null ? BodyLimitFilter.cached(request) : null;
        HttpServletRequest body = cached == null ? request : cached;
        Owner caller = Objects.requireNonNull((Owner) request.getAttribute(ApiKeyFilter.CALLER), "No caller on a /v1 request");
        Key key = new Key(caller.tenantId(), caller.applicationId(), values.getFirst());
        String fingerprint = fingerprint(request, cached == null ? file.identity() : cached.body(), StreamedRequests.wanted(request), endUser(request));
        String answerId = ASKS.matcher(request.getServletPath()).matches() ? Ids.next("msg") : null;
        switch (answerId == null ? keys.claim(key, fingerprint) : keys.claim(key, fingerprint, answerId)) {
            case Claim.Acquired acquired -> run(body, response, chain, key, answerId);
            case Claim.InUse inUse -> refuse(request, response, HttpServletResponse.SC_CONFLICT,
                    "idempotency_key_in_use", "A request with this " + HEADER + " is still running");
            case Claim.Reused reused -> refuse(request, response, 422,
                    "idempotency_key_reused", "This " + HEADER + " belongs to a different request");
            case Claim.Finished(int status, String answer) -> replay(response, status, answer);
            case Claim.Answer(String messageId) -> retry(body, response, chain, messageId);
        }
    }

    /**
     * What the rest of the chain answers is stored first, then sent. A failure to store still sends it. One of {@link
     * #COME_AGAIN} lets the key go first, for a caller who comes again at once. That may wait for the very database that
     * turned the caller away, so it has a thread of its own, and the caller is told after a moment all the same (point 82).
     * An answer that streams goes out as it is written.
     *
     * <p>A key that names its answer keeps naming it: of what such a request is answered, only a refusal is stored, which
     * a client's error made before anything was asked, and only while no retry has come. After one of {@link #COME_AGAIN}
     * or a failure the answer may still be asked for, by a retry with the same key, or be there already.
     *
     * @param answerId the message the key names, or null when the request asks no model
     */
    private void run(HttpServletRequest request, HttpServletResponse response, FilterChain chain, Key key,
            @Nullable String answerId) throws ServletException, IOException {
        ContentCachingResponseWrapper answer = new ContentCachingResponseWrapper(response);
        AtomicBoolean streamed = new AtomicBoolean();
        request.setAttribute(STREAMING, (Streaming) () -> {
            streamed.set(true);
            return response;
        });
        if (answerId != null) {
            request.setAttribute(ANSWER, new Named(answerId, false));
        }
        chain.doFilter(request, answer);
        if (streamed.get()) {
            return;
        }
        int status = answer.getStatus();
        if (COME_AGAIN.contains(status)) {
            if (answerId == null) {
                Map<String, String> logContext = MDC.getCopyOfContextMap();
                try {
                    Thread.startVirtualThread(() -> letGo(key, logContext)).join(A_MOMENT);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException | Error e) {
                    // With no thread to be had, the caller is told all the same, and the key's lease lets it go later.
                    LOG.error("An {} could not be let go, so a retry gets 409 until its lease runs out, and then runs the"
                            + " request", HEADER, e);
                }
            }
            answer.copyBodyToResponse();
            return;
        }
        try {
            if (answerId == null) {
                keys.finish(key, status, storable(request, answer.getContentAsByteArray()));
            } else if (HttpStatus.valueOf(status).is4xxClientError()) {
                keys.refuse(key, answerId, status, storable(request, answer.getContentAsByteArray()));
            }
        } catch (RuntimeException e) {
            LOG.error("The answer to an {} could not be stored, so a retry after the lease runs the request again", HEADER, e);
        }
        answer.copyBodyToResponse();
    }

    /** @param logContext the request's, whose ID a failure's line then has */
    private void letGo(Key key, @Nullable Map<String, String> logContext) {
        if (logContext != null) {
            MDC.setContextMap(logContext);
        }
        try {
            keys.release(key);
        } catch (RuntimeException e) {
            LOG.error("An {} could not be let go, so a retry gets 409 until its lease runs out, and then runs the request",
                    HEADER, e);
        }
    }

    /** The answer as it may be kept. When fields must go and they cannot be taken out, nothing of the body is kept. */
    private static String storable(HttpServletRequest request, byte[] answer) {
        if (!(request.getAttribute(NOT_STORED) instanceof Set<?> fields) || fields.isEmpty()) {
            return new String(answer, StandardCharsets.UTF_8);
        }
        try {
            if (JSON.readTree(answer) instanceof ObjectNode object) {
                fields.forEach(field -> object.remove(String.valueOf(field)));
                return JSON.writeValueAsString(object);
            }
        } catch (JacksonException e) {
            LOG.warn("An answer with fields that must not be stored was not a JSON object, so its body was not kept");
            return "";
        }
        return "";
    }

    /**
     * A retry of a request that asks a model: the controller answers with the message the key names, and asks for it only
     * if it was never asked for. The key stays as it is, whatever comes of the retry, and nothing is buffered.
     */
    private static void retry(HttpServletRequest request, HttpServletResponse response, FilterChain chain, String messageId)
            throws ServletException, IOException {
        request.setAttribute(ANSWER, new Named(messageId, true));
        chain.doFilter(request, response);
    }

    /** The first answer again. Only this request's own Request-Id differs. */
    private static void replay(HttpServletResponse response, int status, String answer) throws IOException {
        if (answer.isEmpty() && status >= HttpServletResponse.SC_BAD_REQUEST) {
            // A refusal made with sendError left no body here; the error page writes the problem again.
            response.sendError(status);
            return;
        }
        response.setStatus(status);
        if (!answer.isEmpty()) {
            response.setContentType(status >= HttpServletResponse.SC_BAD_REQUEST
                    ? MediaType.APPLICATION_PROBLEM_JSON_VALUE
                    : MediaType.APPLICATION_JSON_VALUE);
            response.getOutputStream().write(answer.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void refuse(HttpServletRequest request, HttpServletResponse response, int status, String code, String detail)
            throws IOException {
        request.setAttribute(Problems.CODE, code);
        response.sendError(status, detail);
    }

    /** What a controller calls to answer an idempotent request as a stream. */
    @FunctionalInterface
    interface Streaming {

        /** The response to stream the answer through, unbuffered. The filter stores nothing of it. */
        HttpServletResponse start();
    }

    /** The end user of a request made with a browser's token, or null for one made with a server key. */
    private static @Nullable String endUser(HttpServletRequest request) {
        return request.getAttribute(ApiKeyFilter.BROWSER) instanceof SessionTokens.Session session ? session.endUserId() : null;
    }

    /**
     * The method, the path and the body: the same key on another operation is another request. A request that asks for a
     * stream is another request than the same one asking for JSON (M2-10 decision 1), so its fingerprint says so. A
     * browser's request names its end user too, so another end user of the application with the same key makes another
     * request and never gets this one's answer (M2-12 decision 2). That of any other request is as it was before, so the
     * keys stored before still match.
     */
    private static String fingerprint(HttpServletRequest request, byte[] body, boolean streamed, @Nullable String endUser) {
        String query = request.getQueryString();
        String target = (endUser == null ? "" : "end user " + endUser + "\n") + (streamed ? "stream\n" : "")
                + request.getMethod() + " " + request.getServletPath() + (query == null ? "" : "?" + query) + "\n";
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(target.getBytes(StandardCharsets.UTF_8));
            digest.update(body);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime has SHA-256", e);
        }
    }
}
