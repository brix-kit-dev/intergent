package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.OutputStreamAppender;
import ch.qos.logback.core.read.ListAppender;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.logging.LogManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.logging.LoggingSystemProperty;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.DefaultResourceLoader;
import tools.jackson.databind.json.JsonMapper;

/**
 * M3-7-1 in Spring Boot's logging: the redacting system is the one every Spring context of the engine gets; it puts a
 * redacting encoder around the console's own encoder once, however many contexts start and stop; and the lines come
 * out masked, as text and as Spring Boot's JSON.
 */
@ExtendWith(OutputCaptureExtension.class)
class RedactingLoggingSystemTest {

    private static final Logger LOG = LoggerFactory.getLogger(RedactingLoggingSystemTest.class);
    /** Writes as Tomcat does, through java.util.logging. */
    private static final java.util.logging.Logger JDK_LOG = java.util.logging.Logger.getLogger(RedactingLoggingSystemTest.class.getName());
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A Spring context of the engine's kind, which sets up the logging as a role's does. */
    private static ConfigurableApplicationContext context(String... args) {
        return new SpringApplicationBuilder(RoleSettings.Empty.class).web(WebApplicationType.NONE).logStartupInfo(false).run(args);
    }

    /** The console's appender, as it is now. */
    private static Appender<ILoggingEvent> console() {
        return ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(Logger.ROOT_LOGGER_NAME).getAppender("CONSOLE");
    }

    /** The redacting system comes before Spring Boot's own Logback one, so it is the one a context gets. */
    @Test
    void everyContextGetsTheRedactingSystem() {
        assertThat(LoggingSystem.get(getClass().getClassLoader())).isInstanceOf(RedactingLoggingSystem.class);
    }

    /** The console writes through one redacting encoder, around Spring Boot's own, not through one around another. */
    private static void assertRedactedOnce() {
        assertThat(console()).isInstanceOf(OutputStreamAppender.class);
        Object encoder = ((OutputStreamAppender<ILoggingEvent>) console()).getEncoder();
        assertThat(encoder).isInstanceOf(RedactingEncoder.class);
        assertThat(((RedactingEncoder) encoder).delegate()).isNotInstanceOf(RedactingEncoder.class);
    }

    /**
     * A context that starts after another has gone sets up the console again, and one that starts while another runs, as
     * a second api of a test does, finds it set up and leaves it, and java.util.logging's lines to it, as they are; either way
     * the console then writes through one redacting encoder, and a line comes out masked, its exception too.
     */
    @Test
    void theConsoleWritesThroughOneRedactingEncoderWhateverTheContext(CapturedOutput output) {
        try (ConfigurableApplicationContext first = context()) {
            assertThat(first.isActive()).isTrue();
            assertRedactedOnce();
            Appender<ILoggingEvent> console = console();
            int from = output.getAll().length();
            try (ConfigurableApplicationContext meanwhile = context()) {
                assertThat(meanwhile.isActive()).isTrue();
                assertRedactedOnce();
                assertThat(console()).isSameAs(console);
                JDK_LOG.warning("While another runs, asked from " + PlantedData.PHONE);
            }
            JDK_LOG.warning("Once it has gone, asked from " + PlantedData.PHONE);
            assertThat(output.getAll().substring(from).lines().filter(line -> line.contains("asked from"))).satisfiesExactly(
                    line -> assertThat(line).endsWith("While another runs, asked from [phone]"),
                    line -> assertThat(line).endsWith("Once it has gone, asked from [phone]"));
        }
        try (ConfigurableApplicationContext second = context()) {
            assertThat(second.isActive()).isTrue();
            assertRedactedOnce();
            int from = output.getOut().length();

            LOG.warn("Asked from {} by {}", PlantedData.PHONE, PlantedData.EMAIL, new IllegalStateException("Card " + PlantedData.CARD));

            assertThat(output.getOut().substring(from)).contains("Asked from [phone] by [email]", "Card [card]")
                    .doesNotContain(PlantedData.PHONE, PlantedData.EMAIL, PlantedData.CARD);
        }
    }

