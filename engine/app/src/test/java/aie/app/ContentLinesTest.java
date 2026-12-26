package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.LoggerContext;
import java.util.List;
import java.util.Map;
import org.apache.juli.logging.Log;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * M3-7-2-3 and point 113, S-6: below INFO, Spring's web part and Tomcat get only those lines into the log that are known to
 * hold nothing of what was sent or answered: a request's address, what handled it, its status, its connection, and what was
 * wrong with it. None of their others is written, whatever it says, one that no version has yet included. From INFO up their
 * lines come through, but for one of Spring's, and so do the lines of the engine and of other libraries at every level.
 * Every Spring context gets the filter that does it, once.
 */
@ExtendWith(OutputCaptureExtension.class)
class ContentLinesTest {

    /** What was sent, which these lines would quote. It is no personal data, so no rule masks it. */
    private static final String BODY = "sakura-m3723 is what was sent";
    private static final List<String> LOGGERS = List.of("org.springframework", "org.apache", "aie.app.ContentLinesTest");
    private static final String WEB = "org.springframework.web.";
    private static final String MVC = WEB + "servlet.mvc.method.annotation.";
    /** The loggers of the lines that would quote it, each with one of its lines. */
    private static final List<Map.Entry<String, String>> QUOTING = List.of(
            Map.entry(MVC + "RequestResponseBodyMethodProcessor", "Read \"application/json;charset=UTF-8\" to [" + BODY + "]"),
            Map.entry(MVC + "HttpEntityMethodProcessor", "Writing [" + BODY + "]"),
            Map.entry(MVC + "HttpEntityMethodProcessor", "Using 'application/json', given [" + BODY + "] and supported [application/json]"),
            Map.entry(MVC + "ExceptionHandlerExceptionResolver", "Resolved [HttpMessageNotReadableException: JSON parse error: '" + BODY + "']"),
            Map.entry(WEB + "method.HandlerMethod", "Arguments: [" + BODY + "]"),
            Map.entry(WEB + "method.HandlerMethod", "Error handling return value=[<200 OK OK," + BODY + ",[]>]"),
            Map.entry(WEB + "method.HandlerMethod", "Could not resolve parameter [0] in public void send(): " + BODY),
            Map.entry(WEB + "servlet.DispatcherServlet", "Unresolved failure from \"ERROR\" dispatch: Parameter [a] with value [" + BODY + "]"),
            Map.entry(WEB + "servlet.DispatcherServlet", "Failed to complete request: " + BODY),
            Map.entry(WEB + "servlet.DispatcherServlet", "Said in a way that no version has yet: " + BODY),
            Map.entry(WEB + "client.DefaultRestClient", "Writing [" + BODY + "] as \"application/json\""),
            Map.entry("org.springframework.http.converter.StringHttpMessageConverter", "Wrote " + BODY),
            Map.entry("org.springframework.boot.context.config.ConfigDataImporter", "Considering resource URL [https://config/app.yaml?token=" + BODY + "]"),
            Map.entry("org.apache.coyote.http11.Http11InputBuffer", "Received [POST / HTTP/1.1\r\nAuthorization: Bearer the key\r\n\r\n" + BODY + "]"),
            Map.entry("org.apache.coyote.ReaderThatNoVersionHasYet", "Read " + BODY),
            Map.entry("org.apache.tomcat.util.http.Rfc6265CookieProcessor", "Cookies: Parsing b[]: a=" + BODY),
            Map.entry("org.apache.tomcat.util.http.Parameters", "Decoding query a=" + BODY + " UTF-8"),
            Map.entry("org.apache.catalina.connector.CoyoteAdapter", " Requested cookie session id is " + BODY),
            Map.entry("org.apache.catalina.valves.RemoteIpValve", "Invalid value [" + BODY + "] found for port in HTTP header [X-Forwarded-Port]"),
            Map.entry("org.apache.catalina.core.ContainerBase.[Tomcat].[localhost].[/].[dispatcherServlet]", "Servlet.service() threw " + BODY));
    /** The lines that are written below INFO, each by its logger. */
    private static final List<Map.Entry<String, String>> KNOWN = List.of(
            Map.entry(WEB + "servlet.DispatcherServlet", "GET \"/v1/model-keys?cursor=c\", parameters={masked}"),
            Map.entry(WEB + "servlet.DispatcherServlet", "\"ERROR\" dispatch for POST \"/v1/sessions\", parameters={}"),
            Map.entry(WEB + "servlet.DispatcherServlet", "Completed 200 OK, headers={masked}"),
            Map.entry(WEB + "servlet.DispatcherServlet", "Exiting from \"ERROR\" dispatch, status 400"),
            Map.entry(WEB + "servlet.DispatcherServlet", "Exiting but response remains open for further handling"),
            Map.entry(MVC + "RequestMappingHandlerMapping", "Mapped to aie.http.ModelKeysController#listModelKeys(String)"),
            Map.entry(MVC + "ExceptionHandlerExceptionResolver", "Using @ExceptionHandler aie.http.ProblemAdvice#failed(Exception)"),
            Map.entry("org.apache.tomcat.util.net.NioEndpoint", "Socket: [NioSocketWrapper@1], Read direct from socket: [203]"),
            Map.entry("org.apache.coyote.http11.Http11Processor", "Error parsing HTTP request header"),
            Map.entry("org.apache.coyote.http2.Http2UpgradeHandler", "The connection was closed due to error"),
            Map.entry("org.apache.coyote.http2.StreamProcessor", "Error during request processing"),
            Map.entry("org.apache.tomcat.util.http.parser.Cookie", "An invalid cookie was received"),
            Map.entry("org.springframework.boot.autoconfigure.logging.ConditionEvaluationReportLogger", "CONDITIONS EVALUATION REPORT"),
            Map.entry("org.springframework.jdbc.core.JdbcTemplate", "Executing prepared SQL statement [select 1]"),
            Map.entry("aie.app.ContentLinesTest", "Read \"the engine's own\" line"));

