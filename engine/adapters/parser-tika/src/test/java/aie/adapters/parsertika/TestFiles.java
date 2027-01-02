package aie.adapters.parsertika;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Small PDF and Word files, written by hand so that no library that writes them is needed. */
public final class TestFiles {

    private static final String PACKAGE = "http://schemas.openxmlformats.org/package/2006/";
    private static final String OFFICE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/";
    private static final String WORD = "application/vnd.openxmlformats-officedocument.wordprocessingml.";

    private static final String UNSEEN = "\0";

    private TestFiles() {
    }

    /** A PDF with these pages, each with its lines, seen or {@link #unseen}. Any letters do, Japanese too. */
    @SafeVarargs
    public static byte[] pdf(List<String>... pages) {
        return pdf("", pages);
    }

    /** This line of a PDF in letters that are there and are not drawn, as a scan has them over its picture. */
    public static String unseen(String line) {
        return UNSEEN + line;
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
                        .mapToObj(page -> 4 + 2 * page + " 0 R").collect(Collectors.joining(" ")) + "] >>",
                "<< /Type /Font /Subtype /Type0 /BaseFont /KozMinPro-Regular-UniJIS-UTF16-H /Encoding /UniJIS-UTF16-H /DescendantFonts ["
                        + "<< /Type /Font /Subtype /CIDFontType0 /BaseFont /KozMinPro-Regular /DW 1000"
                        + " /CIDSystemInfo << /Registry (Adobe) /Ordering (Japan1) /Supplement 6 >> >>] >>"));
        for (List<String> lines : pages) {
            objects.add("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents " + (objects.size() + 2) + " 0 R"
                    + " /Resources << /Font << /F1 3 0 R >> >> >>");
            String words = lines.stream().map(line -> (line.startsWith(UNSEEN) ? "3 Tr <" : "0 Tr <")
                            + HexFormat.of().formatHex(line.replace(UNSEEN, "").getBytes(StandardCharsets.UTF_16BE)) + "> Tj 0 -14 Td ")
                    .collect(Collectors.joining("", "BT /F1 12 Tf 72 720 Td ", "ET"));
            objects.add("<< /Length " + words.length() + " >>\nstream\n" + words + "\nendstream");
        }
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

    /** What Word makes of a file with a password: one of its old kind, in which the document is a part that nobody can read. */
    public static byte[] lockedDocx() {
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
                        + each.getValue().replace(" ", "\" Target=\"") + "\"/>")
                .collect(Collectors.joining("", "<Relationships xmlns=\"" + PACKAGE + "relationships\">", "</Relationships>"));
    }
}
