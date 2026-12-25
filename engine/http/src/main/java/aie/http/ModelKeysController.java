package aie.http;

import aie.core.gateway.api.Gateway;
import aie.core.gateway.api.ModelKeyChecks;
import aie.core.gateway.api.ModelKeyChecks.KeyRefused;
import aie.core.gateway.api.ModelKeyChecks.KeyTaken;
import aie.core.gateway.api.ModelKeyChecks.KeyUnchecked;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ModelKey;
import aie.core.tenancy.api.ModelKey.NotAnApiKey;
import aie.core.tenancy.api.ModelKeyProviders;
import aie.core.tenancy.api.ModelKeys;
import aie.core.tenancy.api.ModelKeys.PlacedKey;
import aie.http.api.ModelKeysApi;
import aie.http.api.model.ModelKeyList;
import aie.http.api.model.PutModelKeyRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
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
 * The model-keys operations of the contract (point 53-2-2, ADR-0002 decision 4): an application places, reads and
 * removes its own API keys at the model providers. Server keys only, as the contract's x-callers say, so a browser's
 * token never gets here (S-10); with On-Behalf-Of, the keys are those of the lower tenant's application the key acts as.
 * A key is placed only once its provider has taken it (point 53-4-2-2). A key never comes back, and no detail repeats
 * one (S-6). The gateway calls the application's models with these keys (point 53-5-3-3); a key whose provider refused
 * it then is listed as refused, with when and with which status (point 53-5-4-4).
 */
@RestController
class ModelKeysController implements ModelKeysApi {

    /**
     * The version of the contract's x-model-key-attestation: the text that an application's owner confirms before placing
     * a key. A key is placed only under this one, and the row keeps it. ModelKeysControllerTest holds it to the contract.
     */
    static final String ATTESTATION_VERSION = "2026-12-08";
    /** The status of a key in use that its provider has not refused. */
    static final String ACTIVE = "active";
    /** The status of a key in use that its provider refused, which the engine uses no more (point 53-5-4). */
    static final String REFUSED = "refused";
    /** The contract's Provider: the name of the adapter of the provider's models. */
    private static final Pattern PROVIDER = Pattern.compile("[a-z][a-z0-9-]{0,31}");
    private static final String PROVIDER_RULE = "provider must be 1 to 32 lower-case letters, digits and -, starting with a letter";
    /** The contract's Limit: a page holds 1 to 100 keys, and 20 when the caller asks for no number. */
    private static final int MIN_PAGE = 1;
    private static final int MAX_PAGE = 100;
    private static final String LIMIT_RULE = "limit must be a whole number from " + MIN_PAGE + " to " + MAX_PAGE;
    /** A cursor is the next_cursor of a page before: the provider of its last key. */
    private static final String CURSOR_RULE = "cursor must be a next_cursor of this list";
    /**
     * Retry-After of a key its provider could not check, when the provider asked for no wait (point 53-4-2-2): as long as
     * a breaker skips a model that fails (M3-12-3), since a provider that fails now is likely to fail for a while.
     */
    static final Duration UNCHECKED_RETRY_AFTER = Duration.ofSeconds(30);

    private final ModelKeys keys;
    private final ModelKeyProviders providers;
    private final ModelKeyChecks checks;
    private final HttpServletRequest request;

    ModelKeysController(ModelKeys keys, ModelKeyProviders providers, ModelKeyChecks checks, HttpServletRequest request) {
        this.keys = keys;
        this.providers = providers;
        this.checks = checks;
        this.request = request;
    }