    private static ConfigurableApplicationContext context() {
        return new SpringApplicationBuilder(RoleSettings.Empty.class).web(WebApplicationType.NONE).logStartupInfo(false).run();
    }

    private static long filters() {
        return ((LoggerContext) LoggerFactory.getILoggerFactory()).getTurboFilterList().stream()
                .filter(ContentLines.class::isInstance).count();
    }

    @Test
    void belowInfoOnlyKnownLinesOfSpringsWebPartAndTomcatAreWritten(CapturedOutput output) {
        try (ConfigurableApplicationContext context = context()) {
            assertThat(context.isActive()).isTrue();
            LogLevels.trace(LOGGERS);
            try {
                int from = output.getOut().length();
                for (Map.Entry<String, String> line : QUOTING) {
                    LoggerFactory.getLogger(line.getKey()).debug(line.getValue());
                    LoggerFactory.getLogger(line.getKey()).trace(line.getValue());
                }
                assertThat(output.getOut().substring(from)).isEmpty();

                for (Map.Entry<String, String> line : KNOWN) {
                    LoggerFactory.getLogger(line.getKey()).debug(line.getValue());
                    LoggerFactory.getLogger(line.getKey()).trace(line.getValue());
                }
                assertThat(output.getOut().substring(from).lines()).hasSize(2 * KNOWN.size());
            } finally {
                LogLevels.back(LOGGERS);
            }
        }
    }

    /** Tomcat's names above are those of its loggers: one that no logger has would let nothing through, and nobody would see. */
    @Test
    void theNamesOfTomcatsKnownLinesAreThoseOfItsLoggers() throws ClassNotFoundException {
        for (String name : KNOWN.stream().map(Map.Entry::getKey).filter(name -> name.startsWith("org.apache.")).toList()) {
            assertThat(Class.forName(name).getDeclaredFields()).as(name).anyMatch(field -> field.getType().equals(Log.class));
        }
    }

    /** Spring writes an exception it answered at WARN once an operator sets spring.mvc.log-resolved-exception. */
    @Test
    void fromInfoUpTheirLinesAreWrittenButForTheOneWithAnExceptionThatWasAnswered(CapturedOutput output) {
        try (ConfigurableApplicationContext context = context()) {
            assertThat(context.isActive()).isTrue();
            int from = output.getOut().length();

            LoggerFactory.getLogger(MVC + "ExceptionHandlerExceptionResolver").warn("Resolved [HttpMessageNotReadableException: " + BODY + "]");
            LoggerFactory.getLogger(WEB + "servlet.DispatcherServlet").info("Initializing Servlet 'dispatcherServlet'");
            LoggerFactory.getLogger("org.apache.catalina.core.StandardService").info("Starting service [Tomcat]");
            LoggerFactory.getLogger("org.apache.catalina.core.StandardContext").error("A Tomcat that cannot start");

            assertThat(output.getOut().substring(from)).doesNotContain(BODY)
                    .contains("Initializing Servlet 'dispatcherServlet'", "Starting service [Tomcat]", "A Tomcat that cannot start");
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
