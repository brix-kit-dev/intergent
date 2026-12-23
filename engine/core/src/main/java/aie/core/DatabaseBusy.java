package aie.core;

import aie.ports.DatabaseBusyException;

/**
 * Tells the failures of a busy database from the others (point 82), for those who may not see the port itself: nothing of
 * the work was done, and the same work may well go through a moment later.
 */
public final class DatabaseBusy {

    private DatabaseBusy() {
    }

    /** Whether this failure came of a busy database, however often it was wrapped on its way. */
    public static boolean causes(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof DatabaseBusyException) {
                return true;
            }
        }
        return false;
    }
}
