package aie.http;

import aie.core.Ids;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ApiKeyManagement;
import aie.core.tenancy.api.ApiKeyManagement.CreatedKey;
import aie.core.tenancy.api.ApiKeyManagement.KeyStoppedException;
import aie.core.tenancy.api.ApiKeyManagement.WorkingKey;
import aie.core.tenancy.api.EndUsers;
import aie.core.tenancy.api.SessionGroups;
import aie.core.tenancy.api.SessionTokens;
import aie.core.tenancy.api.SessionTokens.IdentityLevel;
import aie.core.tenancy.api.SessionTokens.Issued;
import aie.http.api.IdentityApi;
import aie.http.api.model.ApiKey;
import aie.http.api.model.ApiKeyList;
import aie.http.api.model.CreateAnonymousSessionRequest;
import aie.http.api.model.CreateApiKeyRequest;
import aie.http.api.model.CreateSessionRequest;
import aie.http.api.model.CreatedApiKey;
import aie.http.api.model.Session;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/**
 * The identity operations of the contract: creating, listing and revoking keys, and creating sessions and anonymous
 * sessions. The generated interface has no defaults, so every operation has to be here.
 */
@RestController
class IdentityController implements IdentityApi {

    /** The contract allows a name of up to 100 characters. */
    static final int MAX_NAME = 100;
    /** The contract's KeyId: this prefix, then letters and digits, at most 64 characters in all. */
    private static final String KEY_PREFIX = "key_";
    private static final int MAX_KEY_ID = 64;
    private static final Pattern KEY_ID = Pattern.compile(KEY_PREFIX + "[0-9A-Za-z]+");
    /** The contract's Limit: a page holds 1 to 100 keys, and 20 when the caller asks for no number. */
    private static final int MIN_PAGE = 1;
    private static final int MAX_PAGE = 100;
    private static final String LIMIT_RULE = "limit must be a whole number from " + MIN_PAGE + " to " + MAX_PAGE;
    /** A cursor is the next_cursor of a page before: the ID of its last key. */
    private static final String CURSOR_RULE = "cursor must be a next_cursor of this list";

    private final ApiKeyManagement keys;
    private final EndUsers endUsers;
    private final SessionGroups sessionGroups;
    private final SessionTokens sessionTokens;
    private final SentMessagesFilter sent;
    private final HttpServletRequest request;

    IdentityController(ApiKeyManagement keys, EndUsers endUsers, SessionGroups sessionGroups, SessionTokens sessionTokens,
            SentMessagesFilter sent, HttpServletRequest request) {
        this.keys = keys;
        this.endUsers = endUsers;
        this.sessionGroups = sessionGroups;
        this.sessionTokens = sessionTokens;
        this.sent = sent;
        this.request = request;
    }

    /**
     * A key of another application, an unknown one and a revoked one all read as missing. A key ID the contract does not
     * allow is refused before that, and nothing is looked up for it, as for a conversation or message ID (point 36).
     */
    @Override
    public ResponseEntity<Void> deleteApiKey(
            String keyId, @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        String id = keyId(keyId);
        if (!keys.revoke(caller(), id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return ResponseEntity.noContent().build();
    }

    /** The key ID of the path, as the contract's KeyId allows it. The whole ID has to match, as a conversation ID does. */
    private static String keyId(String keyId) {
        if (!isKeyId(keyId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "key_id must be " + KEY_PREFIX
                    + " followed by 1 to " + (MAX_KEY_ID - KEY_PREFIX.length()) + " letters or digits");
        }
        return keyId;
    }

    private static boolean isKeyId(String text) {
        return KEY_ID.matcher(text).matches() && text.length() <= MAX_KEY_ID;
    }

    /**
     * The keys of the caller's application that work, one page after the cursor, never with a key itself (point 89): after a
     * leak they show which of them were made with the leaked one. One key more than the page is read, to know whether
     * another follows.
     */
    @Override
    public ResponseEntity<ApiKeyList> listApiKeys(Integer limit, @Nullable String cursor, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        if (limit < MIN_PAGE || limit > MAX_PAGE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, LIMIT_RULE);
        }
        if (cursor != null && !isKeyId(cursor)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, CURSOR_RULE);
        }
        List<WorkingKey> read = keys.list(caller(), limit + 1, cursor);
        List<WorkingKey> page = read.subList(0, Math.min(limit, read.size()));
        return ResponseEntity.ok(new ApiKeyList(page.stream().map(IdentityController::shown).toList(),
                read.size() > limit ? page.getLast().keyId() : null));
    }

    private static ApiKey shown(WorkingKey key) {
        return new ApiKey(key.keyId(), key.createdAt().atOffset(ZoneOffset.UTC))
                .name(key.name())
                .createdBy(key.createdBy())
                .expiresAt(key.expiresAt() == null ? null : key.expiresAt().atOffset(ZoneOffset.UTC));
    }

