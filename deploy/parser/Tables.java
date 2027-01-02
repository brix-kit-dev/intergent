import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.xml.sax.Attributes;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.AttributesImpl;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Takes what a library reads in a workbook or in slides, and writes of it the headings, paragraphs and tables alone, in plain
 * words. Comments, the addresses behind links, and what pictures are called stay out.
 *
 * <p>No such file says which row is a table's header, without which the rows below mean little. So it is the first row with
 * more than one cell, together with rows of words that fill its gaps, as a header of two rows has them. After an empty row, one
 * of words alone is the header of another table. A header too long to be said again above each piece of the text that searches
 * find is not written. Each cell says its column's name instead.
 */
class Tables extends DefaultHandler {

    /** A number, an amount, a date or a time: what a header does not consist of. */
    private static final Pattern FIGURE = Pattern.compile("(?=.*\\p{Nd})[\\p{Nd}\\p{Sc}\\p{Punct}\\s年月日時分秒円％〜～]+");

    /** How long a header may be, in characters, with what stands between the cells. A piece says no longer one again. */
    private static final int LONGEST_HEADER = 128;
    private static final int BETWEEN_CELLS = 4;

    private final ContentHandler page;
    /** A heading that is written once there is something below it. */
    private String heading;
    private List<String> header;
    /** Whether the header is not written yet, as the next row may be a part of it. */
    private boolean waits;
    private boolean open;
    private boolean afterGap;

    /** What is read now: the words of a heading, a paragraph or a cell, or null. */
    private StringBuilder words;
    private List<String> cells;
    private boolean inTable;
    private BitSet rowsAfterGap;
    private int rowsRead;

    Tables(ContentHandler page) {
        this.page = page;
    }

    /** Which rows of the table that begins stand below one that the library does not tell of, counted from 0. */
    BitSet rowsAfterGap() throws SAXException {
        return new BitSet();
    }

    final void heading(String text) throws SAXException {
        close();
        header = null;
        heading = text;
    }

    void paragraph(String text) throws SAXException {
        if (!text.isBlank()) {
            close();
            element("p", text);
        }
    }

    final void row(List<String> row) throws SAXException {
        int last = row.size();
        while (last > 0 && row.get(last - 1).isBlank()) {
            last--;
        }
        List<String> said = row.subList(0, last).stream().map(String::strip).toList();
        long filled = said.stream().filter(cell -> !cell.isEmpty()).count();
        if (filled == 0) {
            afterGap = true;
            return;
        }
        if (filled == 1 && (header == null || afterGap)) {
            paragraph(said.getLast());
            return;
        }
        boolean ofWords = said.stream().noneMatch(cell -> FIGURE.matcher(cell).matches());
        if (header == null || afterGap && ofWords) {
            close();
            header = said;
            waits = true;
        } else if (waits && ofWords && fillsAGap(said)) {
            header = both(header, said);
        } else {
            begin();
            write("td", said);
        }
        afterGap = false;
    }

    private boolean fillsAGap(List<String> row) {
        return IntStream.range(0, Math.min(header.size(), row.size())).anyMatch(i -> header.get(i).isEmpty() && !row.get(i).isEmpty());
    }

    private static List<String> both(List<String> above, List<String> below) {
        return IntStream.range(0, Math.max(above.size(), below.size()))
                .mapToObj(i -> ((i < above.size() ? above.get(i) : "") + " " + (i < below.size() ? below.get(i) : "")).strip()).toList();
    }

    private boolean isWide() {
        return header.stream().mapToInt(cell -> cell.length() + BETWEEN_CELLS).sum() > LONGEST_HEADER;
    }

    /** A table that goes on below a paragraph has its header again. */
    private void begin() throws SAXException {
        if (!open) {
            tag("table");
            open = true;
            waits = false;
            if (!isWide()) {
                write("th", header);
            }
        }
    }

    private void write(String kind, List<String> row) throws SAXException {
        boolean named = isWide();
        start("tr");
        for (int i = 0; i < row.size(); i++) {
            String name = named && i < header.size() ? header.get(i) : "";
            if (!named || !row.get(i).isEmpty()) {
                element(kind, name.isEmpty() ? row.get(i) : name + ": " + row.get(i));
            }
        }
        page.endElement("", "tr", "tr");
    }

    /** A header with nothing below it is a row as any other. */
    final void close() throws SAXException {
        if (waits) {
            begin();
        }
        if (open) {
            page.endElement("", "table", "table");
            open = false;
        }
    }

    private void tag(String name) throws SAXException {
        if (heading != null) {
            String first = heading;
            heading = null;
            element("h1", first);
        }
        start(name);
    }

    private void element(String name, String text) throws SAXException {
        tag(name);
        page.characters(text.toCharArray(), 0, text.length());
        page.endElement("", name, name);
    }

    private void start(String name) throws SAXException {
        page.startElement("", name, name, new AttributesImpl());
    }

    @Override
    public void startDocument() throws SAXException {
        page.startDocument();
        start("html");
        start("body");
    }

    @Override
    public void endDocument() throws SAXException {
        close();
        page.endElement("", "body", "body");
        page.endElement("", "html", "html");
        page.endDocument();
    }

    @Override
    public void startElement(String uri, String name, String qName, Attributes attributes) throws SAXException {
        switch (name) {
            case "table" -> {
                inTable = true;
                afterGap = true;
                rowsAfterGap = rowsAfterGap();
                rowsRead = 0;
            }
            case "tr" -> {
                cells = new ArrayList<>();
                afterGap |= rowsAfterGap.get(rowsRead++);
            }
            case "h1", "p" -> {
                if (!inTable) {
                    words = "slide-comment".equals(attributes.getValue("class")) ? null : new StringBuilder();
                }
            }
            case "td" -> words = new StringBuilder();
            case "br" -> {
                if (inTable && words != null) { // What follows in a cell is a comment on it.
                    cells.add(words.toString());
                    words = null;
                }
            }
            default -> {
                // Nothing that says how a table is made.
            }
        }
    }

    @Override
    public void characters(char[] text, int from, int length) {
        if (words != null) {
            words.append(text, from, length);
        }
    }

    @Override
    public void endElement(String uri, String name, String qName) throws SAXException {
        switch (name) {
            case "table" -> inTable = false;
            case "tr" -> row(cells);
            case "td" -> {
                if (words != null) {
                    cells.add(words.toString());
                    words = null;
                }
            }
            case "h1" -> heading(said());
            case "p" -> {
                if (!inTable && words != null) {
                    paragraph(said());
                }
            }
            default -> {
                // As above.
            }
        }
    }

    private String said() {
        String said = words.toString().strip();
        words = null;
        return said;
    }
}
