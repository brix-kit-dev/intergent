package aie.adapters.parsertika;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;

/** Small files of PDF and Office, written by hand so that no library that writes them is needed. */
public final class TestFiles {

    private static final String PACKAGE = "http://schemas.openxmlformats.org/package/2006/";
    private static final String OFFICE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/";
    private static final String WORD = "application/vnd.openxmlformats-officedocument.wordprocessingml.";

    private static final String EXCEL = "application/vnd.openxmlformats-officedocument.spreadsheetml.";
    private static final String POWERPOINT = "application/vnd.openxmlformats-officedocument.presentationml.";
    private static final String DRAWING = "http://schemas.openxmlformats.org/drawingml/2006/";

    private static final String UNSEEN = "\0";
    private static final String MEANINGLESS = "\1";
    private static final String PICTURE = "\2";
    /** How the cells of {@link #number} may look: numbers of formats that Excel knows without being told, and codes of others. */
    private static final List<String> LOOKS = List.of("0", "14", "20", "56", "57", "[$-411]ggge\"年\"m\"月\"d\"日\";@", "m\"月\"d\"日\"\\(aaa\\)",
            "#,##0\"円\"");

    public static final String WHOLE_PAGE = "595 0 0 842 0 0";

    private TestFiles() {
    }

    /** A PDF with these pages, each with its lines, seen or {@link #unseen}, or {@link #picture}s. Any letters do, Japanese too. */
    @SafeVarargs
    public static byte[] pdf(List<String>... pages) {
        return pdf("", pages);
    }

    /** This line of a PDF in letters that are there and are not drawn, as a scan has them over its picture. */
    public static String unseen(String line) {
        return UNSEEN + line;
    }

    /** This line in letters of which the file does not say what they mean. */
    public static String meaningless(String line) {
        return MEANINGLESS + line;
    }

    /**
     * A page as a scanner makes it, in place of a line.
     *
     * @param name of a file in {@code pages} of the tests' resources. {@code across.png} says what classes cost, {@code down.png} is
     *     written from top to bottom, and {@code label.jp2} is a fifth of a page that says what bread there is
     * @param place where it is, as a matrix of a PDF. All of the page is {@link #WHOLE_PAGE}
     */
    public static String picture(String name, String place) {
        return PICTURE + name + " " + place;
    }

    /** One that opens with a password alone, which nobody knows. */
    public static byte[] lockedPdf() {
        return pdf("/Encrypt << /Filter /Standard /V 1 /R 2 /P -4 /O <" + "41".repeat(32) + "> /U <" + "42".repeat(32) + "> >> /ID [<01> <01>]",
                List.of("secret"));
    }

