package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.OutputStreamAppender;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.logging.LoggingSystemProperty;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * M3-7-1 in Spring Boot's logging: the redacting system is the one every Spring context of the engine gets; it puts a
 * redacting encoder around the console's own encoder once, however many contexts start and stop; and the lines come
 * out masked, as text and as Spring Boot's JSON.
 */
@ExtendWith(OutputCaptureExtension.class)
class RedactingLoggingSystemTest {

    private static final Logger LOG = LoggerFactory.getLogger(RedactingLoggingSystemTest.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A Spring context of the engine's kind, which sets up the logging as a role's does. */
    private static ConfigurableApplicationContext context(String... args) {
        return new SpringApplicationBuilder(RoleSettings.Empty.class).web(WebApplicationType.NONE).logStartupInfo(false).run(args);
    }

    /** The encoder the console appender writes with now. */
    private static Object consoleEncoder() {
        LoggerContext loggers = (LoggerContext) LoggerFactory.getILoggerFactory();
        Appender<ILoggingEvent> console = loggers.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("CONSOLE");
        assertThat(console).isInstanceOf(OutputStreamAppender.class);
        return ((OutputStreamAppender<ILoggingEvent>) console).getEncoder();
    }

    /** The redacting system comes before Spring Boot's own Logback one, so it is the one a context gets. */
    @Test
    void everyContextGetsTheRedactingSystem() {
        assertThat(LoggingSystem.get(getClass().getClassLoader())).isInstanceOf(RedactingLoggingSystem.class);
    }

    /** The console writes through one redacting encoder, around Spring Boot's own, not through one around another. */
    private static void assertRedactedOnce() {
        Object encoder = consoleEncoder();
        assertThat(encoder).isInstanceOf(RedactingEncoder.class);
        assertThat(((RedactingEncoder) encoder).delegate()).isNotInstanceOf(RedactingEncoder.class);
    }

    /**
     * A context that starts after another has gone sets up the console again, and one that starts while another runs, as
     * a second api of a test does, finds it set up; either way the console then writes through one redacting encoder, and
     * a line comes out masked, its exception too.
     */
    @Test
    void theConsoleWritesThroughOneRedactingEncoderWhateverTheContext(CapturedOutput output) {
        try (ConfigurableApplicationContext first = context()) {
            assertThat(first.isActive()).isTrue();
            assertRedactedOnce();
            try (ConfigurableApplicationContext meanwhile = context()) {
                assertThat(meanwhile.isActive()).isTrue();
                assertRedactedOnce();
            }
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
