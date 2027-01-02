import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.microsoft.ooxml.XSSFExcelExtractorDecorator;
import org.apache.tika.utils.XMLReaderUtils;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.Attributes;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** Reads workbooks of Excel since 2007, and files of values with something between them (CSV). */
final class Sheets {

    private static final String STYLES = "application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml";
    private static final String FULL_DATE = "yyyy年m月d日";
    private static final String YEAR_AND_MONTH = "yyyy年m月";
    private static final String DAY = "m月d日";
    /**
     * Formats that a file names by their numbers alone. 14 and 22 look as the computer's own country has it, and the library
     * takes America's. The others are Japan's (ECMA-376, 18.8.30), and the library shows a count of days for them.
     */
    private static final Map<Integer, String> BY_NUMBER = Map.ofEntries(Map.entry(14, "yyyy/m/d"), Map.entry(22, "yyyy/m/d h:mm"),
            Map.entry(27, FULL_DATE), Map.entry(28, FULL_DATE), Map.entry(29, FULL_DATE), Map.entry(30, "yyyy/m/d"), Map.entry(31, FULL_DATE),
            Map.entry(32, "h時mm分"), Map.entry(33, "h時mm分ss秒"), Map.entry(34, YEAR_AND_MONTH), Map.entry(35, DAY),
            Map.entry(36, FULL_DATE), Map.entry(50, FULL_DATE), Map.entry(51, FULL_DATE), Map.entry(52, YEAR_AND_MONTH), Map.entry(53, DAY),
            Map.entry(54, FULL_DATE), Map.entry(55, YEAR_AND_MONTH), Map.entry(56, DAY), Map.entry(57, FULL_DATE), Map.entry(58, FULL_DATE));
    /** What is between the letters of a format: words, a character by itself, and a country, a colour or a condition. */
    private static final Pattern BETWEEN = Pattern.compile("\"([^\"]*)\"|\\\\(.)|\\[(?:\\$|[<>=]|[A-Za-z]{3})[^]]*]");
    private static final Pattern DATE = Pattern.compile("(?i)(?=.*[ymdhsgea])[^0#?]*");
    /** Those of a date in Japanese, in which aaa is the name of the day. */
    private static final Pattern JAPANESE = Pattern.compile("(?i).*(?:\\[\\$-(?:411|ja-jp)|a{3}).*");

    private Sheets() {
    }

    static Metadata workbook(Path file, ContentHandler page, ParseContext context) throws Exception {
        Metadata metadata = new Metadata();
        try (OPCPackage book = OPCPackage.open(file.toFile(), PackageAccess.READ_WRITE)) {
            try {
                boolean japanese = withFormatsThatAreKnown(book);
                Sheet sheet = new Sheet(context, book, japanese ? Locale.JAPAN : Locale.ENGLISH);
                sheet.getXHTML(new Tables(page) {
                    @Override
                    BitSet rowsAfterGap() throws SAXException {
                        return sheet.rowsAfterGap();
                    }
                }, metadata, context);
            } finally {
                book.revert(); // Nobody wants the file as it is now.
            }
        }
        return metadata;
    }

    /** The sheet that the library reads at the time. It does not tell of the rows that the file leaves out as they are empty. */
    private static final class Sheet extends XSSFExcelExtractorDecorator {

        private final ParseContext context;

        Sheet(ParseContext context, OPCPackage book, Locale locale) {
            super(context, book, locale);
            this.context = context;
        }

        BitSet rowsAfterGap() throws SAXException {
            BitSet rows = new BitSet();
            try (InputStream in = sheetParts.getLast().getInputStream()) {
                XMLReaderUtils.parseSAX(in, new DefaultHandler() {
                    private int count;
                    private int last;

                    @Override
                    public void startElement(String uri, String name, String qName, Attributes attributes) {
                        if (name.equals("row")) {
                            String said = attributes.getValue("r");
                            int number = said == null ? last + 1 : Integer.parseInt(said);
                            rows.set(count++, number > last + 1);
                            last = number;
                        }
                    }
                }, context);
            } catch (IOException | TikaException e) {
                throw new SAXException(e);
            }
            return rows;
        }
    }

