package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.logging.LoggingSystemProperty;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * M3-7-2-2 on the console: a line of a sensitive call keeps its metadata. The engine's own text stays, which says only
 * IDs, names and numbers; another library's text is withheld; an exception keeps its classes and frames, down its causes
 * and suppressed ones, and never a message. That holds as text, as Spring Boot's JSON, and as that JSON with a stack
 * trace printer, which reads the throwable itself. A line of any other class goes as it came.
 */
@ExtendWith(OutputCaptureExtension.class)
class SensitiveLinesTest {

    private static final Logger ENGINE = LoggerFactory.getLogger(SensitiveLinesTest.class);
    private static final Logger LIBRARY = LoggerFactory.getLogger("org.example.library.Client");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** What someone said, which a sensitive line may not hold. It is no personal data, so no rule masks it. */
    private static final String SAID = "sakura-m3722 is what was said";

    private static ConfigurableApplicationContext context(String... args) {
        return new SpringApplicationBuilder(RoleSettings.Empty.class).web(WebApplicationType.NONE).logStartupInfo(false).run(args);
    }

    private static IllegalStateException failure() {
        IllegalStateException failure = new IllegalStateException("Refused: " + SAID, new IllegalArgumentException("Because " + SAID));
        failure.addSuppressed(new UnsupportedOperationException("Also " + SAID));
        failure.addSuppressed(new Quoting());
        return failure;
    }

    /** An exception whose own toString quotes what was said, which Logback prints in place of its class and message. */
    private static final class Quoting extends RuntimeException {

        private static final long serialVersionUID = 1L;

        @Override
        public String toString() {
            return "Quoting says " + SAID;
        }
    }

    /** A line of the engine with an exception, and a line of another library that quotes what was said, in a call of this class. */
    private static void logACall(String dataClass) {
        MDC.put("data_class", dataClass);
        try {
            ENGINE.warn("Answer msg_lines failed", failure());
            LIBRARY.warn("Read {}", SAID);
        } finally {
            MDC.clear();
        }
    }

    /** Runs with Spring Boot's JSON, and gives the format its old value back, since Spring Boot keeps it after a context. */
    private static void withJson(Runnable run, String... args) {
        String format = LoggingSystemProperty.CONSOLE_STRUCTURED_FORMAT.getEnvironmentVariableName();
        String before = System.getProperty(format);
        try {
            run.run();
        } finally {
            if (before == null) {
                System.clearProperty(format);
            } else {
                System.setProperty(format, before);
            }
        }
    }

    @Test
    void aSensitiveLineKeepsItsMetadataAsText(CapturedOutput output) {
        try (ConfigurableApplicationContext text = context()) {
            assertThat(text.isActive()).isTrue();
            int from = output.getOut().length();

            logACall("sensitive");

            String written = output.getOut().substring(from);
            assertThat(written).contains("[sensitive] aie.app.SensitiveLinesTest", "Answer msg_lines failed",
                            "java.lang.IllegalStateException", "Caused by: java.lang.IllegalArgumentException",
                            "Suppressed: java.lang.UnsupportedOperationException", "Suppressed: aie.app.SensitiveLinesTest$Quoting",
                            "at aie.app.SensitiveLinesTest.failure(", "WARN", "org.example.library.Client", MetadataOnly.WITHHELD)
                    .doesNotContain("sakura-m3722", "Refused", "Because", "Also", "Quoting says", ": null");
            assertThat(written.lines()).contains("java.lang.IllegalStateException", "Caused by: java.lang.IllegalArgumentException",
                    "\tSuppressed: java.lang.UnsupportedOperationException", "\tSuppressed: aie.app.SensitiveLinesTest$Quoting");
        }
    }

    /** The other classes keep every word, personal as well: its rules mask personal data alone (M3-7-1). */
    @Test
    void anyOtherLineGoesAsItCame(CapturedOutput output) {
        try (ConfigurableApplicationContext text = context()) {
            assertThat(text.isActive()).isTrue();
            for (String dataClass : List.of("public", "internal", "personal")) {
                int from = output.getOut().length();

                logACall(dataClass);

                assertThat(output.getOut().substring(from)).as(dataClass)
                        .contains("java.lang.IllegalStateException: Refused: " + SAID, "Caused by: java.lang.IllegalArgumentException: Because " + SAID,
                                "Suppressed: java.lang.UnsupportedOperationException: Also " + SAID, "Suppressed: Quoting says " + SAID,
                                "Read " + SAID)
                        .doesNotContain(MetadataOnly.WITHHELD);
            }
        }
    }

    @Test
    void aSensitiveLineKeepsItsMetadataAsJson(CapturedOutput output) {
        withJson(() -> {
            try (ConfigurableApplicationContext json = context("--logging.structured.format.console=ecs")) {
                assertThat(json.isActive()).isTrue();
                int from = output.getOut().length();

                logACall("sensitive");

                assertJsonLines(output.getOut().substring(from));
            }
        });
    }

    /** With a stack trace printer Spring Boot prints the throwable of a ThrowableProxy, so that one keeps no message either. */
    @Test
    void aSensitiveLineKeepsItsMetadataAsJsonWithAStackTracePrinter(CapturedOutput output) {
        withJson(() -> {
            try (ConfigurableApplicationContext json = context("--logging.structured.format.console=ecs",
                    "--logging.structured.json.stacktrace.include-common-frames=true")) {
                assertThat(json.isActive()).isTrue();
                int from = output.getOut().length();

                logACall("sensitive");

                assertJsonLines(output.getOut().substring(from));
            }
        });
    }

    private static void assertJsonLines(String written) {
        List<JsonNode> lines = written.lines().filter(line -> line.startsWith("{")).map(JSON::readTree).toList();
        assertThat(lines).filteredOn(line -> line.path("log").path("logger").asString().equals("aie.app.SensitiveLinesTest"))
                .singleElement().satisfies(line -> {
                    assertThat(line.path("message").asString()).isEqualTo("Answer msg_lines failed");
                    assertThat(line.path("data_class").asString()).isEqualTo("sensitive");
                    assertThat(line.path("error").path("type").asString()).isEqualTo("java.lang.IllegalStateException");
                    JsonNode message = line.path("error").path("message");
                    assertThat(message.isMissingNode() || message.isNull()).as(message.toString()).isTrue();
                    assertThat(line.path("error").path("stack_trace").asString())
                            .contains("java.lang.IllegalStateException", "Caused by: java.lang.IllegalArgumentException",
                                    "Suppressed: java.lang.UnsupportedOperationException", "Suppressed: aie.app.SensitiveLinesTest$Quoting",
                                    "SensitiveLinesTest.failure(");
                });
        assertThat(lines).filteredOn(line -> line.path("log").path("logger").asString().equals("org.example.library.Client"))
                .singleElement().satisfies(line -> assertThat(line.path("message").asString()).isEqualTo(MetadataOnly.WITHHELD));
        assertThat(written).doesNotContain("sakura-m3722", "Refused", "Because", "Also", "Quoting says", ": null");
    }
}
