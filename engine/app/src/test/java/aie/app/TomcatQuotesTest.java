package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import jakarta.servlet.ServletException;
import java.io.File;
import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.PatternSyntaxException;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.connector.Connector;
import org.apache.coyote.CompressionConfig;
import org.apache.tomcat.util.http.InvalidParameterException;
import org.apache.tomcat.util.http.Parameters;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.NestedExceptionUtils;

/**
 * Point 113, S-6: whatever Tomcat quotes of a request stays out of the log, in Tomcat's own lines and in the lines others
 * write about its exceptions, while its words, the exceptions' classes and their frames stay. What it says of its own
 * settings stays whole. LogSpotCheckTest sends the real api such requests.
 */
@ExtendWith(OutputCaptureExtension.class)
class TomcatQuotesTest {

    /** What a request held. It is no personal data and no key, so nothing masks it. */
    private static final String SENT = "sakura-m113";
    /** Loggers with which Tomcat writes about the requests it reads. */
    private static final List<String> READERS = List.of("org.apache.coyote.http11.Http11Processor",
            "org.apache.coyote.http2.Http2UpgradeHandler", "org.apache.tomcat.util.http.parser.Cookie",
            "org.apache.tomcat.util.buf.UDecoder", "org.apache.catalina.connector.CoyoteAdapter");
    private static final String NOTE = "\n Note: further occurrences of request parsing errors will be logged at DEBUG level.";

    private ConfigurableApplicationContext context;

    @BeforeEach
    void setUpTheLogAsARoleDoes() {
        context = new SpringApplicationBuilder(RoleSettings.Empty.class).web(WebApplicationType.NONE).logStartupInfo(false).run();
    }

    @AfterEach
    void close() {
        context.close();
    }

    /** What reaches the log of one line, at ERROR, since Spring Boot turns some of Tomcat's loggers down to that. */
    private static String written(CapturedOutput output, String logger, String text, Throwable failure) {
        int from = output.getOut().length();
        LoggerFactory.getLogger(logger).error(text, failure);
        return output.getOut().substring(from);
    }

    /** Tomcat puts each value in square brackets. A value may hold brackets of its own, or its line may end within it. */
    @Test
    void aLineOfTomcatsAboutARequestKeepsItsWordsAndLosesItsValues(CapturedOutput output) {
        for (String logger : READERS) {
            assertThat(written(output, logger, "The host [" + SENT + "] is not valid" + NOTE, null)).as(logger)
                    .contains("The host [withheld] is not valid" + NOTE).doesNotContain(SENT);
            assertThat(written(output, logger, "The host [x] " + SENT + " [y] is not valid", null)).as(logger)
                    .contains("The host [withheld] is not valid\n").doesNotContain(SENT);
            assertThat(written(output, logger, "HTTP header [te], Value [" + SENT + "]", null)).as(logger)
                    .contains("HTTP header [withheld]\n").doesNotContain(SENT);
            assertThat(written(output, logger, "Read ] [" + SENT, null)).as(logger).contains("Read ] [withheld]\n").doesNotContain(SENT);
            assertThat(written(output, logger, "Error parsing HTTP request header", new IllegalArgumentException(SENT))).as(logger)
                    .contains("Error parsing HTTP request header\n\njava.lang.IllegalArgumentException\n\tat aie.app.TomcatQuotesTest.")
                    .doesNotContain(SENT);
        }
    }

    /**
     * An exception that Tomcat threw while it read a request quotes it, so whoever logs it, such as the engine's error
     * page, writes its classes and frames alone: when it is another one's cause as well, whose message mostly repeats it,
     * as Spring's does, or one that was suppressed. The line's own words stay.
     */
    @Test
    void anExceptionAboutARequestKeepsNoMessageWhoeverLogsIt(CapturedOutput output) {
        byte[] query = ("cursor=%zz" + SENT).getBytes(StandardCharsets.UTF_8);
        Throwable thrown = catchThrowable(() -> new Parameters().processParameters(query, 0, query.length));
        assertThat(thrown).isInstanceOf(InvalidParameterException.class).hasMessageContaining(SENT);
        Throwable wrapped = new ServletException("Request processing failed: " + thrown, thrown);
        Throwable suppressing = new IllegalStateException("Closed after " + SENT);
        suppressing.addSuppressed(thrown);

        for (String logger : List.of("aie.http.ProblemAdvice", "org.springframework.web.servlet.DispatcherServlet",
                "org.apache.catalina.core.ContainerBase.[Tomcat].[localhost].[/].[dispatcherServlet]")) {
            assertThat(written(output, logger, "The request [req_1] failed", thrown)).as(logger).doesNotContain(SENT)
                    .contains("The request [req_1] failed", "\n" + InvalidParameterException.class.getName() + "\n\tat org.apache.tomcat.util.http.");
            assertThat(written(output, logger, "The request [req_1] failed", wrapped)).as(logger).doesNotContain(SENT)
                    .contains("The request [req_1] failed", "\njakarta.servlet.ServletException\n\tat aie.app.TomcatQuotesTest.",
                            "\nCaused by: " + InvalidParameterException.class.getName() + "\n");
            assertThat(written(output, logger, "The request [req_1] failed", suppressing)).as(logger).doesNotContain(SENT)
                    .contains("The request [req_1] failed", "\njava.lang.IllegalStateException\n\tat aie.app.TomcatQuotesTest.",
                            "\tSuppressed: " + InvalidParameterException.class.getName() + "\n");
        }
    }

