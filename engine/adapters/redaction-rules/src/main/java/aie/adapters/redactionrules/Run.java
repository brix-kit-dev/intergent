package aie.adapters.redactionrules;

import java.util.Arrays;

/**
 * Digits of a text with nothing between them but separators, such as spaces and hyphens (point 117). Digits with nothing at
 * all between them are a group. A run is one number, or several things side by side, such as a card's number and its expiry
 * date. So a number is looked for in the groups of a run, and is always made of whole ones, since a few digits inside a longer
 * group are a part of another number. The same object takes one run of a text after the other.
 */
final class Run {

    /** What may stand between two groups, one bit for each family, so that several are known by their sum. */
    static final int SPACE = 1;
    static final int HYPHEN = 2;
    static final int DOT = 4;
    static final int OTHER = 8;

    /** The value of each digit, and where in the text it starts and ends. */
    private byte[] digits = new byte[64];
    private int[] from = new int[64];
    private int[] to = new int[64];
    private int count;
    /** The first digit of each group, with one more behind the last group, and what stands before each. */
    private int[] first = new int[65];
    private int[] before = new int[65];
    private int groups;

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

    /** What stands between these groups. */
    int between(int start, int end) {
        int between = 0;
        for (int group = start + 1; group <= end; group++) {
            between |= before[group];
        }
        return between;
    }

    /**
     * Whether these groups are something of their own: what stands beside them is not what stands between them, or the group
     * there is a part of something else, as the last one of a date is in 2026-12-25 4111 11 1111 111111.
     */
    boolean isAlone(int start, int end) {
        int between = between(start, end);
        return (start == 0 || (before[start] & between) == 0 || start > 1 && (before[start - 1] & before[start]) == 0)
                && (end + 1 == groups || (before[end + 1] & between) == 0 || end + 2 < groups && (before[end + 2] & before[end + 1]) == 0);
    }

    /** Whether each of these groups is one digit, and those beside them are not. */
    boolean isDigitByDigit(int start, int end) {
        return total(start, end) == end - start + 1 && (start == 0 || size(start - 1) > 1) && (end + 1 == groups || size(end + 1) > 1);
    }
}
