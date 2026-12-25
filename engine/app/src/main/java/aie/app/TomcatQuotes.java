package aie.app;

import ch.qos.logback.classic.spi.IThrowableProxy;
import java.util.Arrays;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * What Tomcat quotes of a request, which no line of the log holds (S-6, point 113). Tomcat reads a request before the
 * engine sees it, or while the engine reads its body, and what it cannot read it quotes, with nothing turned on: a header
 * line with the key or the token in it, a cookie of the site the engine is part of, or the rest of a body. Broken, a key
 * has no shape left by which {@link RedactingEncoder} could mask it.
 *
 * <p>In a line of its own, Tomcat's words are fixed and each value stands in square brackets, so all from the first bracket
 * to the last goes, and the words around it stay. TomcatQuotesTest holds the texts of the Tomcat in use to that. Below
 * INFO, few of its lines are written at all ({@link ContentLines}). Its exceptions quote requests in lines of others too,
 * such as the engine's own about a request that failed, so there they keep their classes and frames alone
 * ({@link ClassNamesOnly}).
 */
final class TomcatQuotes {

    /**
     * Where Tomcat reads requests: the loggers it writes about them with, and the classes that throw what quotes them.
     * Connectors, protocols and their configs are not among them: they set Tomcat up, and speak of the operator's settings.
     */
    private static final Pattern READERS = Pattern.compile("org\\.apache\\.(?:coyote|tomcat\\.util\\.(?:buf|http)|catalina\\.connector)\\."
            + "(?!.*(?:Connector|Protocol|Config)$).*");
    private static final Pattern JDK = Pattern.compile("(?:java|javax|jdk|sun)\\..*");
    /** What the JVM throws itself, as when its memory runs out: its message quotes nobody. */
    private static final Pattern JVM = Pattern.compile("java\\.lang\\.\\w+Error");

    private TomcatQuotes() {
    }

    /** True for the name of a logger, or of a class, with which Tomcat reads requests. */
    static boolean readsRequests(@Nullable String name) {
        return name != null && READERS.matcher(name).matches();
    }

    /** A text of Tomcat's without its values. One can hold brackets of its own, so all goes from the first to the last. */
    static String without(String text) {
        int from = text.indexOf('[');
        if (from < 0) {
            return text;
        }
        int to = text.lastIndexOf(']');
        return text.substring(0, from) + MetadataOnly.WITHHELD + (to < from ? "" : text.substring(to + 1));
    }

    /** True when this exception, one of its causes or one it suppressed was thrown while Tomcat read a request. */
    static boolean in(@Nullable IThrowableProxy failure) {
        return failure != null && (thrownReading(failure) || in(failure.getCause())
                || failure.getSuppressed() != null && Arrays.stream(failure.getSuppressed()).anyMatch(TomcatQuotes::in));
    }

    /** True when a class that reads requests threw this one, or made the JDK throw it. */
    private static boolean thrownReading(IThrowableProxy failure) {
        return !JVM.matcher(failure.getClassName()).matches()
                && Arrays.stream(failure.getStackTraceElementProxyArray()).map(frame -> frame.getStackTraceElement().getClassName())
                        .filter(name -> !JDK.matcher(name).matches()).findFirst().filter(TomcatQuotes::readsRequests).isPresent();
    }
}
