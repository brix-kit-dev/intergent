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
 * M3-7-2-1 in the format of a line: it carries its request's ID, the caller's trace and its call's class, in three
 * brackets of text, and as fields of Spring Boot's JSON. A line of no call has the brackets, empty.
 */
@ExtendWith(OutputCaptureExtension.class)
class LogFormatTest {

    private static final Logger LOG = LoggerFactory.getLogger(LogFormatTest.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";

    private static ConfigurableApplicationContext context(String... args) {
        return new SpringApplicationBuilder(RoleSettings.Empty.class).web(WebApplicationType.NONE).logStartupInfo(false).run(args);
    }

    /** A line as a call logs it, with the keys the request filters and the ask put into the log context. */
    private static void logACallsLine() {
        MDC.put("request_id", "req_format");
        MDC.put("trace_id", TRACE);
        MDC.put("data_class", "sensitive");
        try {
            LOG.warn("A line of a call");
        } finally {
            MDC.clear();
        }
    }

    @Test
    void aTextLineCarriesItsRequestItsTraceAndItsClass(CapturedOutput output) {
        try (ConfigurableApplicationContext text = context()) {
            assertThat(text.isActive()).isTrue();
            int from = output.getOut().length();

            logACallsLine();
            LOG.warn("A line of no call");

            List<String> lines = output.getOut().substring(from).lines().toList();
            assertThat(lines).filteredOn(line -> line.contains("A line of a call")).singleElement().asString()
                    .contains("[req_format] [" + TRACE + "] [sensitive] ");
            assertThat(lines).filteredOn(line -> line.contains("A line of no call")).singleElement().asString()
                    .contains("] [] [] [] ");
        }
    }

    @Test
    void aJsonLineCarriesThemAsFields(CapturedOutput output) {
        String format = LoggingSystemProperty.CONSOLE_STRUCTURED_FORMAT.getEnvironmentVariableName();
        String before = System.getProperty(format);
        try (ConfigurableApplicationContext json = context("--logging.structured.format.console=ecs")) {
            assertThat(json.isActive()).isTrue();
            int from = output.getOut().length();

            logACallsLine();

            assertThat(output.getOut().substring(from).lines().filter(line -> line.contains("A line of a call")))
                    .singleElement().satisfies(line -> {
                        JsonNode fields = JSON.readTree(line);
                        assertThat(fields.path("request_id").asString()).isEqualTo("req_format");
                        assertThat(fields.path("trace_id").asString()).isEqualTo(TRACE);
                        assertThat(fields.path("data_class").asString()).isEqualTo("sensitive");
                    });
        } finally {
            // Spring Boot keeps the format as a system property after its context has closed; the next contexts must not
            // write JSON.
            if (before == null) {
                System.clearProperty(format);
            } else {
                System.setProperty(format, before);
            }
        }
    }
}
