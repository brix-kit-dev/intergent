import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.tika.exception.EncryptedDocumentException;
import org.apache.tika.extractor.EmbeddedDocumentExtractor;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.parser.microsoft.OfficeParserConfig;
import org.apache.tika.parser.microsoft.ooxml.OOXMLParser;
import org.apache.tika.parser.pdf.PDFParser;
import org.apache.tika.parser.pdf.PDFParserConfig;
import org.apache.tika.sax.ContentHandlerDecorator;
import org.apache.tika.sax.ToHTMLContentHandler;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.xml.sax.Attributes;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;

/**
 * Reads one file, whose format and bytes come on its standard input, and writes the page that it makes on its standard output.
 * Then it ends, with a number that says how it went. The {@link Keeper} starts it before the file is there, so that nobody
 * waits for Java and the libraries.
 */
public final class Reader {

    private static final int DONE = 0;
    private static final int ENCRYPTED = 10;
    private static final int UNREADABLE = 11;
    private static final int TOO_LARGE = 12;

    private static final int MOST_PAGES = 1_000;
    /** How much the parts of a file of Office may be together, once unpacked. */
    private static final long MOST_UNPACKED = 300L * 1024 * 1024;
    /** How long a web page may be without the pictures inside it, in characters. */
    private static final int MOST_OF_A_PAGE = 10 * 1024 * 1024;
    /** A picture inside a page, as some programs write them. It may be most of the page, and says nothing. */
    private static final Pattern PICTURE = Pattern.compile("data:[A-Za-z0-9.+/-]{3,60};base64,[A-Za-z0-9+/=]*+");

    /** The parts that a Word file has at the least. */
    private static final Map<String, String> LEAST_OF_WORD = Map.of(
            "[Content_Types].xml", """
                    <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                    <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                    <Override PartName="/word/document.xml"
                        ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""",
            "_rels/.rels", """
                    <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="a"
                        Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"
                        Target="word/document.xml"/></Relationships>""",
            "word/document.xml", """
                    <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r>
                    <w:t>-</w:t></w:r></w:p></w:body></w:document>""");

    private Reader() {
    }

    public static void main(String[] args) throws Exception {
        OutputStream out = new BufferedOutputStream(new FileOutputStream(FileDescriptor.out), 1024);
        System.setOut(System.err); // No library writes into the page.
        warmUp();
        out.write('\n');
        out.flush();
        Path file = Path.of("file");
        String format = line(System.in);
        Files.copy(System.in, file);
        int how = read(format, file, out);
        out.flush();
        Runtime.getRuntime().halt(how);
    }

