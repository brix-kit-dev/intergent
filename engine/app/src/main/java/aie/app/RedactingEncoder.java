package aie.app;

import aie.adapters.redactionrules.RuleRedaction;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.spi.ContextAwareBase;
import java.nio.charset.Charset;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes what an appender's own encoder wrote, with the personal data in it masked (S-6, M3-7-1): email addresses, card
 * numbers and telephone numbers, by the rules that mask what a model is shown (M3-4-2), as {@code [email]},
 * {@code [card]} and {@code [phone]}. It works on the line as written, so it masks the message, every exception's text
 * with its causes, and any field of a pattern or of a structured format alike, whoever logged it. It reads the bytes in
 * the charset they were written in, so other text keeps its form, and when it finds nothing it writes them unchanged.
 *
 * <p>A line of a sensitive call goes to the appender's encoder as its metadata only (M3-7-2-2, {@link MetadataOnly}).
 *
 * <p>The engine's IDs in a line stay as they are (M3-7-3-1): a trace ID, 32 hexadecimal digits, and an ID such as req_
 * or msg_ with its 26 characters. A run of digits inside one can look like a telephone number, and masked, the ID would
 * no longer lead to its request. A card number or a telephone number is never one of them: it is shorter, and has no
 * prefix.
 *
 * <p>A model provider's key that an application placed is masked after its kind, such as sk-ant-api03-, before anything
 * else is looked at (point 53-2-2, S-6): nothing logs one, and should anything ever do, the line still holds none.
 */
final class RedactingEncoder extends ContextAwareBase implements Encoder<ILoggingEvent> {

    private static final RuleRedaction RULES = new RuleRedaction();
    /**
     * A model provider's key, in the shape verify.sh looks for in a build's log, which BuildLogKeysTest holds to every
     * kind of key the providers make. Its kind stays, so a line still says which kind of key was there.
     */
    private static final Pattern MODEL_KEY = Pattern.compile("\\b(sk-(?:[a-z]+[0-9]*-){0,2})[A-Za-z0-9_-]{20,}");
    /** The engine's IDs, which the rules leave alone: trace IDs, and IDs with a prefix and a ULID. */
    private static final Pattern IDS = Pattern.compile(
            "(?<![0-9A-Za-z])(?:[0-9a-f]{32}|[a-z]{2,8}_[0-9A-HJKMNP-TV-Z]{26})(?![0-9A-Za-z])");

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

    /** A text with its model keys and personal data masked, and the engine's IDs in it as they were. */
    static String redacted(String text) {
        String keyless = MODEL_KEY.matcher(text).replaceAll("$1<masked>");
        Matcher ids = IDS.matcher(keyless);
        StringBuilder masked = new StringBuilder(keyless.length());
        int from = 0;
        while (ids.find()) {
            masked.append(RULES.redact(keyless.substring(from, ids.start())).text()).append(ids.group());
            from = ids.end();
        }
        return masked.append(RULES.redact(keyless.substring(from)).text()).toString();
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
