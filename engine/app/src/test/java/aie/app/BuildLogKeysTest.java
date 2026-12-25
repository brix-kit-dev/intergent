package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.core.tenancy.api.ApiKeys;
import aie.core.tenancy.api.SiteKeys;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Code point 28: verify.sh fails the build when the build printed a key. These tests hold the shapes it looks for to the
 * keys the engine really issues, and to the model providers' keys an application places (point 53-2-1). They never print
 * a key: a failure names only the kind of key, its environment and cell.
 */
class BuildLogKeysTest {

    private static final List<String> ENVIRONMENTS = List.of("test", "live");
    /** The shortest and the longest cell code, and two in between. */
    private static final List<String> CELLS = List.of("a", "dev", "jp1", "cell0001");

    /** Each kind of model key, by name, as the providers make them. */
    private static final Map<String, String> MODEL_KEYS = Map.of(
            "Anthropic API key", FakeModelKeys.anthropic(1),
            "Anthropic admin key", FakeModelKeys.anthropic("admin01", 2),
            "Anthropic OAuth token", FakeModelKeys.anthropic("oat01", 3),
            "OpenAI project key", FakeModelKeys.openAi("proj", 4),
            "OpenAI service account key", FakeModelKeys.openAi("svcacct", 5),
            "OpenAI admin key", FakeModelKeys.openAi("admin", 6),
            "OpenAI older key", FakeModelKeys.openAiLegacy(7));

    private static Pattern shape;
    private static Pattern modelShape;

    @BeforeAll
    static void readTheShapes() throws IOException, URISyntaxException {
        Path testClasses = Path.of(BuildLogKeysTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String script = Files.readString(testClasses.getParent().getParent().getParent().resolve("verify.sh"));
        shape = Pattern.compile(variable(script, "key_shape"));
        modelShape = Pattern.compile(variable(script, "model_key_shape"));
    }

    private static String variable(String script, String name) {
        Matcher line = Pattern.compile("(?m)^" + name + "='([^']+)'$").matcher(script);
        assertThat(line.find()).as("verify.sh sets %s", name).isTrue();
        return line.group(1);
    }

    private static boolean found(String printed) {
        return shape.matcher(printed).find();
    }

    private static boolean foundAModelKey(String printed) {
        return modelShape.matcher(printed).find();
    }

    @Test
    void itFindsEveryApiKey() {
        for (String environment : ENVIRONMENTS) {
            for (String cell : CELLS) {
                assertThat(found("created key_01 " + ApiKeys.issue(environment, cell) + ".")).as("API key, %s, %s", environment, cell).isTrue();
            }
        }
    }

    @Test
    void itFindsEverySiteKey() {
        for (String environment : ENVIRONMENTS) {
            for (String cell : CELLS) {
                assertThat(found("created site_01 " + SiteKeys.issue(environment, cell) + ".")).as("site key, %s, %s", environment, cell).isTrue();
            }
        }
    }

    /** After a failed test, QuietOutput prints what the test printed with every key masked. That must not fail the build. */
    @Test
    void itLetsAMaskedKeyThrough() {
        assertThat(found(QuietOutput.masked("created key_01 " + ApiKeys.issue("live", "cell0001")))).isFalse();
        assertThat(found(QuietOutput.masked("created site_01 " + SiteKeys.issue("test", "a")))).isFalse();
    }

    /** Wherever a log line holds it: alone, after a space, an = or a quote, and in JSON. */
    @Test
    void itFindsEveryKindOfModelKey() {
        MODEL_KEYS.forEach((kind, key) -> {
            for (String printed : List.of(key, "placed " + key + ".", "key=" + key, "'" + key + "'", "{\"key\":\"" + key + "\"}")) {
                assertThat(foundAModelKey(printed)).as("%s, printed as %s", kind, printed.replace(key, "the key")).isTrue();
            }
        });
    }

    @Test
    void itLetsAMaskedModelKeyThrough() {
        MODEL_KEYS.forEach((kind, key) -> assertThat(foundAModelKey(QuietOutput.masked("placed " + key + ".")))
                .as(kind).isFalse());
        assertThat(QuietOutput.masked("placed " + FakeModelKeys.anthropic(8) + ".")).isEqualTo("placed sk-ant-api03-<masked>.");
    }

    /**
     * Point 53-2-2: the api's log masks every kind of model key that this shape finds, so the log and the scan agree on
     * what a key is.
     */
    @Test
    void theApisLogMasksEveryModelKeyItFinds() {
        MODEL_KEYS.forEach((kind, key) -> assertThat(foundAModelKey(RedactingEncoder.redacted("placed " + key + ".")))
                .as(kind).isFalse());
    }

    /** Point 113: the api's log masks every key of the engine's own that this script finds, server keys and site keys. */
    @Test
    void theApisLogMasksEveryKeyOfTheEnginesItFinds() {
        for (String environment : ENVIRONMENTS) {
            for (String cell : CELLS) {
                for (String key : List.of(ApiKeys.issue(environment, cell), SiteKeys.issue(environment, cell))) {
                    assertThat(found(RedactingEncoder.redacted("created " + key + "."))).as("%s, %s", environment, cell).isFalse();
                }
            }
        }
    }

    /** Words in a build's output that hold sk- but are no key, and the stand-ins too short to be one. */
    @Test
    void itLeavesWhatOnlyLooksLikeAModelKeyAlone() {
        for (String printed : List.of("task-scheduler-thread-pool-executor-1", "disk-space-health-indicator-auto-configuration",
                "risk-assessment-report-generator-2026", "sk-test-key", "sk-ant-test-key", "sk-ant-api03-<masked>",
                "sk-proj-short")) {
            assertThat(foundAModelKey(printed)).as(printed).isFalse();
        }
    }
}
