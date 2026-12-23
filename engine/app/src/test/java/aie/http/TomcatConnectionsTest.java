package aie.http;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Point 101: Tomcat takes no more connections at a time than a third of the heap has room for, at 128 KiB each. */
class TomcatConnectionsTest {

    @ParameterizedTest
    @CsvSource({
        // heap in MiB, the limit that was set, the limit then
        "256, 8192, 682",
        "512, 8192, 1365",
        "1024, 8192, 2730",
        "3071, 8192, 8189",
        "3072, 8192, 8192",
        "16384, 8192, 8192",
        "512, 100, 100",
        "512, -1, 1365",
        "16384, -1, 43690",
    })
    void aThirdOfTheHeapIsForTheConnections(long mebibytes, int configured, int most) {
        assertThat(TomcatConnections.most(mebibytes * 1024 * 1024, configured)).isEqualTo(most);
    }
}
