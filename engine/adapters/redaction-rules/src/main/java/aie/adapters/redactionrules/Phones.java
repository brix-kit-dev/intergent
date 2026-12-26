package aie.adapters.redactionrules;

import static aie.adapters.redactionrules.Run.COMMA;
import static aie.adapters.redactionrules.Run.DOT;
import static aie.adapters.redactionrules.Run.HYPHEN;
import static aie.adapters.redactionrules.Run.SLASH;
import static aie.adapters.redactionrules.Run.SPACE;
import static aie.adapters.redactionrules.Run.isBetween;
import static aie.adapters.redactionrules.Run.isOne;

import aie.ports.RedactionPort.Likelihood;

/**
 * What telephone numbers look like (point 117). Their digits alone tell little: many an order's number of 11 digits starts
 * like a mobile one. The groups they are written in tell more. So some groups of a run are
 * <ul>
 *   <li>likely a telephone number, when it has the digits of one in the groups they are usually written in, such as
 *       090-1234-5678, and is no part of something longer; or when it is a mobile number of Japan, since hardly anything else
 *       starts like one;
 *   <li>possibly one, when it has the digits of one with nothing between them, or in other groups.
 * </ul>
 * What stands before a number makes it more likely, or less: see {@link Numbers}.
 */
final class Phones {

    /** The fewest digits of a number that looks like a telephone's by itself. */
    private static final int FEWEST_DIGITS = 10;
    /** The most, with the 00 of a call abroad and the country's code: in the usual groups or in one, and in any others. */
    private static final int MOST_DIGITS_IN_USUAL_GROUPS = 15;
    private static final int MOST_DIGITS = 17;
    /** The most groups of one that is not written digit by digit, such as 00 33 6 12 34 56 78. */
    private static final int MOST_GROUPS = 7;

    private Phones() {
    }

    /** How likely these groups are a telephone number, when they are one group or those it is usually written in; null for none. */
    static Likelihood usual(Run run, int start, int end) {
        int total = run.total(start, end);
        if (total < FEWEST_DIGITS || total > MOST_DIGITS_IN_USUAL_GROUPS) {
            return null;
        }
        if (start == end) {
            return inOneGroup(run, start, total);
        }
        if (run.isDigitByDigit(start, end)) {
            return digitByDigit(run, start, end, total);
        }
        int shape = run.shape(start, end);
        boolean american = isNorthAmerican(run, start, total) && (shape == 0x334 || shape == 0x1334);
        boolean abroad = isWithCountryCode(run, start, end, total);
        boolean usual = american || abroad || isNational(run, start) && isUsualNational(run, start, shape)
                || isChineseMobile(run, start, total) && (shape == 0x344 || shape == 0x38 || shape == 0x74);
        if (!usual || areApart(run, start, end, american) || run.areThings(start, end)) {
            return null;
        }
        boolean one = areGroupsOfOne(run, start, end, shape);
        boolean alone = run.isAlone(start, end);
        boolean tens = run.areTens(start, end);
        if (tens && !alone || !one && run.goesWithTheNext(end)) {
            return null;
        }
        boolean whole = alone || abroad || isJapaneseMobile(run, start, total) || run.hasBracket(start, end);
        return one && whole && !tens ? Likelihood.LIKELY : Likelihood.POSSIBLE;
    }

    /**
     * Whether what stands between these groups is between several things: a comma or a slash between two; the dot of a decimal
     * number, such as 139.76712480; and for an American number, whose digits are also those of sizes and prices, anything but
     * spaces, hyphens and dots.
     */
    private static boolean areApart(Run run, int start, int end, boolean american) {
        int between = run.between(start, end);
        boolean two = end - start == 1;
        return american && (between & ~(SPACE | HYPHEN | DOT)) != 0
                || two && ((between & (COMMA | SLASH)) != 0 || between == DOT && !isNational(run, start));
    }

