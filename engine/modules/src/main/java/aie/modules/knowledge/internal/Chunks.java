package aie.modules.knowledge.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.ToLongFunction;

/**
 * Cuts a text into the pieces that searches find (blueprint 11.1). A piece holds whole sentences or lines, up to 512
 * tokens of them, and starts with the last ones of the piece before, up to 128 tokens, so that what belongs together is
 * together in one of them. A sentence too long for a piece is cut anywhere.
 *
 * <p>Headings and tables are known by the signs that Markdown has for them (point 167). By themselves, neither a sentence nor
 * a number says what it is about. So a piece that starts below a heading says it first, with those above it, and one that
 * starts within a table the table's header. A row stays whole. A piece never ends with a heading, and what is below one
 * starts with nothing from above it.
 */
public final class Chunks {

    public static final int TOKENS = 512;
    public static final int OVERLAP = 128;
    /** How many tokens of a piece may be said again from above it: the header of its table and headings. */
    private static final int REPEATED = 128;

    /**
     * A sentence of more characters is cut before its tokens are counted, as hardly any so long fits in a piece. Counting
     * the whole of a long one, then each half, and so on, would take many times as long as counting it once.
     */
    private static final int COUNTED = 2_000;

    /** They end a sentence wherever they are. */
    private static final String FULL_STOPS = "。！？\n";
    /** They end one only before a space, as in 3.5 or example.jp they do not. */
    private static final String STOPS_BEFORE_A_SPACE = ".!?";
    /** The level of a table's header, below that of every heading. */
    private static final int TABLE = 7;

    private Chunks() {
    }

    /** As below, of any number. */
    public static List<String> of(String text, ToLongFunction<String> tokens) {
        return of(text, tokens, Integer.MAX_VALUE).orElseThrow();
    }

