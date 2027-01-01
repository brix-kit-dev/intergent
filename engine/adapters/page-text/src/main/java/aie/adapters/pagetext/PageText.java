package aie.adapters.pagetext;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeFilter;

/**
 * The text of a web page as its readers see it (point 150), so that a host pushes its pages as they are. What the layout says
 * stays, in the signs that Markdown has for it: headings, lists, and tables, of which each row is a line, with a line of
 * dashes below the header.
 *
 * <p>What a reader does not see is left out, such as scripts, comments and what is hidden, and so is what is no part of what
 * the page says: menus, buttons, and how a word is read. Of a page that marks its main part, only that counts. An address
 * behind a link is left out as well, and a picture says what its {@code alt} says.
 *
 * <p>It goes through the page once or twice, and asks for nothing that would look at the same part again and again, as anyone
 * who may push can send a page of a hundred thousand elements, one inside the other.
 */
public final class PageText {

    private static final Set<String> NOT_READ = Set.of("script", "style", "noscript", "template", "svg", "math", "canvas", "iframe",
            "object", "audio", "video", "nav", "button", "select", "textarea", "rt", "rp");
    private static final Pattern HIDDEN = Pattern.compile("(?i)(display\\s*:\\s*none|visibility\\s*:\\s*hidden)");
    /** What takes more than a line, so that its row cannot be one. */
    private static final String LONG = "table, ul, ol, dl, pre, h1, h2, h3, h4, h5, h6";

    /** A page of 1 MiB can take a hundred times as much memory while it is read, so only so many are read at once. */
    private static final Semaphore READING = new Semaphore(2, true);

    private PageText() {
    }

    /** Empty when the page says nothing, as one that a script fills in the browser. Any text is a page, however broken. */
    public static String of(String html) {
        READING.acquireUninterruptibly();
        try {
            Element page = Jsoup.parse(html).body();
            Element[] main = new Element[1];
            page.filter((node, depth) -> {
                if (!isRead(node)) {
                    return NodeFilter.FilterResult.SKIP_ENTIRELY;
                }
                if (node instanceof Element element && (element.normalName().equals("main") || element.attr("role").equals("main"))) {
                    main[0] = element;
                    return NodeFilter.FilterResult.STOP;
                }
                return NodeFilter.FilterResult.CONTINUE;
            });
            String text = main[0] == null ? "" : textOf(main[0]);
            return text.isEmpty() ? textOf(page) : text;
        } finally {
            READING.release();
        }
    }

