package aie.app;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.FileAppender;
import ch.qos.logback.core.OutputStreamAppender;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;
import org.springframework.boot.logging.LogFile;
import org.springframework.boot.logging.LoggingInitializationContext;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.logging.LoggingSystemFactory;
import org.springframework.boot.logging.LoggingSystemProperty;
import org.springframework.boot.logging.logback.LogbackLoggingSystem;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.util.ClassUtils;

/**
 * Spring Boot's Logback logging system, with every line redacted before it is written (S-6, M3-7-1): once Spring Boot
 * has set up the appenders, or set them up again, each appender that writes lines, to the console or to a file, writes
 * them through a {@link RedactingEncoder} around its own encoder. That holds for the text pattern and for the
 * structured formats Spring Boot writes JSON in, and for every logger. Its {@link Factory} comes first in the app's
 * {@code META-INF/spring.factories}, so every Spring context of the process uses it: every role, and every test of the
 * app that starts one. Lines of libraries that could hold what was sent or answered are not written at all ({@link ContentLines}).
 */
public class RedactingLoggingSystem extends LogbackLoggingSystem {

    public RedactingLoggingSystem(ClassLoader classLoader) {
        super(classLoader);
    }

    @Override
    public void initialize(LoggingInitializationContext context, @Nullable String configLocation, @Nullable LogFile logFile) {
        super.initialize(context, configLocation, logFile);
        redactEveryAppender();
        dropContentLines();
    }

    @Override
    protected void reinitialize(LoggingInitializationContext context) {
        super.reinitialize(context);
        redactEveryAppender();
        dropContentLines();
    }

    /**
     * Adds the filter that keeps libraries' lines that could hold what was sent or answered from being written (M3-7-2-3), once.
     * Setting the loggers up again takes the filters away, so it comes back each time.
     */
    static void dropContentLines() {
        LoggerContext loggers = (LoggerContext) LoggerFactory.getILoggerFactory();
        if (loggers.getTurboFilterList().stream().noneMatch(ContentLines.class::isInstance)) {
            ContentLines filter = new ContentLines();
            filter.setContext(loggers);
            filter.start();
            loggers.addTurboFilter(filter);
        }
    }

    /** Puts a redacting encoder around the encoder of every appender that writes lines, once. */
    static void redactEveryAppender() {
        LoggerContext loggers = (LoggerContext) LoggerFactory.getILoggerFactory();
        for (Logger logger : loggers.getLoggerList()) {
            for (Iterator<Appender<ILoggingEvent>> appenders = logger.iteratorForAppenders(); appenders.hasNext(); ) {
                if (appenders.next() instanceof OutputStreamAppender<ILoggingEvent> writer
                        && !(writer.getEncoder() instanceof RedactingEncoder)) {
                    RedactingEncoder redacting = new RedactingEncoder(writer.getEncoder(), charsetOf(writer));
                    redacting.setContext(loggers);
                    writer.setEncoder(redacting);
                }
            }
        }
    }

    /**
     * The charset the appender's encoder writes in: a layout encoder's own, or else the one Spring Boot resolved for the
     * console or for the file, which its structured encoders write in, or else UTF-8, the default of both.
     */
    private static Charset charsetOf(OutputStreamAppender<ILoggingEvent> writer) {
        Encoder<ILoggingEvent> encoder = writer.getEncoder();
        if (encoder instanceof LayoutWrappingEncoder<?> layout && layout.getCharset() != null) {
            return layout.getCharset();
        }
        LoggingSystemProperty property = writer instanceof FileAppender<?>
                ? LoggingSystemProperty.FILE_CHARSET : LoggingSystemProperty.CONSOLE_CHARSET;
        String resolved = System.getProperty(property.getEnvironmentVariableName());
        return resolved == null || resolved.isBlank() ? StandardCharsets.UTF_8 : Charset.forName(resolved);
    }

    /** Comes before Spring Boot's own Logback factory, so the redacting system is the one every context gets. */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public static final class Factory implements LoggingSystemFactory {

        private static final boolean PRESENT = ClassUtils.isPresent("ch.qos.logback.classic.LoggerContext", Factory.class.getClassLoader());

        @Override
        public @Nullable LoggingSystem getLoggingSystem(ClassLoader classLoader) {
            return PRESENT ? new RedactingLoggingSystem(classLoader) : null;
        }
    }
}
