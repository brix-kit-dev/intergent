package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * S-6, M3-7-1: verify.sh fails the build when its log holds any of the data the spot checks plant. These tests hold the
 * pattern it looks for to {@link PlantedData}, and to what a masked log holds instead.
 */
class BuildLogPlantedTest {

    private static Pattern planted;

    @BeforeAll
    static void readThePattern() throws IOException, URISyntaxException {
        Path testClasses = Path.of(BuildLogPlantedTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String script = Files.readString(testClasses.getParent().getParent().getParent().resolve("verify.sh"));
        Matcher line = Pattern.compile("(?m)^planted='([^']+)'$").matcher(script);
        assertThat(line.find()).as("verify.sh sets planted").isTrue();
        planted = Pattern.compile(line.group(1));
    }

    @Test
    void itFindsEveryPlantedValue() {
        for (String value : PlantedData.ALL) {
            assertThat(planted.matcher("2026-12-01 ERROR said " + value + ".").find()).as(value).isTrue();
        }
    }

    /** The masked forms, and the check that refuses the planted row, pass. */
    @Test
    void itLetsWhatAMaskedLogHoldsThrough() {
        assertThat(planted.matcher("Card [card], call [phone] or write to [email]; spot_check_refuses").find()).isFalse();
    }

    /** Every planted value but the row is personal data the rules mask, so a log only holds it when masking failed. */
    @Test
    void theRulesMaskEveryPlantedPersonalValue() {
        assertThat(RedactingEncoder.redacted(PlantedData.PHONE)).isEqualTo("[phone]");
        assertThat(RedactingEncoder.redacted(PlantedData.EMAIL)).isEqualTo("[email]");
        assertThat(RedactingEncoder.redacted(PlantedData.CARD)).isEqualTo("[card]");
        assertThat(RedactingEncoder.redacted(PlantedData.ROW)).isEqualTo(PlantedData.ROW);
    }
}
