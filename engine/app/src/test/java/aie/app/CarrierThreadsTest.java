package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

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

    @Test
    void aJavaBefore24MayMakeEnoughForEveryConnection() {
        CarrierThreads.allowEnough(21);

        assertThat(System.getProperty(CarrierThreads.SETTING)).isEqualTo("10000");
        assertThat(CarrierThreads.areKept(23)).isTrue();
    }

    @Test
    void aLaterJavaKeepsItsOwnSetting() {
        CarrierThreads.allowEnough(24);
        CarrierThreads.allowEnough(25);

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
