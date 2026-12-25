package aie.app;

import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.StackTraceElementProxy;
import ch.qos.logback.classic.spi.ThrowableProxy;
import java.util.Arrays;

/**
 * An exception as a line of a sensitive call shows it (blueprint 7.3, M3-7-2-2), and as any line shows one that quotes a
 * request (point 113, {@link TomcatQuotes}): the names of its classes and its frames, down its causes and suppressed ones,
 * and none of its messages, which may quote what someone said. The frames are code, not content, and they are what a fix
 * needs.
 *
 * <p>It is a ThrowableProxy, and its throwable a stand-in that prints the same way, because Spring Boot's JSON takes the
 * throwable of a ThrowableProxy and prints that one when a stack trace printer is set.
 */
final class ClassNamesOnly extends ThrowableProxy {

    private final IThrowableProxy original;
    private final ClassNamesOnly cause;
    private final ClassNamesOnly[] suppressed;

    private ClassNamesOnly(IThrowableProxy original, Shown shown, ClassNamesOnly cause, ClassNamesOnly[] suppressed) {
        super(shown);
        this.original = original;
        this.cause = cause;
        this.suppressed = suppressed;
    }

    /** The exception of a line, its causes and suppressed ones too, as a sensitive line shows it. */
    static ClassNamesOnly of(IThrowableProxy original) {
        ClassNamesOnly cause = original.getCause() == null ? null : of(original.getCause());
        IThrowableProxy[] originals = original.getSuppressed() == null ? new IThrowableProxy[0] : original.getSuppressed();
        ClassNamesOnly[] suppressed = Arrays.stream(originals).map(ClassNamesOnly::of).toArray(ClassNamesOnly[]::new);
        StackTraceElement[] frames = Arrays.stream(original.getStackTraceElementProxyArray())
                .map(StackTraceElementProxy::getStackTraceElement).toArray(StackTraceElement[]::new);
        Shown shown = new Shown(original.getClassName(), frames, cause == null ? null : cause.getThrowable());
        for (ClassNamesOnly each : suppressed) {
            shown.addSuppressed(each.getThrowable());
        }
        return new ClassNamesOnly(original, shown, cause, suppressed);
    }

    @Override
    public String getClassName() {
        return original.getClassName();
    }

    @Override
    public String getMessage() {
        return null;
    }

    /**
     * What Logback writes in place of "class: message": the class alone, as Java's own toString writes an exception
     * without a message, rather than "class: null". An exception's own toString can quote its message, so it is not used.
     */
    @Override
    public String getOverridingMessage() {
        return original.getClassName();
    }

    @Override
    public StackTraceElementProxy[] getStackTraceElementProxyArray() {
        return original.getStackTraceElementProxyArray();
    }

    @Override
    public int getCommonFrames() {
        return original.getCommonFrames();
    }

    @Override
    public IThrowableProxy getCause() {
        return cause;
    }

    @Override
    public IThrowableProxy[] getSuppressed() {
        return suppressed.clone();
    }

    @Override
    public boolean isCyclic() {
        return original.isCyclic();
    }

    /** The stand-in: it prints as the name of the class it stands for, with that exception's frames, and no message. */
    static final class Shown extends Throwable {

        private static final long serialVersionUID = 1L;

        private final String className;

        Shown(String className, StackTraceElement[] frames, Throwable cause) {
            super(null, cause, true, true);
            this.className = className;
            setStackTrace(frames);
        }

        @Override
        public String toString() {
            return className;
        }

        /** Its frames are the original's, so the ones of the thread that makes it are not taken. */
        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }
}
