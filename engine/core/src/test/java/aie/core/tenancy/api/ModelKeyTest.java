package aie.core.tenancy.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;

import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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

    /** The message never holds what was given, since that may be a key with a space too many. */
    @ParameterizedTest
    @MethodSource("notKeys")
    void anythingElseIsRefusedWithoutBeingShown(String given) {
        assertThatThrownBy(() -> ModelKey.of(given))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A model key is 20 to 512 printable ASCII characters without spaces");
    }
}
