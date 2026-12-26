package aie.adapters.redactionrules;

/**
 * What makes digits the number of a payment card (point 117): an issuer gives out numbers that start like these and are as
 * long, and they pass the Luhn check. The check alone lets one number in ten through, so a barcode, an order's number or a
 * phone's IMEI would pass for a card's.
 */
final class Cards {

    /** The fewest digits of a card's number, and the most. Those of 13 are long gone, and barcodes have as many. */
    static final int FEWEST_DIGITS = 14;
    static final int MOST_DIGITS = 19;

    private Cards() {
    }

    /** Whether the digits from here to there are a card's number. */
    static boolean isNumber(byte[] digits, int from, int to) {
        return isIssued(digits, from, to - from) && passesLuhn(digits, from, to);
    }

    /** Whether an issuer gives out numbers of this length with these first digits. */
    private static boolean isIssued(byte[] digits, int from, int length) {
        if (length < FEWEST_DIGITS || length > MOST_DIGITS) {
            return false;
        }
        int two = 10 * digits[from] + digits[from + 1];
        int four = 100 * two + 10 * digits[from + 2] + digits[from + 3];
        // Visa from 4, Mastercard and Maestro from 5, UnionPay, Discover, RuPay and Maestro from 6.
        boolean large = two >= 40 && two <= 69;
        return switch (length) {
            // Diners Club, and American Express.
            case 14 -> two == 30 || two == 36 || two == 38 || two == 39;
            case 15 -> two == 34 || two == 37;
            // Also JCB, and Mir and Mastercard from 2.
            case 16 -> large || four >= 3528 && four <= 3589 || four >= 2200 && four <= 2720;
            // Orders have as many digits, but hardly from 6, as UnionPay's cards do.
            case 17, 18 -> digits[from] == 6;
            default -> large;
        };
    }

    /** Whether the check that every card's number passes holds for these digits. */
    private static boolean passesLuhn(byte[] digits, int from, int to) {
        int sum = 0;
        for (int i = to - 1, place = 0; i >= from; i--, place++) {
            int digit = place % 2 == 0 ? digits[i] : 2 * digits[i];
            sum += digit > 9 ? digit - 9 : digit;
        }
        return sum % 10 == 0;
    }
}
