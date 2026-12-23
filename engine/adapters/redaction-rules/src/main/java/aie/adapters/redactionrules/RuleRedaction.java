package aie.adapters.redactionrules;

import aie.ports.RedactionPort;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link RedactionPort} by rules inside the engine (blueprint 4.1, M3 decision 5): no text leaves the process. It masks
 * the personal data a customer most often types (M3-4-2): email addresses, payment card numbers and telephone numbers,
 * with digits half-width or full-width. Each kind has its placeholder, {@code [email]}, {@code [card]} and
 * {@code [phone]}.
 *
 * <p>The rules mask what looks like such data and leave the rest of the text as it was:
 * <ul>
 *   <li>an email address: a local part, {@code @} or {@code ＠}, and a domain with a dot;
 *   <li>a card number: 13 to 19 digits, single spaces or hyphens between them allowed, that pass the Luhn check, so
 *       an order number of the same length rarely does;
 *   <li>a telephone number: after {@code +}, 8 to 15 digits, country code included; a national number from {@code 0}, 10
 *       or 11 digits, the area code in brackets or not; or a Chinese mobile number, 11 digits from {@code 13} to
 *       {@code 19}. Groups may be split by a space or a hyphen of any width, and by the long vowel mark that Japanese
 *       keyboards often give for one.
 * </ul>
 * A number inside a longer run of digits is not taken for one of these. Emails go first, then cards, then phones, so the
 * digits of an address or a card are not read as a phone. Rules always miss some personal data, so masking never lowers
 * a data class (blueprint 7.3).
 *
 * <p>Whatever anyone says is masked in a time that grows no faster than its length, and with a stack that does not grow
 * with it (point 100): the patterns of the numbers repeat a bounded number of times, and match a number in few ways, and
 * an address, which may be of any length, is read by hand.
 */
public final class RuleRedaction implements RedactionPort {

    private static final String DIGIT = "[0-9０-９]";
    /** Between two groups of a number: a space, a hyphen of any width, or the long vowel mark typed for one. */
    private static final String SEPARATOR = "[\\x20\\u3000\\-‐－ー]";

    private static final Pattern CARD = Pattern.compile(
            "(?<![0-9０-９+＋])" + DIGIT + "(?:" + SEPARATOR + "?" + DIGIT + "){12,18}(?![0-9０-９])");
    /** What follows a number that another one stands right behind: a separator, and a national or a Chinese mobile number. */
    private static final String ANOTHER = SEPARATOR + "(?:[(（]?[0０](?:[)）]?" + SEPARATOR + "?" + DIGIT + "){9,10}|[1１][3-9３-９](?:"
            + SEPARATOR + "?" + DIGIT + "){9})(?![0-9０-９])";
    /**
     * A plus sign and 8 to 15 digits, each with a separator and a bracket before it or a bracket after it, or none. It takes
     * the digits one by one and not by groups, as they may be split into groups in thousands of ways, which would all be
     * tried where a number turns out too long (point 100). Once it has 8, it leaves another number behind it whole.
     */
    private static final Pattern INTERNATIONAL = Pattern.compile("(?<![0-9０-９A-Za-z])[+＋]" + DIGIT + "(?:" + SEPARATOR
            + "?[(（]?" + DIGIT + "[)）]?){7}(?:(?!" + ANOTHER + ")" + SEPARATOR + "?[(（]?" + DIGIT + "[)）]?){0,7}(?![0-9０-９])");
    private static final Pattern NATIONAL = Pattern.compile("(?<![0-9０-９+＋])[(（]?[0０]" + DIGIT + "{1,4}[)）]?" + SEPARATOR
            + "?" + DIGIT + "{1,4}" + SEPARATOR + "?" + DIGIT + "{3,4}(?![0-9０-９])");
    private static final Pattern CHINESE_MOBILE = Pattern.compile("(?<![0-9０-９+＋])[1１][3-9３-９]" + DIGIT + SEPARATOR + "?"
            + DIGIT + "{4}" + SEPARATOR + "?" + DIGIT + "{4}(?![0-9０-９])");

    /** The rules of the numbers in the order they apply, each with the test a match must also pass. */
    private static final List<Rule> RULES = List.of(
            new Rule(Kind.CARD, CARD, RuleRedaction::passesLuhn),
            new Rule(Kind.PHONE, INTERNATIONAL, match -> true),
            new Rule(Kind.PHONE, CHINESE_MOBILE, match -> true),
            new Rule(Kind.PHONE, NATIONAL, match -> between(digits(match).length(), 10, 11)));

