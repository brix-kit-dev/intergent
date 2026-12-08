package aie.core.tenancy.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Point 53-2-1: a model key prints masked wherever it goes. The key here is put together when the test runs, so the
 * source holds nothing a secret scanner takes for a key, and the refused values are named, so no test's name shows one.
 */
class ModelKeyTest {

    /** In the form of an Anthropic API key. */
    private static final String KEY = "sk-" + "ant-" + "api03-" + "Ab1_-".repeat(19);

    @Test
    void itPrintsMaskedAndShowsOnlyItsLastFour() {
        ModelKey key = ModelKey.of(KEY);

        assertThat(key).hasToString("<masked>");
        assertThat("placed " + key).isEqualTo("placed <masked>");
        assertThat(String.format("placed %s", key)).isEqualTo("placed <masked>");
        assertThat(key.last4()).isEqualTo("b1_-");
        assertThat(key.reveal().equals(KEY)).isTrue();
    }

    /** A record prints its parts, so one that holds a key prints it masked too. */
    @Test
    void whatHoldsOnePrintsItMasked() {
        record Placing(String provider, ModelKey key) {
        }

        assertThat(new Placing("anthropic", ModelKey.of(KEY))).hasToString("Placing[provider=anthropic, key=<masked>]");
    }

    @Test
    void itTakes20To512PrintableCharacters() {
        assertThat(ModelKey.of("!".repeat(20)).last4()).isEqualTo("!!!!");
        assertThat(ModelKey.of("~".repeat(512)).reveal()).hasSize(512);
    }

    static Stream<Named<String>> notKeys() {
        return Stream.of(
                named("nothing", null),
                named("empty", ""),
                named("19 characters", "x".repeat(19)),
                named("513 characters", "x".repeat(513)),
                named("a space after it", KEY + " "),
                named("a space before it", " " + KEY),
                named("a line break after it", KEY + "\n"),
                named("a tab inside", KEY.substring(0, 20) + "\t" + KEY.substring(20)),
                named("a NUL inside", KEY.substring(0, 20) + "\0" + KEY.substring(20)),
                named("a letter beyond ASCII", KEY.substring(0, 20) + "é" + KEY.substring(20)),
                named("a full-width letter", KEY.substring(0, 20) + "Ａ" + KEY.substring(20)));
    }

    /** In the form of a JSON Web Token: a header, a body and a signature, each in base64url, with a dot between. */
    private static final String JWT = "eyJ" + "hbGciOiJSUzI1NiJ9" + "." + "eyJzdWIiOiIxIn0" + "." + "Ab1_-".repeat(9);

    static Stream<Arguments> notApiKeys() {
        return Stream.of(
                arguments(named("Anthropic's OAuth token", "sk-" + "ant-" + "oat01-" + "Ab1_-".repeat(19)),
                        ModelKey.NotAnApiKey.OAUTH_TOKEN, "an OAuth token"),
                arguments(named("Anthropic's OAuth refresh token", "sk-" + "ant-" + "ort01-" + "Ab1_-".repeat(19)),
                        ModelKey.NotAnApiKey.OAUTH_TOKEN, "an OAuth token"),
                arguments(named("Anthropic's admin key", "sk-" + "ant-" + "admin01-" + "Ab1_-".repeat(19)),
                        ModelKey.NotAnApiKey.ADMIN_KEY, "an admin key"),
                arguments(named("a JWT", JWT), ModelKey.NotAnApiKey.JWT, "a JWT"),
                arguments(named("a JWT without its signature", JWT.substring(0, JWT.lastIndexOf('.') + 1)),
                        ModelKey.NotAnApiKey.JWT, "a JWT"));
    }

    /** Point 53-2-2, ADR-0002 decision 2: the shapes that tell themselves apart as no API key, each by its kind. */
    @ParameterizedTest
    @MethodSource("notApiKeys")
    void aKeyWhoseShapeShowsItIsNoApiKeySaysWhatItIs(String given, ModelKey.NotAnApiKey kind, String description) {
        assertThat(ModelKey.of(given).notAnApiKey()).contains(kind);
        assertThat(kind.description()).isEqualTo(description);
    }

    static Stream<Named<String>> mayBeApiKeys() {
        return Stream.of(
                named("Anthropic's API key", KEY),
                named("another form of Anthropic's key", "sk-" + "ant-" + "api04-" + "Ab1_-".repeat(19)),
                named("OpenAI's project key", "sk-" + "proj-" + "Ab1_-".repeat(30)),
                named("OpenAI's service account key", "sk-" + "svcacct-" + "Ab1_-".repeat(30)),
                named("OpenAI's older key", "sk-" + "Ab1C2".repeat(10)),
                named("OpenAI's admin key, whose shape OpenAI does not document", "sk-" + "admin-" + "Ab1_-".repeat(30)),
                named("a key with eyJ and no dot", "eyJ" + "Ab1_-".repeat(10)),
                named("a key with eyJ inside", "sk-" + "ant-" + "api03-" + "eyJ." + "Ab1_-".repeat(19)),
                named("a key with OAuth's prefix inside", "x-sk-" + "ant-" + "oat01-" + "Ab1_-".repeat(19)));
    }

    /**
     * Anything else may be an API key, so it is not refused by its shape: a provider's key that is none is found by
     * trying it (point 53-4). OpenAI's kinds of key are not told apart by their shapes at all.
     */
    @ParameterizedTest
    @MethodSource("mayBeApiKeys")
    void anyOtherKeyMayBeAnApiKey(String given) {
        assertThat(ModelKey.of(given).notAnApiKey()).isEmpty();
    }

    /** The message never holds what was given, since that may be a key with a space too many. */
    @ParameterizedTest
    @MethodSource("notKeys")
    void anythingElseIsRefusedWithoutBeingShown(String given) {
        assertThatThrownBy(() -> ModelKey.of(given))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A model key is 20 to 512 printable ASCII characters without spaces");
    }
}