    /**
     * Point 114, S-6: a log that something else than this system sets up goes round the masking, and nobody is told, so no
     * role starts with one: a configuration of the operator's own, or an option of the JVM's for Spring Boot's logging or for
     * a library that logs, as Tomcat's own start script gives two of java.util.logging's. The message names all that was given.
     */
    @Test
    void noRoleStartsWithALogThatSomethingElseSetsUp(CapturedOutput output) {
        for (List<String> given : List.of(List.of("logging.config"), List.of("org.springframework.boot.logging.LoggingSystem"),
                List.of("logback.configurationFile"), List.of("slf4j.provider"),
                List.of("org.apache.commons.logging.Log", "org.apache.commons.logging.LogFactory"), List.of("java.util.logging.config.class"),
                List.of("java.util.logging.config.file", "java.util.logging.manager"))) {
            boolean setting = given.contains("logging.config");
            // An option is refused before any context starts with it: with this place for the settings, none would start.
            String place = setting ? "" : " --spring.config.location=file:/nowhere/";
            int from = output.getErr().length();
            given.forEach(name -> System.setProperty(name, "none"));
            try {
                assertThat(List.of("--role=api", "--role=migrate", "--role=admin create-tenant")).as(given.toString()).allSatisfy(role ->
                        assertThat(EngineApplication.launch((role + place).split(" "))).isEqualTo(EngineApplication.EXIT_FAILED));
            } finally {
                given.forEach(System::clearProperty);
            }
            assertThat(output.getErr().substring(from).lines().filter(line -> line.contains(" must not be given: "))).as(given.toString())
                    .hasSize(3).allSatisfy(line -> assertThat(line).endsWith(
                    ": " + (setting ? "logging.config" : "-D" + String.join(", -D", given))
                            + " must not be given: lines could reach a log with the keys and the personal data in them."
                            + " LOGGING_LEVEL_..., LOGGING_FILE_NAME and LOGGING_STRUCTURED_FORMAT_CONSOLE set up the log."
                            + (setting ? " It was given by \"logging.config\" from property source \"systemProperties\"" : "")));
        }
    }

    /**
     * Point 114: java.util.logging, through which Tomcat writes, is set up by a file of the JRE's own before the engine runs.
     * Whatever handlers that names, for all its loggers or for one, its lines go to Logback alone once a context has started.
     */
    @Test
    void noHandlerThatTheJresOwnFileNamesIsUsed(CapturedOutput output, @TempDir Path folder) throws IOException {
        Path written = folder.resolve("jre.log");
        LogManager.getLogManager().readConfiguration(new ByteArrayInputStream("""
                handlers=java.util.logging.FileHandler,java.util.logging.ConsoleHandler
                java.util.logging.FileHandler.pattern=%s
                aie.app.jre.handlers=java.util.logging.ConsoleHandler
                """.formatted(written).getBytes(StandardCharsets.UTF_8)));
        java.util.logging.Logger jres = java.util.logging.Logger.getLogger("aie.app.jre");
        int from = output.getAll().length();
        try (ConfigurableApplicationContext context = context()) {
            assertThat(context.isActive()).isTrue();
            jres.warning("Asked from " + PlantedData.PHONE);
        }

        assertThat(output.getAll().substring(from).lines().filter(line -> line.contains("Asked from"))).singleElement().asString()
                .endsWith("Asked from [phone]");
        assertThat(Files.notExists(written) || Files.size(written) == 0).as("nothing is in the JRE's own file").isTrue();
    }

    /**
     * Point 114: a context sets up Spring Boot's own appenders, whether it is given another configuration or could find one on
     * the class path, so no line goes round the masking until the role refuses to start, nor where nobody was told.
     */
    @Test
    void aLogConfigurationOfSomebodyElsesIsNeverUsed(CapturedOutput output, @TempDir Path folder) throws IOException {
        Path written = folder.resolve("own.log");
        Path own = Files.writeString(folder.resolve("logback.xml"), """
                <configuration>
                  <appender name="FILE" class="ch.qos.logback.core.FileAppender">
                    <file>%s</file><encoder><pattern>%%msg%%n</pattern></encoder>
                  </appender>
                  <appender name="ASYNC" class="ch.qos.logback.classic.AsyncAppender"><appender-ref ref="FILE"/></appender>
                  <root level="INFO"><appender-ref ref="ASYNC"/></root>
                </configuration>
                """.formatted(written));
        int from = output.getOut().length();
        try (ConfigurableApplicationContext given = context("--logging.config=" + own.toUri())) {
            assertThat(given.isActive()).isTrue();
            LOG.warn("Given one, asked from {}", PlantedData.PHONE);
        }
        try (URLClassLoader classPath = new URLClassLoader(new URL[] {folder.toUri().toURL()}, getClass().getClassLoader());
                ConfigurableApplicationContext found = new SpringApplicationBuilder(new DefaultResourceLoader(classPath), RoleSettings.Empty.class)
                        .web(WebApplicationType.NONE).logStartupInfo(false).run()) {
            assertThat(found.isActive()).isTrue();
            LOG.warn("With one to find, asked from {}", PlantedData.PHONE);
        }

        assertThat(written).doesNotExist();
        assertThat(output.getOut().substring(from)).contains("Given one, asked from [phone]", "With one to find, asked from [phone]");
    }

