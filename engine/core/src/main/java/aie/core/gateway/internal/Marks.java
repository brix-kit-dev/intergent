package aie.core.gateway.internal;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Takes the marks out of one call's answer with which the model says what document a sentence rests on, such as {@code [doc1]}
 * (point 152), and keeps which documents they name. They go before the output check reads the answer, so that nothing passes it
 * in two halves with a mark between them. The answer comes in pieces, and what may be the start of a mark waits for the next.
 * The spaces before a mark go with it when they come in one piece with its start, as models write them. Spaces alone do not
 * wait, or the end of each sentence would, which the output check lets out once a space follows it. An answer that reaches its
 * longest within a mark ends before it: nobody is shown half of one.
 */
final class Marks {

    /** What each document is called, with its number after it, as the model is shown it and asked to write it. */
    static final String NAME = "doc";
    private static final String NUMBER = "\\h{0,3}+[0-9０-９]{1,3}+\\h{0,3}+";
    private static final String OPENING = "[［【";
    /**
     * One document or up to ten in brackets of any width. It gives back nothing that it has read, and what may still be a mark is
     * short, so that no text takes long to read.
     */
    private static final Pattern MARK = Pattern.compile(
            "[\\[［【]\\h{0,3}+" + NAME + "(" + NUMBER + "(?:[,、，;]\\h{0,3}+(?:" + NAME + ")?+" + NUMBER + "){0,9}+)[\\]］】]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DIGITS = Pattern.compile("[0-9０-９]+");

    /** How many documents the model was shown. A mark that names another names nothing. */
    private final int documents;
    private final StringBuilder held = new StringBuilder();
    private final Set<Integer> cited = new LinkedHashSet<>();

    Marks(int documents) {
        this.documents = documents;
    }

    /**
     * A text that the model is shown and did not write, such as a document's or the customer's, with round brackets in place of
     * those of each mark, so that the model does not take it over as one of its own.
     */
    static String without(String text) {
        return MARK.matcher(text).replaceAll(mark -> "(" + mark.group().substring(1, mark.group().length() - 1) + ")");
    }

    /** What the next piece adds to the answer. */
    String piece(String piece) {
        held.append(piece);
        StringBuilder clean = new StringBuilder();
        int from = withoutMarks(clean);
        int begun = begun(from);
        int end = begun == held.length() ? begun : beforeSpaces(from, begun);
        clean.append(held, from, end);
        held.delete(0, end);
        return clean.toString();
    }

    /** What was held of the answer, once it has ended: a bracket alone is text, and more than that is the start of a mark. */
    String end() {
        int begun = begun(0);
        String left = begun == held.length() || beforeSpaces(begun + 1, held.length()) == begun + 1 ? held.toString() : "";
        held.setLength(0);
        return left;
    }

    /** The place of each document that the answer so far names, from 0, in the order in which it names them. */
    List<Integer> cited() {
        return List.copyOf(cited);
    }

    /** Adds what stands before and between the marks held, without the spaces before each, and says where the last one ends. */
    private int withoutMarks(StringBuilder clean) {
        int from = 0;
        for (Matcher mark = MARK.matcher(held); mark.find(); from = mark.end()) {
            clean.append(held, from, beforeSpaces(from, mark.start()));
            for (Matcher digits = DIGITS.matcher(mark.group(1)); digits.find(); ) {
                int number = Integer.parseInt(digits.group());
                if (number >= 1 && number <= documents) {
                    cited.add(number - 1);
                }
            }
        }
        return from;
    }

    /** Where the last thing held starts that may become a mark, or the end when nothing may. No mark holds an opening bracket. */
    private int begun(int from) {
        for (int at = held.length() - 1; at >= from; at--) {
            if (OPENING.indexOf(held.charAt(at)) >= 0) {
                Matcher mark = MARK.matcher(held.substring(at));
                return !mark.lookingAt() && mark.hitEnd() ? at : held.length();
            }
        }
        return held.length();
    }

    /** Where the spaces start that stand before a place. */
    private int beforeSpaces(int from, int place) {
        int at = place;
        while (at > from && space(held.charAt(at - 1))) {
            at--;
        }
        return at;
    }

    /** A space on a line, of any width. */
    private static boolean space(char c) {
        return c == '\t' || Character.getType(c) == Character.SPACE_SEPARATOR;
    }
}
