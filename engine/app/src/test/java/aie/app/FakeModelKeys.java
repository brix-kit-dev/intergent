package aie.app;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Random;

/**
 * Made-up keys in the forms of the model providers' keys (point 53-2-1), for the tests of what an application places.
 * They are put together when a test runs, so the source holds nothing a secret scanner takes for a key. Each has the
 * provider's prefix and about its length, so it matches verify.sh's model_key_shape: a test that prints one fails the
 * build, as a real key would. The same seed gives the same key.
 */
final class FakeModelKeys {

    /** What the providers' keys are made of after their prefix. */
    private static final String URL_SAFE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    private static final String ALPHANUMERIC = URL_SAFE.substring(0, 62);

    private FakeModelKeys() {
    }

    /** Anthropic's kinds of key, by the part of the prefix after sk-ant-: api03 for an API key, admin01, oat01. */
    static String anthropic(String kind, long seed) {
        return "sk-" + "ant-" + kind + "-" + made(URL_SAFE, 95, seed);
    }

    /** An Anthropic API key. */
    static String anthropic(long seed) {
        return anthropic("api03", seed);
    }

    /** OpenAI's kinds of key, by the part of the prefix after sk-: proj, svcacct or admin. */
    static String openAi(String kind, long seed) {
        return "sk-" + kind + "-" + made(URL_SAFE, 156, seed);
    }

    /** OpenAI's older form of key, sk- and 48 letters and digits. */
    static String openAiLegacy(long seed) {
        return "sk-" + made(ALPHANUMERIC, 48, seed);
    }

    /**
     * A JSON Web Token, as a sign-in gives: a header and a body, each JSON in base64url, and a made-up signature, with a
     * dot between them (point 53-2-2). No provider takes one as an API key.
     */
    static String jwt(long seed) {
        Base64.Encoder base64url = Base64.getUrlEncoder().withoutPadding();
        return base64url.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + base64url.encodeToString(("{\"sub\":\"user-" + seed + "\",\"exp\":1893456000}").getBytes(StandardCharsets.UTF_8))
                + "." + made(URL_SAFE, 86, seed);
    }

    private static String made(String alphabet, int length, long seed) {
        Random random = new Random(seed);
        StringBuilder made = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            made.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return made.toString();
    }
}
