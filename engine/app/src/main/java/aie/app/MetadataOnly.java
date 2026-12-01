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
import org.slf4j.Marker;
import org.slf4j.event.KeyValuePair;

/**
 * A line of a sensitive call as it is written (blueprint 7.3, S-6, M3-7-2-2): its metadata, which is its time, level,
 * thread, logger, log context and markers, and of its text only what the engine itself says, which is IDs, names and
 * numbers. What any other library says, Spring, Tomcat or the driver, is withheld, since nothing holds that to IDs, and
 * an exception keeps its classes and its frames, never its messages ({@link ClassNamesOnly}). Every other line goes as it
 * came. The call's class is the one its log context carries (M3-7-2-1).
 */
final class MetadataOnly implements ILoggingEvent {

    /** What a sensitive line of another library says instead of its text. */
    static final String WITHHELD = "[withheld]";
    /** The loggers of the engine itself, whose lines say only IDs, names and numbers. */
    private static final String ENGINE = "aie.";

    private final ILoggingEvent event;
    private final boolean engine;
    private final IThrowableProxy throwable;

    private MetadataOnly(ILoggingEvent event) {
        this.event = event;
        this.engine = event.getLoggerName() != null && event.getLoggerName().startsWith(ENGINE);
        this.throwable = event.getThrowableProxy() == null ? null : ClassNamesOnly.of(event.getThrowableProxy());
    }

    /** The line as it is to be written: its metadata only when it belongs to a sensitive call, else the line as it came. */
    static ILoggingEvent of(ILoggingEvent event) {
        Map<String, String> context = event.getMDCPropertyMap();
        boolean sensitive = context != null && DataClass.SENSITIVE.wireName().equals(context.get(LogContext.DATA_CLASS));
        return sensitive ? new MetadataOnly(event) : event;
    }

    @Override
    public String getMessage() {
        return engine ? event.getMessage() : WITHHELD;
    }

    @Override
    public Object[] getArgumentArray() {
        return engine ? event.getArgumentArray() : null;
    }

    @Override
    public String getFormattedMessage() {
        return engine ? event.getFormattedMessage() : WITHHELD;
    }

    @Override
    public IThrowableProxy getThrowableProxy() {
        return throwable;
    }

    @Override
    public List<KeyValuePair> getKeyValuePairs() {
        return engine ? event.getKeyValuePairs() : null;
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
