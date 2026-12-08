package aie.core.tenancy.api;

import java.util.Arrays;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * An application's own API key for a model provider (ADR-0002 decision 4). It prints as {@code <masked>} wherever it
 * goes, so it reaches no log, trace or error message by accident (S-6). Only {@link #reveal()} gives the key itself, for
 * the request to its provider; its last four characters may be shown, so a tenant can tell its keys apart.
 */
public final class ModelKey {

    /** The shortest key taken. Both providers' keys are far longer. */
    public static final int MIN_LENGTH = 20;
    /** The longest key taken. */
    public static final int MAX_LENGTH = 512;
    /** What a key may hold: printable ASCII without spaces, since it goes into a request header as it is. */
    private static final Pattern KEY = Pattern.compile("[!-~]+");

    private final String key;

    private ModelKey(String key) {
        this.key = key;
    }

    /** @throws IllegalArgumentException for a key that is not 20 to 512 printable ASCII characters without spaces, never naming it */
    public static ModelKey of(String key) {
        if (key == null || key.length() < MIN_LENGTH || key.length() > MAX_LENGTH || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("A model key is " + MIN_LENGTH + " to " + MAX_LENGTH
                    + " printable ASCII characters without spaces");
        }
        return new ModelKey(key);
    }

    /** The key itself, for the request to its provider and nothing else. */
    public String reveal() {
        return key;
    }

    /** The key's last four characters. */
    public String last4() {
        return key.substring(key.length() - 4);
    }

    /**
     * What the key is when its shape shows it is not an API key (ADR-0002 decision 2), or empty. The engine takes only an
     * API key from the provider's console, never a token of a sign-in to a subscription. Only shapes that tell themselves
     * apart are refused here; a key that its provider does not take is found by trying it (point 53-4).
     */
    public Optional<NotAnApiKey> notAnApiKey() {
        return Arrays.stream(NotAnApiKey.values()).filter(kind -> kind.shape.test(key)).findFirst();
    }

    /** The kinds of key whose shape shows they are not an API key. */
    public enum NotAnApiKey {
        /**
         * Anthropic's OAuth tokens: sk-ant-oat01-..., which a sign-in to a Claude subscription gives, and the refresh
         * token sk-ant-ort01-... that comes with it.
         */
        OAUTH_TOKEN("an OAuth token", key -> key.startsWith("sk-ant-oat") || key.startsWith("sk-ant-ort")),
        /** Anthropic's admin key, sk-ant-admin01-..., which manages an organization and calls no model. */
        ADMIN_KEY("an admin key", key -> key.startsWith("sk-ant-admin")),
        /**
         * A JSON Web Token, which sign-ins give: its header is a JSON object, so its base64url starts with eyJ, and a dot
         * ends it. No provider's API key has this shape.
         */
        JWT("a JWT", key -> key.startsWith("eyJ") && key.indexOf('.') > 0);

        private final String description;
        private final Predicate<String> shape;

        NotAnApiKey(String description, Predicate<String> shape) {
            this.description = description;
            this.shape = shape;
        }

        /** The kind, as a sentence names it: an OAuth token, an admin key, a JWT. */
        public String description() {
            return description;
        }
    }

    /** Never the key. */
    @Override
    public String toString() {
        return "<masked>";
    }
}
