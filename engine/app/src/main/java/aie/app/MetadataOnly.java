package aie.app;

import aie.core.LogContext;
import aie.core.trust.api.DataClass;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.LoggerContextVO;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.Marker;
import org.slf4j.event.KeyValuePair;

/**
 * A line of a sensitive call as it is written (blueprint 7.3, S-6, M3-7-2-2): its metadata, which is its time, level,
 * thread, logger, log context and markers, and of its text only what the engine itself says, which is IDs, names and
 * numbers. What any other library says, Spring, Tomcat or the driver, is withheld, since nothing holds that to IDs, and
 * an exception keeps its classes and its frames, never its messages ({@link ClassNamesOnly}). The call's class is the one
 * its log context carries (M3-7-2-1).
 *
 * <p>Of a line about a request that Tomcat reads, what Tomcat quotes of the request goes, whatever the call's class
 * ({@link TomcatQuotes}, point 113). Every other line goes as it came.
 */
final class MetadataOnly implements ILoggingEvent {

    /** What a line says in place of a text, or of the part of it, that is not written. */
    static final String WITHHELD = "[withheld]";
    /** The loggers of the engine itself, whose lines say only IDs, names and numbers. */
    private static final String ENGINE = "aie.";

    private final ILoggingEvent event;
    private final @Nullable String text;
    private final @Nullable IThrowableProxy throwable;

    /** @param text what the line says instead of its own text, or null for a line that keeps that */
    private MetadataOnly(ILoggingEvent event, @Nullable String text) {
        this.event = event;
        this.text = text;
        this.throwable = event.getThrowableProxy() == null ? null : ClassNamesOnly.of(event.getThrowableProxy());
    }

    /** The line as it is to be written, which is the line as it came unless one of the two rules above holds for it. */
    static ILoggingEvent of(ILoggingEvent event) {
        String logger = event.getLoggerName();
        Map<String, String> context = event.getMDCPropertyMap();
        if (context != null && DataClass.SENSITIVE.wireName().equals(context.get(LogContext.DATA_CLASS))) {
            return new MetadataOnly(event, logger != null && logger.startsWith(ENGINE) ? null : WITHHELD);
        }
        if (TomcatQuotes.readsRequests(logger)) {
            return new MetadataOnly(event, TomcatQuotes.without(String.valueOf(event.getFormattedMessage())));
        }
        return TomcatQuotes.in(event.getThrowableProxy()) ? new MetadataOnly(event, null) : event;
    }

    @Override
    public String getMessage() {
        return text == null ? event.getMessage() : text;
    }

    @Override
    public Object[] getArgumentArray() {
        return text == null ? event.getArgumentArray() : null;
    }

    @Override
    public String getFormattedMessage() {
        return text == null ? event.getFormattedMessage() : text;
    }

    @Override
    public @Nullable IThrowableProxy getThrowableProxy() {
        return throwable;
    }

    @Override
    public List<KeyValuePair> getKeyValuePairs() {
        return text == null ? event.getKeyValuePairs() : null;
    }

    @Override
    public String getThreadName() {
        return event.getThreadName();
    }

    @Override
    public Level getLevel() {
        return event.getLevel();
    }

    @Override
    public String getLoggerName() {
        return event.getLoggerName();
    }

    @Override
    public LoggerContextVO getLoggerContextVO() {
        return event.getLoggerContextVO();
    }

    @Override
    public StackTraceElement[] getCallerData() {
        return event.getCallerData();
    }

    @Override
    public boolean hasCallerData() {
        return event.hasCallerData();
    }

    @Override
    public List<Marker> getMarkerList() {
        return event.getMarkerList();
    }

    @Override
    public Map<String, String> getMDCPropertyMap() {
        return event.getMDCPropertyMap();
    }

    /** As the event's own, which Logback still reads in places. */
    @Override
    @Deprecated
    public Map<String, String> getMdc() {
        return event.getMDCPropertyMap();
    }

    @Override
    public long getTimeStamp() {
        return event.getTimeStamp();
    }

    @Override
    public int getNanoseconds() {
        return event.getNanoseconds();
    }

    @Override
    public Instant getInstant() {
        return event.getInstant();
    }

    @Override
    public long getSequenceNumber() {
        return event.getSequenceNumber();
    }

    @Override
    public void prepareForDeferredProcessing() {
        event.prepareForDeferredProcessing();
    }
}