    /**
     * Places the key, or replaces the one in use, which is wiped. The body is checked before anything else, then whether
     * the cell takes a tenant's key for the provider: any other provider is not found. Then a key whose shape shows it is
     * not an API key is refused, such as an OAuth token of a sign-in to a subscription (ADR-0002 decision 2). Only then
     * does the provider check the key (point 53-4-2-2), within 10 seconds, while it holds one of the tenant's places among
     * the calls under way here (M3-6-3). A key the provider refuses is model_key_rejected; one it could not check now is
     * model_unavailable, and a tenant with no place free is rate_limited, each with how long to wait. None of them is
     * placed, and the key in use stays. The row keeps the caller's server key and the attestation's version.
     */
    @Override
    public ResponseEntity<aie.http.api.model.ModelKey> putModelKey(String provider, PutModelKeyRequest body,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        String named = provider(provider);
        ModelKey key = key(body.getApiKey());
        attested(body.getAttestationVersion());
        if (!providers.takes(named)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        key.notAnApiKey().ifPresent(kind -> {
            throw new Rejected(kind);
        });
        Owner caller = caller();
        switch (checks.checkKey(caller.tenantId(), named, key.reveal())) {
            case KeyTaken taken -> {
                // The provider took it, so it is placed.
            }
            case KeyRefused refused -> throw new Rejected(refused);
            case KeyUnchecked unchecked -> throw new Unchecked(
                    unchecked.retryAfter() == null ? UNCHECKED_RETRY_AFTER : unchecked.retryAfter());
            case Gateway.TooManyCalls full -> throw new TenantFull();
        }
        return ResponseEntity.ok(shown(keys.place(caller, named, key, ATTESTATION_VERSION)));
    }

    /**
     * Removes the key in use and wipes it. A provider the cell no longer takes a tenant's key for is not asked about, so
     * its key can still be removed; without a key in use, the provider is not found.
     */
    @Override
    public ResponseEntity<Void> deleteModelKey(String provider, @Nullable String engineVersion, @Nullable String traceparent,
            @Nullable String onBehalfOf) {
        if (!keys.remove(caller(), provider(provider))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return ResponseEntity.noContent().build();
    }

    /**
     * The keys in use, in the order of their providers' names, each as a character compares, one page after the cursor.
     * An application has a key for a few providers at most, so the page is cut here. A key removed between two pages
     * moves no other: the next page starts after the cursor's provider, whether or not it still has a key.
     */
    @Override
    public ResponseEntity<ModelKeyList> listModelKeys(Integer limit, @Nullable String cursor, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        int size = pageSize(limit);
        String after = cursor(cursor);
        List<PlacedKey> rest = keys.list(caller()).stream()
                .sorted(Comparator.comparing(PlacedKey::provider))
                .filter(placed -> after == null || placed.provider().compareTo(after) > 0)
                .toList();
        List<PlacedKey> page = rest.subList(0, Math.min(size, rest.size()));
        return ResponseEntity.ok(new ModelKeyList(page.stream().map(ModelKeysController::shown).toList(),
                rest.size() > size ? page.getLast().provider() : null));
    }

    /**
     * A limit that is not a whole number never reaches listModelKeys, since Spring cannot make it an Integer. It gets the
     * limit's own rule, as a number out of range does. Of this controller's parameters only the limit is not text.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Object> notAWholeNumber(MethodArgumentTypeMismatchException mismatch) {
        return Problems.response(HttpStatus.BAD_REQUEST.value(), LIMIT_RULE, HttpHeaders.EMPTY);
    }

    /**
     * A key that is not an API key, or one its provider refused: the detail names its kind, or the provider's status and
     * codes, never the key, and says what to place instead.
     */
    @ExceptionHandler(Rejected.class)
    ResponseEntity<Object> rejected(Rejected rejected) {
        return Problems.response(HttpStatus.UNPROCESSABLE_CONTENT.value(), "model_key_rejected", rejected.getMessage(),
                HttpHeaders.EMPTY);
    }

    /**
     * A key its provider could not check now (point 53-4 decision 3): model_unavailable, with the wait the provider asked
     * for, or {@link #UNCHECKED_RETRY_AFTER}. Why it could not, which may name classes of the engine's libraries, is in
     * the log alone.
     */
    @ExceptionHandler(Unchecked.class)
    ResponseEntity<Object> unchecked(Unchecked unchecked) {
        return Problems.response(HttpStatus.SERVICE_UNAVAILABLE.value(), "model_unavailable", unchecked.getMessage(),
                retryAfter(unchecked.retryAfter));
    }

    /**
     * The tenant has as many model calls under way here as it may (M3-6-3), so its key was not checked: rate_limited, with
     * the wait of an answer, as for a message.
     */
    @ExceptionHandler(TenantFull.class)
    ResponseEntity<Object> tenantFull(TenantFull full) {
        return Problems.response(HttpStatus.TOO_MANY_REQUESTS.value(), full.getMessage(),
                retryAfter(ConversationController.RETRY_AFTER));
    }

    private static HttpHeaders retryAfter(Duration wait) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, Long.toString(wait.toSeconds()));
        return headers;
    }