    /** With nothing between its digits, only a mobile number of Japan looks like nothing else. */
    private static Likelihood inOneGroup(Run run, int group, int total) {
        boolean code = run.isPartOfACode(group);
        if (isJapaneseMobile(run, group, total)) {
            return code ? Likelihood.POSSIBLE : Likelihood.LIKELY;
        }
        boolean phone = isNational(run, group) && total <= 12 || isChineseMobile(run, group, total) || isNorthAmerican(run, group, total)
                || isWithCountryCode(run, group, group, total) || isBehind00(run, group, total);
        return phone && !code ? Likelihood.POSSIBLE : null;
    }

    private static Likelihood digitByDigit(Run run, int start, int end, int total) {
        if ((run.between(start, end) & ~(SPACE | HYPHEN)) != 0 || run.areThings(start, end)) {
            return null;
        }
        if (isJapaneseMobile(run, start, total) || isChineseMobile(run, start, total)) {
            return Likelihood.LIKELY;
        }
        return isNational(run, start) && total <= 11 ? Likelihood.POSSIBLE : null;
    }

    /** Whether a national number that starts like this one is usually written in groups of these sizes. */
    private static boolean isUsualNational(Run run, int start, int shape) {
        return switch (shape) {
            // Two digits are also a month or a day, so only the area codes of Japan and its neighbours.
            case 0x244, 0x28 -> isBetween(run.digit(start, 1), 2, 4) || run.digit(start, 1) == 6;
            case 0x334, 0x424, 0x46, 0x433, 0x514 -> true;
            case 0x344, 0x38, 0x74, 0x434, 0x47, 0x533, 0x56 -> true;
            default -> false;
        };
    }

    /**
     * Whether these groups are set apart as those of one number are: all alike; or its area code by a space and the rest by
     * hyphens, or any way behind one of 2 digits. Behind one of 3, a hyphen and then a space is a Japanese postal code with
     * another number behind it. And where the hyphens go on, they join a longer number, with something else before it.
     */
    private static boolean areGroupsOfOne(Run run, int start, int end, int shape) {
        int between = run.between(start, end);
        boolean area = between == (SPACE | HYPHEN);
        for (int group = start + 2; group <= end; group++) {
            area &= (run.before(group) & HYPHEN) != 0;
        }
        return isOne(between) || (area || shape == 0x244) && !run.goesWithTheNext(end);
    }

    /**
     * How likely these groups are a telephone number, though it is not usually written in them: possibly, when they are
     * something of their own, set apart alike, and not several things; null for none. Those of 3 and 7 are as well a bank's
     * branch and an account there, and those of 4 and 8 a parcel's number.
     */
    static Likelihood unusual(Run run, int start, int end) {
        int total = run.total(start, end);
        if (start == end || end - start >= MOST_GROUPS || total < FEWEST_DIGITS || total > MOST_DIGITS || !run.isAlone(start, end)
                || run.isDate(start) || run.areThings(start, end)) {
            return null;
        }
        int between = run.between(start, end);
        int shape = run.shape(start, end);
        boolean separate = (between & ~(SPACE | HYPHEN | DOT)) == 0;
        boolean phone = isBehind00(run, start, total) && (run.size(end) > 2 || isOne(between))
                || separate && shape == 0x444 && isNational(run, start)
                || separate && isOne(between) && (isNationalInAnyGroups(run, start, end, total) || isChineseInAnyGroups(run, start, end, total)
                        || isNorthAmerican(run, start, total) && (shape == 0x37 || shape == 0x137));
        return phone ? Likelihood.POSSIBLE : null;
    }

    /** Two groups of 5 digits are the numbers of two things, and 2 digits before a dot are the start of a decimal number. */
    private static boolean isNationalInAnyGroups(Run run, int start, int end, int total) {
        int size = run.size(start);
        boolean two = end - start == 1 && (size == 5 && total == 10 || size == 2 && run.before(end) == DOT);
        return isNational(run, start) && total <= 12 && size > (total == 10 ? 1 : 2) && !two;
    }

