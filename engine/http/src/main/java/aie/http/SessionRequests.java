package aie.http;

import aie.core.tenancy.api.SessionGroups;
import aie.core.tenancy.api.SessionTokens;
import aie.core.tenancy.api.SessionTokens.IdentityLevel;
import aie.http.api.model.CreateSessionRequest;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * The checks on a {@code POST /v1/sessions} body, with the limits of the contract's CreateSessionRequest. The scopes
 * and context travel inside the token, which the browser sends in a request header, so they are kept small. The groups stay
 * with the engine. A body that fails a check gets 400 before anything is made, so it leaves no end user behind. The host's
 * IDs and the context values take no NUL (point 37): the database cannot store one, and the context goes on to the host's
 * actions (blueprint 6.6).
 */
final class SessionRequests {

    static final int MAX_EXTERNAL_ID = 255;
    static final int MAX_SCOPES = 20;
    static final int MAX_SCOPE = 64;
    static final int MAX_CONTEXT = 10;
    static final int MAX_CONTEXT_KEY = 40;
    static final int MAX_CONTEXT_VALUE = 200;
    /** An anonymous session's previous_token: more than any token the engine issues, which stay near 3 KB (point 43). */
    static final int MAX_PREVIOUS_TOKEN = 4096;
    /** Scope names and context keys, as the contract's pattern says. It must match the whole name. */
    static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.:-]+");

    /**
     * A body that passed every check. A host that gives no level has not said that it checked the user, so the level is
     * {@code unverified} then (ADR-0005). The locale is in standard form, or null without one.
     */
    record Checked(String externalId, IdentityLevel identityLevel, List<String> groups, List<String> scopes,
            Map<String, String> context, String locale) {
    }

    private SessionRequests() {
    }

    /** The body as the token will carry it. {@code tokens} counts the bytes, so the limit is what the token holds. */
    static Checked check(CreateSessionRequest body, SessionTokens tokens) {
        String externalId = externalUserId(body.getExternalUserId());
        List<String> scopes = body.getScopes() == null ? List.of() : body.getScopes();
        if (scopes.size() > MAX_SCOPES) {
            throw refused("scopes may have at most " + MAX_SCOPES + " entries");
        }
        if (!scopes.stream().allMatch(scope -> isName(scope, MAX_SCOPE))) {
            throw refused("each scope must have 1 to " + MAX_SCOPE + " letters, digits or _ . : -");
        }
        Map<String, String> context = body.getContext() == null ? Map.of() : body.getContext();
        if (context.size() > MAX_CONTEXT) {
            throw refused("context may have at most " + MAX_CONTEXT + " entries");
        }
        if (!context.keySet().stream().allMatch(key -> isName(key, MAX_CONTEXT_KEY))) {
            throw refused("each context key must have 1 to " + MAX_CONTEXT_KEY + " letters, digits or _ . : -");
        }
        if (!context.values().stream().allMatch(SessionRequests::isContextValue)) {
            throw refused("each context value must be a string of at most " + MAX_CONTEXT_VALUE + " characters");
        }
        if (context.values().stream().anyMatch(value -> value.indexOf('\0') >= 0)) {
            throw refused("each context value cannot hold a NUL character");
        }
        String locale = locale(body.getLocale());
        int bytes = tokens.claimsBytes(scopes, context);
        if (bytes > SessionTokens.MAX_CLAIMS_BYTES) {
            throw refused("scopes and context may take at most " + SessionTokens.MAX_CLAIMS_BYTES
                    + " bytes together as JSON, and these take " + bytes);
        }
        IdentityLevel level = body.getIdentityLevel() == null
                ? IdentityLevel.UNVERIFIED
                : IdentityLevel.fromWireName(body.getIdentityLevel().getValue()).orElseThrow();
        List<String> groups = groups(body.getGroups());
        if (!groups.isEmpty() && level != IdentityLevel.VERIFIED) {
            throw refused("groups needs identity_level verified, as anyone can say that they are a user whom the host has not checked");
        }
        return new Checked(externalId, level, groups, List.copyOf(scopes), Map.copyOf(context), locale);
    }

    /** The host's IDs of a user's groups, as the contract's ExternalGroupIds allows them, each once, or none without any. */
    static List<String> groups(List<String> value) {
        if (value == null) {
            return List.of();
        }
        if (value.size() > SessionGroups.MAX_GROUPS) {
            throw refused("groups may have at most " + SessionGroups.MAX_GROUPS + " entries");
        }
        for (String group : value) {
            if (group == null || group.isEmpty() || group.codePointCount(0, group.length()) > MAX_EXTERNAL_ID) {
                throw refused("each group must have 1 to " + MAX_EXTERNAL_ID + " characters");
            }
            if (group.indexOf('\0') >= 0) {
                throw refused("each group cannot hold a NUL character");
            }
        }
        return value.stream().distinct().toList();
    }

    /**
     * The host's ID of a user, as the contract's ExternalUserId allows it and the database can store it: without a NUL
     * (point 37). The contract counts characters, not UTF-16 units.
     */
    static String externalUserId(String value) {
        if (value == null || value.isEmpty() || value.codePointCount(0, value.length()) > MAX_EXTERNAL_ID) {
            throw refused("external_user_id must have 1 to " + MAX_EXTERNAL_ID + " characters");
        }
        if (value.indexOf('\0') >= 0) {
            throw refused("external_user_id cannot hold a NUL character");
        }
        return value;
    }

    /** The locale in standard form, or null without one. Anonymous sessions take it the same way. */
    static String locale(String value) {
        return value == null ? null : SessionTokens.standardLocale(value).orElseThrow(() ->
                refused("locale must be a BCP 47 language tag of at most " + SessionTokens.MAX_LOCALE + " characters, such as ja-JP"));
    }

    /**
     * An anonymous session's previous_token as the contract allows it, or null without one (point 43). Whether it can be
     * renewed is not a check: a token that cannot be renewed just makes a new visitor.
     */
    static String previousToken(String value) {
        if (value == null) {
            return null;
        }
        if (value.codePointCount(0, value.length()) > MAX_PREVIOUS_TOKEN) {
            throw refused("previous_token must have at most " + MAX_PREVIOUS_TOKEN + " characters");
        }
        if (value.indexOf('\0') >= 0) {
            throw refused("previous_token cannot hold a NUL character");
        }
        return value;
    }

    private static boolean isName(String name, int maxLength) {
        return name != null && name.length() <= maxLength && NAME.matcher(name).matches();
    }

    /** The contract counts characters, so a value of 200 symbols outside the basic plane passes too. */
    private static boolean isContextValue(String value) {
        return value != null && value.codePointCount(0, value.length()) <= MAX_CONTEXT_VALUE;
    }

    private static ResponseStatusException refused(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }
}
