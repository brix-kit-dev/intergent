package aie.adapters.parsertika;

import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

/** The container that reads files, as deploy/dev/compose.yaml has it. */
public final class TestParser {

    private static final int PORT = 9998;
    private static final String LOCALHOST = "127.0.0.1";
    private static final long MEMORY = 1536L * 1024 * 1024;

    /** It stays, as it takes minutes to build, and is built anew only when its file changes. */
    private static final ImageFromDockerfile IMAGE = new ImageFromDockerfile("aie-parser-test", false)
            .withDockerfile(repository().resolve("deploy/parser/Dockerfile"));

    private TestParser() {
    }

    /** One as it runs for the engine. */
    public static GenericContainer<?> container() {
        String[] command = list("command");
        return container(repository().resolve("deploy/parser/Reader.java"), command[2], command[3]);
    }

    /**
     * @param reader the program that reads the files
     * @param page how many seconds it may take for a page
     * @param file how many seconds it may take for a file
     */
    static GenericContainer<?> container(Path reader, String page, String file) {
        return new GenericContainer<>(IMAGE)
                .withFileSystemBind(repository().resolve("deploy/parser").toString(), "/parser", BindMode.READ_ONLY)
                .withFileSystemBind(reader.toAbsolutePath().toString(), "/parser/Reader.java", BindMode.READ_ONLY)
                .withTmpFs(Map.of("/tmp", "size=256m,mode=755"))
                .withExposedPorts(PORT)
                .withCreateContainerCmdModifier(create -> {
                    create.withUser("0:0").withEntrypoint(list("entrypoint"));
                    // By default Docker publishes on every address, and this server has a public one (blueprint 12.6).
                    create.getHostConfig().withPortBindings(new PortBinding(Ports.Binding.bindIp(LOCALHOST), ExposedPort.tcp(PORT)))
                            .withInit(true).withReadonlyRootfs(true).withCapDrop(Capability.ALL)
                            .withCapAdd(Capability.CHOWN, Capability.KILL, Capability.SETGID, Capability.SETUID)
                            .withSecurityOpts(List.of("no-new-privileges")).withPidsLimit(512L)
                            .withMemory(MEMORY).withMemorySwap(MEMORY).withNanoCPUs(2_000_000_000L);
                })
                .withCommand("/parser/Reader.java", list("command")[1], page, file)
                .waitingFor(Wait.forLogMessage("ready\\n", 1).withStartupTimeout(Duration.ofMinutes(3)));
    }

    public static URI address(GenericContainer<?> container) {
        return URI.create("http://" + LOCALHOST + ":" + container.getMappedPort(PORT));
    }

    /** The list of the parser's under this name. */
    private static String[] list(String name) {
        return inCompose("build: ../parser\n(?s:.*?)\n    " + name + ": \\[(.*)]").replace("\"", "").split(", ");
    }

    private static String inCompose(String sought) {
        try {
            Matcher matcher = Pattern.compile(sought).matcher(Files.readString(repository().resolve("deploy/dev/compose.yaml")));
            if (!matcher.find()) {
                throw new IllegalStateException("deploy/dev/compose.yaml does not say: " + sought);
            }
            return matcher.group(1);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** From whichever module's folder the test runs in. */
    private static Path repository() {
        Path directory = Path.of("").toAbsolutePath();
        while (!Files.exists(directory.resolve("deploy/dev/compose.yaml"))) {
            directory = directory.getParent();
        }
        return directory;
    }
}
