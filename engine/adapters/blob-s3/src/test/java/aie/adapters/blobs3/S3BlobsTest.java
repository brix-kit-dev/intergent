package aie.adapters.blobs3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.ports.BlobException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;

/** Point 170: whole files are kept in a storage that speaks S3, each with its tenant. */
class S3BlobsTest {

    private static final GenericContainer<?> STORAGE = TestStorage.container();
    private static final AtomicBoolean INSIDE_TX = new AtomicBoolean();
    private static S3Blobs blobs;

    @TempDir
    private Path directory;

    @BeforeAll
    static void start() {
        STORAGE.start();
        blobs = new S3Blobs(TestStorage.settings(STORAGE), INSIDE_TX::get);
    }

    @AfterAll
    static void stop() {
        blobs.close();
        STORAGE.stop();
    }

    @Test
    void aFileComesBackAsItWas() throws IOException {
        byte[] large = new byte[50 * 1024 * 1024];
        new Random(170).nextBytes(large);
        Path file = Files.write(directory.resolve("large"), large);

        blobs.put("ten_a", "file_large", file);

        try (InputStream kept = blobs.open("ten_a", "file_large").orElseThrow()) {
            assertThat(kept.readAllBytes()).isEqualTo(large);
        }
    }

    @Test
    void aFileIsItsTenantsAlone() throws IOException {
        blobs.put("ten_a", "file_same", file("of a"));
        blobs.put("ten_b", "file_same", file("of b"));

        assertThat(text("ten_a", "file_same")).isEqualTo("of a");
        assertThat(text("ten_b", "file_same")).isEqualTo("of b");
        assertThat(blobs.open("ten_c", "file_same")).isEmpty();
    }

    @Test
    void aFileOfTheSameNameTakesItsPlace() throws IOException {
        blobs.put("ten_a", "file_again", file("first"));
        blobs.put("ten_a", "file_again", file("second"));

        assertThat(text("ten_a", "file_again")).isEqualTo("second");
    }

    @Test
    void aRemovedFileIsGoneAndOneThatIsNotThereIsNoneToRemove() throws IOException {
        blobs.put("ten_a", "file_removed", file("here"));

        blobs.remove("ten_a", "file_removed");
        blobs.remove("ten_a", "file_removed");

        assertThat(blobs.open("ten_a", "file_removed")).isEmpty();
    }

    @Test
    void noNameLeadsToAnotherTenantsFile() {
        for (String name : new String[] {"../ten_b/file_same", "a/b", "", ".", "a b"}) {
            assertThatThrownBy(() -> blobs.open("ten_a", name)).as(name).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> blobs.open(name, "file_same")).as(name).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void aStorageThatDoesNotAnswerIsToldWithoutItsKeys() throws IOException {
        S3Blobs.Settings nowhere = new S3Blobs.Settings(URI.create("http://127.0.0.1:1"), "engine-files", "engine", "a-secret");
        try (S3Blobs lost = new S3Blobs(nowhere, () -> false)) {
            assertThatThrownBy(() -> lost.put("ten_a", "file_lost", file("lost"))).isInstanceOf(BlobException.class)
                    .hasStackTraceContaining("The storage of files could not keep a file")
                    .satisfies(e -> assertThat(e.getCause().toString()).doesNotContain("a-secret"));
        }
        assertThat(nowhere.toString()).doesNotContain("a-secret");
    }

    @Test
    void itIsNeverCalledInsideATransaction() {
        INSIDE_TX.set(true);
        try {
            assertThatThrownBy(() -> blobs.open("ten_a", "file_same")).isInstanceOf(IllegalStateException.class).hasMessageContaining("A-14");
        } finally {
            INSIDE_TX.set(false);
        }
    }

    private Path file(String text) throws IOException {
        return Files.writeString(Files.createTempFile(directory, "file", ""), text);
    }

    private static String text(String tenantId, String name) throws IOException {
        try (InputStream kept = blobs.open(tenantId, name).orElseThrow()) {
            return new String(kept.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
