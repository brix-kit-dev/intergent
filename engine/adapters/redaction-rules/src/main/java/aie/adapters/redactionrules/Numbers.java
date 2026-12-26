package aie.adapters.redactionrules;

import aie.ports.RedactionPort.Kind;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;

/**
 * The telephone and payment card numbers of a text (M3-4-2, point 117).
 *
 * <p>It reads the digits of the text, half-width, full-width or of another script, into runs: digits with nothing between
 * them but separators, which are spaces, hyphens, dots and whatever else people, input methods and copied pages put
 * between the groups of a number. A run holds more than the number: the date before it, the card's expiry date after it,
 * the next number. So it looks for a number from each group of the run to each group within reach, and never takes a part
 * of a group, since a number inside a longer run of digits is another number. What it finds may overlap, where the groups
 * can be read in two ways; it masks all of it, so that no part of a number is left.
 *
 * <p>A number is found in one of two ways:
 * <ul>
 *   <li>in the groups it is usually written in, wherever it stands in the run;
 *   <li>in any other groups, when it stands on its own there: what sets it apart from the digits beside it, if there are
 *       any, is not what sets its own groups apart, and no number in its usual groups starts in it. In the middle of a
 *       longer number, such as a parcel's or an order's, a few groups that happen to add up are none.
 * </ul>
 *
 * <p>These are numbers:
 * <ul>
 *   <li>a card: 13 to 19 digits that pass the Luhn check, so an order number of the same length rarely does;
 *   <li>a telephone number after a plus sign: 8 to 15 digits, country code included, in any groups;
 *   <li>a national one from {@code 0}: 10 or 11 digits, or a Chinese one of 4 and 8;
 *   <li>a Chinese mobile number: 11 digits from {@code 13} to {@code 19};
 *   <li>one of North America, in groups of 3, 3 and 4;
 *   <li>one with its country's code and no plus sign: from {@code 81}, {@code 86} or {@code 00}.
 * </ul>
 */
final class Numbers {

    /** The most digits of a number: a card's. */
    private static final int MOST_DIGITS = 19;
    /** The most digits of a telephone number without a plus sign or 00: a Chinese mobile one's with its country's code. */
    private static final int MOST_DIGITS_OF_A_PHONE = 13;
    /** The fewest digits of a number: a telephone number's after a plus sign. */
    private static final int FEWEST_DIGITS = 8;
    /** The most characters between two groups of a number, such as a hyphen with spaces around it. */
    private static final int WIDEST_GAP = 5;

    /** What may stand between two groups, one bit for each family, so that several are known by their sum. */
    private static final int SPACE = 1;
    private static final int HYPHEN = 2;
    private static final int DOT = 4;
    private static final int SLASH = 8;
    private static final int COMMA = 16;
    private static final int OTHER = 32;
    /** A bracket goes with any separator: an area code has one and the groups after it another. */
    private static final int BRACKET = 64;
    /** What no number has between its digits. */
    private static final int NONE = -1;

    private final String text;
    private final Set<Kind> found;
    private final StringBuilder masked = new StringBuilder();
    /** How much of the text is in {@link #masked} already. */
    private int copied;

    /** The digits of the run being read: the value of each, and where in the text it starts and ends. */
    private byte[] digits = new byte[64];
    private int[] from = new int[64];
    private int[] to = new int[64];
    private int count;
    /** The groups of the run: the first digit of each, with one more behind the last, and what stands before each. */
    private int[] first = new int[65];
    private int[] before = new int[65];
    private int groups;
    /** What stands behind the last digit so far, and how many characters of it. */
    private int gap;
    private int gapLength;
    /** Where the plus sign in front of the run is, or -1. */
    private int plus = -1;
    /** Whether that plus sign stands behind a digit with a space between, so that a space behind it makes a sum of it. */
    private boolean plusBehindDigit;

    /** The number found from each group on, if any: its last group and its kind. */
    private int[] last = new int[64];
    private Kind[] kind = new Kind[64];

