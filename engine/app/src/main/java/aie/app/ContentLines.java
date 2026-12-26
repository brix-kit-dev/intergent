package aie.app;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import java.util.regex.Pattern;
import org.slf4j.Marker;

/**
 * Below INFO, Spring's web part and Tomcat get into the log only with lines that are known to hold nothing of what was sent
 * or answered (blueprint 7.3, S-6, M3-7-2-3, point 113). There they write it in many lines and many ways: bodies, headers,
 * a handler's arguments, what it answered, and the messages of exceptions that quote any of these. The call's class could
 * hold none of them back: they come before the engine knows it, since a request's body itself declares it, or hold an
 * answer to a read, with messages of many classes. So the rule names what may come through, whatever the call's class, and
 * a line that a later version of theirs adds stays out until it is known as well:
 * <ul>
 *   <li>Spring's: a request's address, the method that handles it, the one that answers its failure, and its status;
 *   <li>Tomcat's: those about connections, whatever they say, and those of the four loggers that tell what was wrong with
 *       a request, at INFO at first and then at DEBUG, without the values they quote ({@link TomcatQuotes}).
 * </ul>
 *
 * <p>From INFO up, their lines come through, but for the one that Spring writes about each exception it answered, with its
 * message, once an operator sets spring.mvc.log-resolved-exception.
 *
 * <p>Spring Boot's lines below INFO about where it reads settings from stay out too: an address may hold a password or a
 * token (point 116).
 *
 * <p>Spring and Tomcat hand Logback the whole line as its format, through commons-logging and the bridge from
 * java.util.logging.
 */
final class ContentLines extends TurboFilter {

    private static final Pattern SPRING = Pattern.compile("org\\.springframework\\.(?:web|http)\\..*");
    private static final Pattern SPRING_KNOWN = Pattern.compile(
            "(?:\"[A-Z]+\" dispatch for )?[A-Z]+ \"|Mapped to |Using @ExceptionHandler |Completed |Exiting ");
    private static final String SETTINGS = "org.springframework.boot.context.config.";
    private static final String TOMCAT = "org.apache.";
    private static final Pattern TOMCAT_KNOWN = Pattern.compile("org\\.apache\\.(?:tomcat\\.util\\.net\\..*|tomcat\\.util\\.http\\.parser\\.Cookie"
            + "|coyote\\.http11\\.Http11Processor|coyote\\.http2\\.(?:Http2UpgradeHandler|StreamProcessor))");

    @Override
    public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params, Throwable t) {
        if (format == null || logger == null) {
            return FilterReply.NEUTRAL;
        }
        String name = logger.getName();
        boolean belowInfo = !level.isGreaterOrEqual(Level.INFO);
        boolean quotes = SPRING.matcher(name).matches()
                ? belowInfo && !SPRING_KNOWN.matcher(format).lookingAt() || format.startsWith("Resolved [")
                : belowInfo && (name.startsWith(SETTINGS) || name.startsWith(TOMCAT) && !TOMCAT_KNOWN.matcher(name).matches());
        return quotes ? FilterReply.DENY : FilterReply.NEUTRAL;
    }
}
