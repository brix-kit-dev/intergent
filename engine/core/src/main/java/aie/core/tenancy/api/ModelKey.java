package aie.core.tenancy.api;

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

    /** Never the key. */
    @Override
    public String toString() {
        return "<masked>";
    }
}
