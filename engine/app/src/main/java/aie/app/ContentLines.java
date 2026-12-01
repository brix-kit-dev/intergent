package aie.app;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import java.util.List;
import org.slf4j.Marker;

/**
 * The libraries' lines that write what was sent or answered are never written, whatever the call's class (blueprint 7.3,
 * S-6, M3-7-2-3). They come before the engine knows the call's class, which a request's body itself declares, or hold
 * an answer to a read, with messages of many classes, so no class could hold them back:
 * <ul>
 *   <li>Spring's web lines, at DEBUG the first hundred characters and at TRACE all of them: a body Spring MVC reads
 *       ("Read \"...\" to [...]"), a body Spring writes, its HTTP clients' as well ("Writing [...]"), and a handler's
 *       arguments ("Arguments: ...");
 *   <li>Tomcat's line with a request as it came ("Received [...]"): every header, the key in Authorization among them,
 *       and the body. Tomcat writes it at its own trace level, so it comes once its loggers are at TRACE, and the bridge
 *       from java.util.logging hands it over at DEBUG.
 * </ul>
 * Every other line of theirs is written as it was. Spring and Tomcat hand Logback the whole line as its format, through
 * spring-jcl and the bridge from java.util.logging.
 */
final class ContentLines extends TurboFilter {

    /** The lines it stops: the loggers whose names start so, and the lines that start so. */
    private record Lines(String loggers, List<String> starts) {
    }

    private static final List<Lines> STOPPED = List.of(
            new Lines("org.springframework.web.", List.of("Read \"", "Writing [", "Arguments: ")),
            new Lines("org.apache.coyote.", List.of("Received [")));

    @Override
    public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params, Throwable t) {
        if (format == null || logger == null) {
            return FilterReply.NEUTRAL;
        }
        for (Lines lines : STOPPED) {
            if (logger.getName().startsWith(lines.loggers())) {
                for (String start : lines.starts()) {
                    if (format.startsWith(start)) {
                        return FilterReply.DENY;
                    }
                }
            }
        }
        return FilterReply.NEUTRAL;
    }
}