    private Numbers(String text, Set<Kind> found) {
        this.text = text;
        this.found = found;
    }

    /** The text with each number masked, noting the kinds there were. */
    static String masked(String text, Set<Kind> found) {
        return new Numbers(text, found).read();
    }

    private String read() {
        int next;
        for (int i = 0; i < text.length(); i = next) {
            int point = text.codePointAt(i);
            next = i + Character.charCount(point);
            int digit = Character.digit(point, 10);
            if (digit >= 0) {
                add(digit, i, next);
            } else if (isPlus(point)) {
                plus(i);
            } else if (count > 0 || plus >= 0) {
                between(point);
            }
        }
        end();
        return copied == 0 ? text : masked.append(text, copied, text.length()).toString();
    }

    private void add(int digit, int start, int end) {
        if (count == 0 && plusBehindDigit && gapLength > 0) {
            plus = -1;
        }
        if (count == digits.length) {
            digits = Arrays.copyOf(digits, 2 * count);
            from = Arrays.copyOf(from, 2 * count);
            to = Arrays.copyOf(to, 2 * count);
        }
        if (count == 0 || gapLength > 0) {
            if (groups + 1 == first.length) {
                first = Arrays.copyOf(first, 2 * groups + 1);
                before = Arrays.copyOf(before, 2 * groups + 1);
            }
            first[groups] = count;
            // Spaces beside something else, as around a hyphen, set nothing apart of their own.
            before[groups++] = gap == SPACE ? SPACE : gap & ~SPACE;
        }
        digits[count] = (byte) digit;
        from[count] = start;
        to[count++] = end;
        gap = 0;
        gapLength = 0;
    }

    /** A plus sign starts a run. One right behind a digit adds two numbers up, and so does one with spaces around it. */
    private void plus(int at) {
        boolean behindDigit = count > 0;
        boolean sum = behindDigit && gapLength == 0;
        end();
        plus = sum ? -1 : at;
        plusBehindDigit = behindDigit;
    }

    private void between(int point) {
        if (RuleRedaction.isUnseen(point)) {
            return;
        }
        int separator = separator(point);
        if (separator == NONE || ++gapLength > WIDEST_GAP || count == 0 && separator != SPACE && separator != BRACKET) {
            end();
            return;
        }
        gap |= separator;
    }

    private static boolean isPlus(int point) {
        return point == '+' || point == '＋' || point == '﹢';
    }

    /** The family of a character that may stand between two groups of a number, or {@link #NONE}. */
    private static int separator(int point) {
        return switch (point) {
            case ' ', '\t' -> SPACE;
            case '-', '~', '～', '−', 'ー', 'ｰ', '─', '━', '˗', '⁃' -> HYPHEN;
            case '.', '．', '。', '｡', '・', '･', '·', '•', '‧', '∙', '⋅' -> DOT;
            case '/', '／', '|', '｜' -> SLASH;
            case ',', '，', '、', '､' -> COMMA;
            case '_', '＿', '=', '＝', '*', '＊', 'の' -> OTHER;
            case '(', ')', '（', '）' -> BRACKET;
            default -> point < 0x80 ? NONE : switch (Character.getType(point)) {
                case Character.SPACE_SEPARATOR -> SPACE;
                case Character.DASH_PUNCTUATION -> HYPHEN;
                default -> NONE;
            };
        };
    }

    /** Masks the numbers of the run, which ends here. */
    private void end() {
        if (count >= FEWEST_DIGITS) {
            first[groups] = count;
            find();
            mask();
        }
        count = 0;
        groups = 0;
        gap = 0;
        gapLength = 0;
        plus = -1;
        plusBehindDigit = false;
    }