    /**
     * Point 114: a start can fail before the engine's log is set up, such as over a file of settings that cannot be read,
     * where the message quotes the start of the line. The console has it, masked too, and nothing of what Logback found for
     * itself is used, such as an AsyncAppender in a logback.xml on the class path, whose lines cannot be masked.
     */
    @Test
    void aStartThatFailsBeforeTheLogIsSetUpIsMaskedToo(CapturedOutput output, @TempDir Path folder) throws IOException {
        Path settings = Files.writeString(folder.resolve("application.yaml"), "engine:\n  key: \"" + TestApi.KEY + "\n  other: 1\n");
        LoggerContext loggers = (LoggerContext) LoggerFactory.getILoggerFactory();
        loggers.reset();
        ListAppender<ILoggingEvent> behind = new ListAppender<>();
        behind.start();
        AsyncAppender async = new AsyncAppender();
        async.setContext(loggers);
        async.addAppender(behind);
        async.start();
        loggers.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(async);
        String quoted = TestApi.KEY.substring(0, 30);
        int from = output.getAll().length();

        assertThatThrownBy(() -> context("--spring.config.location=" + settings.toUri())).hasMessageContaining(quoted);
        async.stop();

        assertThat(output.getAll().substring(from)).contains("Application run failed", "  key: \"aie_test_dev_<masked>").doesNotContain(quoted);
        assertThat(behind.list).isEmpty();
    }

    /**
     * Point 113, S-6: over HTTP/2, which is off unless an operator turns it on, Tomcat writes the name and the value of
     * each header to lines of its own at TRACE, and quotes one it refuses with nothing turned on. No header reaches the
     * log: neither the key, nor the same key as a user name in Basic, which no longer has its shape, nor a refused one.
     */
    @Test
    void noHeaderReachesTheLogOverHttp2(CapturedOutput output) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString((TestApi.KEY + ":").getBytes(StandardCharsets.UTF_8));
        List<String> loggers = List.of("org.apache");
        int from;
        try (ConfigurableApplicationContext api = TestApi.start("--server.port=0", "--server.http2.enabled=true");
                HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + TestApi.port(api)
                    + "/v1/conversations/conv_1")).timeout(Duration.ofSeconds(30));
            from = output.getOut().length();
            LogLevels.trace(loggers);
            // The first request asks Tomcat to change to HTTP/2, and the others come in its frames.
            client.send(request.setHeader("Authorization", TestApi.AUTHORIZATION).build(), HttpResponse.BodyHandlers.ofString());
            for (String authorization : List.of(TestApi.AUTHORIZATION, basic)) {
                assertThat(client.send(request.setHeader("Authorization", authorization).build(), HttpResponse.BodyHandlers.ofString())
                        .version()).isEqualTo(HttpClient.Version.HTTP_2);
            }
            // Tomcat takes no brackets in a query, and says so with another logger than over HTTP/1.1.
            HttpRequest brackets = request.copy().uri(URI.create("http://127.0.0.1:" + TestApi.port(api) + "/v1/conversations?a=[b]")).build();
            assertThat(client.send(brackets, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);
            HttpRequest refused = request.setHeader("te", PlantedData.ROW).build();
            assertThatThrownBy(() -> client.send(refused, HttpResponse.BodyHandlers.ofString())).isInstanceOf(IOException.class);
        } finally {
            LogLevels.back(loggers);
        }

        String logged = output.getOut().substring(from);
        assertThat(Map.of("the key", TestApi.KEY, "the key's end", TestApi.KEY.substring(TestApi.KEY.length() - 20), "the key in Basic", basic,
                        "the refused header", PlantedData.ROW)
                .entrySet().stream().filter(part -> logged.contains(part.getValue())).map(Map.Entry::getKey).sorted())
                .as("what reached the log").isEmpty();
        assertThat(logged).contains(".http2.Http2UpgradeHandler ", "\norg.apache.coyote.http2.StreamException\n")
                .containsPattern("\\.http2\\.StreamProcessor +: Error state \\[withheld\\] reported while processing request");
    }

    /**
     * Decision 2 of M3-7: with Spring Boot's JSON, each line is still one JSON object, masked like the text. Spring Boot
     * keeps the format it was given in a system property after its context has gone, so the test takes it back, or every
     * later context of the process would write JSON too.
     */
    @Test
    void jsonLinesAreMaskedToo(CapturedOutput output) {
        String format = LoggingSystemProperty.CONSOLE_STRUCTURED_FORMAT.getEnvironmentVariableName();
        String before = System.getProperty(format);
        try (ConfigurableApplicationContext json = context("--logging.structured.format.console=ecs")) {
            assertThat(json.isActive()).isTrue();
            int from = output.getOut().length();

            LOG.warn("Asked from {} with\n{}", PlantedData.PHONE, FakeModelKeys.anthropic(61), new IllegalStateException("Mail "
                    + PlantedData.EMAIL, new RuntimeException("Card " + PlantedData.CARD)));

            List<String> lines = output.getOut().substring(from).lines().filter(line -> line.contains("Asked from")).toList();
            assertThat(lines).singleElement().satisfies(line -> {
                assertThat(JSON.readTree(line).isObject()).isTrue();
                assertThat(line).contains("Asked from [phone] with\\nsk-ant-api03-<masked>", "Mail [email]", "Card [card]")
                        .doesNotContain(PlantedData.PHONE, PlantedData.EMAIL, PlantedData.CARD);
            });
        } finally {
            if (before == null) {
                System.clearProperty(format);
            } else {
                System.setProperty(format, before);
            }
        }
    }
}
