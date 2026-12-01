package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.OutputStreamAppender;
import java.util.List;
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

            LOG.warn("Asked from {}", PlantedData.PHONE, new IllegalStateException("Mail " + PlantedData.EMAIL,
                    new RuntimeException("Card " + PlantedData.CARD)));

            List<String> lines = output.getOut().substring(from).lines().filter(line -> line.contains("Asked from")).toList();
            assertThat(lines).singleElement().satisfies(line -> {
                assertThat(JSON.readTree(line).isObject()).isTrue();
                assertThat(line).contains("Asked from [phone]", "Mail [email]", "Card [card]")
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