    /** Says the formats of the book's dates in a way that the library knows. Returns whether some are Japan's. */
    private static boolean withFormatsThatAreKnown(OPCPackage book) throws Exception {
        boolean japanese = false;
        for (PackagePart styles : book.getPartsByContentType(STYLES)) {
            byte[] before;
            try (InputStream in = styles.getInputStream()) {
                before = in.readAllBytes();
            }
            Map<Integer, String> codes = new TreeMap<>(BY_NUMBER);
            Element root = XMLReaderUtils.buildDOM(new ByteArrayInputStream(before), new ParseContext()).getDocumentElement();
            NodeList formats = root.getElementsByTagNameNS("*", "numFmt");
            for (int i = 0; i < formats.getLength(); i++) {
                Element format = (Element) formats.item(i);
                String code = format.getAttribute("formatCode");
                japanese |= JAPANESE.matcher(code).matches();
                codes.put(Integer.valueOf(format.getAttribute("numFmtId")), known(code));
            }
            Element all = root.getOwnerDocument().createElementNS(root.getNamespaceURI(), "numFmts");
            codes.forEach((number, code) -> {
                Element format = root.getOwnerDocument().createElementNS(root.getNamespaceURI(), "numFmt");
                format.setAttribute("numFmtId", number.toString());
                format.setAttribute("formatCode", code);
                all.appendChild(format);
            });
            root.appendChild(all); // The last one counts.
            book.removePart(styles.getPartName());
            try (OutputStream out = book.createPart(styles.getPartName(), STYLES).getOutputStream()) {
                TransformerFactory.newInstance().newTransformer().transform(new DOMSource(root), new StreamResult(out));
            }
        }
        return japanese;
    }

    /**
     * The format of a date in the letters that the library knows, without words that are no part of a date, as it takes one with
     * others for no date. The year of an era becomes that of the calendar. Any other format stays as it is.
     */
    private static String known(String code) {
        if (code.contains("[$-F800]")) { // A long date as the computer's own country has it.
            return "yyyy/m/d";
        }
        String first = code.split(";", 2)[0];
        String letters = BETWEEN.matcher(first).replaceAll("");
        if (letters.contains("General") || !DATE.matcher(letters).matches()) {
            return code;
        }
        return BETWEEN.matcher(first).replaceAll(found -> Objects.requireNonNullElse(found.group(1), Objects.requireNonNullElse(found.group(2), ""))
                        .replace("曜日", "").replaceAll("[^年月日時分秒/:.,-]", " "))
                .replaceAll("[()（）]", " ").replaceAll("(?i)g+", "").replaceAll("(?i)e+", "yyyy").replaceAll("(?i)aaaa", "dddd").replaceAll("(?i)aaa", "ddd").strip();
    }

    /** What is between the values is told by the first line: a tab if it has one, else the semicolon or the comma, whichever it has more of. */
    static void values(Path file, ContentHandler page) throws IOException, SAXException {
        try (BufferedReader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            in.mark(1);
            if (in.read() != '\uFEFF') {
                in.reset();
            }
            char between = between(in);
            Tables tables = new Tables(page);
            tables.startDocument();
            for (CSVRecord row : CSVParser.parse(in, CSVFormat.EXCEL.builder().setDelimiter(between).setIgnoreEmptyLines(true).get())) {
                tables.row(row.toList());
            }
            tables.endDocument();
        }
    }

    private static char between(BufferedReader in) throws IOException {
        char[] start = new char[8192];
        in.mark(start.length);
        int read = in.read(start);
        in.reset();
        String first = new String(start, 0, Math.max(0, read)).replaceAll("\"[^\"]*\"", "").lines().findFirst().orElse("");
        return first.contains("\t") ? '\t' : count(first, ';') > count(first, ',') ? ';' : ',';
    }

    private static long count(String line, char sign) {
        return line.chars().filter(each -> each == sign).count();
    }
}
