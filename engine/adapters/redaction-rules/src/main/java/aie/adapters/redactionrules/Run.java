package aie.adapters.redactionrules;

import java.util.Arrays;

/**
 * Digits of a text with nothing between them but separators, such as spaces and hyphens (point 117). Digits with nothing at
 * all between them are a group. A run is one number, or several things side by side, such as a date, a number and how many
 * people come. So a number is looked for in the groups of a run, and is always made of whole ones, since a few digits inside a
 * longer group are a part of another number. The same object takes one run of a text after the other.
 */
final class Run {

    /** What may stand between two groups, one bit for each family, so that several are known by their sum. */
    static final int SPACE = 1;
    static final int HYPHEN = 2;
    static final int DOT = 4;
    static final int SLASH = 8;
    static final int COMMA = 16;
    static final int OTHER = 32;
    /** A bracket goes with any other: an area code has one and the groups after it something else. */
    static final int BRACKET = 64;

    private final String text;
    /** The value of each digit, and where in the text it starts and ends. */
    private byte[] digits = new byte[64];
    private int[] from = new int[64];
    private int[] to = new int[64];
    private int count;
    /** The first digit of each group, with one more behind the last group, and what stands before each. */
    private int[] first = new int[65];
    private int[] before = new int[65];
    private int groups;

    Run(String text) {
        this.text = text;
    }

    void clear() {
        count = 0;
        groups = 0;
    }

    /**
     * Adds a digit.
     *
     * @param separators what stands between it and the digit before it: 0 for nothing at all
     */
    void add(int digit, int start, int end, int separators) {
        if (count == digits.length) {
            digits = Arrays.copyOf(digits, 2 * count);
            from = Arrays.copyOf(from, 2 * count);
            to = Arrays.copyOf(to, 2 * count);
        }
        if (count == 0 || separators != 0) {
            if (groups + 2 > first.length) {
                first = Arrays.copyOf(first, 2 * first.length);
                before = Arrays.copyOf(before, 2 * before.length);
            }
            first[groups] = count;
            before[groups++] = separators;
        }
        digits[count] = (byte) digit;
        from[count] = start;
        to[count++] = end;
        first[groups] = count;
    }

    int count() {
        return count;
    }

    int groups() {
        return groups;
    }

    /** How many digits the group has. */
    int size(int group) {
        return first[group + 1] - first[group];
    }

    /** How many digits these groups have together. */
    int total(int start, int end) {
        return first[end + 1] - first[start];
    }

    /** One digit of the number that starts with this group, counted from 0. */
    int digit(int group, int place) {
        return digits[first[group] + place];
    }

    /** Where in the text the group starts. */
    int from(int group) {
        return from[first[group]];
    }

    /** Where in the text the group ends. */
    int to(int group) {
        return to[first[group + 1] - 1];
    }

    /** What stands between the group and the one before it. */
    int before(int group) {
        return before[group];
    }

    /** What stands between these groups, brackets aside. */
    int between(int start, int end) {
        int between = 0;
        for (int group = start + 1; group <= end; group++) {
            between |= before[group];
        }
        return between & ~BRACKET;
    }

    /** Whether a bracket stands between these groups, as behind an area code. */
    boolean hasBracket(int start, int end) {
        for (int group = start + 1; group <= end; group++) {
            if ((before[group] & BRACKET) != 0) {
                return true;
            }
        }
        return false;
    }

    /** Whether what stands between them is of one family at most. */
    static boolean isOne(int separators) {
        return Integer.bitCount(separators) <= 1;
    }

    /** How many digits each of these groups has, as the digits of a hexadecimal number: 0x344 for groups of 3, 4 and 4. */
    int shape(int start, int end) {
        int shape = 0;
        for (int group = start; group <= end; group++) {
            shape = 16 * shape + size(group);
        }
        return shape;
    }

    /**
     * Whether these groups are something of their own: what stands beside them is not what stands between them, or the group
     * there is a part of something else, as the last one of a date is in 2026-12-25 03 1234 5678.
     */
    boolean isAlone(int start, int end) {
        int between = between(start, end);
        return (start == 0 || (before[start] & between) == 0 || start > 1 && (before[start - 1] & before[start]) == 0)
                && (end + 1 == groups || (before[end + 1] & between) == 0 || end + 2 < groups && (before[end + 2] & before[end + 1]) == 0);
    }

    /**
     * Whether this group goes with what stands behind it more than with what stands before it: a date starts with it, or the
     * next one is as long and set apart in the same way, as in 130 4901-2345-6789.
     */
    boolean goesWithTheNext(int group) {
        return isDate(group) && before[group + 1] != before[group]
                || group + 1 < groups && before[group + 1] == before[group] && size(group + 1) == size(group);
    }

    /** Whether each of these groups is one digit, and those beside them are not. */
    boolean isDigitByDigit(int start, int end) {
        return total(start, end) == end - start + 1 && (start == 0 || size(start - 1) > 1) && (end + 1 == groups || size(end + 1) > 1);
    }

    /**
     * Whether these groups are several things and no number: hours of a day; or sizes and prices, which are hundreds, or powers
     * of two, or as far from each other as the ones before. Such things start with 0, or have hyphens or dots between them, only
     * when they have two digits each.
     */
    boolean areThings(int start, int end) {
        if (areHours(start, end)) {
            return true;
        }
        if (!mayBeThings(start, end)) {
            return false;
        }
        boolean several = end - start > 1;
        long step = value(start + 1) - value(start);
        boolean even = several && step > 0;
        boolean powers = several;
        for (int group = start; group <= end; group++) {
            even &= group == start || value(group) - value(group - 1) == step;
            powers &= Long.bitCount(value(group)) == 1;
        }
        return even || powers || areMultiples(100, start, end);
    }

