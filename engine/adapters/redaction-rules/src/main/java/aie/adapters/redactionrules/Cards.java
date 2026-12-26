package aie.adapters.redactionrules;

import static aie.adapters.redactionrules.Run.DOT;
import static aie.adapters.redactionrules.Run.HYPHEN;
import static aie.adapters.redactionrules.Run.OTHER;
import static aie.adapters.redactionrules.Run.SPACE;

import aie.ports.RedactionPort.Kind;
import aie.ports.RedactionPort.Likelihood;
import java.util.Arrays;
import java.util.Set;

/**
 * The payment card numbers of a text (M3-4-2, point 117). An issuer gives out numbers that start like these and are as long,
 * and they pass the Luhn check. The check alone lets one number in ten through, so a barcode, an order's number or a phone's
 * IMEI would pass for a card's. With both, one in the usual groups is likely a card's, and one in others possibly.
 *
 * <p>It reads the digits of the text, half-width, full-width or of another script, into runs ({@link Run}): digits with
 * nothing between them but separators. A run holds more than the number, such as the card's expiry date after it. So it looks
 * for a number from each group of the run to each group within reach. What stands before the number makes it more likely, or
 * less, as {@link Words} knows.
 */
final class Cards {

    /** The fewest digits of a card's number, and the most. Those of 13 are long gone, and barcodes have as many. */
    private static final int FEWEST_DIGITS = 14;
    private static final int MOST_DIGITS = 19;
    /** The most characters between two groups of a number, such as a hyphen with spaces around it. */
    private static final int WIDEST_GAP = 5;
    /** What no number has between its digits. */
    private static final int NONE = -1;

    private final String text;
    private final Likelihood least;
    private final Set<Kind> found;
    private final StringBuilder masked = new StringBuilder();
    /** How much of the text is in {@link #masked} already. */
    private int copied;
    private final Run run = new Run();
    /** What stands behind the last digit so far, and how many characters of it. */
    private int gap;
    private int gapLength;
    /** The number found from each group on, if any: its last group or -1, and how likely it is. */
    private int[] last = new int[64];
    private Likelihood[] likelihood = new Likelihood[64];

    private Cards(String text, Likelihood least, Set<Kind> found) {
        this.text = text;
        this.least = least;
        this.found = found;
    }

    /** The text with each number masked that is at least as likely, noting the kind when there was one. */
    static String masked(String text, Likelihood least, Set<Kind> found) {
        return new Cards(text, least, found).read();
    }

    private String read() {
        int next;
        for (int i = 0; i < text.length(); i = next) {
            int point = text.codePointAt(i);
            next = i + Character.charCount(point);
            int digit = Character.digit(point, 10);
            if (digit >= 0) {
                // Spaces beside something else, as around a hyphen, set nothing apart of their own.
                run.add(digit, i, next, gap == SPACE ? SPACE : gap & ~SPACE);
                gap = 0;
                gapLength = 0;
            } else if (run.count() > 0 && !RuleRedaction.isUnseen(point)) {
                int separator = separator(point);
                gap |= separator;
                if (separator == NONE || ++gapLength > WIDEST_GAP) {
                    end();
                }
            }
        }
        end();
        return copied == 0 ? text : masked.append(text, copied, text.length()).toString();
    }

    /** The family of a character that may stand between two groups of a number, or {@link #NONE}. */
    private static int separator(int point) {
        return switch (point) {
            case ' ', '\t' -> SPACE;
            case '-', '−', 'ー', 'ｰ', '─', '━', '˗', '⁃', '一' -> HYPHEN;
            case '.', '．', '。', '｡' -> DOT;
            case '/', '／', ',', '，', '、', '､', '_', '＿', '=', '＝', '*', '＊', '~', '～', '〜', '・', '･', '·', '•' -> OTHER;
            default -> point < 0x80 ? NONE : switch (Character.getType(point)) {
                case Character.SPACE_SEPARATOR -> SPACE;
                case Character.DASH_PUNCTUATION -> HYPHEN;
                default -> NONE;
            };
        };
    }

    /** Masks the numbers of the run, which ends here. */
    private void end() {
        if (run.count() >= FEWEST_DIGITS) {
            find();
            mask();
        }
        run.clear();
        gap = 0;
        gapLength = 0;
    }

    /** Notes the shortest number from each group on. */
    private void find() {
        int groups = run.groups();
        if (last.length < groups) {
            last = new int[2 * groups];
            likelihood = new Likelihood[2 * groups];
        }
        Arrays.fill(last, 0, groups, -1);
        Words.Meaning word = Words.before(text, run.from(0));
        for (int group = 0; group < groups; group++) {
            find(group, groups, true, word);
        }
        // From the last group back, so that the next number in its usual groups is known. No other reaches into it.
        int next = groups;
        for (int group = groups - 1; group >= 0; group--) {
            if (last[group] >= 0) {
                next = group;
            } else {
                find(group, next, false, word);
            }
        }
    }

