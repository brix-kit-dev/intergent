package aie.adapters.redactionrules;

/**
 * The words that say that the number behind them is a telephone's, in the languages the engine's visitors write (point 117).
 * Some numbers look like any other: an American one of 10 digits with nothing between them like an order's, a Chinese
 * landline of 12 like a parcel's. Only such a word tells them apart.
 */
final class TelephoneWords {

    private static final String[] WORDS = {"tel", "telephone", "phone", "cellphone", "cell", "mobile", "fax", "call", "text",
        "contact", "電話", "携帯", "連絡先", "电话", "手机", "手機", "联系方式"};
    /** What may stand between such a word and its number, besides a few spaces and signs. */
    private static final String[] BETWEEN = {"number", "no", "is", "at", "on", "me", "us", "番号", "号码", "號碼", "の", "は", "が", "に",
        "是", "为", "為"};
    /** How many of those may stand in a row, as in "phone number is" or 携帯の番号は. */
    private static final int MOST_BETWEEN = 3;
    /** The signs that may, and how many of them and of spaces in a row. */
    private static final String SIGNS = ":.,#=()[]+-、・「」『』【】";
    private static final int MOST_SIGNS = 4;

    private TelephoneWords() {
    }

    /** Whether such a word stands before this place in the text. It looks at a few characters only, however long the text is. */
    static boolean standBefore(String text, int place) {
        int end = place;
        for (int between = 0; between <= MOST_BETWEEN; between++) {
            for (int signs = 0; signs < MOST_SIGNS && end > 0 && isSign(text.charAt(end - 1)); signs++) {
                end--;
            }
            if (lengthOfOneBefore(text, end, WORDS) > 0) {
                return true;
            }
            int length = lengthOfOneBefore(text, end, BETWEEN);
            if (length == 0) {
                return false;
            }
            end -= length;
        }
        return false;
    }

    /** The length of the word of these that ends here, or 0. A Latin one starts where no other letter stands before it. */
    private static int lengthOfOneBefore(String text, int end, String[] words) {
        for (String word : words) {
            int start = end - word.length();
            if (start >= 0 && isAt(text, start, word)
                    && (start == 0 || !RuleRedaction.isLatin(word.charAt(0)) || !RuleRedaction.isLatin(text.charAt(start - 1)))) {
                return word.length();
            }
        }
        return 0;
    }

    private static boolean isAt(String text, int start, String word) {
        for (int i = 0; i < word.length(); i++) {
            if (Character.toLowerCase(RuleRedaction.halfWidth(text.charAt(start + i))) != word.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSign(char c) {
        return RuleRedaction.isSpace(c) || RuleRedaction.isUnseen(c) || SIGNS.indexOf(RuleRedaction.halfWidth(c)) >= 0;
    }
}
