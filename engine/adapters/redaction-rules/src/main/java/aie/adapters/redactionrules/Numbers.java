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
 *   <li>a card's, as {@link Cards} knows them: 14 to 19 digits;
 *   <li>a telephone's after a plus sign: 8 to 15 digits, country code included, in any groups;
 *   <li>a national one from {@code 0}: 10 or 11 digits, or a Chinese one of 4 and 8;
 *   <li>a Chinese mobile one: 11 digits from {@code 13} to {@code 19};
 *   <li>one of North America: in groups of 3, 3 and 4, or 11 digits from {@code 1};
 *   <li>one with its country's code and no plus sign: from {@code 81}, {@code 86} or {@code 00};
 *   <li>after a word for a telephone, as {@link TelephoneWords} knows them, any other of 8 to 13 digits.
 * </ul>
 */
final class Numbers {

    /** The most digits of a telephone number with its country's code, after a plus sign. */
    private static final int MOST_DIGITS_ABROAD = 15;
    /** The most digits of one without a plus sign or 00: a Chinese mobile one's with its country's code. */
    private static final int MOST_DIGITS_OF_A_PHONE = 13;
    /** The fewest digits of a number: a telephone number's after a plus sign. */
    private static final int FEWEST_DIGITS = 8;
    /** The most characters between two groups of a number, such as a hyphen with spaces around it. */
    private static final int WIDEST_GAP = 5;
    /** The most letters in a row that make a code of the digits on both sides of them. */
    private static final int MOST_LETTERS_IN_A_CODE = 3;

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
    /** Whether that plus sign stands behind a number or right behind a letter, so that a space behind it makes it theirs. */
    private boolean plusBehindOther;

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
        if (count == 0 && plusBehindOther && gapLength > 0) {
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

    /**
     * A plus sign starts a run. One right behind a digit adds two numbers up, and so does one with spaces around it; one
     * right behind a letter with a space after it ends a name, such as Disney+.
     */
    private void plus(int at) {
        boolean behindDigits = count > 0;
        boolean sum = behindDigits && gapLength == 0;
        end();
        plus = sum ? -1 : at;
        plusBehindOther = behindDigits || at > 0 && Character.isLetter(text.charAt(at - 1));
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
            case '-', '−', 'ー', 'ｰ', '─', '━', '˗', '⁃' -> HYPHEN;
            case '.', '．', '。', '｡' -> DOT;
            case '/', '／', '|', '｜' -> SLASH;
            case ',', '，', '、', '､' -> COMMA;
            // Also what sets the two ends of a range apart, and the things of a list.
            case '_', '＿', '=', '＝', '*', '＊', 'の', '~', '～', '〜', '・', '･', '·', '•', '‧', '∙', '⋅' -> OTHER;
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
        plusBehindOther = false;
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
        if (isDate(0)) {
            return;
        }
        if (plus >= 0) {
            findInAnyGroups(MOST_DIGITS_ABROAD, wholeAbroad());
        } else if (last[0] < 0 && TelephoneWords.standBefore(text, from[0])) {
            findInAnyGroups(MOST_DIGITS_OF_A_PHONE, 10);
        }
    }

    /** Notes the longest number that starts with this group and ends before that one, in its usual groups or in others. */
    private void find(int start, int limit, boolean usual) {
        int between = 0;
        int fewest = Integer.MAX_VALUE;
        for (int end = start; end < limit; end++) {
            int total = first[end + 1] - first[start];
            if (total > Cards.MOST_DIGITS) {
                return;
            }
            if (end > start) {
                between |= before[end];
                fewest = Math.min(fewest, size(end - 1));
            }
            if (usual ? fewest < 4 && total > MOST_DIGITS_OF_A_PHONE : start > 0 && (before[start] & between & ~BRACKET) != 0) {
                return; // No longer one from here on can be a number either.
            }
            if (usual ? isUsualPhone(start, end, total, between) : isAnyPhone(start, end, total, between & ~BRACKET)) {
                last[start] = end;
                kind[start] = Kind.PHONE;
            } else if (total >= Cards.FEWEST_DIGITS
                    && (usual ? isUsualCard(start, end, between & ~BRACKET) : isAnyCard(start, end, total, between & ~BRACKET))
                    && Cards.isNumber(digits, first[start], first[end + 1])) {
                last[start] = end;
                kind[start] = Kind.CARD;
            }
        }
    }

    /**
     * Notes the number that starts the run, whatever its groups, since a plus sign or a word for a telephone stands before
     * it. It takes whole groups up to the most digits it may have. Once it is whole, it takes no more; and once it has the
     * fewest, it leaves another number behind it whole. Commas before every three digits make an amount of it.
     */
    private void findInAnyGroups(int most, int whole) {
        int end = 0;
        int thousands = 0;
        while (end < groups && first[end + 1] <= most && first[end] < whole && (first[end] < FEWEST_DIGITS || last[end] < 0)
                && (plus >= 0 || end == 0 || (before[end] & ~(SPACE | HYPHEN | DOT | BRACKET)) == 0)) {
            thousands += end > 0 && before[end] == COMMA && size(end) == 3 ? 1 : 0;
            end++;
        }
        boolean amount = end > 1 && thousands == end - 1;
        if (first[end] >= FEWEST_DIGITS && end - 1 >= last[0] && !amount) {
            last[0] = end - 1;
            kind[0] = Kind.PHONE;
        }
    }

    /** With how many digits the number after the plus sign is whole, where its country's code tells: 1, 81 or 86. */
    private int wholeAbroad() {
        if (digits[0] == 1) {
            return 11;
        }
        if (digits[0] != 8 || digits[1] != 1 && digits[1] != 6) {
            return MOST_DIGITS_ABROAD;
        }
        // The 0 that a national number starts with may stand behind the code, in brackets.
        int at = digits[2] == 0 ? 3 : 2;
        boolean mobile = digits[1] == 1 ? digits[at + 1] == 0 : digits[at] == 1 && digits[at + 1] >= 3;
        return at + (digits[1] == 1 ? mobile ? 10 : 9 : mobile ? 11 : 10);
    }

    private boolean isUsualPhone(int start, int end, int total, int between) {
        int apart = between & ~BRACKET;
        int groups = end - start + 1;
        if (groups == 1 && isPartOfACode(start)) {
            return false;
        }
        if (isNorthAmerican(start, end, total)) {
            return groups == 1 || (between & (HYPHEN | DOT | BRACKET)) != 0 && (apart & ~(SPACE | HYPHEN | DOT)) == 0
                    || apart == SPACE && !isInAList(start, end);
        }
        if (size(start) == 1) {
            // Digit by digit, whatever stands between them, with no other single digit beside them.
            boolean phone = total == 10 && isNational(start) || total == 11 && (isNational(start) || isChineseMobile(start));
            return groups == total && phone
                    && (start == 0 || size(start - 1) > 1) && (end + 1 == this.groups || size(end + 1) > 1);
        }
        if (isNational(start)) {
            return isUsualNational(start, end, total, apart);
        }
        if (isChineseMobile(start)) {
            return total == 11 && (groups == 1 || isOne(apart) && (groups == 3 && size(start) == 3 && size(end) == 4
                    || groups == 2 && (size(start) == 3 || size(start) == 7) && (apart & ~(SPACE | HYPHEN)) == 0));
        }
        return groups == 1 && isAbroad(start, end, total) || isWithCountryCode(start, end, total);
    }

    /** Whether it is a national number in the usual groups: one, or an area code, perhaps a middle one, and the rest. */
    private boolean isUsualNational(int start, int end, int total, int apart) {
        int groups = end - start + 1;
        int size = size(start);
        int lastSize = size(end);
        if (total == 12) {
            return groups == 2 && isChineseOf12(start);
        }
        if (total != 10 && total != 11 || groups > 3) {
            return false;
        }
        if (size == 2) {
            // Two digits are also a month, a day or the minutes of a time, so only the area codes of Japan and its neighbours.
            return total == 10 && (isBetween(digit(start, 1), 2, 4) || digit(start, 1) == 6)
                    && (isOne(apart) || (apart & ~(SPACE | HYPHEN | OTHER)) == 0) && (groups == 2 ? apart != DOT : lastSize == 4);
        }
        // Two groups with 5 digits in the last are the numbers of two things.
        return groups == 1 || lastSize == 4 || groups == 2 && lastSize > 5
                || groups == 3 && lastSize == 3 && (size == 5 || size == 4 && total == 10);
    }

    /**
     * Whether it is a Japanese or a Chinese number with its country's code, 81 or 86, and no plus sign: a mobile one in one
     * group, or any behind the group of its code. In one group a landline's digits look like those of many other things.
     */
    private boolean isWithCountryCode(int start, int end, int total) {
        int at = first[start];
        if (total < 11 || digits[at] != 8 || digits[at + 1] != 1 && digits[at + 1] != 6
                || start < end && (size(start) != 2 || size(end) < 4 || end - start > 4)) {
            return false;
        }
        boolean japan = digits[at + 1] == 1;
        // The 0 that a national number starts with may stand behind the code, in brackets or not.
        int number = at + (digits[at + 2] == 0 && start < end ? 3 : 2);
        int length = at + total - number;
        return japan && length == 10 && digits[number] >= 7 && digits[number + 1] == 0
                || !japan && length == 11 && digits[number] == 1 && digits[number + 1] >= 3
                || japan && length == 9 && size(end) == 4;
    }

    /**
     * Whether it is a number of another country after 00, the prefix of a call abroad. An American barcode may start like it
     * and has 13 digits, so 13 with nothing between them are only a Japanese landline's or one of North America.
     */
    private boolean isAbroad(int start, int end, int total) {
        if (total < 13 || total > (start < end ? 17 : 15) || digit(start, 0) != 0 || digits[first[start] + 1] != 0) {
            return false;
        }
        int code = first[start] + 2;
        return digits[code] > 0 && (start < end || total > 13 || digits[code] == 1 && isNorthAmericanFrom(code + 1)
                || digits[code] == 8 && digits[code + 1] == 1 && digits[code + 2] > 0);
    }

    /**
     * Whether it is one of North America: in groups of 3, 3 and 4, with the country's code 1 before them or not, or, with the
     * code, in one group.
     */
    private boolean isNorthAmerican(int start, int end, int total) {
        int code = total == 11 && digit(start, 0) == 1 ? 1 : 0;
        if (total != 10 + code) {
            return false;
        }
        int area = start + (code == 1 && size(start) == 1 ? 1 : 0);
        boolean grouped = end - area == 2 && size(area) == 3 && size(area + 1) == 3;
        return (grouped || code == 1 && start == end) && isNorthAmericanFrom(first[start] + code);
    }

    /**
     * Whether the 10 digits from here on are a number of North America. Its first two codes of 3 start with neither 0 nor 1
     * and do not end with 11, and an area code has no 9 in the middle. One that ends with 00 is of no person's telephone, but
     * the sizes and the prices of many things do.
     */
    private boolean isNorthAmericanFrom(int at) {
        return isCodeOf3(at) && digits[at + 1] != 9 && digits[at + 1] + digits[at + 2] > 0 && isCodeOf3(at + 3);
    }

    private boolean isCodeOf3(int at) {
        return digits[at] >= 2 && (digits[at + 1] != 1 || digits[at + 2] != 1);
    }

    /** Whether it is a phone in groups that are not the usual ones, on its own in the run. */
    private boolean isAnyPhone(int start, int end, int total, int apart) {
        int groups = end - start + 1;
        int size = size(start);
        if (groups == 1 || size == 1 || total < 10 || isDate(start) || !isAlone(start, end, apart)) {
            return false;
        }
        if (isAbroad(start, end, total)) {
            return size(end) >= 3;
        }
        if (total == 12) {
            // Set apart alike, three groups of 4 are a parcel's number.
            return groups == 3 && isNational(start) && isChineseOf12(start) && size(end) == 4 && before[start + 1] != before[end];
        }
        boolean alike = isOne(apart);
        if (isNational(start)) {
            return alike && (apart & ~(SPACE | HYPHEN | DOT)) == 0
                    && (total == 10 && (groups > 2 || size != 5 && !(size == 2 && apart == DOT)) || total == 11 && size > 2);
        }
        if (!isChineseMobile(start) || total != 11 || size < 3 || size(end) < 3) {
            return false;
        }
        // Two groups with a hyphen between are the two ends of a range.
        return groups == 2 ? apart == SPACE : groups == 3 && size(start + 1) >= 3
                && (alike && (apart & ~(SPACE | HYPHEN)) == 0 || before[start + 1] == SPACE && before[end] == HYPHEN);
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

    /** Whether a card is written in these groups: one, or, set apart alike, groups of 4 up to the last, or 4, 6 and the rest. */
    private boolean isUsualCard(int start, int end, int apart) {
        if (start == end) {
            return true;
        }
        if (!isOne(apart) || size(start) != 4) {
            return false;
        }
        if (end - start == 2 && size(start + 1) == 6) {
            return true;
        }
        for (int group = start + 1; group < end; group++) {
            if (size(group) != 4) {
                return false;
            }
        }
        return size(end) <= 4;
    }

    /**
     * Whether a card may be in these groups, on its own in the run: digit by digit, or in any that are not all of 3 digits or
     * fewer, as those of a list of sizes are.
     */
    private boolean isAnyCard(int start, int end, int total, int apart) {
        int largest = 0;
        for (int group = start; group <= end; group++) {
            largest = Math.max(largest, size(group));
        }
        return (apart & ~(SPACE | HYPHEN)) == 0 && isAlone(start, end, apart) && (largest > 3 || end - start + 1 == total);
    }

    /** Whether what stands beside these groups is not what stands between them. */
    private boolean isAlone(int start, int end, int apart) {
        return (start == 0 || (before[start] & apart) == 0) && (end + 1 == groups || (before[end + 1] & apart) == 0);
    }

    /**
     * Whether nothing but spaces sets another group of 3 or 4 digits apart from these, as in a list of sizes. The year of a
     * date is none.
     */
    private boolean isInAList(int start, int end) {
        return start > 0 && before[start] == SPACE && isBetween(size(start - 1), 3, 4) && !isDate(start - 3)
                || end + 1 < groups && before[end + 1] == SPACE && isBetween(size(end + 1), 3, 4) && !isDate(end + 1);
    }

    /** Whether a hyphen alone joins this group to one of 5 digits or more, as the parts of an order's number are joined. */
    private boolean isPartOfACode(int group) {
        return group > 0 && isJoined(group) && size(group - 1) >= 5
                || group + 1 < groups && isJoined(group + 1) && size(group + 1) >= 5;
    }

    private boolean isJoined(int group) {
        return before[group] == HYPHEN && from[first[group]] - to[first[group] - 1] == 1;
    }

    /**
     * Whether a number may start with this group. It may not
     * <ul>
     *   <li>with the fraction of a decimal number, such as the digits after the dot of 0.0123456789;
     *   <li>inside a date with its year, or with the two digits that end another date or a time, which would pass for an area
     *       code;
     *   <li>in the postal code behind a 〒;
     *   <li>with the end of a code of letters and digits, such as a parcel's 1Z12345E0205271688.
     * </ul>
     */
    private boolean canStart(int group) {
        boolean fraction = group > 0 && before[group] == DOT && size(group - 1) == 1 && digit(group - 1, 0) == 0
                && (group == 1 || before[group - 1] != DOT);
        return !fraction && !isDate(group - 1) && !isDate(group - 2) && !endsADateOrTime(group)
                && (group > 1 || !isPostalCode()) && (group > 0 || !endsACode());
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

    /**
     * Whether this group ends a date or a time, such as 12/05, 2026/12 or 14:05, whose colon ended the run before: two digits
     * joined to one or two more, or to a year. A hyphen behind them makes them the start of a number all the same.
     */
    private boolean endsADateOrTime(int group) {
        int sign = from[first[group]] - 1;
        if (size(group) != 2 || group + 1 < groups && (before[group + 1] & HYPHEN) != 0
                || sign < 1 || "/-.:".indexOf(RuleRedaction.halfWidth(text.charAt(sign))) < 0) {
            return false;
        }
        int digitsBefore = 0;
        while (digitsBefore < 3 && digitsBefore < sign && Character.isDigit(text.charAt(sign - 1 - digitsBefore))) {
            digitsBefore++;
        }
        return digitsBefore == 1 || digitsBefore == 2 || group > 0 && isYear(group - 1);
    }

    /** Whether the run starts with a Japanese postal code, which has its mark before it. */
    private boolean isPostalCode() {
        int at = from[0] - 1;
        if (at > 0 && RuleRedaction.isSpace(text.charAt(at))) {
            at--;
        }
        return groups > 1 && size(0) == 3 && size(1) == 4 && at >= 0 && text.charAt(at) == '〒';
    }

    /** Whether the run ends a code: digits before it, with nothing between but a few Latin letters. */
    private boolean endsACode() {
        int at = from[0] - 1;
        while (at >= 0 && from[0] - at <= MOST_LETTERS_IN_A_CODE && RuleRedaction.isLatin(text.charAt(at))) {
            at--;
        }
        return at >= 0 && at < from[0] - 1 && Character.isDigit(text.charAt(at));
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
