package aie.guard.supply;

import static org.assertj.core.api.Assertions.assertThat;

import aie.guard.supply.DependencyLock.Entry;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The eval gate's check of its downloads (M3-13-3), on a lock of two files, with a stand-in for Maven Central. */
class SupplyCheckTest {

    private static final String LONG_AGO = "Tue, 03 Jun 2025 10:15:30 GMT";
    private static final String YESTERDAY = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC).minusDays(1));
    private static final String ROOT = "/maven2/";

    @TempDir
    Path directory;

    private Path repository;
    private HttpServer central;
    private final Map<String, String> published = new ConcurrentHashMap<>();

    @BeforeEach
    void lockTwoFilesAndStartCentral() throws IOException {
        repository = Files.createDirectory(directory.resolve("repository"));
        DependencyLock.write(directory.resolve("dependency-lock.txt"), List.of(entry("g/a/1/a-1.jar", "a"), entry("g/b/1/b-1.jar", "b")));
        Files.writeString(directory.resolve("release-age-exceptions.txt"), "# none\n");
        central = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        central.createContext(ROOT, exchange -> {
            String date = published.get(exchange.getRequestURI().getPath().substring(ROOT.length()));
            if (date != null) {
                exchange.getResponseHeaders().add("Last-Modified", date);
            }
            exchange.sendResponseHeaders(date == null ? 404 : 200, -1);
            exchange.close();
        });
        central.start();
    }

    @AfterEach
    void stopCentral() {
        central.stop(0);
    }

    private String central() {
        return "http://127.0.0.1:" + central.getAddress().getPort() + ROOT;
    }

    private static Entry entry(String path, String content) {
        return new Entry(DependencyLock.sha256(content.getBytes(StandardCharsets.UTF_8)), path);
    }

    /** A file the build downloaded, which Central published long ago. */
    private void download(String path, String content) throws IOException {
        Path file = repository.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        published.put(path, LONG_AGO);
    }

    private List<String> downloads() throws IOException {
        return SupplyCheck.downloads(directory, repository, central());
    }

    @Test
    void partOfTheLockPasses() throws IOException {
        download("g/a/1/a-1.jar", "a");
        download("g/a/1/_remote.repositories", "Maven's bookkeeping");

        assertThat(downloads()).isEmpty();
    }

    @Test
    void aDownloadTheLockDoesNotHoldFails() throws IOException {
        download("g/a/1/a-1.jar", "a");
        download("g/c/1/c-1.jar", "c");

        assertThat(downloads()).containsExactly("S-8: downloaded but not in the lock: g/c/1/c-1.jar");
    }

    @Test
    void aDownloadWithAnotherHashFails() throws IOException {
        download("g/a/1/a-1.jar", "not a");

        assertThat(downloads()).containsExactly("S-8: hash differs from the lock: g/a/1/a-1.jar");
    }

    @Test
    void anEmptyRepositoryFails() throws IOException {
        assertThat(downloads()).singleElement().asString().contains("S-8", "nothing was downloaded into", "repository");
    }

    /** The lock holds what was committed; a version that has not waited 7 days fails here too, as in verify.sh. */
    @Test
    void aVersionUnderSevenDaysOldFails() throws IOException {
        download("g/a/1/a-1.jar", "a");
        published.put("g/a/1/a-1.jar", YESTERDAY);

        assertThat(downloads()).singleElement().asString().contains("S-8", "released less than 7 days ago: g:a:1");
    }

    @Test
    void aVersionWithoutAReleaseDateFails() throws IOException {
        download("g/a/1/a-1.jar", "a");
        published.remove("g/a/1/a-1.jar");

        assertThat(downloads()).containsExactly("S-8: no release date for g:a:1");
    }

    @Test
    void aVersionAPersonApprovedPasses() throws IOException {
        download("g/a/1/a-1.jar", "a");
        published.put("g/a/1/a-1.jar", YESTERDAY);
        Files.writeString(directory.resolve("release-age-exceptions.txt"), "g:a:1  2026-12-06  owner  an emergency patch\n");

        assertThat(downloads()).isEmpty();
    }

    /** The command evals.sh runs: it passes on part of the lock, and fails on a download the lock does not hold. */
    @Test
    void theCommandChecksTheDownloads() throws IOException {
        String[] command = {"check-downloads", directory.toString(), repository.toString()};
        download("g/a/1/a-1.jar", "a");

        assertThat(SupplyCheck.run(command, central())).isZero();
        download("g/c/1/c-1.jar", "c");
        assertThat(SupplyCheck.run(command, central())).isEqualTo(1);
    }

    @Test
    void anUnknownCommandIsRefused() throws IOException {
        download("g/a/1/a-1.jar", "a");

        assertThat(SupplyCheck.run(new String[] {"check-download", directory.toString(), repository.toString()}, central()))
                .isEqualTo(2);
        assertThat(SupplyCheck.run(new String[] {"check-downloads", directory.toString()}, central())).isEqualTo(2);
    }
}