    /**
     * Notes the shortest number that starts with this group and ends before that one, in its usual groups or in others. In a
     * longer one, the last group may be the start of the telephone's number behind the card's.
     */
    private void find(int start, int limit, boolean usual, Words.Meaning word) {
        // The digits behind a plus sign are a telephone's, and those behind 0. a part of 1.
        if (start == 0 ? isBehindAPlusSign() : run.before(start) == DOT && run.size(start - 1) == 1 && run.digit(start - 1, 0) == 0) {
            return;
        }
        for (int end = start; end < limit && run.total(start, end) <= MOST_DIGITS; end++) {
            if (isIssued(start, end) && (usual ? isInUsualGroups(start, end) : isInOthers(start, end)) && passesLuhn(start, end)) {
                Likelihood byItself = usual ? Likelihood.LIKELY : Likelihood.POSSIBLE;
                Likelihood behindTheWord = start > 0 ? byItself : behind(word, byItself);
                if (behindTheWord != null) {
                    last[start] = end;
                    likelihood[start] = behindTheWord;
                    return;
                }
            }
        }
    }

    private boolean isBehindAPlusSign() {
        int before = run.from(0) - 1;
        return before >= 0 && RuleRedaction.halfWidth(text.charAt(before)) == '+';
    }

    /** How likely a card's number is behind these words, or null when they make it none. */
    private static Likelihood behind(Words.Meaning word, Likelihood likelihood) {
        return switch (word) {
            case CARD -> Likelihood.LIKELY;
            case ELSE -> Likelihood.POSSIBLE;
            case CODE -> likelihood == Likelihood.LIKELY ? Likelihood.POSSIBLE : null;
            case PHONE, UNKNOWN -> likelihood;
        };
    }

    /** Whether an issuer gives out numbers of this length with these first digits. */
    private boolean isIssued(int start, int end) {
        int length = run.total(start, end);
        if (length < FEWEST_DIGITS) {
            return false;
        }
        int two = 10 * run.digit(start, 0) + run.digit(start, 1);
        int four = 100 * two + 10 * run.digit(start, 2) + run.digit(start, 3);
        // Visa from 4, Mastercard and Maestro from 5, UnionPay, Discover, RuPay and Maestro from 6.
        boolean large = two >= 40 && two <= 69;
        return switch (length) {
            // Diners Club, and American Express.
            case 14 -> two == 30 || two == 36 || two == 38 || two == 39;
            case 15 -> two == 34 || two == 37;
            // Also JCB, and Mir and Mastercard from 2.
            case 16 -> large || four >= 3528 && four <= 3589 || four >= 2200 && four <= 2720;
            // Orders have as many digits, but hardly from 6, as UnionPay's cards do.
            case 17, 18 -> run.digit(start, 0) == 6;
            case 19 -> large;
            default -> false;
        };
    }

    /** One group, or, set apart alike, groups of 4 up to the last, or 4, 6 and the rest, or digit by digit. */
    private boolean isInUsualGroups(int start, int end) {
        if (start == end) {
            return true;
        }
        boolean fours = run.size(end) <= 4;
        for (int group = start; group < end; group++) {
            fours &= run.size(group) == 4;
        }
        return Integer.bitCount(run.between(start, end)) == 1
                && (fours || end - start == 2 && run.size(start) == 4 && run.size(start + 1) == 6 || run.isDigitByDigit(start, end));
    }

    /** Groups of something of its own, unless all have 3 digits or fewer, as those of a list of sizes have. */
    private boolean isInOthers(int start, int end) {
        int largest = 0;
        for (int group = start; group <= end; group++) {
            largest = Math.max(largest, run.size(group));
        }
        return largest > 3 && (run.between(start, end) & ~(SPACE | HYPHEN)) == 0 && run.isAlone(start, end);
    }

    /** Whether the check that every card's number passes holds for these digits. */
    private boolean passesLuhn(int start, int end) {
        int length = run.total(start, end);
        int sum = 0;
        for (int place = 0; place < length; place++) {
            int digit = run.digit(start, length - 1 - place) * (1 + place % 2);
            sum += digit > 9 ? digit - 9 : digit;
        }
        return sum % 10 == 0;
    }

    /** Masks what was found in the run. Numbers that overlap are masked as one. */
    private void mask() {
        for (int group = 0; group < run.groups(); group++) {
            if (!isFound(group)) {
                continue;
            }
            int start = group;
            int end = -1;
            boolean likely = false;
            for (; end < 0 || group <= end; group++) {
                if (isFound(group)) {
                    end = Math.max(end, last[group]);
                    likely |= likelihood[group] == Likelihood.LIKELY;
                }
            }
            group = end;
            found.add(Kind.CARD);
            masked.append(text, copied, run.from(start)).append(likely ? RuleRedaction.placeholder(Kind.CARD) : RuleRedaction.ANY_NUMBER);
            copied = run.to(end);
        }
    }

    /** Whether a number was found from this group on that is likely enough. */
    private boolean isFound(int group) {
        return last[group] >= 0 && likelihood[group].compareTo(least) >= 0;
    }
}
