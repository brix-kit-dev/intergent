package aie.adapters.redactionrules;

import aie.ports.RedactionPort.Kind;
import java.util.BitSet;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The email addresses and the digits of texts that everyone may read (point 134), so that a telephone number or an address that
 * stands in them is known wherever it stands again. A number is known by the digits that it has within its country, which it
 * has in every way of writing it: 03-1234-5678 is +81 3 1234 5678. The library reads none of these texts, so that they may be
 * long and take none of what it may read of the others (point 100).
 */
final class Published {

    static final Published NOTHING = new Published(List.of());

    /** The fewest digits that say which number it is. */
    private static final int FEWEST_DIGITS = 7;

    private final Set<String> addresses = new HashSet<>();
    /** The digits of each stretch that may be a number, or some beside each other, with a space behind each stretch. */
    private final StringBuilder digits = new StringBuilder();
    /** Behind which of them something else stands than a digit. */
    private final BitSet ends = new BitSet();

    Published(List<String> texts) {
        for (String text : texts) {
            Addresses.masked(text, EnumSet.noneOf(Kind.class), address -> {
                addresses.add(folded(address));
                return true;
            });
            for (String stretch : Phones.stretches(text)) {
                for (int i = 0; i < stretch.length(); i++) {
                    if (Character.isDigit(stretch.charAt(i))) {
                        digits.append(stretch.charAt(i));
                    } else {
                        ends.set(digits.length());
                    }
                }
                ends.set(digits.length());
                digits.append(' ');
            }
        }
    }

    /** Whether this address stands in them, whatever its letters look like. */
    boolean hasAddress(String address) {
        return addresses.contains(folded(address));
    }

    /**
     * Whether these digits stand in them, one after another, whatever divides them, and begin and end where a number may: the
     * barcodes 4901234567894 and 4989012345678 hold all the digits of 090-1234-5678 but the first, and do not publish it.
     *
     * @param country the code of the number's country, or 0 when it is not known
     */
    boolean hasDigits(String some, int country) {
        if (some.length() < FEWEST_DIGITS) {
            return false;
        }
        for (int at = digits.indexOf(some); at >= 0; at = digits.indexOf(some, at + 1)) {
            if (ends.get(at + some.length()) && begins(at, country)) {
                return true;
            }
        }
        return false;
    }

    /** Whether only what is dialled before a number within its country, or from another one, stands before it there. */
    private boolean begins(int at, int country) {
        int from = at;
        while (from > 0 && !ends.get(from) && digits.charAt(from - 1) != ' ') {
            from--;
        }
        String before = digits.substring(from, at);
        return before.isEmpty() || before.equals("0") || country > 0 && before.matches("(?:00|010|011)?" + country + "0?");
    }

    private static String folded(String address) {
        StringBuilder folded = new StringBuilder(address.length());
        address.chars().filter(c -> !RuleRedaction.isSpace(c) && !RuleRedaction.isUnseen(c))
                .forEach(c -> folded.append(c == '﹫' ? '@' : RuleRedaction.halfWidth((char) c)));
        return folded.toString().toLowerCase(Locale.ROOT);
    }
}
