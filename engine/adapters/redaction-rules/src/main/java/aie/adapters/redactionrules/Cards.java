package aie.adapters.redactionrules;

import static aie.adapters.redactionrules.Run.HYPHEN;
import static aie.adapters.redactionrules.Run.SPACE;
import static aie.adapters.redactionrules.Run.isOne;

import aie.ports.RedactionPort.Likelihood;

/**
 * What the numbers of payment cards look like (point 117): an issuer gives out numbers that start like these and are as long,
 * and they pass the Luhn check. The check alone lets one number in ten through, so a barcode, an order's number or a phone's
 * IMEI would pass for a card's. With both, one of the usual groups is likely a card's, and one in others possibly.
 */
final class Cards {

    /** The fewest digits of a card's number, and the most. Those of 13 are long gone, and barcodes have as many. */
    private static final int FEWEST_DIGITS = 14;
    static final int MOST_DIGITS = 19;

    private Cards() {
    }

    /**
     * How likely these groups are a card's number in the groups it is usually written in: one, or, set apart alike, groups of 4
     * up to the last, or 4, 6 and the rest, or digit by digit; null for none.
     */
    static Likelihood usual(Run run, int start, int end) {
        return isIssued(run, start, end) && (start == end || isOne(run.between(start, end)) && areUsualGroups(run, start, end))
                && passesLuhn(run, start, end) ? Likelihood.LIKELY : null;
    }

    private static boolean areUsualGroups(Run run, int start, int end) {
        boolean fours = run.size(end) <= 4;
        for (int group = start; group < end; group++) {
            fours &= run.size(group) == 4;
        }
        return fours || end - start == 2 && run.size(start) == 4 && run.size(start + 1) == 6 || run.isDigitByDigit(start, end);
    }

    /**
     * How likely these groups are a card's number, though it is not usually written in them: possibly, when they are something
     * of their own, unless all have 3 digits or fewer, as those of a list of sizes have; null for none.
     */
    static Likelihood unusual(Run run, int start, int end) {
        if (!isIssued(run, start, end) || (run.between(start, end) & ~(SPACE | HYPHEN)) != 0) {
            return null;
        }
        int largest = 0;
        for (int group = start; group <= end; group++) {
            largest = Math.max(largest, run.size(group));
        }
        return largest > 3 && run.isAlone(start, end) && passesLuhn(run, start, end) ? Likelihood.POSSIBLE : null;
    }

    /** Whether an issuer gives out numbers of this length with these first digits. */
    private static boolean isIssued(Run run, int start, int end) {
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

    /** Whether the check that every card's number passes holds for these digits. */
    private static boolean passesLuhn(Run run, int start, int end) {
        int length = run.total(start, end);
        int sum = 0;
        for (int place = 0; place < length; place++) {
            int digit = run.digit(start, length - 1 - place) * (1 + place % 2);
            sum += digit > 9 ? digit - 9 : digit;
        }
        return sum % 10 == 0;
    }
}