    @Override
    public Redacted redact(String text) {
        if (text == null) {
            throw new IllegalArgumentException("Masking needs a text");
        }
        Set<Kind> found = EnumSet.noneOf(Kind.class);
        String masked = withoutAddresses(text, found);
        for (Rule rule : RULES) {
            masked = rule.apply(masked, found);
        }
        return new Redacted(masked, Set.copyOf(found));
    }

    /**
     * The text with each email address masked: a local part, {@code @} or {@code ＠}, and a domain of labels with dots
     * between them, up to its last label made of two letters or more. Each at sign is looked at once, with what stands
     * before it and after it up to the next one, so every character is read twice at most.
     */
    private static String withoutAddresses(String text, Set<Kind> found) {
        StringBuilder masked = new StringBuilder(text.length());
        int copied = 0;
        for (int at = nextAt(text, 0); at >= 0; at = nextAt(text, at + 1)) {
            int start = at;
            while (start > copied && isLocal(text.charAt(start - 1))) {
                start--;
            }
            int end = domainEnd(text, at + 1);
            // What touches the address before it is the rest of that one's domain, and no address of its own.
            boolean apart = start == 0 || !isLocal(text.charAt(start - 1));
            if (start < at && end > 0 && apart) {
                found.add(Kind.EMAIL);
                masked.append(text, copied, start).append(placeholder(Kind.EMAIL));
                copied = end;
            }
        }
        return copied == 0 ? text : masked.append(text, copied, text.length()).toString();
    }

    private static int nextAt(String text, int from) {
        for (int i = from; i < text.length(); i++) {
            if (text.charAt(i) == '@' || text.charAt(i) == '＠') {
                return i;
            }
        }
        return -1;
    }

    /** Where the domain that starts here ends: after its last label of two letters or more, its first label aside, or -1. */
    private static int domainEnd(String text, int start) {
        int end = -1;
        int label = start;
        boolean letters = true;
        for (int i = start; ; i++) {
            char next = i < text.length() ? text.charAt(i) : ' ';
            if (isLabel(next)) {
                letters &= isLetter(next);
                continue;
            }
            if (i == label) {
                return end;
            }
            if (label > start && letters && i - label >= 2) {
                end = i;
            }
            if (next != '.') {
                return end;
            }
            label = i + 1;
            letters = true;
        }
    }

    private static boolean isLetter(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    /** A character of a domain's label. */
    private static boolean isLabel(char c) {
        return isLetter(c) || c >= '0' && c <= '9' || c == '-';
    }

    /** A character of an address's local part. */
    private static boolean isLocal(char c) {
        return isLabel(c) || c == '.' || c == '_' || c == '%' || c == '+';
    }

    /** The placeholder of a kind, such as [phone]. */
    static String placeholder(Kind kind) {
        return "[" + kind.name().toLowerCase(Locale.ROOT) + "]";
    }

    /** The digits of a match, full-width ones as their plain values. */
    private static String digits(String match) {
        StringBuilder digits = new StringBuilder();
        match.codePoints().filter(Character::isDigit).forEach(point -> digits.append(Character.digit(point, 10)));
        return digits.toString();
    }

    private static boolean between(int value, int least, int most) {
        return value >= least && value <= most;
    }

    /** Whether the digits pass the Luhn check that every payment card number passes. */
    private static boolean passesLuhn(String match) {
        String digits = digits(match);
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) {
            int digit = digits.charAt(digits.length() - 1 - i) - '0';
            if (i % 2 == 1) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
        }
        return sum % 10 == 0;
    }

    /**
     * One rule of a number: what it finds, and what a match must also be.
     *
     * @param kind the kind of personal data it masks
     * @param pattern what looks like it
     * @param holds whether a match is one, such as a card number that passes the Luhn check
     */
    private record Rule(Kind kind, Pattern pattern, Predicate<String> holds) {

        /** The text with each match that holds masked, noting the kind when there was one. */
        String apply(String text, Set<Kind> found) {
            Matcher matcher = pattern.matcher(text);
            return matcher.replaceAll(match -> {
                if (!holds.test(match.group())) {
                    return Matcher.quoteReplacement(match.group());
                }
                found.add(kind);
                return Matcher.quoteReplacement(placeholder(kind));
            });
        }
    }
}