    /**
     * A key as the contract shows it: never the key itself, only its last four characters; and once its provider
     * refused it, when it first did and with which status (point 53-5-4-4), never what it said, which the keys do not
     * keep.
     */
    private static aie.http.api.model.ModelKey shown(PlacedKey placed) {
        ModelKeys.Refusal refusal = placed.refusal();
        aie.http.api.model.ModelKey shown = new aie.http.api.model.ModelKey(placed.provider(), placed.last4(),
                refusal == null ? ACTIVE : REFUSED, placed.createdAt().atOffset(ZoneOffset.UTC));
        return refusal == null ? shown
                : shown.refusedAt(refusal.at().atOffset(ZoneOffset.UTC)).refusedStatus(refusal.status());
    }

    /** The provider of the path, as the contract's Provider allows it, checked before anything is looked up. */
    private static String provider(String provider) {
        if (!PROVIDER.matcher(provider).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, PROVIDER_RULE);
        }
        return provider;
    }

    /** The key of the body. The detail never repeats it, whatever was wrong with it. */
    private static ModelKey key(@Nullable String apiKey) {
        try {
            return ModelKey.of(apiKey);
        } catch (IllegalArgumentException notAKey) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "api_key must be " + ModelKey.MIN_LENGTH + " to "
                    + ModelKey.MAX_LENGTH + " printable ASCII characters without spaces, as the provider issued it");
        }
    }

    /** Only the current text's version is taken: a key placed under an older text would be kept without its consent. */
    private static void attested(@Nullable String version) {
        if (!ATTESTATION_VERSION.equals(version)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "attestation_version must be the current version of x-model-key-attestation, " + ATTESTATION_VERSION);
        }
    }

    /** The page size the caller asked for, as the contract's Limit allows it; Spring gives 20 without a number. */
    private static int pageSize(Integer limit) {
        if (limit < MIN_PAGE || limit > MAX_PAGE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, LIMIT_RULE);
        }
        return limit;
    }

    /** The cursor, written as a next_cursor is: a provider. An empty one is refused, as for every list. */
    private static @Nullable String cursor(@Nullable String cursor) {
        if (cursor != null && !PROVIDER.matcher(cursor).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, CURSOR_RULE);
        }
        return cursor;
    }

    /** ApiKeyFilter has put the caller here before any /v1 request reaches a controller. */
    private Owner caller() {
        return Objects.requireNonNull((Owner) request.getAttribute(ApiKeyFilter.CALLER), "No caller on a /v1 request");
    }

    /**
     * A key that is not an API key, or that its provider refused, for {@link #rejected}. It carries no stack, and nothing of
     * the key: the provider's refusal has its status and codes, never its message, which may quote the key.
     */
    private static final class Rejected extends RuntimeException {

        private static final long serialVersionUID = 1L;

        Rejected(NotAnApiKey kind) {
            super("The key looks like " + kind.description() + ", not an API key. Create an API key in the provider's "
                    + "console and place that", null, false, false);
        }

        Rejected(KeyRefused refused) {
            super("The provider refused the key, so it was not placed: " + refused.reason() + ". Place an API key that the "
                    + "provider takes and that may list its models", null, false, false);
        }
    }

    /** A key its provider could not check now, for {@link #unchecked}. It carries no stack, and nothing of the key. */
    private static final class Unchecked extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final Duration retryAfter;

        Unchecked(Duration retryAfter) {
            super("The provider could not check the key now, so it was not placed. Place it again after Retry-After", null,
                    false, false);
            this.retryAfter = retryAfter;
        }
    }

    /** A tenant with no place free for a check, for {@link #tenantFull}. It carries no stack, and nothing of the key. */
    private static final class TenantFull extends RuntimeException {

        private static final long serialVersionUID = 1L;

        TenantFull() {
            super("The tenant has as many questions and model calls under way as it may have at once, so the key was not"
                    + " checked or placed. Place it again after Retry-After", null, false, false);
        }
    }
}
