package aie.app;

import aie.adapters.redactionrules.RuleRedaction;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.spi.ContextAwareBase;
import java.nio.charset.Charset;
import java.util.Objects;

/**
 * Writes what an appender's own encoder wrote, with the personal data in it masked (S-6, M3-7-1): email addresses, card
 * numbers and telephone numbers, by the rules that mask what a model is shown (M3-4-2), as {@code [email]},
 * {@code [card]} and {@code [phone]}. It works on the line as written, so it masks the message, every exception's text
 * with its causes, and any field of a pattern or of a structured format alike, whoever logged it. It reads the bytes in
 * the charset they were written in, so other text keeps its form, and when it finds nothing it writes them unchanged.
 *
 * <p>A line of a sensitive call goes to the appender's encoder as its metadata only (M3-7-2-2, {@link MetadataOnly}).
 */
final class RedactingEncoder extends ContextAwareBase implements Encoder<ILoggingEvent> {

    private static final RuleRedaction RULES = new RuleRedaction();

    private final Encoder<ILoggingEvent> delegate;
    private final Charset charset;

    /**
     * @param delegate the encoder that writes the line, which keeps its own settings and its own life cycle
     * @param charset the charset the delegate writes in
     */
    RedactingEncoder(Encoder<ILoggingEvent> delegate, Charset charset) {
        this.delegate = Objects.requireNonNull(delegate, "A redacting encoder redacts what another encoder wrote");
        this.charset = Objects.requireNonNull(charset, "A redacting encoder reads the bytes in their charset");
    }

    /** The encoder whose lines it redacts. */
    Encoder<ILoggingEvent> delegate() {
        return delegate;
    }

    /** The charset it reads and writes the lines in. */
    Charset charset() {
        return charset;
    }

    /** A text with its personal data masked. */
    static String redacted(String text) {
        return RULES.redact(text).text();
    }

    @Override
    public byte[] headerBytes() {
        return redacted(delegate.headerBytes());
    }

    @Override
    public byte[] encode(ILoggingEvent event) {
        return redacted(delegate.encode(MetadataOnly.of(event)));
    }

    @Override
    public byte[] footerBytes() {
        return redacted(delegate.footerBytes());
    }

    private byte[] redacted(byte[] written) {
        if (written == null || written.length == 0) {
            return written;
        }
        String text = new String(written, charset);
        String masked = redacted(text);
        return masked.equals(text) ? written : masked.getBytes(charset);
    }

    @Override
    public void start() {
        if (!delegate.isStarted()) {
            delegate.start();
        }
    }

    @Override
    public void stop() {
        delegate.stop();
    }

    @Override
    public boolean isStarted() {
        return delegate.isStarted();
    }
}
