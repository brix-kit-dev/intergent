package aie.core;

/**
 * The keys of the log context, SLF4J's MDC, that the engine's lines carry. One place names them, so that what the
 * interface layer puts there is what the core reads back, such as the audit's request ID (M3-5-1).
 */
public final class LogContext {

    /** The ID of the request a line belongs to, as its Request-Id header gives it (blueprint 6.2). */
    public static final String REQUEST_ID = "request_id";

    /**
     * The data class of the call a line belongs to (blueprint 7.3, M3-7-2), as its wire name, such as personal: the
     * call's floor from the moment it is asked, the class its input check found once that is known, and the call's own
     * class once its question is stored. A request's lines before it asks, and lines of no call, carry none.
     */
    public static final String DATA_CLASS = "data_class";

    private LogContext() {
    }
}
