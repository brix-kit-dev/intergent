package aie.core.tenancy.api;

import java.time.Duration;
import java.time.Instant;
import java.util.IllformedLocaleException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The short-lived end user tokens of blueprint 6.5. The host's server trades its key for one, and the browser then
 * uses it. A token names its tenant, application and end user, how far the host vouches for that user, what the token
 * may do, the identifiers the host bound to the session, the end user's language when the host gave one, and the session
 * itself when the engine keeps its {@link SessionGroups}. It is signed, so checking it reads no table (blueprint 7.6), and
 * it ends after {@link #LIFETIME}. An anonymous one can be traded for a new token of the same end user until
 * {@link #RENEWAL_WINDOW} after that, and until {@link #RENEWAL_LIMIT} after that visitor's first token.
 */
public interface SessionTokens {

    /** How long every token lives. It is fixed, so no caller can ask for a long-lived one. */
    Duration LIFETIME = Duration.ofHours(1);

    /**
     * How long after it expired an anonymous token still names its end user for a new token, so that a visitor who
     * comes back within it goes on with the same conversations (point 43). It is fixed, like {@link #LIFETIME}.
     */
    Duration RENEWAL_WINDOW = Duration.ofDays(7);

    /**
     * How long after a visitor's first token their end user can be renewed, however new the last token is (ADR-0005). So
     * whoever gets hold of a visitor's token does not read their conversations for ever. It is fixed, like {@link #LIFETIME}.
     */
    Duration RENEWAL_LIMIT = Duration.ofDays(30);

    /**
     * The shapes of the IDs a token carries: the type prefix of blueprint 6.2, then 1 to 60 letters and digits. An ID
     * that {@code Ids} makes has 26. A session holds only these, so no token is signed that {@link #verify} refuses.
     */
    Pattern TENANT_ID = Pattern.compile("ten_[0-9A-Za-z]{1,60}");
    Pattern APPLICATION_ID = Pattern.compile("app_[0-9A-Za-z]{1,60}");
    Pattern END_USER_ID = Pattern.compile("eu_[0-9A-Za-z]{1,60}");
    Pattern SESSION_ID = Pattern.compile("ses_[0-9A-Za-z]{1,60}");

    /** Whether the value is an ID of this shape. Null is not. */
    static boolean isId(Pattern shape, String value) {
        return value != null && shape.matcher(value).matches();
    }

    /** The longest locale, in characters. The contract's Locale has the same limit. */
    int MAX_LOCALE = 35;

    /**
     * The tag in its standard BCP 47 form, such as {@code ja-JP} for {@code ja-jp} or {@code he} for {@code iw}, or
     * empty when it is not a well-formed tag of at most {@link #MAX_LOCALE} characters.
     */
    static Optional<String> standardLocale(String tag) {
        if (tag == null || tag.length() > MAX_LOCALE) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Locale.Builder().setLanguageTag(tag).build().toLanguageTag());
        } catch (IllformedLocaleException e) {
            return Optional.empty();
        }
    }

    /**
     * The most bytes that scopes and context may take in a token, as compact UTF-8 JSON. The browser sends the token in
     * a request header, and this keeps it near 3 KB. The contract's CreateSessionRequest states the same limit.
     */
    int MAX_CLAIMS_BYTES = 2048;

    /**
     * A signed token for the session. It expires {@link #LIFETIME} from now.
     *
     * @throws IllegalArgumentException when the scopes and context take more than {@link #MAX_CLAIMS_BYTES}
     */
    Issued issue(Session session);

    /**
     * Like {@link #issue}, for a visitor whose earlier token {@link #renewable} read: the new token says when their first
     * one was issued, for {@link #RENEWAL_LIMIT} to count from.
     */
    Issued renew(Session session, Instant since);

    /**
     * How many bytes these scopes and context take in a token: the compact UTF-8 JSON that a token writes for them,
     * escapes included. Empty ones take none, because a token leaves them out.
     */
    int claimsBytes(List<String> scopes, Map<String, String> context);

    /**
     * The session in a token, or empty when the token is malformed, changed, signed with another algorithm or an
     * unknown key, or expired. Every failure looks the same, so a caller learns nothing about why.
     */
    Optional<Verified> verify(String token);

    /**
     * The session in an anonymous token that a visitor may trade for a new token of the same end user (point 43): one
     * that {@link #verify} would take but for its expiry, and that has not expired, or expired less than
     * {@link #RENEWAL_WINDOW} ago, when their first token was issued less than {@link #RENEWAL_LIMIT} ago. Empty for any
     * other token, and every failure looks the same, as for {@link #verify}.
     * A token of a host's end user is never renewable, not even while it works, because only the host vouches for that
     * user. Like {@link #verify}, it reads no table.
     */
    Optional<Renewable> renewable(String token);

    /** How far the host vouches for the end user. Anonymous tokens come from site keys, not from a server key. */
    enum IdentityLevel {
        ANONYMOUS,
        UNVERIFIED,
        VERIFIED;

        /** The name on the wire and in the contract. */
        public String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** The level with this wire name, or empty. */
        public static Optional<IdentityLevel> fromWireName(String name) {
            for (IdentityLevel level : values()) {
                if (level.wireName().equals(name)) {
                    return Optional.of(level);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * What a token says. {@code scopes} names what the token may do. {@code context} holds the business identifiers
     * the host bound to the session, such as an order number. The model cannot change them, but the browser can read
     * them, so they hold no secrets. {@code locale} is the end user's language as the host gave it, in the form
     * {@link SessionTokens#standardLocale} returns, or null when the host gave none. {@code sessionId} is the engine's ID of
     * the session, by which it finds its {@link SessionGroups}, or null for a session without groups.
     *
     * @throws IllegalArgumentException when an ID does not have its shape, such as {@link SessionTokens#TENANT_ID}, or
     *     the locale is not in that standard form
     */
    record Session(
            String tenantId,
            String applicationId,
            String endUserId,
            IdentityLevel identityLevel,
            List<String> scopes,
            Map<String, String> context,
            String locale,
            String sessionId) {

        public Session {
            requireId("tenant", TENANT_ID, tenantId);
            requireId("application", APPLICATION_ID, applicationId);
            requireId("end user", END_USER_ID, endUserId);
            if (sessionId != null) {
                requireId("own", SESSION_ID, sessionId);
            }
            scopes = List.copyOf(scopes);
            context = Map.copyOf(context);
            if (locale != null && !standardLocale(locale).equals(Optional.of(locale))) {
                throw new IllegalArgumentException("A session locale must be a BCP 47 tag in standard form, such as ja-JP");
            }
        }

        /** A session without groups. */
        public Session(String tenantId, String applicationId, String endUserId, IdentityLevel identityLevel, List<String> scopes,
                Map<String, String> context, String locale) {
            this(tenantId, applicationId, endUserId, identityLevel, scopes, context, locale, null);
        }
    }

    private static void requireId(String kind, Pattern shape, String value) {
        if (!isId(shape, value)) {
            throw new IllegalArgumentException("A session's " + kind + " ID must match " + shape.pattern() + ", and " + value + " does not");
        }
    }

    /** A new token and the moment it stops working. */
    record Issued(String token, Instant expiresAt) {
    }

    /** The session a valid token carries, and the moment it stops working. */
    record Verified(Session session, Instant expiresAt) {
    }

    /** The session a visitor's earlier token carries, and when that visitor's first token was issued. */
    record Renewable(Session session, Instant since) {
    }
}