    /** Notes the longest number from each group on. */
    private void find() {
        if (last.length < groups) {
            last = new int[first.length];
            kind = new Kind[first.length];
        }
        for (int group = 0; group < groups; group++) {
            last[group] = -1;
            if (canStart(group)) {
                find(group, groups, true);
            }
        }
        // From the last group back, so that the next number in its usual groups is known.
        int next = groups;
        for (int group = groups - 1; group >= 0; group--) {
            if (last[group] >= 0) {
                next = group;
            } else if (canStart(group)) {
                find(group, next, false);
            }
        }
        // No country's code starts with 0: the plus sign stands before a national number, or before the offset of a time.
        if (digits[0] == 0) {
            plus = -1;
        }
        if (plus >= 0) {
            findAfterPlus();
        }
    }

    /** Notes the longest number that starts with this group and ends before that one, in its usual groups or in others. */
    private void find(int start, int limit, boolean usual) {
        int between = 0;
        int fewest = Integer.MAX_VALUE;
        for (int end = start; end < limit; end++) {
            int total = first[end + 1] - first[start];
            if (total > MOST_DIGITS) {
                return;
            }
            if (end > start) {
                between |= before[end];
                fewest = Math.min(fewest, size(end - 1));
            }
            int apart = between & ~BRACKET;
            if (usual ? fewest < 4 && total > MOST_DIGITS_OF_A_PHONE : start > 0 && (before[start] & apart) != 0) {
                return; // No longer one from here on can be a number either.
            }
            if (usual ? isUsualPhone(start, end, total, apart) : isAnyPhone(start, end, total, apart)) {
                last[start] = end;
                kind[start] = Kind.PHONE;
            } else if (total >= 13 && (usual ? isUsualCard(start, end, total, apart, fewest) : isAnyCard(start, end, total, apart))
                    && passesLuhn(first[start], first[end + 1])) {
                last[start] = end;
                kind[start] = Kind.CARD;
            }
        }
    }

    /**
     * A number after a plus sign takes whole groups as long as it has 15 digits at most. Once it has 8, it leaves another
     * number behind it whole. Commas before every three digits make an amount of it.
     */
    private void findAfterPlus() {
        int end = 0;
        int thousands = 0;
        while (end < groups && first[end + 1] <= 15 && (first[end] < FEWEST_DIGITS || last[end] < 0)) {
            thousands += end > 0 && before[end] == COMMA && size(end) == 3 ? 1 : 0;
            end++;
        }
        boolean amount = end > 1 && thousands == end - 1;
        if (first[end] >= FEWEST_DIGITS && end - 1 >= last[0] && !amount) {
            last[0] = end - 1;
            kind[0] = Kind.PHONE;
        }
    }

    private boolean isUsualPhone(int start, int end, int total, int apart) {
        int groups = end - start + 1;
        int size = size(start);
        int lastSize = size(end);
        if (size == 1) {
            // Digit by digit, whatever stands between them, with no other single digit beside them.
            return groups == total && total >= 10 && (start == 0 || size(start - 1) > 1) && (end + 1 == this.groups || size(end + 1) > 1)
                    && (isNational(start) && total <= 11 || isChineseMobile(start) && total == 11);
        }
        if (isNational(start) && groups <= 3) {
            if (total == 12) {
                return groups == 2 && isChineseOf12(start);
            }
            boolean ends = groups == 1 || lastSize >= 4 || lastSize == 3 && size >= 4;
            // Two digits are also a month, a day or the seconds of a time, which a phone's other groups do not follow.
            return ends && (size > 2 ? total == 10 || total == 11
                    : total == 10 && (isOne(apart) || (apart & ~(SPACE | HYPHEN)) == 0) && !(groups == 2 && apart == DOT));
        }
        if (isChineseMobile(start) && total == 11) {
            return groups == 1 || groups == 2 && (size == 3 && apart != DOT || size == 7)
                    || groups == 3 && size == 3 && lastSize == 4;
        }
        if (digit(start, 0) == 8) {
            return isWithCountryCode(start, groups, total, size, lastSize);
        }
        return isNorthAmerican(start, groups, total, size, lastSize) && (apart & (HYPHEN | DOT)) != 0
                && (apart & ~(HYPHEN | DOT | SPACE)) == 0;
    }

