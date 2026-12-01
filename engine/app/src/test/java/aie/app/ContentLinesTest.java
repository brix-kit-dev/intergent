package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.LoggerContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * M3-7-2-3: with Spring's and Tomcat's loggers at TRACE, the lines that write what was sent or answered are not written,
 * from the loggers that write them: a body Spring read or wrote, a handler's arguments, and a request as Tomcat received
 * it. Their other lines are, and so is a line of the engine that starts the same way. Every Spring context gets the
 * filter that does it, once.
 */
@ExtendWith(OutputCaptureExtension.class)
class ContentLinesTest {

    /** What was sent, which these lines would quote. It is no personal data, so no rule masks it. */
    private static final String BODY = "sakura-m3723 is what was sent";
    private static final String SPRING_WEB = "org.springframework.web";
    private static final String TOMCAT = "org.apache.coyote";

    private static ConfigurableApplicationContext context() {
        return new SpringApplicationBuilder(RoleSettings.Empty.class).web(WebApplicationType.NONE).logStartupInfo(false).run();
    }

    private static long filters() {
        return ((LoggerContext) LoggerFactory.getILoggerFactory()).getTurboFilterList().stream()
                .filter(ContentLines.class::isInstance).count();
    }

    @Test
    void linesWithWhatWasSentOrAnsweredAreNotWritten(CapturedOutput output) {
        try (ConfigurableApplicationContext context = context()) {
            assertThat(context.isActive()).isTrue();
            LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
            logging.setLogLevel(SPRING_WEB, LogLevel.TRACE);
            logging.setLogLevel(TOMCAT, LogLevel.TRACE);
            try {
                int from = output.getOut().length();

                LoggerFactory.getLogger("org.springframework.web.servlet.mvc.method.annotation.RequestResponseBodyMethodProcessor")
                        .debug("Read \"application/json;charset=UTF-8\" to [" + BODY + "]");
                LoggerFactory.getLogger("org.springframework.web.servlet.mvc.method.annotation.HttpEntityMethodProcessor")
                        .trace("Writing [" + BODY + "]");
                LoggerFactory.getLogger("org.springframework.web.method.HandlerMethod").trace("Arguments: [" + BODY + "]");
                LoggerFactory.getLogger("org.springframework.web.client.DefaultRestClient")
                        .debug("Writing [" + BODY + "] as \"application/json\"");
                LoggerFactory.getLogger("org.apache.coyote.http11.Http11InputBuffer")
                        .debug("Received [POST /v1/conversations HTTP/1.1\r\nAuthorization: Bearer the key\r\n\r\n" + BODY + "]");
                LoggerFactory.getLogger("org.springframework.web.servlet.mvc.method.annotation.HttpEntityMethodProcessor")
                        .debug("Using 'application/json', given [*/*]");
                LoggerFactory.getLogger("org.apache.coyote.http11.Http11InputBuffer").debug("Before fill(): parsingHeader: [true]");
                LoggerFactory.getLogger(ContentLinesTest.class).warn("Read \"the engine's own\" line");

                assertThat(output.getOut().substring(from)).doesNotContain(BODY, "Bearer the key")
                        .contains("Using 'application/json', given [*/*]", "Before fill(): parsingHeader: [true]",
                                "Read \"the engine's own\" line");
            } finally {
                logging.setLogLevel(SPRING_WEB, null);
                logging.setLogLevel(TOMCAT, null);
            }
        }
    }

    /** Each context sets the loggers up again, which takes the filters away, so each puts it back, and only once. */
    @Test
    void everyContextHasTheFilterOnce() {
        try (ConfigurableApplicationContext first = context()) {
            assertThat(first.isActive()).isTrue();
            assertThat(filters()).isOne();
            try (ConfigurableApplicationContext meanwhile = context()) {
                assertThat(meanwhile.isActive()).isTrue();
                assertThat(filters()).isOne();
            }
        }
        try (ConfigurableApplicationContext second = context()) {
            assertThat(second.isActive()).isTrue();
            assertThat(filters()).isOne();
        }
    }
}
