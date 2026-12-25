package aie.app;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.logging.LogManager;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;

/**
 * Turns loggers up to TRACE, the most an operator could turn on, and back, for the tests that look at what a library
 * writes then.
 *
 * <p>Tomcat's lines come from java.util.logging. A logger that is turned up and back keeps the level it went back to there
 * as its own, so a later test that turns up a logger above it would miss its lines, and find nothing in the log for that
 * reason. So the levels of the loggers below are cleared there each time.
 */
final class LogLevels {

    private LogLevels() {
    }

    /** These loggers and all below them at TRACE. */
    static void trace(List<String> loggers) {
        clear(loggers);
        set(loggers, LogLevel.TRACE);
    }

    /** These loggers and all below them at the level they inherit, as before {@link #trace}. */
    static void back(List<String> loggers) {
        set(loggers, null);
        clear(loggers);
    }

    private static void set(List<String> loggers, LogLevel level) {
        LoggingSystem logging = LoggingSystem.get(LogLevels.class.getClassLoader());
        loggers.forEach(logger -> logging.setLogLevel(logger, level));
    }

    private static void clear(List<String> loggers) {
        LogManager manager = LogManager.getLogManager();
        Collections.list(manager.getLoggerNames()).stream()
                .filter(name -> loggers.stream().anyMatch(logger -> name.equals(logger) || name.startsWith(logger + ".")))
                .map(manager::getLogger).filter(Objects::nonNull).forEach(logger -> logger.setLevel(null));
    }
}
