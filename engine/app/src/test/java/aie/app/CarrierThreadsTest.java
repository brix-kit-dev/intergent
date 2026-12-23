package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Point 96: on a Java whose waiting virtual threads keep their platform threads, the JDK may make enough of those for every
 * connection. PackagedJarIT holds what it is for: slow clients hold up no one else.
 */
class CarrierThreadsTest {

    private String before;

    @BeforeEach
    void withoutTheSetting() {
        before = System.clearProperty(CarrierThreads.SETTING);
    }

    @AfterEach
    void asItWas() {
        if (before == null) {
            System.clearProperty(CarrierThreads.SETTING);
        } else {
            System.setProperty(CarrierThreads.SETTING, before);
        }
    }

    /** The engine sets it before anything else, whatever it is told to run, and for more than the connections Tomcat takes. */
    @Test
    void onAJavaBefore24TheEngineStartsWithEnoughForEveryConnection() throws IOException {
        assertThat(EngineApplication.launch(new String[0], 21)).isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(System.getProperty(CarrierThreads.SETTING)).isEqualTo("10000");
        assertThat(CarrierThreads.areKept(23)).isTrue();
        try (InputStream yaml = getClass().getResourceAsStream("/application.yaml")) {
            Matcher connections = Pattern.compile("max-connections: (\\d+)").matcher(new String(yaml.readAllBytes(), StandardCharsets.UTF_8));
            assertThat(connections.find()).isTrue();
            assertThat(Integer.parseInt(connections.group(1))).isLessThan(CarrierThreads.ENOUGH);
        }
    }

    @Test
    void aLaterJavaKeepsItsOwnSetting() {
        EngineApplication.launch(new String[0], 24);
        EngineApplication.launch(new String[0], 25);

        assertThat(System.getProperty(CarrierThreads.SETTING)).isNull();
        assertThat(CarrierThreads.areKept(24)).isFalse();
    }

    @Test
    void whatAnOperatorSetStands() {
        System.setProperty(CarrierThreads.SETTING, "512");

        CarrierThreads.allowEnough(21);

        assertThat(System.getProperty(CarrierThreads.SETTING)).isEqualTo("512");
    }
}