    private static int read(String format, Path file, OutputStream out) throws IOException {
        ContentHandler page = new ToHTMLContentHandler(out, "UTF-8");
        try {
            switch (format) {
                case "pdf" -> parse(pdf(), file, new Pages(page, true));
                case "docx", "xlsx", "pptx" -> {
                    if (!isZip(file)) {
                        return ENCRYPTED; // Office puts a document with a password into a file of its old kind.
                    }
                    if (unpacked(file) > MOST_UNPACKED) {
                        return TOO_LARGE;
                    }
                    office(format, file, page);
                }
                case "csv" -> Sheets.values(file, page);
                case "html" -> {
                    String text = PICTURE.matcher(Files.readString(file)).replaceAll("");
                    if (text.length() > MOST_OF_A_PAGE) {
                        return TOO_LARGE;
                    }
                    Document read = Jsoup.parse(text);
                    read.outputSettings().prettyPrint(false);
                    out.write(read.outerHtml().getBytes(StandardCharsets.UTF_8));
                }
                default -> throw new IOException("No such format: " + format);
            }
            return DONE;
        } catch (EncryptedDocumentException e) {
            return ENCRYPTED;
        } catch (Exception | StackOverflowError e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof TooManyPages) {
                    return TOO_LARGE;
                }
            }
            return UNREADABLE;
        }
    }

    /** It is no exception that the libraries know, which they might pass over. */
    static final class TooManyPages extends RuntimeException {

        private static final long serialVersionUID = 1L;
    }

    /**
     * Of a part that it cannot read, the library says so and goes on without it. Then nobody would know that half of the prices
     * are missing, so the file is refused.
     */
    private static void office(String format, Path file, ContentHandler page) throws Exception {
        Metadata metadata = switch (format) {
            case "docx" -> parse(new OOXMLParser(), file, new Pages(page, false));
            case "xlsx" -> Sheets.workbook(file, page, context());
            default -> {
                Slides slides;
                try (OPCPackage deck = OPCPackage.open(file.toFile(), PackageAccess.READ)) {
                    slides = new Slides(page, deck, MOST_PAGES);
                }
                yield parse(new OOXMLParser(), file, slides);
            }
        };
        if (metadata.get(TikaCoreProperties.TIKA_META_EXCEPTION_WARNING) != null) {
            throw new IOException("A part of the file is broken");
        }
    }

    private static Metadata parse(Parser parser, Path file, ContentHandler page) throws Exception {
        Metadata metadata = new Metadata();
        try (TikaInputStream in = TikaInputStream.get(file, metadata)) {
            parser.parse(in, page, metadata, context());
        }
        return metadata;
    }

    private static ParseContext context() {
        OfficeParserConfig config = new OfficeParserConfig();
        config.setIncludeHeadersAndFooters(false);
        config.setIncludeDeletedContent(false);
        config.setIncludeMoveFromContent(false);
        config.setConcatenatePhoneticRuns(false); // How Japanese words are read.
        ParseContext context = new ParseContext();
        context.set(OfficeParserConfig.class, config);
        context.set(EmbeddedDocumentExtractor.class, new Nothing());
        return context;
    }

    private static Parser pdf() {
        PDFParserConfig config = new PDFParserConfig();
        config.setExtractAnnotationText(false); // The addresses behind links.
        config.setExtractBookmarksText(false);
        return new PDFParser(config);
    }

    private static boolean isZip(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return in.read() == 'P' && in.read() == 'K';
        }
    }

    private static long unpacked(Path file) throws IOException {
        long all = 0;
        byte[] some = new byte[65_536];
        try (ZipFile zip = new ZipFile(file.toFile())) {
            for (Enumeration<? extends ZipEntry> entries = zip.entries(); entries.hasMoreElements();) {
                try (InputStream part = zip.getInputStream(entries.nextElement())) {
                    for (int read = part.read(some); read >= 0 && all <= MOST_UNPACKED; read = part.read(some)) {
                        all += read;
                    }
                }
            }
        }
        return all;
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int c = in.read(); c != '\n'; c = in.read()) {
            if (c < 0) {
                throw new IOException("No file came");
            }
            line.append((char) c);
        }
        return line.toString();
    }

    /** Reads two files that say nothing, so that what the libraries need is loaded. */
    private static void warmUp() throws Exception {
        Path file = Path.of("empty");
        try (PDDocument pdf = new PDDocument()) {
            pdf.addPage(new PDPage());
            pdf.save(file.toFile());
        }
        ContentHandler page = new ToHTMLContentHandler(new ByteArrayOutputStream(), "UTF-8");
        parse(pdf(), file, new Pages(page, true));
        try (ZipOutputStream word = new ZipOutputStream(Files.newOutputStream(file))) {
            for (Map.Entry<String, String> part : LEAST_OF_WORD.entrySet()) {
                word.putNextEntry(new ZipEntry(part.getKey()));
                word.write(part.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }
        parse(new OOXMLParser(), file, new Pages(page, false));
        Files.delete(file);
    }

    /** What is inside a file, such as its pictures and attachments, is left alone. */
    private static final class Nothing implements EmbeddedDocumentExtractor {

        @Override
        public boolean shouldParseEmbedded(Metadata metadata, ParseContext context) {
            return false;
        }

        @Override
        public void parseEmbedded(TikaInputStream in, ContentHandler handler, Metadata metadata, ParseContext context, boolean outputHtml) {
            // Nothing.
        }
    }

    /**
     * Leaves out what a PDF or a Word file itself marks as no part of its text, such as the numbers of its pages and the comments
     * of whoever worked on it, what its links lead to, and what its pictures are called.
     * In a PDF a line ends where the paper does, so in Chinese and Japanese, which put no space between words, the lines are
     * joined. In Word it ends where whoever wrote it wanted that.
     */
    private static final class Pages extends ContentHandlerDecorator {

        /** As the library calls them: the pages' own things and links in a PDF, and comments in Word. */
        private static final Set<String> NOT_TEXT = Set.of("artifact", "annotation", "comment");

        private final boolean joins;
        private int pages;
        /** How deep in what is left out, or 0. */
        private int left;
        private char last;
        private boolean lineEnds;

        Pages(ContentHandler page, boolean joins) {
            super(page);
            this.joins = joins;
        }

        @Override
        public void startElement(String uri, String name, String qName, Attributes attributes) throws SAXException {
            String kind = name.equals("div") ? attributes.getValue("class") : null;
            if (left > 0 || name.equals("img") || kind != null && NOT_TEXT.contains(kind)) {
                left++;
                return;
            }
            if ("page".equals(kind) && ++pages > MOST_PAGES) {
                throw new TooManyPages();
            }
            between(name);
            super.startElement(uri, name, qName, attributes);
        }

        @Override
        public void endElement(String uri, String name, String qName) throws SAXException {
            if (left > 0) {
                left--;
                return;
            }
            between(name);
            super.endElement(uri, name, qName);
        }

        /** Lines go on within a paragraph alone. */
        private void between(String name) throws SAXException {
            if (!name.equals("span")) {
                endLine();
                last = 0;
            }
        }

        private void endLine() throws SAXException {
            if (lineEnds) {
                lineEnds = false;
                super.characters(new char[] {'\n'}, 0, 1);
            }
        }

        @Override
        public void characters(char[] text, int from, int length) throws SAXException {
            if (left > 0) {
                return;
            }
            StringBuilder kept = new StringBuilder(length + 1);
            for (int i = from; i < from + length; i++) {
                char c = text[i];
                if (joins && c == '\n' && !lineEnds && isUnspaced(last)) {
                    lineEnds = true;
                    continue;
                }
                if (lineEnds) {
                    lineEnds = false;
                    if (!isUnspaced(c)) {
                        kept.append('\n');
                    }
                }
                kept.append(c);
                last = c;
            }
            super.characters(kept.toString().toCharArray(), 0, kept.length());
        }

        @Override
        public void ignorableWhitespace(char[] text, int from, int length) throws SAXException {
            if (left == 0) {
                characters(text, from, length);
            }
        }

        private static boolean isUnspaced(char c) {
            return switch (Character.UnicodeBlock.of(c)) {
                case Character.UnicodeBlock b when b == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION
                        || b == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS -> true;
                case null, default -> switch (Character.UnicodeScript.of(c)) {
                    case HAN, HIRAGANA, KATAKANA -> true;
                    default -> false;
                };
            };
        }
    }
}