    /** Two groups with a hyphen between them are the two ends of a range. */
    private static boolean isChineseInAnyGroups(Run run, int start, int end, int total) {
        return isChineseMobile(run, start, total) && run.size(start) > 2 && run.size(end) > 2
                && (end - start == 1 ? run.before(end) == SPACE : end - start == 2 && run.size(start + 1) > 2);
    }

    /** Whether it starts as a national number does: with 0 and the first digit of an area code. */
    private static boolean isNational(Run run, int start) {
        return run.digit(start, 0) == 0 && run.digit(start, 1) > 0;
    }

    /** Whether it is a mobile number of Japan, or one for the internet there: 050 to 090, and 8 digits. */
    private static boolean isJapaneseMobile(Run run, int start, int total) {
        return total == 11 && run.digit(start, 0) == 0 && run.digit(start, 1) >= 5 && run.digit(start, 2) == 0;
    }

    /** Whether it is a mobile number of China: 11 digits from 13 to 19. */
    static boolean isChineseMobile(Run run, int start, int total) {
        return total == 11 && run.digit(start, 0) == 1 && run.digit(start, 1) >= 3;
    }

    /**
     * Whether it is a number of North America, with the country's code 1 before it or not. Its first two codes of 3 start with
     * neither 0 nor 1 and do not end with 11, and an area code has no 9 in the middle. One that ends with 00 is of no person's
     * telephone, but the sizes and the prices of many things do.
     */
    private static boolean isNorthAmerican(Run run, int start, int total) {
        int area = total == 11 && run.digit(start, 0) == 1 ? 1 : 0;
        return total == 10 + area && isCodeOf3(run, start, area) && run.digit(start, area + 1) != 9
                && run.digit(start, area + 1) + run.digit(start, area + 2) > 0 && isCodeOf3(run, start, area + 3);
    }

    private static boolean isCodeOf3(Run run, int start, int place) {
        return run.digit(start, place) >= 2 && (run.digit(start, place + 1) != 1 || run.digit(start, place + 2) != 1);
    }

    /**
     * Whether it has the code of Japan, South Korea, China, Taiwan or Hong Kong before it and no plus sign, with 00 before the
     * code or without, in one group or in the first of several: a mobile number, or, in several groups, a landline of Japan.
     */
    private static boolean isWithCountryCode(Run run, int start, int end, int total) {
        int from = run.digit(start, 0) == 0 && run.digit(start, 1) == 0 ? 2 : 0;
        int code = 10 * run.digit(start, from) + run.digit(start, from + 1);
        int length = from + (code == 85 || code == 88 ? 3 : 2);
        if (start < end && (run.size(start) != length || run.size(end) < 3 || end - start > 4)) {
            return false;
        }
        // The 0 that a national number starts with may stand behind the code, in brackets or not.
        int number = start < end && run.digit(start, length) == 0 ? length + 1 : length;
        int digits = total - number;
        int one = run.digit(start, number);
        int two = run.digit(start, number + 1);
        return switch (code) {
            case 81 -> digits == 10 && one >= 7 && two == 0 || start < end && digits == 9 && run.size(end) == 4;
            case 82 -> digits == 10 && one == 1 && two == 0;
            case 85 -> digits == 8 && one >= 5 && run.digit(start, length - 1) == 2;
            case 86 -> digits == 11 && one == 1 && two >= 3;
            case 88 -> digits == 9 && one == 9 && run.digit(start, length - 1) == 6;
            default -> false;
        };
    }

    /** Whether it is a number of any other country after 00, the prefix of a call abroad. */
    private static boolean isBehind00(Run run, int start, int total) {
        return total >= 13 && run.size(start) > 1 && run.digit(start, 0) == 0 && run.digit(start, 1) == 0 && run.digit(start, 2) > 0;
    }
}