    /** Whether it is a Japanese or a Chinese number with its country's code, 81 or 86, and no plus sign. */
    private boolean isWithCountryCode(int start, int groups, int total, int size, int lastSize) {
        int at = first[start];
        if (digits[at + 1] == 1 && total == 12 && digits[at + 2] >= 7 && digits[at + 3] == 0) {
            return groups == 1 || groups <= 4 && lastSize >= 4;
        }
        if (digits[at + 1] == 1 && total == 11) {
            return size == 2 && digits[at + 2] > 0 && (groups == 3 || groups == 4) && lastSize == 4;
        }
        return digits[at + 1] == 6 && total == 13 && digits[at + 2] == 1 && digits[at + 3] >= 3
                && (groups == 1 || groups <= 4 && lastSize >= 4);
    }

    /** Whether it is a phone in groups that are not the usual ones, on its own in the run. */
    private boolean isAnyPhone(int start, int end, int total, int apart) {
        int groups = end - start + 1;
        int size = size(start);
        if (groups == 1 || size == 1 || !isAlone(start, end, apart)) {
            return false;
        }
        if (digit(start, 0) == 0 && digit(start, 1) == 0) {
            // The country's code after 00, the prefix of a call abroad.
            return digits[first[start] + 2] > 0 && total >= 13 && total <= 17 && size(end) >= 3;
        }
        if (total == 12 && groups == 3 && isNational(start)) {
            // Set apart alike, these are the groups of a parcel's number.
            return isChineseOf12(start) && size(end) == 4 && before[start + 1] != before[end];
        }
        if (!isOne(apart) || (apart & ~(SPACE | HYPHEN | DOT)) != 0) {
            return false;
        }
        if (isNational(start)) {
            return total == 10 && !(groups == 2 && size == 2 && apart == DOT) || total == 11 && size > 2;
        }
        if (isChineseMobile(start) && total == 11) {
            return groups <= 3 && size >= 3 && size(start + 1) >= 3 && size(end) >= 3 && apart != DOT;
        }
        return isNorthAmerican(start, groups, total, size, size(end));
    }

    /** Whether it starts as a national number does: with 0 and the first digit of an area code. */
    private boolean isNational(int start) {
        return digit(start, 0) == 0 && digit(start, 1) > 0;
    }

    /** Whether it starts as a Chinese number of 12 digits does: an area code of 4, and a number that starts with 2 to 8. */
    private boolean isChineseOf12(int start) {
        return size(start) == 4 && digit(start, 1) >= 3 && isBetween(digit(start + 1, 0), 2, 8);
    }

    private boolean isChineseMobile(int start) {
        return digit(start, 0) == 1 && digit(start, 1) >= 3;
    }

    private boolean isNorthAmerican(int start, int groups, int total, int size, int lastSize) {
        return groups == 3 && total == 10 && size == 3 && lastSize == 4 && digit(start, 0) >= 2 && digit(start + 1, 0) >= 2;
    }

    /**
     * Whether a card would be in these groups: one, or groups set apart alike, the first of 4, 6 or 8 digits, the last of 3
     * or more and the others of 4 or more.
     */
    private boolean isUsualCard(int start, int end, int total, int apart, int fewest) {
        return start == end || isOne(apart) && fewest >= 4 && size(start) <= 8 && size(start) % 2 == 0 && size(end) >= 3
                && isLengthOfACard(start, total);
    }

    private boolean isAnyCard(int start, int end, int total, int apart) {
        return (apart & ~(SPACE | HYPHEN)) == 0 && isAlone(start, end, apart) && isLengthOfACard(start, total);
    }

    /** Cards of 17 and 18 digits are Chinese ones, from 6. Others of that length in groups are the numbers of orders. */
    private boolean isLengthOfACard(int start, int total) {
        return total < 17 || total > 18 || digit(start, 0) == 6;
    }

