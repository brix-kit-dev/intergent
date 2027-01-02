package aie.ports;

/** The storage of files did not do what it was asked. Its message names no key and nothing that a file holds. */
public class BlobException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public BlobException(String message, Throwable cause) {
        super(message, cause);
    }
}
