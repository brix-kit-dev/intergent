package aie.adapters.blobs3;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/** A throwaway storage of files, the same as that of the development setup, with its bucket. */
public final class TestStorage {

    private static final Pattern IMAGE = Pattern.compile("(?m)^\\s*image:\\s*(\\S*seaweedfs\\S*)");
    private static final String LOCALHOST = "127.0.0.1";
    private static final int PORT = 8333;
    private static final String BUCKET = "engine-files";
    private static final String ACCESS_KEY = "engine";
    private static final String SECRET_KEY = "files-test-secret";

    private TestStorage() {
    }

    public static GenericContainer<?> container() {
        return new GenericContainer<>(DockerImageName.parse(devImage()))
                .withCommand("mini", "-bucket=" + BUCKET, "-webdav=false", "-admin.ui=false", "-mq.broker=false")
                .withEnv("AWS_ACCESS_KEY_ID", ACCESS_KEY)
                .withEnv("AWS_SECRET_ACCESS_KEY", SECRET_KEY)
                .withExposedPorts(PORT)
                // By default Docker publishes on every address, and this server has a public one (blueprint 12.6).
                .withCreateContainerCmdModifier(command -> command.getHostConfig()
                        .withPortBindings(new PortBinding(Ports.Binding.bindIp(LOCALHOST), ExposedPort.tcp(PORT))))
                .waitingFor(Wait.forHttp("/healthz").forPort(PORT));
    }

    public static S3Blobs.Settings settings(GenericContainer<?> storage) {
        return new S3Blobs.Settings(URI.create("http://" + LOCALHOST + ":" + storage.getMappedPort(PORT)), BUCKET, ACCESS_KEY,
                SECRET_KEY);
    }

    /** The same as the arguments of a role that uses it. */
    public static List<String> arguments(GenericContainer<?> storage) {
        S3Blobs.Settings settings = settings(storage);
        return List.of("--engine.files.endpoint=" + settings.endpoint(), "--engine.files.bucket=" + settings.bucket(),
                "--engine.files.access.key=" + settings.accessKey(), "--engine.files.secret.key="
                        + Base64.getEncoder().encodeToString(settings.secretKey().getBytes(StandardCharsets.UTF_8)));
    }

    private static String devImage() {
        try {
            Matcher matcher = IMAGE.matcher(Files.readString(repository().resolve("deploy/dev/compose.yaml")));
            if (!matcher.find()) {
                throw new IllegalStateException("deploy/dev/compose.yaml names no storage of files");
            }
            return matcher.group(1);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path repository() {
        Path directory = Path.of("").toAbsolutePath();
        while (directory != null && !Files.exists(directory.resolve("deploy/dev/compose.yaml"))) {
            directory = directory.getParent();
        }
        if (directory == null) {
            throw new IllegalStateException("The repository was not found above " + Path.of("").toAbsolutePath());
        }
        return directory;
    }
}