    @SafeVarargs
    private static byte[] pdf(String more, List<String>... pages) {
        List<String> objects = new ArrayList<>(List.of("<< /Type /Catalog /Pages 2 0 R >>",
                "<< /Type /Pages /Count " + pages.length + " /Kids [" + IntStream.range(0, pages.length)
                        .mapToObj(page -> 5 + 2 * page + " 0 R").collect(Collectors.joining(" ")) + "] >>",
                "<< /Type /Font /Subtype /Type3 /FontBBox [0 0 1000 1000] /FontMatrix [0.001 0 0 0.001 0 0] /CharProcs << >> /FirstChar 0 /LastChar 127"
                        + " /Widths [" + "600 ".repeat(128) + "] /Encoding << /Type /Encoding /Differences [0"
                        + IntStream.range(0, 128).mapToObj(letter -> " /shape" + letter).collect(Collectors.joining()) + "] >> >>",
                "<< /Type /Font /Subtype /Type0 /BaseFont /KozMinPro-Regular-UniJIS-UTF16-H /Encoding /UniJIS-UTF16-H /DescendantFonts ["
                        + "<< /Type /Font /Subtype /CIDFontType0 /BaseFont /KozMinPro-Regular /DW 1000"
                        + " /CIDSystemInfo << /Registry (Adobe) /Ordering (Japan1) /Supplement 6 >> >>] >>"));
        Map<String, String> pictures = new LinkedHashMap<>();
        Stream.of(pages).flatMap(List::stream).filter(line -> line.startsWith(PICTURE)).map(line -> line.substring(1, line.indexOf(' '))).distinct()
                .forEach(name -> pictures.put(name, "/" + name.replace(".", "") + " " + (5 + 2 * pages.length + pictures.size()) + " 0 R"));
        for (List<String> lines : pages) {
            objects.add("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents " + (objects.size() + 2) + " 0 R"
                    + " /Resources << /Font << /F1 4 0 R /F2 3 0 R >> /XObject << " + String.join(" ", pictures.values()) + " >> >> >>");
            String words = lines.stream().filter(line -> line.startsWith(PICTURE)).map(line -> line.substring(1).split(" ", 2))
                    .map(picture -> "q " + picture[1] + " cm /" + picture[0].replace(".", "") + " Do Q ").collect(Collectors.joining())
                    + lines.stream().filter(line -> !line.startsWith(PICTURE)).map(line -> (line.startsWith(MEANINGLESS) ? "/F2" : "/F1") + " 12 Tf "
                            + (line.startsWith(UNSEEN) ? "3 Tr <" : "0 Tr <")
                            + HexFormat.of().formatHex(line.replace(UNSEEN, "").replace(MEANINGLESS, "").getBytes(StandardCharsets.UTF_16BE)) + "> Tj 0 -14 Td ")
                    .collect(Collectors.joining("", "BT /F1 12 Tf 72 720 Td ", "ET"));
            objects.add("<< /Length " + words.length() + " >>\nstream\n" + words + "\nendstream");
        }
        pictures.keySet().forEach(name -> objects.add(pictureObject(name)));
        StringBuilder file = new StringBuilder("%PDF-1.7\n");
        List<Integer> places = new ArrayList<>();
        for (String object : objects) {
            places.add(file.length());
            file.append(places.size()).append(" 0 obj\n").append(object).append("\nendobj\n");
        }
        int table = file.length();
        file.append("xref\n0 ").append(objects.size() + 1).append("\n0000000000 65535 f \n");
        places.forEach(place -> file.append("%010d 00000 n \n".formatted(place)));
        file.append("trailer\n<< /Size ").append(objects.size() + 1).append(" /Root 1 0 R ").append(more)
                .append(" >>\nstartxref\n").append(table).append("\n%%EOF\n");
        return file.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /** A PDF takes a file in JPEG 2000 as it is, and of any other picture its dots. */
    private static String pictureObject(String name) {
        try (InputStream file = TestFiles.class.getResourceAsStream("/pages/" + name)) {
            byte[] bytes = file.readAllBytes();
            BufferedImage picture = name.endsWith(".png") ? ImageIO.read(new ByteArrayInputStream(bytes)) : null;
            String kind = "/Filter /JPXDecode /Width 1654 /Height 320";
            if (picture != null) {
                ByteArrayOutputStream dots = new ByteArrayOutputStream();
                try (DeflaterOutputStream packed = new DeflaterOutputStream(dots)) {
                    packed.write(((DataBufferByte) picture.getRaster().getDataBuffer()).getData());
                }
                bytes = dots.toByteArray();
                kind = "/Filter /FlateDecode /ColorSpace /DeviceGray /BitsPerComponent 1 /Width " + picture.getWidth() + " /Height " + picture.getHeight();
            }
            return "<< /Type /XObject /Subtype /Image " + kind + " /Length " + bytes.length + " >>\nstream\n"
                    + new String(bytes, StandardCharsets.ISO_8859_1) + "\nendstream";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * A Word file with this inside its {@code w:body}. Its style {@code H1} is a heading, its pages have the header "Every page",
     * its comment 0 says "Is this so?", and its footnote 2 "From May on."
     */
    public static byte[] docx(String body) {
        String head = "<w:%s xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" xmlns:r=\"" + OFFICE.replaceAll("/$", "") + "\">";
        Map<String, String> parts = new LinkedHashMap<>();
        parts.put("[Content_Types].xml", "<Types xmlns=\"" + PACKAGE + "content-types\">"
                + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                + "<Override PartName=\"/word/document.xml\" ContentType=\"" + WORD + "document.main+xml\"/>"
                + "<Override PartName=\"/word/styles.xml\" ContentType=\"" + WORD + "styles+xml\"/>"
                + "<Override PartName=\"/word/header1.xml\" ContentType=\"" + WORD + "header+xml\"/>"
                + "<Override PartName=\"/word/comments.xml\" ContentType=\"" + WORD + "comments+xml\"/>"
                + "<Override PartName=\"/word/footnotes.xml\" ContentType=\"" + WORD + "footnotes+xml\"/></Types>");
        parts.put("_rels/.rels", relationships(Map.of("rId1", "officeDocument word/document.xml")));
        parts.put("word/document.xml", head.formatted("document") + "<w:body>" + body
                + "<w:sectPr><w:headerReference w:type=\"default\" r:id=\"rId2\"/></w:sectPr></w:body></w:document>");
        parts.put("word/_rels/document.xml.rels", relationships(Map.of("rId1", "styles styles.xml", "rId2", "header header1.xml",
                "rId3", "comments comments.xml", "rId4", "footnotes footnotes.xml")));
        parts.put("word/styles.xml", head.formatted("styles") + "<w:style w:type=\"paragraph\" w:styleId=\"H1\"><w:name w:val=\"heading 1\"/></w:style></w:styles>");
        parts.put("word/header1.xml", head.formatted("hdr") + paragraph("Every page") + "</w:hdr>");
        parts.put("word/comments.xml", head.formatted("comments") + "<w:comment w:id=\"0\" w:author=\"a\">" + paragraph("Is this so?") + "</w:comment></w:comments>");
        parts.put("word/footnotes.xml", head.formatted("footnotes") + "<w:footnote w:id=\"2\">" + paragraph("From May on.") + "</w:footnote></w:footnotes>");
        return zip(parts);
    }

    /** A paragraph of a Word file. */
    public static String paragraph(String text) {
        return "<w:p><w:r><w:t>" + text + "</w:t></w:r></w:p>";
    }

    /** A paragraph of hidden text, which Word shows to those alone who ask for it. */
    public static String hiddenParagraph(String text) {
        return "<w:p><w:r><w:rPr><w:vanish/></w:rPr><w:t>" + text + "</w:t></w:r></w:p>";
    }

    /**
     * An Excel file with these sheets, by their names, each of {@link #row}s. The first has a comment on A1, "Is this so?", a link
     * to example.jp, a header on paper, "Every page", and a box that says "Closed on rainy days".
     */
    public static byte[] xlsx(Map<String, String> sheets) {
        String main = " xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"" + OFFICE.replaceAll("/$", "") + "\">";
        Map<String, String> parts = new LinkedHashMap<>();
        Map<String, String> book = new LinkedHashMap<>(Map.of("styles", "styles styles.xml", "strings", "sharedStrings sharedStrings.xml"));
        StringBuilder names = new StringBuilder();
        StringBuilder types = new StringBuilder();
        sheets.forEach((name, rows) -> {
            int number = book.size() - 1;
            book.put("rId" + number, "worksheet worksheets/sheet" + number + ".xml");
            names.append("<sheet name=\"").append(name).append("\" sheetId=\"").append(number).append("\" r:id=\"rId").append(number).append("\"/>");
            types.append(type("/xl/worksheets/sheet" + number + ".xml", EXCEL + "worksheet+xml"));
            parts.put("xl/worksheets/sheet" + number + ".xml", "<worksheet" + main + "<sheetData>" + rows + "</sheetData>" + (number > 1 ? ""
                    : "<hyperlinks><hyperlink ref=\"A1\" r:id=\"link\"/></hyperlinks><headerFooter><oddHeader>&amp;CEvery page</oddHeader></headerFooter>"
                            + "<drawing r:id=\"box\"/>") + "</worksheet>");
        });
        parts.put("[Content_Types].xml", types("/xl/workbook.xml", EXCEL + "sheet.main+xml", types + type("/xl/styles.xml", EXCEL + "styles+xml")
                + type("/xl/sharedStrings.xml", EXCEL + "sharedStrings+xml") + type("/xl/comments1.xml", EXCEL + "comments+xml")
                + type("/xl/drawings/drawing1.xml", "application/vnd.openxmlformats-officedocument.drawing+xml")));
        parts.put("_rels/.rels", relationships(Map.of("rId1", "officeDocument xl/workbook.xml")));
        parts.put("xl/workbook.xml", "<workbook" + main + "<sheets>" + names + "</sheets></workbook>");
        parts.put("xl/_rels/workbook.xml.rels", relationships(book));
        parts.put("xl/worksheets/_rels/sheet1.xml.rels", relationships(Map.of("note", "comments ../comments1.xml", "box", "drawing ../drawings/drawing1.xml",
                "link", "hyperlink https://example.jp/\" TargetMode=\"External")));
        parts.put("xl/comments1.xml", "<comments" + main + "<authors><author>a</author></authors><commentList><comment ref=\"A1\" authorId=\"0\"><text>"
                + "<t>Is this so?</t></text></comment></commentList></comments>");
        parts.put("xl/drawings/drawing1.xml", "<xdr:wsDr xmlns:xdr=\"" + DRAWING + "spreadsheetDrawing\" xmlns:a=\"" + DRAWING + "main\"><xdr:twoCellAnchor>"
                + "<xdr:sp><xdr:txBody><a:p><a:r><a:t>Closed on rainy days</a:t></a:r></a:p></xdr:txBody></xdr:sp></xdr:twoCellAnchor></xdr:wsDr>");
        parts.put("xl/sharedStrings.xml", "<sst" + main + "<si><t>東京</t><rPh sb=\"0\" eb=\"2\"><t>トウキョウ</t></rPh></si></sst>");
        List<String> codes = LOOKS.stream().filter(look -> !look.matches("\\d+")).toList();
        parts.put("xl/styles.xml", "<styleSheet" + main + codes.stream().map(code -> "<numFmt numFmtId=\"" + (176 + codes.indexOf(code)) + "\" formatCode=\""
                + code.replace("\"", "&quot;") + "\"/>").collect(Collectors.joining("", "<numFmts>", "</numFmts>"))
                + LOOKS.stream().map(look -> "<xf numFmtId=\"" + (codes.contains(look) ? 176 + codes.indexOf(look) : look) + "\"/>")
                        .collect(Collectors.joining("", "<cellXfs>", "</cellXfs>")) + "</styleSheet>");
        return zip(parts);
    }

    /** A row of a sheet, from its first column on. A cell is text, or a {@link #number}, or empty. */
    public static String row(int number, String... cells) {
        StringBuilder row = new StringBuilder("<row r=\"" + number + "\">");
        for (int i = 0; i < cells.length; i++) {
            String place = "<c r=\"" + (char) ('A' + i) + number + "\"";
            row.append(cells[i].isEmpty() ? "" : cells[i].startsWith("<c") ? place + cells[i].substring(2)
                    : place + " t=\"inlineStr\"><is><t>" + cells[i] + "</t></is></c>");
        }
        return row.append("</row>").toString();
    }

    /** A cell with a number, which looks as one of the formats there are here has it. Days count from 1899-12-30. */
    public static String number(String look, double value) {
        return "<c s=\"" + LOOKS.indexOf(look) + "\"><v>" + value + "</v></c>";
    }

    /** A cell that says "東京", and how that is read. */
    public static String tokyo() {
        return "<c t=\"s\"><v>0</v></c>";
    }

    /** A PowerPoint file with these slides, each of {@link #box}es. The first has the note "Say hello." and the comment "Is this so?". */
    public static byte[] pptx(String... slides) {
        String main = " xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" xmlns:a=\"" + DRAWING + "main\" xmlns:r=\""
                + OFFICE.replaceAll("/$", "") + "\">";
        Map<String, String> parts = new LinkedHashMap<>();
        Map<String, String> deck = new LinkedHashMap<>(Map.of("authors", "commentAuthors commentAuthors.xml"));
        StringBuilder order = new StringBuilder();
        StringBuilder types = new StringBuilder();
        for (int number = slides.length; number > 0; number--) { // What counts is the order of the list, which starts with the last one here.
            deck.put("rId" + number, "slide slides/slide" + number + ".xml");
            order.insert(0, "<p:sldId id=\"" + (255 + number) + "\" r:id=\"rId" + number + "\"/>");
            types.append(type("/ppt/slides/slide" + number + ".xml", POWERPOINT + "slide+xml"));
            parts.put("ppt/slides/slide" + number + ".xml", "<p:sld" + main + "<p:cSld><p:spTree>" + slides[number - 1] + "</p:spTree></p:cSld></p:sld>");
        }
        parts.put("[Content_Types].xml", types("/ppt/presentation.xml", POWERPOINT + "presentation.main+xml", types
                + type("/ppt/notesSlides/notesSlide1.xml", POWERPOINT + "notesSlide+xml") + type("/ppt/comments/comment1.xml", POWERPOINT + "comments+xml")
                + type("/ppt/commentAuthors.xml", POWERPOINT + "commentAuthors+xml")));
        parts.put("_rels/.rels", relationships(Map.of("rId1", "officeDocument ppt/presentation.xml")));
        parts.put("ppt/presentation.xml", "<p:presentation" + main + "<p:sldIdLst>" + order + "</p:sldIdLst></p:presentation>");
        parts.put("ppt/_rels/presentation.xml.rels", relationships(deck));
        parts.put("ppt/slides/_rels/slide1.xml.rels", relationships(Map.of("rId1", "notesSlide ../notesSlides/notesSlide1.xml",
                "rId2", "comments ../comments/comment1.xml")));
        parts.put("ppt/notesSlides/notesSlide1.xml", "<p:notes" + main + "<p:cSld><p:spTree>" + box("sldNum", "88") + box("body", "Say hello.")
                + "</p:spTree></p:cSld></p:notes>");
        parts.put("ppt/comments/comment1.xml", "<p:cmLst" + main + "<p:cm authorId=\"0\" idx=\"1\"><p:text>Is this so?</p:text></p:cm></p:cmLst>");
        parts.put("ppt/commentAuthors.xml", "<p:cmAuthorLst" + main + "<p:cmAuthor id=\"0\" name=\"a\"/></p:cmAuthorLst>");
        return zip(parts);
    }

    /** A box of a slide with these paragraphs, whose place is of this type, such as {@code title}, {@code body} and {@code sldNum}. */
    public static String box(String type, String... paragraphs) {
        return "<p:sp><p:nvSpPr><p:nvPr><p:ph type=\"" + type + "\"/></p:nvPr></p:nvSpPr><p:txBody>" + Stream.of(paragraphs)
                .map(text -> "<a:p><a:r><a:t>" + text.replace("\n", "</a:t></a:r><a:br/><a:r><a:t>") + "</a:t></a:r></a:p>").collect(Collectors.joining())
                + "</p:txBody></p:sp>";
    }

    private static String types(String start, String type, String more) {
        return "<Types xmlns=\"" + PACKAGE + "content-types\"><Default Extension=\"rels\""
                + " ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" + type(start, type) + more + "</Types>";
    }

    private static String type(String part, String type) {
        return "<Override PartName=\"" + part + "\" ContentType=\"" + type + "\"/>";
    }

    /** What Word, Excel and PowerPoint make of a file with a password: one of its old kind, in which the document is a part that nobody can read. */
    public static byte[] lockedOffice() {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        file.writeBytes(HexFormat.of().parseHex("d0cf11e0a1b11ae1"));
        file.writeBytes(new byte[2040]);
        file.writeBytes("EncryptedPackage".getBytes(StandardCharsets.UTF_16LE));
        file.writeBytes(new byte[2016]);
        return file.toByteArray();
    }

    /** An archive of these parts, by their names. */
    public static byte[] zip(Map<String, String> parts) {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(file)) {
            for (Map.Entry<String, String> part : parts.entrySet()) {
                zip.putNextEntry(new ZipEntry(part.getKey()));
                zip.write(part.getValue().getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return file.toByteArray();
    }

    private static String relationships(Map<String, String> kindAndTarget) {
        return kindAndTarget.entrySet().stream().map(each -> "<Relationship Id=\"" + each.getKey() + "\" Type=\"" + OFFICE
                        + each.getValue().replaceFirst(" ", "\" Target=\"") + "\"/>")
                .collect(Collectors.joining("", "<Relationships xmlns=\"" + PACKAGE + "relationships\">", "</Relationships>"));
    }
}