    /** Whether what stands beside these groups is not what stands between them. */
    private boolean isAlone(int start, int end, int apart) {
        return (start == 0 || (before[start] & apart) == 0) && (end + 1 == groups || (before[end + 1] & apart) == 0);
    }

    /**
     * Whether a number may start with this group: not with the fraction of a decimal number, such as the digits after the
     * dot of 0.0123456789, nor inside a date with its year, whose day would pass for the start of an area code.
     */
    private boolean canStart(int group) {
        boolean fraction = group > 0 && before[group] == DOT && size(group - 1) == 1 && digit(group - 1, 0) == 0
                && (group == 1 || before[group - 1] != DOT);
        return !fraction && !isDate(group - 1) && !isDate(group - 2);
    }

    /** Whether a date starts with this group: a year, a month and a day, or a day and a month either way, and a year. */
    private boolean isDate(int group) {
        return group >= 0 && group + 2 < groups && before[group + 1] == before[group + 2]
                && (isYear(group) && isDayOrMonth(group + 1) && isDayOrMonth(group + 2)
                        || isDayOrMonth(group) && isDayOrMonth(group + 1) && isYear(group + 2));
    }

    private boolean isYear(int group) {
        return size(group) == 4 && isBetween(10 * digit(group, 0) + digit(group, 1), 19, 20);
    }

    private boolean isDayOrMonth(int group) {
        return size(group) == 1 && digit(group, 0) > 0
                || size(group) == 2 && isBetween(10 * digit(group, 0) + digit(group, 1), 1, 31);
    }

    /** Whether the check that every payment card number passes holds for these digits. */
    private boolean passesLuhn(int start, int end) {
        int sum = 0;
        for (int i = end - 1, place = 0; i >= start; i--, place++) {
            int digit = place % 2 == 0 ? digits[i] : 2 * digits[i];
            sum += digit > 9 ? digit - 9 : digit;
        }
        return sum % 10 == 0;
    }

    private static boolean isOne(int separators) {
        return Integer.bitCount(separators) <= 1;
    }

    private static boolean isBetween(int value, int least, int most) {
        return value >= least && value <= most;
    }

    private int size(int group) {
        return first[group + 1] - first[group];
    }

    /** One digit of the number that starts with this group, counted from 0. */
    private int digit(int group, int place) {
        return digits[first[group] + place];
    }

    /** Masks what was found in the run. Numbers that overlap are masked as one, with the placeholder of each kind. */
    private void mask() {
        for (int group = 0; group < groups; group++) {
            if (last[group] < 0) {
                continue;
            }
            int start = group;
            int end = last[group];
            Set<Kind> kinds = EnumSet.of(kind[group]);
            for (group++; group <= end; group++) {
                if (last[group] > end) {
                    end = last[group];
                    kinds.add(kind[group]);
                }
            }
            group = end;
            replace(start == 0 && plus >= 0 ? plus : from[first[start]], to[first[end + 1] - 1], kinds);
        }
    }

    /** Puts the placeholders in the place of what stands from here to there, and of a bracket that belongs to it. */
    private void replace(int start, int end, Set<Kind> kinds) {
        int open = 0;
        boolean closed = false;
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c == '(' || c == '（') {
                open++;
            } else if (c == ')' || c == '）') {
                closed |= open == 0;
                open = Math.max(0, open - 1);
            }
        }
        if (closed && start > copied && (text.charAt(start - 1) == '(' || text.charAt(start - 1) == '（')) {
            start--;
        }
        if (open > 0 && end < text.length() && (text.charAt(end) == ')' || text.charAt(end) == '）')) {
            end++;
        }
        masked.append(text, copied, start);
        String space = "";
        for (Kind each : kinds) {
            masked.append(space).append(RuleRedaction.placeholder(each));
            space = " ";
        }
        found.addAll(kinds);
        copied = end;
    }
}
