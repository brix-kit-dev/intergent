package aie.adapters.redactionrules;

import aie.ports.RedactionPort;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * {@link RedactionPort} by rules inside the engine (blueprint 4.1, M3 decision 5): no text leaves the process. It masks
 * the personal data a customer most often types (M3-4-2): email addresses ({@link Addresses}), payment card numbers
 * ({@link Cards}) and telephone numbers ({@link Phones}). Each kind has its placeholder, {@code [email]}, {@code [card]}
 * and {@code [phone]}; a number that may as well be something else, such as an order's, has {@code [number]} (point 117).
 *
 * <p>The rules mask what looks like such data and leave the rest of the text as it was. Emails go first, then cards, so the
 * digits of neither are read as a phone. Rules always miss some personal data, so masking never lowers a data class
 * (blueprint 7.3).
 *
 * <p>Whatever anyone says is masked in a time that grows no faster than its length, and with a stack that does not grow
 * with it (point 100): addresses and cards are read by hand, once, and the library that finds the phones reads so many
 * digits at most of all the texts that are masked together.
 */
public final class RuleRedaction implements RedactionPort {

    /** The placeholder of a number that may be a telephone's or a card's, or something else. */
    static final String ANY_NUMBER = "[number]";

    private final Published published;

    public RuleRedaction() {
        this(Published.NOTHING);
    }

    private RuleRedaction(Published published) {
        this.published = published;
    }

    /** A card's number is masked wherever it stands: no one publishes one on purpose. */
    @Override
    public RedactionPort knowing(List<String> published) {
        return published.isEmpty() ? this : new RuleRedaction(new Published(published));
    }

    @Override
    public Redacted redact(String text, Likelihood least) {
        return redact(text, least, new Phones(published));
    }

    @Override
    public List<Redacted> redact(List<String> texts, Likelihood least) {
        Phones phones = new Phones(published);
        return texts.reversed().stream().map(text -> redact(text, least, phones)).toList().reversed();
    }

    private Redacted redact(String text, Likelihood least, Phones phones) {
        if (text == null || least == null) {
            throw new IllegalArgumentException("Masking needs a text, and how likely what it masks must be personal data");
        }
        Set<Kind> found = EnumSet.noneOf(Kind.class);
        String masked = phones.masked(Cards.masked(Addresses.masked(text, found, published::hasAddress), least, found), least, found);
        return new Redacted(masked, Set.copyOf(found));
    }

    /** The placeholder of a kind, such as [phone]. */
    static String placeholder(Kind kind) {
        return "[" + kind.name().toLowerCase(Locale.ROOT) + "]";
    }

    /** Whether a character shows nothing of its own, such as a zero-width space, a direction mark or a keycap around a digit. */
    static boolean isUnseen(int point) {
        if (point < 0x80) {
            return false;
        }
        return switch (Character.getType(point)) {
            case Character.FORMAT, Character.NON_SPACING_MARK, Character.ENCLOSING_MARK -> true;
            default -> false;
        };
    }

    /** A full-width character of ASCII as its half-width one, and any other as it is. */
    static char halfWidth(char c) {
        return c >= '！' && c <= '～' ? (char) (c - '！' + '!') : c;
    }

    /** Whether a character is a letter of the Latin script, half-width or full-width, with an accent or without. */
    static boolean isLatin(char written) {
        char c = halfWidth(written);
        return c < 0x80 ? c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'
                : Character.isLetter(c) && Character.UnicodeScript.of(c) == Character.UnicodeScript.LATIN;
    }

    /** Whether a character is a space of any width within a line. */
    static boolean isSpace(int point) {
        return point == ' ' || point == '\t' || point >= 0x80 && Character.getType(point) == Character.SPACE_SEPARATOR;
    }
}