    /** Whether these groups are hours: 1400-1600 with a day and a space before them, or with something else behind them or nothing. */
    private boolean areHours(int start, int end) {
        int first = size(start) == 2 && end - start == 2 && before[end - 1] == SPACE ? start + 1 : start;
        return first < end && isTime(first) && isTime(first + 1) && value(first) < value(first + 1)
                && (first + 1 == end || before[first + 2] != before[first + 1]);
    }

    /** Whether each of these groups is a multiple of ten, as sizes and prices often are, and those of one number seldom. */
    boolean areTens(int start, int end) {
        return mayBeThings(start, end) && areMultiples(10, start, end);
    }

    private boolean mayBeThings(int start, int end) {
        return start < end && !hasBracket(start, end)
                && (size(start) == 2 && size(end) == 2 || digit(start, 0) > 0 && (between(start, end) & (HYPHEN | DOT)) == 0);
    }

    private boolean areMultiples(int of, int start, int end) {
        for (int group = start; group <= end; group++) {
            if (value(group) == 0 || value(group) % of != 0) {
                return false;
            }
        }
        return true;
    }

    /** The number that the digits of a group make. */
    private long value(int group) {
        long value = 0;
        for (int place = 0; place < size(group); place++) {
            value = 10 * value + digit(group, place);
        }
        return value;
    }

    /**
     * Whether a number may start with this group. It may not
     * <ul>
     *   <li>with the fraction of a decimal number, such as the digits after the dot of 0.0123456789;
     *   <li>inside a date with its year, or with the two digits that end another date or a time, which would pass for an area
     *       code;
     *   <li>in the postal code behind a 〒.
     * </ul>
     */
    boolean canStart(int group) {
        boolean fraction = group > 0 && before[group] == DOT && size(group - 1) == 1 && digit(group - 1, 0) == 0;
        return !fraction && !isDate(group - 1) && !isDate(group - 2) && !endsADateOrTime(group) && (group > 1 || !isPostalCode());
    }

    /** Whether a date starts with this group: a year, a month and a day, or a day and a month either way, and a year. */
    boolean isDate(int group) {
        return group >= 0 && group + 2 < groups && before[group + 1] == before[group + 2] && before[group + 1] != BRACKET
                && (isYear(group) && isDayOrMonth(group + 1) && isDayOrMonth(group + 2)
                        || isDayOrMonth(group) && isDayOrMonth(group + 1) && isYear(group + 2));
    }

    /** Whether this group is a date of this century with nothing between its year, its month and its day. */
    boolean isDateInOne(int group) {
        return size(group) == 8 && two(group, 0) == 20 && isBetween(two(group, 4), 1, 12) && isBetween(two(group, 6), 1, 31);
    }

    /** Whether this group is a time of the day with nothing between its hour and its minutes, such as 1400: full hours, or fives. */
    private boolean isTime(int group) {
        return size(group) == 4 && two(group, 0) <= 24 && two(group, 2) < 60 && digit(group, 3) % 5 == 0;
    }

    private boolean isYear(int group) {
        return size(group) == 4 && isBetween(two(group, 0), 19, 20);
    }

    private boolean isDayOrMonth(int group) {
        return size(group) == 1 && digit(group, 0) > 0 || size(group) == 2 && isBetween(two(group, 0), 1, 31);
    }

    /** The number that two digits of a group make. */
    private int two(int group, int place) {
        return 10 * digit(group, place) + digit(group, place + 1);
    }

    /**
     * Whether this group ends a date or a time, such as 12/05, 2026/12 or 14:05, whose colon ended the run before: two digits
     * joined to one or two more, or to a year. A hyphen behind them makes them the start of a number all the same, and so does
     * a letter right before the one digit in front of a colon, which numbers several telephones: 電話1:03 1234 5678.
     */
    private boolean endsADateOrTime(int group) {
        int sign = from(group) - 1;
        if (size(group) != 2 || group + 1 < groups && (before[group + 1] & HYPHEN) != 0
                || sign < 1 || "/-.:".indexOf(RuleRedaction.halfWidth(text.charAt(sign))) < 0) {
            return false;
        }
        int digitsBefore = 0;
        while (digitsBefore < 3 && digitsBefore < sign && Character.isDigit(text.charAt(sign - 1 - digitsBefore))) {
            digitsBefore++;
        }
        boolean label = sign > 1 && RuleRedaction.halfWidth(text.charAt(sign)) == ':' && Character.isLetter(text.charAt(sign - 2));
        return !label && (digitsBefore == 1 || digitsBefore == 2) || group > 0 && isYear(group - 1);
    }

    /** Whether the run starts with a Japanese postal code, which has its mark before it. */
    private boolean isPostalCode() {
        int at = from(0) - 1;
        if (at > 0 && RuleRedaction.isSpace(text.charAt(at))) {
            at--;
        }
        return groups > 1 && size(0) == 3 && size(1) == 4 && at >= 0 && text.charAt(at) == '〒';
    }

    /**
     * Whether a hyphen alone joins this group to a longer or a shorter one of 5 digits or more, as the parts of an order's
     * number are joined. Two as long as each other are two numbers.
     */
    boolean isPartOfACode(int group) {
        return isJoined(group) && size(group - 1) >= 5 && size(group - 1) != size(group)
                || isJoined(group + 1) && size(group + 1) >= 5 && size(group + 1) != size(group);
    }

    /** Whether a hyphen and nothing else stands between this group and the one before it. */
    private boolean isJoined(int group) {
        return group > 0 && group < groups && before[group] == HYPHEN && from(group) - to(group - 1) == 1;
    }

    static boolean isBetween(int value, int least, int most) {
        return value >= least && value <= most;
    }
}
