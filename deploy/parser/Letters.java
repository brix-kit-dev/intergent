/** Puts letters together as a page has them. Chinese and Japanese put no space between words. */
final class Letters {

    private Letters() {
    }

    /** Whether a letter is of a writing without spaces. */
    static boolean isUnspaced(char c) {
        return switch (Character.UnicodeBlock.of(c)) {
            case Character.UnicodeBlock b when b == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION
                    || b == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
                    || b == Character.UnicodeBlock.KATAKANA -> true; // Its long sign and its dot are of no writing by themselves.
            case null, default -> switch (Character.UnicodeScript.of(c)) {
                case HAN, HIRAGANA, KATAKANA -> true;
                default -> false;
            };
        };
    }

    /** Adds a line, or a word of one, to those before it. */
    static void add(StringBuilder before, String more) {
        if (!before.isEmpty() && !(isUnspaced(before.charAt(before.length() - 1)) && isUnspaced(more.charAt(0)))) {
            before.append(' ');
        }
        before.append(more);
    }
}
