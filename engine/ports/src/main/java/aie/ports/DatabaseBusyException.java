package aie.ports;

/**
 * A transaction got no connection in time, since every one was in use or the database could not be reached, or lost it
 * before its commit was sent, or waited too long for what another transaction holds (point 82). Nothing of it was done, so
 * the same work may be tried again, and a moment later it may well go through. The message says which it was, for the logs,
 * with the database's code and none of its words.
 */
public final class DatabaseBusyException extends DatabaseException {

    private static final long serialVersionUID = 1L;

    public DatabaseBusyException(String message, Throwable cause) {
        super(message, cause);
    }
}