    /**
     * The pieces in their order, without the spaces around them. A text of nothing but spaces has none.
     *
     * @return empty when the text has more tokens than so many pieces hold. It is read no further then, as it may be long
     */
    public static Optional<List<String>> of(String text, ToLongFunction<String> tokens, int most) {
        Reader reader = new Reader(text, tokens, (long) most * TOKENS);
        List<Part> parts = reader.parts();
        if (reader.isFull()) {
            return Optional.empty();
        }
        List<String> chunks = new ArrayList<>();
        int first = 0;
        while (first < parts.size()) {
            long held = repeated(parts.get(first)) + parts.get(first).tokens();
            int next = first + 1;
            while (next < parts.size() && held + parts.get(next).tokens() <= TOKENS) {
                held += parts.get(next).tokens();
                next++;
            }
            next = next == parts.size() ? next : withoutLastHeadings(parts, first, next);
            String chunk = text.substring(parts.get(first).from(), parts.get(next - 1).to()).strip();
            int start = next == parts.size() ? next : startOfNext(parts, first, next);
            boolean saidAgain = start < parts.size() && parts.get(next - 1).opens() && saysAgain(parts.get(start), chunk);
            if (!chunk.isEmpty() && !saidAgain) {
                chunks.add(above(parts.get(first)) + chunk);
            }
            first = start;
        }
        return Optional.of(chunks);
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

    /** Where a piece ends that would end with headings: before them, unless it is nothing else. */
    private static int withoutLastHeadings(List<Part> parts, int first, int next) {
        int end = next;
        while (end > first && parts.get(end - 1).opens()) {
            end--;
        }
        return end == first ? next : end;
    }

    /**
     * Where the piece after the one from {@code first} to before {@code next} starts: as far back as the overlap goes and
     * the next part still fits, but always further on than the one before, and below the last heading.
     */
    private static int startOfNext(List<Part> parts, int first, int next) {
        long overlap = 0;
        int start = next;
        while (!parts.get(start).opens() && start - 1 > first && !parts.get(start - 1).opens()) {
            Part before = parts.get(start - 1);
            if (overlap + before.tokens() > OVERLAP
                    || repeated(before) + overlap + before.tokens() + parts.get(next).tokens() > TOKENS) {
                break;
            }
            start--;
            overlap += before.tokens();
        }
        return start;
    }

    /** What a piece that starts with this part says before it: the nearest of what is above the part, as far as there is room. */
    private static String above(Part part) {
        StringBuilder lines = new StringBuilder();
        long room = room(part);
        for (Above one = part.above(); one != null && one.tokens() <= room; one = one.parent()) {
            lines.insert(0, one.text() + "\n");
            room -= one.tokens();
        }
        return lines.toString();
    }

    /** Whether a piece that starts with this part says again all of these headings. */
    private static boolean saysAgain(Part part, String headings) {
        return above(part).endsWith(headings.replaceAll("\\n\\s*\\n", "\n") + "\n");
    }

    /** How many tokens that has. */
    private static long repeated(Part part) {
        long room = room(part);
        long left = room;
        for (Above one = part.above(); one != null && one.tokens() <= left; one = one.parent()) {
            left -= one.tokens();
        }
        return room - left;
    }

    private static long room(Part part) {
        return Math.clamp(TOKENS - part.tokens(), 0, REPEATED);
    }

    /**
     * A part of the text, up to before {@code to}.
     *
     * @param opens whether it is a heading or the header of a table, which belongs to what follows
     * @param above what it is below, or null
     */
    private record Part(int from, int to, long tokens, boolean opens, Above above) {
    }

    /**
     * A heading or the header of a table, as the text has it.
     *
     * @param level how many signs a heading has, so that the fewer it has, the more is below it
     * @param parent the next above it, or null
     */
    private record Above(int level, String text, long tokens, Above parent) {
    }

    /** Takes a text apart: into headings, headers and rows of tables, and sentences and lines of anything else. */
    private static final class Reader {

        private final String text;
        private final ToLongFunction<String> tokens;
        private final List<Part> parts = new ArrayList<>();
        private Above above;
        /** How many tokens the parts may still have. */
        private long left;

        private Reader(String text, ToLongFunction<String> tokens, long most) {
            this.text = text;
            this.tokens = tokens;
            this.left = most;
        }

        private boolean isFull() {
            return left < 0;
        }

        /** The whole text as parts, one after the other, none of more than a piece may hold, or its start when they get too many. */
        private List<Part> parts() {
            boolean listing = false;
            boolean table = false;
            int to;
            for (int from = 0; from < text.length() && !isFull(); from = to) {
                to = endOfLine(from);
                String line = text.substring(from, to);
                if (line.isBlank()) {
                    table = leaveTable();
                    blank(from, to, line);
                    continue;
                }
                if (isFence(line)) {
                    listing = !listing;
                }
                int level = listing || line.length() > COUNTED ? 0 : level(line);
                long counted = level == 0 ? 0 : tokens.applyAsLong(line);
                if (level > 0) {
                    leave(level);
                    table = false;
                }
                if (level > 0 && counted <= REPEATED) {
                    put(new Part(from, to, counted, true, above));
                    above = new Above(level, line.strip(), counted, above);
                } else if (!listing && !table && line.indexOf('|') >= 0 && isRule(to, endOfLine(to))) {
                    to = endOfLine(to);
                    table = true;
                    header(from, to, line);
                } else if (table && line.indexOf('|') >= 0) {
                    add(from, to);
                } else {
                    sentences(from, to);
                }
            }
            return parts;
        }

        /** It ends with an empty line, as in Markdown. */
        private boolean leaveTable() {
            leave(TABLE);
            return false;
        }

        /** What is of this level or below it is over. */
        private void leave(int level) {
            while (above != null && above.level() >= level) {
                above = above.parent();
            }
        }

        /** Spaces belong to what is before them, and say nothing of their own. */
        private void blank(int from, int to, String line) {
            Part last = parts.isEmpty() ? null : parts.getLast();
            if (last == null || to - last.from() > COUNTED) {
                add(from, to);
                return;
            }
            long both = last.tokens() + tokens.applyAsLong(line);
            if (both > TOKENS) {
                add(from, to);
            } else {
                parts.set(parts.size() - 1, new Part(last.from(), to, both, last.opens(), last.above()));
            }
        }

        private void put(Part part) {
            parts.add(part);
            left -= part.tokens();
        }

        private void header(int from, int to, String line) {
            String both = text.substring(from, to);
            long counted = both.length() > COUNTED ? Long.MAX_VALUE : tokens.applyAsLong(both);
            if (counted > REPEATED || line.codePoints().noneMatch(Character::isLetterOrDigit)) {
                add(from, to);
                return;
            }
            put(new Part(from, to, counted, true, above));
            above = new Above(TABLE, both.strip(), counted, above);
        }

        private int endOfLine(int from) {
            int end = text.indexOf('\n', from);
            return end < 0 ? text.length() : end + 1;
        }

        /** How many signs the heading has that the line is, or 0. */
        private static int level(String line) {
            int at = indent(line);
            int signs = 0;
            while (at + signs < line.length() && line.charAt(at + signs) == '#') {
                signs++;
            }
            int after = at + signs;
            return signs >= 1 && signs < TABLE && after < line.length() && Character.isWhitespace(line.charAt(after))
                    && !line.substring(after).isBlank() ? signs : 0;
        }

        /** Whether it begins or ends a listing, in which a # is no heading. */
        private static boolean isFence(String line) {
            int at = indent(line);
            return line.startsWith("```", at) || line.startsWith("~~~", at);
        }

        private static int indent(String line) {
            int at = 0;
            while (at < 3 && at < line.length() && line.charAt(at) == ' ') {
                at++;
            }
            return at;
        }

        /** Whether the line from here to there is the one below a table's header, such as {@code |---|:-:|}. */
        private boolean isRule(int from, int to) {
            boolean dash = false;
            boolean bar = false;
            for (int at = from; at < to; at++) {
                char here = text.charAt(at);
                dash |= here == '-';
                bar |= here == '|';
                if (here != '-' && here != '|' && here != ':' && !Character.isWhitespace(here)) {
                    return false;
                }
            }
            return dash && bar;
        }

        private void sentences(int from, int to) {
            int start = from;
            for (int at = from; at < to && !isFull(); at++) {
                if (at == to - 1 || endsSentence(at)) {
                    add(start, at + 1);
                    start = at + 1;
                }
            }
        }

        private boolean endsSentence(int at) {
            char here = text.charAt(at);
            return FULL_STOPS.indexOf(here) >= 0
                    || STOPS_BEFORE_A_SPACE.indexOf(here) >= 0 && Character.isWhitespace(text.charAt(at + 1));
        }

        private void add(int from, int to) {
            long counted = to - from > COUNTED ? Long.MAX_VALUE : tokens.applyAsLong(text.substring(from, to));
            if (counted <= TOKENS || to - from <= 2) {
                put(new Part(from, to, counted, false, above));
                return;
            }
            int middle = from + (to - from) / 2;
            if (Character.isLowSurrogate(text.charAt(middle))) {
                middle++;
            }
            add(from, middle);
            if (!isFull()) {
                add(middle, to);
            }
        }
    }
}