    private static String textOf(Element part) {
        Writer writer = new Writer();
        part.filter(writer);
        // Half a pair of characters, which a page can name by its number, is a question mark from here on.
        return new String(writer.text.toString().strip().getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    private static boolean isRead(Node node) {
        return !(node instanceof Element element) || !NOT_READ.contains(element.normalName()) && !element.hasAttr("hidden")
                && !element.attr("aria-hidden").equals("true") && !HIDDEN.matcher(element.attr("style")).find();
    }

    /** Writes the text of what it visits. */
    private static final class Writer implements NodeFilter {

        private final StringBuilder text = new StringBuilder();
        /** For each list around the place where it is, the number of its last item, or -1 where the items have none. */
        private final Deque<int[]> lists = new ArrayDeque<>();
        /** How long the text was once the mark of the last item was written, so that what the item holds follows on its line. */
        private int marked = -1;
        /** The row that is written as one line, or null. */
        private Element row;
        /** Where that line starts, and its last cell, how many cells it has so far, and whether one of them says anything. */
        private int rowStart;
        private int cellStart;
        private int cells;
        private boolean filled;
        /** Whether no row of the table has ended yet. */
        private boolean firstRow;
        private int preformatted;

        @Override
        public FilterResult head(Node node, int depth) {
            if (!isRead(node)) {
                return FilterResult.SKIP_ENTIRELY;
            }
            if (node instanceof TextNode words) {
                if (preformatted > 0) {
                    text.append(words.getWholeText());
                } else {
                    word(words.text());
                }
            } else if (node instanceof Element element) {
                begin(element);
            }
            return FilterResult.CONTINUE;
        }

        private void begin(Element element) {
            switch (element.normalName()) {
                case "br" -> lines(1);
                case "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    open(2);
                    text.append("#".repeat(element.normalName().charAt(1) - '0')).append(' ');
                }
                case "p" -> open(2);
                case "table" -> {
                    open(2);
                    firstRow = true;
                }
                case "ul", "ol" -> {
                    open(lists.isEmpty() ? 2 : 1);
                    lists.push(new int[] {element.normalName().equals("ol") ? 0 : -1});
                }
                case "li" -> {
                    if (text.length() != marked) {
                        lines(1);
                        text.append("  ".repeat(Math.clamp(lists.size() - 1, 0, 4)));
                    }
                    int[] last = lists.peek();
                    text.append(last == null || last[0] < 0 ? "- " : ++last[0] + ". ");
                    marked = text.length();
                }
                case "tr" -> {
                    open(1);
                    if (row == null && element.selectFirst(LONG) == null) {
                        row = element;
                        rowStart = text.length();
                        cellStart = rowStart;
                        cells = 0;
                        filled = false;
                    }
                }
                case "td", "th" -> {
                    if (row == null) {
                        open(1);
                    } else if (cells++ > 0) {
                        cell();
                    }
                }
                case "pre" -> {
                    open(2);
                    preformatted++;
                }
                case "img" -> word(" " + element.attr("alt") + " ");
                default -> {
                    if (element.isBlock()) {
                        open(1);
                    }
                }
            }
        }

        @Override
        public FilterResult tail(Node node, int depth) {
            if (node instanceof Element element) {
                end(element);
            }
            return FilterResult.CONTINUE;
        }

        private void end(Element element) {
            switch (element.normalName()) {
                case "h1", "h2", "h3", "h4", "h5", "h6", "p", "table" -> lines(2);
                case "ul", "ol" -> {
                    lists.pop();
                    lines(lists.isEmpty() ? 2 : 1);
                }
                case "tr" -> {
                    if (row == element) {
                        endRow();
                    }
                    firstRow = false;
                    lines(1);
                }
                case "pre" -> {
                    preformatted--;
                    lines(2);
                }
                default -> {
                    if (element.isBlock()) {
                        lines(1);
                    }
                }
            }
        }

        /** Between two cells. A row whose first one is empty starts with a sign more, so that the others stay in their columns. */
        private void cell() {
            endCell();
            if (filled || cells > 2) {
                trim();
                text.append(" | ");
            } else {
                text.setLength(rowStart);
                text.append("| | ");
            }
            cellStart = text.length();
        }

        private void endCell() {
            filled = filled || text.length() > cellStart && !text.substring(cellStart).isBlank();
        }

        /** A row of empty cells says nothing. */
        private void endRow() {
            endCell();
            if (!filled) {
                text.setLength(rowStart);
            } else if (firstRow && cells > 1 && isHeader(row)) {
                trim();
                text.append('\n').append("--- | ".repeat(cells - 1)).append("---");
            }
            row = null;
        }

        private static boolean isHeader(Element row) {
            return row.parent() != null && row.parent().normalName().equals("thead")
                    || row.children().stream().allMatch(cell -> cell.normalName().equals("th"));
        }

        /** Adds words that follow what is there, with one space at most between them. */
        private void word(String words) {
            boolean spaced = text.isEmpty() || Character.isWhitespace(text.charAt(text.length() - 1));
            text.append(spaced ? words.stripLeading() : words);
        }

        /** Begins on a new line, unless this is the first thing that an item of a list holds. */
        private void open(int ends) {
            if (text.length() != marked) {
                lines(ends);
            }
        }

        /** Ends the line, with so many line ends in all, and a space in place of them within a row that is one line. */
        private void lines(int ends) {
            trim();
            if (text.isEmpty()) {
                return;
            }
            if (row != null) {
                text.append(text.charAt(text.length() - 1) == '\n' ? "" : " ");
                return;
            }
            int there = 0;
            while (there < ends && there < text.length() && text.charAt(text.length() - 1 - there) == '\n') {
                there++;
            }
            text.repeat('\n', ends - there);
        }

        /** Takes the spaces away that end the text. */
        private void trim() {
            int end = text.length();
            while (end > 0 && text.charAt(end - 1) == ' ') {
                end--;
            }
            text.setLength(end);
        }
    }
}
