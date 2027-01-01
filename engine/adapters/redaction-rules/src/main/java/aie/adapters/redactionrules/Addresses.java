package aie.adapters.redactionrules;

import aie.ports.RedactionPort.Kind;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The email addresses of a text: a local part, an at sign, and a domain of labels with dots between them, up to the letters,
 * two or more, that its last label starts with. Its letters, digits, dots and at sign may be half-width or full-width, its
 * local part may have letters with accents, and spaces may stand beside its at sign (point 117). Each at sign is looked at
 * once, with what stands before it and after it up to the next one, so every character is read twice at most.
 */
final class Addresses {

    /** How many spaces may stand on either side of an at sign. */
    private static final int MOST_SPACES = 2;
    /** What may stand inside a local part, between two of its characters: an input method's hyphens and apostrophes. */
    private static final String JOINING = "ー−‐‑–—―'’";
    /** The last labels of the domains that people here have their mail at, where a space leaves it open whether it is one. */
    private static final Set<String> USUAL_ENDS = Set.of("com net org edu jp cn tw hk kr".split(" "));

    private Addresses() {
    }

    /**
     * The text with each email address masked, noting the kind when there was one.
     *
     * @param stays whether an address is left as it is
     */
    static String masked(String text, Set<Kind> found, Predicate<String> stays) {
        StringBuilder masked = new StringBuilder();
        int copied = 0;
        for (int at = nextAt(text, 0); at >= 0; at = nextAt(text, at + 1)) {
            int localEnd = at;
            while (localEnd > copied && at - localEnd < MOST_SPACES && RuleRedaction.isSpace(text.charAt(localEnd - 1))) {
                localEnd--;
            }
            int start = localEnd;
            boolean local = false;
            while (start > copied && (isLocal(text.charAt(start - 1)) || RuleRedaction.isUnseen(text.charAt(start - 1))
                    || local && start - 1 > copied && JOINING.indexOf(RuleRedaction.halfWidth(text.charAt(start - 1))) >= 0
                            && isLocal(text.charAt(start - 2)))) {
                start--;
                local |= isLocal(text.charAt(start));
            }
            // What touches the address before it is the rest of that one's domain, and no address of its own.
            boolean apart = start == 0 || !isLocal(text.charAt(start - 1));
            int end = local && apart ? domainEnd(text, at + 1, localEnd < at) : -1;
            if (end > 0 && stays.test(text.substring(start, end))) {
                masked.append(text, copied, end);
                copied = end;
            } else if (end > 0) {
                found.add(Kind.EMAIL);
                masked.append(text, copied, start).append(RuleRedaction.placeholder(Kind.EMAIL));
                copied = end;
            }
        }
        return copied == 0 ? text : masked.append(text, copied, text.length()).toString();
    }

    private static int nextAt(String text, int from) {
        for (int i = from; i < text.length(); i++) {
            if (RuleRedaction.halfWidth(text.charAt(i)) == '@' || text.charAt(i) == '﹫') {
                return i;
            }
        }
        return -1;
    }

    /**
     * Where the domain that starts here ends: after the letters, two or more, that its last label starts with, its first
     * label aside, or -1. An at sign with a space before it and none behind it starts a name, as on Instagram, unless the
     * domain ends as those of mail do.
     */
    private static int domainEnd(String text, int from, boolean spaceBefore) {
        int start = from;
        while (start < text.length() && start - from < MOST_SPACES && RuleRedaction.isSpace(text.charAt(start))) {
            start++;
        }
        boolean name = spaceBefore && start == from;
        boolean spaced = spaceBefore || start > from;
        int end = -1;
        int label = start;
        int characters = 0;
        int letters = 0;
        int lettersEnd = -1;
        for (int i = start; ; i++) {
            char next = i < text.length() ? RuleRedaction.halfWidth(text.charAt(i)) : ' ';
            if (isLabel(next)) {
                if (letters == characters && isLetter(next)) {
                    letters++;
                    lettersEnd = i + 1;
                }
                characters++;
                continue;
            }
            if (RuleRedaction.isUnseen(next)) {
                continue;
            }
            // A keyboard may put a space behind the dot, as in "taro@example. com".
            if (characters == 0 && next == ' ' && end < 0 && !spaced && label > start && i == label && isUsualEnd(text, i + 1)) {
                continue;
            }
            if (label > start && letters >= 2) {
                end = lettersEnd;
            }
            // The full stop of Chinese and Japanese is typed for a dot, but behind a whole domain it ends the sentence.
            if (characters == 0 || next != '.' && (end > 0 || next != '。' && next != '｡')) {
                return name && end > 0 && !isUsualEnd(text, startOfLetters(text, end)) ? -1 : end;
            }
            label = i + 1;
            characters = 0;
            letters = 0;
        }
    }

    private static int startOfLetters(String text, int end) {
        int start = end;
        while (start > 0 && isLetter(RuleRedaction.halfWidth(text.charAt(start - 1)))) {
            start--;
        }
        return start;
    }

    /** Whether the letters that stand here are one of the usual last labels. */
    private static boolean isUsualEnd(String text, int from) {
        StringBuilder letters = new StringBuilder();
        for (int i = from; i < text.length() && letters.length() < 4 && isLetter(RuleRedaction.halfWidth(text.charAt(i))); i++) {
            letters.append(Character.toLowerCase(RuleRedaction.halfWidth(text.charAt(i))));
        }
        return USUAL_ENDS.contains(letters.toString());
    }

    private static boolean isLetter(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    /** A character of a domain's label. */
    private static boolean isLabel(char c) {
        return isLetter(c) || c >= '0' && c <= '9' || c == '-';
    }

    /** A character of an address's local part. */
    private static boolean isLocal(char written) {
        char c = RuleRedaction.halfWidth(written);
        return isLabel(c) || c == '.' || c == '_' || c == '%' || c == '+' || RuleRedaction.isLatin(c);
    }
}
