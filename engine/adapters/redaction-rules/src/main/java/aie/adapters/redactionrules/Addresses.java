package aie.adapters.redactionrules;

import aie.ports.RedactionPort.Kind;
import java.util.Set;

/**
 * The email addresses of a text: a local part, an at sign, and a domain of labels with dots between them, up to its last
 * label made of two letters or more. Its letters, digits, dots and at sign may be half-width or full-width, its local part
 * may have letters with accents, and spaces may stand beside its at sign (point 117). Each at sign is looked at once, with
 * what stands before it and after it up to the next one, so every character is read twice at most.
 */
final class Addresses {

    /** How many spaces may stand on either side of an at sign. */
    private static final int MOST_SPACES = 2;

    private Addresses() {
    }

    /** The text with each email address masked, noting the kind when there was one. */
    static String masked(String text, Set<Kind> found) {
        StringBuilder masked = new StringBuilder();
        int copied = 0;
        for (int at = nextAt(text, 0); at >= 0; at = nextAt(text, at + 1)) {
            int localEnd = at;
            while (localEnd > copied && at - localEnd < MOST_SPACES && RuleRedaction.isSpace(text.charAt(localEnd - 1))) {
                localEnd--;
            }
            int start = localEnd;
            boolean local = false;
            while (start > copied && (isLocal(text.charAt(start - 1)) || RuleRedaction.isUnseen(text.charAt(start - 1)))) {
                start--;
                local |= isLocal(text.charAt(start));
            }
            // What touches the address before it is the rest of that one's domain, and no address of its own.
            boolean apart = start == 0 || !isLocal(text.charAt(start - 1));
            int end = local && apart ? domainEnd(text, at + 1) : -1;
            if (end > 0) {
                found.add(Kind.EMAIL);
                masked.append(text, copied, start).append(RuleRedaction.placeholder(Kind.EMAIL));
                copied = end;
            }
        }
        return copied == 0 ? text : masked.append(text, copied, text.length()).toString();
    }

    private static int nextAt(String text, int from) {
        for (int i = from; i < text.length(); i++) {
            if (halfWidth(text.charAt(i)) == '@' || text.charAt(i) == '﹫') {
                return i;
            }
        }
        return -1;
    }

    /** Where the domain that starts here ends: after its last label of two letters or more, its first label aside, or -1. */
    private static int domainEnd(String text, int from) {
        int start = from;
        while (start < text.length() && start - from < MOST_SPACES && RuleRedaction.isSpace(text.charAt(start))) {
            start++;
        }
        int end = -1;
        int label = start;
        int characters = 0;
        boolean letters = true;
        for (int i = start; ; i++) {
            char next = i < text.length() ? halfWidth(text.charAt(i)) : ' ';
            if (isLabel(next)) {
                characters++;
                letters &= isLetter(next);
                continue;
            }
            if (characters > 0 && RuleRedaction.isUnseen(next)) {
                continue;
            }
            if (characters == 0) {
                return end;
            }
            if (label > start && letters && characters >= 2) {
                end = i;
            }
            // The full stop of Chinese and Japanese is typed for a dot, but behind a whole domain it ends the sentence.
            if (next != '.' && (end > 0 || next != '。' && next != '｡')) {
                return end;
            }
            label = i + 1;
            characters = 0;
            letters = true;
        }
    }

    /** A full-width character of ASCII as its half-width one, and any other as it is. */
    private static char halfWidth(char c) {
        return c >= '！' && c <= '～' ? (char) (c - '！' + '!') : c;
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
        char c = halfWidth(written);
        return isLabel(c) || c == '.' || c == '_' || c == '%' || c == '+'
                || c >= 0x80 && Character.isLetter(c) && Character.UnicodeScript.of(c) == Character.UnicodeScript.LATIN;
    }
}
