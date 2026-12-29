package aie.modules.knowledge.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToLongFunction;

/**
 * Cuts a text into the pieces that searches find (blueprint 11.1). A piece holds whole sentences or lines, up to 512
 * tokens of them, and starts with the last ones of the piece before, up to 128 tokens, so that what belongs together is
 * together in one of them. A sentence too long for a piece is cut anywhere.
 */
public final class Chunks {

    public static final int TOKENS = 512;
    public static final int OVERLAP = 128;

    /**
     * A sentence of more characters is cut before its tokens are counted, as hardly any so long fits in a piece. Counting
     * the whole of a long one, then each half, and so on, would take many times as long as counting it once.
     */
    private static final int COUNTED = 2_000;

    /** They end a sentence wherever they are. */
    private static final String FULL_STOPS = "。！？\n";
    /** They end one only before a space, as in 3.5 or example.jp they do not. */
    private static final String STOPS_BEFORE_A_SPACE = ".!?";

    private Chunks() {
    }

    /** The pieces in their order, without the spaces around them. A text of nothing but spaces has none. */
    public static List<String> of(String text, ToLongFunction<String> tokens) {
        List<Part> parts = parts(text, tokens);
        List<String> chunks = new ArrayList<>();
        int first = 0;
        while (first < parts.size()) {
            long held = parts.get(first).tokens();
            int next = first + 1;
            while (next < parts.size() && held + parts.get(next).tokens() <= TOKENS) {
                held += parts.get(next).tokens();
                next++;
            }
            String chunk = text.substring(parts.get(first).from(), parts.get(next - 1).to()).strip();
            if (!chunk.isEmpty()) {
                chunks.add(chunk);
            }
            first = next == parts.size() ? next : startOfNext(parts, first, next);
        }
        return chunks;
    }

    /**
     * About how many pieces a text has, without counting its tokens, which takes seconds for a long one. A token is some four
     * letters of English, and a little more than one character of Japanese or Chinese. For prose it is a quarter off at most.
     */
    public static int about(String text) {
        long wide = text.chars().filter(character -> character > 0x7F).count();
        long tokens = (wide * 85 + (text.length() - wide) * 25) / 100;
        return tokens <= TOKENS ? 1 : Math.toIntExact(Math.ceilDiv(tokens - OVERLAP, TOKENS - OVERLAP));
    }

    /**
     * Where the piece after the one from {@code first} to before {@code next} starts: as far back as the overlap goes and
     * the next part still fits, but always further on than the one before.
     */
    private static int startOfNext(List<Part> parts, int first, int next) {
        long repeated = 0;
        int start = next;
        while (start - 1 > first && repeated + parts.get(start - 1).tokens() <= OVERLAP
                && repeated + parts.get(start - 1).tokens() + parts.get(next).tokens() <= TOKENS) {
            start--;
            repeated += parts.get(start).tokens();
        }
        return start;
    }

    /** The whole text as sentences and lines, one after the other, none of more than a piece may hold. */
    private static List<Part> parts(String text, ToLongFunction<String> tokens) {
        List<Part> parts = new ArrayList<>();
        int from = 0;
        for (int at = 0; at < text.length(); at++) {
            if (at == text.length() - 1 || endsSentence(text, at)) {
                add(parts, text, from, at + 1, tokens);
                from = at + 1;
            }
        }
        return parts;
    }

    private static boolean endsSentence(String text, int at) {
        char here = text.charAt(at);
        return FULL_STOPS.indexOf(here) >= 0
                || STOPS_BEFORE_A_SPACE.indexOf(here) >= 0 && Character.isWhitespace(text.charAt(at + 1));
    }

    private static void add(List<Part> parts, String text, int from, int to, ToLongFunction<String> tokens) {
        long counted = to - from > COUNTED ? Long.MAX_VALUE : tokens.applyAsLong(text.substring(from, to));
        if (counted <= TOKENS || to - from <= 2) {
            parts.add(new Part(from, to, counted));
            return;
        }
        int middle = from + (to - from) / 2;
        if (Character.isLowSurrogate(text.charAt(middle))) {
            middle++;
        }
        add(parts, text, from, middle, tokens);
        add(parts, text, middle, to, tokens);
    }

    /** A part of the text, up to before {@code to}. */
    private record Part(int from, int to, long tokens) {
    }
}