    /**
     * A limit that is not a whole number never reaches listApiKeys, since Spring cannot make it an Integer. It gets the
     * limit's own rule, as a number out of range does. Of this controller's parameters only the limit is not text.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Object> notAWholeNumber(MethodArgumentTypeMismatchException mismatch) {
        return Problems.response(HttpStatus.BAD_REQUEST.value(), LIMIT_RULE, HttpHeaders.EMPTY);
    }

    /** The caller's key was revoked, or expired, while its request came in: the answer is that of any key that does not work. */
    @ExceptionHandler(KeyStoppedException.class)
    ResponseEntity<Object> stopped(KeyStoppedException stopped) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.WWW_AUTHENTICATE, ApiKeyFilter.INVALID_KEY);
        return Problems.response(HttpStatus.UNAUTHORIZED.value(), ApiKeyFilter.NOT_VALID, headers);
    }

    /**
     * Another key for the caller's application, so old and new keys work side by side during a rotation. Only a hash of
     * the key is kept, so the answer stored for an Idempotency-Key leaves the key out (contract: CreatedApiKey.key). A
     * name takes no NUL, which the database cannot store (point 37).
     */
    @Override
    public ResponseEntity<CreatedApiKey> createApiKey(CreateApiKeyRequest body, @Nullable String idempotencyKey,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        OffsetDateTime expiresAt = body.getExpiresAt();
        if (expiresAt != null && !expiresAt.toInstant().isAfter(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "expires_at must be in the future");
        }
        String name = body.getName();
        if (name != null && name.codePointCount(0, name.length()) > MAX_NAME) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "name may be at most " + MAX_NAME + " characters");
        }
        if (name != null && name.indexOf('\0') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "name cannot hold a NUL character");
        }
        CreatedKey created = keys.create(caller(), name, expiresAt == null ? null : expiresAt.toInstant());
        request.setAttribute(IdempotencyFilter.NOT_STORED, Set.of("key"));
        CreatedApiKey answer = new CreatedApiKey(created.keyId(), created.createdAt().atOffset(ZoneOffset.UTC))
                .key(created.key())
                .name(created.name())
                .expiresAt(created.expiresAt() == null ? null : created.expiresAt().atOffset(ZoneOffset.UTC));
        return ResponseEntity.status(HttpStatus.CREATED).body(answer);
    }

    /**
     * A token for an end user of the caller's application, with the end user made the first time the host's ID is seen. A
     * user whom the host has not checked is another one than the checked one of the same ID (ADR-0005). For On-Behalf-Of,
     * the caller is already the lower tenant's application. The engine never stores a token, so the answer stored for an
     * Idempotency-Key leaves it out (contract: Session.token). The user's groups are kept for as long as the token lives, and
     * before anyone gets it, so no token names a session whose groups nobody knows (ADR-0007, rule 3).
     */
    @Override
    public ResponseEntity<Session> createSession(CreateSessionRequest body, @Nullable String idempotencyKey,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        SessionRequests.Checked checked = SessionRequests.check(body, sessionTokens);
        sent.hold(request, "", checked.groups());
        Owner caller = caller();
        String endUserId = checked.identityLevel() == IdentityLevel.VERIFIED
                ? endUsers.resolve(caller, checked.externalId())
                : endUsers.resolveUnverified(caller, checked.externalId());
        String sessionId = checked.groups().isEmpty() ? null : Ids.next("ses");
        Issued issued = sessionTokens.issue(new SessionTokens.Session(caller.tenantId(), caller.applicationId(), endUserId,
                checked.identityLevel(), checked.scopes(), checked.context(), checked.locale(), sessionId));
        if (sessionId != null) {
            sessionGroups.keep(caller, sessionId, checked.groups(), issued.expiresAt());
        }
        request.setAttribute(IdempotencyFilter.NOT_STORED, Set.of("token"));
        Session answer = new Session(issued.expiresAt().atOffset(ZoneOffset.UTC), endUserId, checked.identityLevel().wireName())
                .token(issued.token())
                .scopes(checked.scopes());
        return ResponseEntity.status(HttpStatus.CREATED).body(answer);
    }

    /**
     * A token with the lowest rights for a visitor of the host's site (blueprint 6.5): no scopes, no context, and an end
     * user of its own. A visitor who brings a token that can still be renewed keeps that token's end user, and so their
     * conversations (point 43); any other visitor gets a new one. SiteKeyFilter has checked the site key and the origin,
     * so the caller is the key's application. The token is never stored, so a replay leaves it out, as it does for
     * sessions.
     */
    @Override
    public ResponseEntity<Session> createAnonymousSession(CreateAnonymousSessionRequest body,
            @Nullable String idempotencyKey, @Nullable String engineVersion, @Nullable String traceparent) {
        String locale = SessionRequests.locale(body.getLocale());
        String previousToken = SessionRequests.previousToken(body.getPreviousToken());
        Owner caller = caller();
        SessionTokens.Renewable before = renewable(caller, previousToken).orElse(null);
        String endUserId = before == null ? endUsers.anonymous(caller) : before.session().endUserId();
        SessionTokens.Session visitor = new SessionTokens.Session(caller.tenantId(), caller.applicationId(), endUserId,
                IdentityLevel.ANONYMOUS, List.of(), Map.of(), locale);
        Issued issued = before == null ? sessionTokens.issue(visitor) : sessionTokens.renew(visitor, before.since());
        request.setAttribute(IdempotencyFilter.NOT_STORED, Set.of("token"));
        Session answer = new Session(issued.expiresAt().atOffset(ZoneOffset.UTC), endUserId, IdentityLevel.ANONYMOUS.wireName())
                .token(issued.token())
                .scopes(List.of());
        return ResponseEntity.status(HttpStatus.CREATED).body(answer);
    }

    /**
     * A visitor's earlier token, when SessionTokens can renew it and it is of the caller's tenant and application (point
     * 43). Its end user carries over, and when their first token was issued. Nothing else does: the new token has the
     * locale this request gives, as for any visitor.
     */
    private Optional<SessionTokens.Renewable> renewable(Owner caller, @Nullable String previousToken) {
        return Optional.ofNullable(previousToken)
                .flatMap(sessionTokens::renewable)
                .filter(before -> before.session().tenantId().equals(caller.tenantId())
                        && before.session().applicationId().equals(caller.applicationId()));
    }

    /** ApiKeyFilter has put the caller here before any /v1 request reaches a controller. */
    private Owner caller() {
        return Objects.requireNonNull((Owner) request.getAttribute(ApiKeyFilter.CALLER), "No caller on a /v1 request");
    }

}
