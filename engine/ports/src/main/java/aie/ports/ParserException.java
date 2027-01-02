package aie.ports;

/** The parser of files broke off. Its message says nothing of what the file holds. */
public class ParserException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ParserException(String message, Throwable cause) {
        super(message, cause);
    }
}