    /** Why Tomcat does not start is no request's, and an operator needs every word of it: here a port that is taken. */
    @Test
    void whatTomcatSaysOfItsSettingsStays(CapturedOutput output) throws IOException {
        Throwable refused;
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Connector connector = new Connector();
            connector.setProperty("address", "127.0.0.1");
            connector.setPort(taken.getLocalPort());
            connector.setThrowOnFailure(true);
            refused = catchThrowable(connector::init);
        }
        assertThat(refused).isInstanceOf(LifecycleException.class).hasRootCauseInstanceOf(BindException.class);
        // Java gives the system's own words, in the system's language.
        String why = NestedExceptionUtils.getMostSpecificCause(refused).toString();

        for (String logger : List.of("org.apache.catalina.util.LifecycleBase", "org.springframework.boot.SpringApplication",
                "org.apache.coyote.http11.Http11NioProtocol")) {
            assertThat(written(output, logger, "Failed to initialize component [Connector[\"http-nio-18080\"]]", refused)).as(logger)
                    .contains("Failed to initialize component [Connector[\"http-nio-18080\"]]", LifecycleException.class.getName() + ": "
                            + refused.getMessage(), "Caused by: " + why);
        }
        assertThat(written(output, "org.apache.tomcat.util.net.Acceptor", "Socket accept failed", new IOException("Too many open files")))
                .contains("Socket accept failed", "java.io.IOException: Too many open files");

        Throwable wrong = catchThrowable(() -> new CompressionConfig().setNoCompressionUserAgents("(gorilla"));
        assertThat(written(output, "org.springframework.boot.SpringApplication", "Application run failed", wrong))
                .contains(PatternSyntaxException.class.getName() + ": Unclosed group near index 8\n(gorilla");
    }

    /**
     * The JDK's own exceptions quote what Tomcat handed to it, so the class that made it throw counts. What the JVM itself
     * throws quotes nobody, and an operator needs to read that the memory ran out, wherever it did.
     */
    @Test
    void anExceptionOfTheJdkCountsAsTheOneWhoCalledItAndWhatTheJvmRunsOutOfStays(CapturedOutput output) {
        Throwable quoting = new NumberFormatException("For input string: \"" + SENT + "\"");
        quoting.setStackTrace(new StackTraceElement[] {new StackTraceElement("java.lang.Long", "parseLong", "Long.java", 1),
                new StackTraceElement("org.apache.coyote.Request", "getContentLengthLong", "Request.java", 1)});
        assertThat(written(output, "aie.http.ProblemAdvice", "The request failed", quoting)).doesNotContain(SENT)
                .contains("\njava.lang.NumberFormatException\n\tat java.lang.Long.parseLong(Long.java:1)");

        Throwable outOfMemory = new OutOfMemoryError("Java heap space");
        outOfMemory.setStackTrace(new StackTraceElement[] {new StackTraceElement("java.nio.ByteBuffer", "allocate", "ByteBuffer.java", 1),
                new StackTraceElement("org.apache.coyote.http11.Http11InputBuffer", "init", "Http11InputBuffer.java", 1)});
        assertThat(written(output, "org.apache.coyote.http11.Http11NioProtocol", "Error reading request, ignored", outOfMemory))
                .contains("\njava.lang.OutOfMemoryError: Java heap space\n");
    }

    /**
     * What the rule rests on, for the Tomcat in use: every text it has for reading requests puts each value into brackets,
     * but for the times of a cache and the page of a redirect; and the classes that log what a client sent, at INFO at
     * first and then at DEBUG, are the three whose lines ContentLines lets through, and AbstractProcessor, which writes them
     * with the loggers of the two that extend it for HTTP/1.1 and HTTP/2, let through as well. Should either change with a
     * later Tomcat, this finds it.
     */
    @Test
    void tomcatPutsEveryValueOfARequestIntoBrackets() throws Exception {
        List<String> texts = new ArrayList<>();
        List<String> loose = new ArrayList<>();
        List<String> logging = new ArrayList<>();
        try (JarFile tomcat = new JarFile(new File(Connector.class.getProtectionDomain().getCodeSource().getLocation().toURI()))) {
            for (JarEntry entry : Collections.list(tomcat.entries())) {
                String name = entry.getName().replace('/', '.');
                if (name.endsWith(".LocalStrings.properties") && TomcatQuotes.readsRequests(name)) {
                    Properties read = new Properties();
                    read.load(tomcat.getInputStream(entry));
                    texts.addAll(read.stringPropertyNames());
                    read.stringPropertyNames().stream().filter(key -> TomcatQuotes.without(read.getProperty(key)).matches("(?s).*\\{\\d.*"))
                            .forEach(loose::add);
                } else if (name.endsWith(".class") && new String(tomcat.getInputStream(entry).readAllBytes(), StandardCharsets.ISO_8859_1)
                        .contains("org/apache/tomcat/util/log/UserDataHelper")) {
                    logging.add(name.substring(0, name.length() - ".class".length()).replaceAll("\\$.*", ""));
                }
            }
        }

        assertThat(texts).hasSizeGreaterThan(300);
        assertThat(loose).containsExactlyInAnyOrder("stringCache.byteTime", "stringCache.charTime", "coyoteResponse.sendRedirect.note");
        assertThat(logging.stream().filter(name -> !name.startsWith("org.apache.tomcat.util.log.")).distinct())
                .containsExactlyInAnyOrder("org.apache.coyote.AbstractProcessor", "org.apache.coyote.http11.Http11Processor",
                        "org.apache.coyote.http2.Http2UpgradeHandler", "org.apache.tomcat.util.http.parser.Cookie")
                .allMatch(TomcatQuotes::readsRequests);
    }
}
