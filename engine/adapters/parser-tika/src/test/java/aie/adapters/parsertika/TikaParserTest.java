package aie.adapters.parsertika;

import static aie.adapters.parsertika.TestFiles.WHOLE_PAGE;
import static aie.adapters.parsertika.TestFiles.box;
import static aie.adapters.parsertika.TestFiles.number;
import static aie.adapters.parsertika.TestFiles.paragraph;
import static aie.adapters.parsertika.TestFiles.picture;
import static aie.adapters.parsertika.TestFiles.row;
import static aie.adapters.parsertika.TestFiles.tokyo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.ports.ParserException;
import aie.ports.ParserPort.Parsed;
import aie.ports.ParserPort.Reason;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.testcontainers.containers.GenericContainer;

/** Files read in the container of deploy/parser, and what a file can do that takes its reader over (point 171). */
@Execution(ExecutionMode.SAME_THREAD)
class TikaParserTest {

    private static final GenericContainer<?> CONTAINER = TestParser.container();
    /** Its reader does what the file says, and has 3 seconds for a page and 20 for a file. */
    private static final GenericContainer<?> HOSTILE = TestParser.container(Path.of("src/test/resources/hostile/Reader.java"), "3", "20");
    private static TikaParser parser;
    private static TikaParser hostile;

    @BeforeAll
    static void start() {
        CompletableFuture.allOf(CompletableFuture.runAsync(CONTAINER::start), CompletableFuture.runAsync(HOSTILE::start)).join();
        parser = new TikaParser(TestParser.address(CONTAINER));
        hostile = new TikaParser(TestParser.address(HOSTILE));
    }

    @AfterAll
    static void stop() {
        parser.close();
        hostile.close();
        CONTAINER.stop();
        HOSTILE.stop();
    }

    private static Parsed parse(String format, byte[] file) {
        return parser.parse(format, new ByteArrayInputStream(file), file.length);
    }

    private static String page(String format, byte[] file) {
        return html(parse(format, file));
    }

    private static String html(Parsed parsed) {
        assertThat(parsed).isInstanceOf(Parsed.Pages.class);
        return String.join("", ((Parsed.Pages) parsed).html());
    }

    private static Parsed tell(String what) {
        return hostile.parse("html", new ByteArrayInputStream(what.getBytes(StandardCharsets.UTF_8)), what.length());
    }

    private static List<String> answered(String what) {
        return html(tell(what)).strip().lines().toList();
    }

    /** A line of a PDF ends where the paper does, and not where a word does, which Japanese does not show. */
    @Test
    void aPdfIsReadPageByPage() {
        String page = page("pdf", TestFiles.pdf(List.of("会社は、労働者の採用に当たり、男女かかわりなく均等な機", "会を与えます。"),
                List.of("Returns are taken for", "30 days.")));

        assertThat(page.split("<div class=\"page\"")).hasSize(3);
        assertThat(page).contains("均等な機会を与えます。").containsPattern("taken for\\s+30 days");
    }

    /** A scanner says at most which page it is. Of a file that lost what its letters mean, one sees more than it says. */
    @Test
    void thePagesOfAPdfThatArePicturesAreNamed() {
        Parsed.Pages read = (Parsed.Pages) parse("pdf", TestFiles.pdf(List.of("Returns are taken for 30 days."), List.of("- 2 -", picture("across.png", WHOLE_PAGE)),
                List.of(), List.of("Our shop has a sign.", picture("across.png", "200 0 0 283 60 300")), List.of(TestFiles.meaningless("Returns are taken"), "for 30 days."),
                List.of("The sign again, and all that one reads below it, in so many words that it needs no more of them than these.", picture("across.png", WHOLE_PAGE))));

        assertThat(read.pictures()).containsExactly(2, 3, 5);
        assertThat(read.html()).hasSize(6);
        assertThat(read.html().get(1)).contains("- 2 -");
        assertThat(read.html().get(4)).doesNotContain("days");
    }

    private static List<String> recognized(byte[] pdf, Integer... pages) {
        Parsed parsed = parser.recognize(new ByteArrayInputStream(pdf), pdf.length, List.of(pages));
        assertThat(parsed).isInstanceOf(Parsed.Pages.class);
        return ((Parsed.Pages) parsed).html();
    }

    /** One lies on its side, as they do when a scanner takes them in that way, and one is in JPEG 2000, for which Java has no reader. */
    @Test
    void thePicturesOfPagesAreRead() {
        byte[] scan = TestFiles.pdf(List.of(), List.of(picture("across.png", WHOLE_PAGE)), List.of(picture("across.png", "0 420 -595 0 595 0")),
                List.of("never asked for"), List.of(picture("label.jp2", "595 0 0 115 0 600")), List.of(picture("down.png", WHOLE_PAGE)));

        List<String> read = recognized(scan, 1, 2, 3, 5, 6);

        assertThat(read).hasSize(5);
        assertThat(read.getFirst()).doesNotContain("<p>");
        assertThat(read.subList(1, 3)).allSatisfy(page -> assertThat(page).contains("<p>陶芸教室は毎週土曜日の午前十時に始まります。エプロンとタオルをお持ちください。</p>",
                "<p>染物 2,300 円 12 名</p>", "Please call us by Friday to change your booking."));
        assertThat(read.get(3)).contains("本日のおすすめは焼きたてのりんごパンです。");
        assertThat(read.getLast()).contains("勤務規則", "この規則は、当店で働く人の勤務時間、休日および給与について定める。", "給与は毎月二十五日に支払う。");
    }

    /** A scanner may make a picture much finer than one needs it. It is opened as large as that, which takes a quarter of the memory. */
    @Test
    void aVeryFinePictureIsRead() {
        assertThat(recognized(TestFiles.pdf(List.of(picture("label.jp2", "198 0 0 38 60 600"))), 1).getFirst()).contains("焼きたてのりんごパン");
    }

    /** Or the document would be there without the page, and nobody would know. */
    @Test
    void aPictureThatCannotBeOpenedIsNoEmptyPage() {
        byte[] pdf = TestFiles.pdf(List.of(picture("label.jp2", "595 0 0 115 0 600")));
        int picture = new String(pdf, StandardCharsets.ISO_8859_1).indexOf("jp2c") + 4;
        Arrays.fill(pdf, picture, picture + 100, (byte) 0);

        assertThat(parser.recognize(new ByteArrayInputStream(pdf), pdf.length, List.of(1))).isEqualTo(new Parsed.Refused(Reason.UNREADABLE));
    }

    /** Some scanners make strips of a page, each a picture of its own. */
    @Test
    void aPageOfManyPicturesIsAPicture() {
        List<String> strips = IntStream.range(0, 10).mapToObj(strip -> picture("across.png", "595 0 0 84 0 " + 84 * strip)).toList();

        assertThat(((Parsed.Pages) parse("pdf", TestFiles.pdf(Stream.concat(Stream.of("Returns are taken for 30 days."), strips.stream()).toList()))).pictures())
                .containsExactly(1);
    }

    @Test
    void aPdfWithoutPagesIsRefused() {
        assertThat(parse("pdf", TestFiles.pdf())).isEqualTo(new Parsed.Refused(Reason.UNREADABLE));
    }

    @Test
    void aPageThatThereIsNotIsNotRead() {
        byte[] pdf = TestFiles.pdf(List.of("Returns are taken for 30 days."));

        assertThat(parser.recognize(new ByteArrayInputStream(pdf), pdf.length, List.of(2))).isEqualTo(new Parsed.Refused(Reason.UNREADABLE));
        for (String pages : List.of("0x1", "1,", "1;2", "12345", "1" + ",1".repeat(100))) {
            assertThatThrownBy(() -> parse("scan?pages=" + pages, pdf)).as(pages).isInstanceOf(ParserException.class).hasMessageContaining("404");
        }
    }

    /** That sign ends a page in what the parser answers. */
    @Test
    void aFileCannotEndAPageItself() {
        for (String format : List.of("html", "csv")) {
            assertThat(((Parsed.Pages) parse(format, "<p>One\f1".getBytes(StandardCharsets.UTF_8))).html()).as(format).hasSize(1);
        }
    }

    @Test
    void anAnswerThatCannotBeIsAnError() {
        for (String answer : List.of("pages 2", "pages 1 1", "pages x", "pages 1 2 3", "pages -1", "pages 99999999999", "ends")) {
            assertThatThrownBy(() -> tell(answer)).as(answer).isInstanceOf(ParserException.class);
        }
        byte[] two = "pages another\f".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> hostile.recognize(new ByteArrayInputStream(two), two.length, List.of(1)))
                .isInstanceOf(ParserException.class).hasMessageContaining("2 pages of 1");
    }

    @Test
    void aWordFileKeepsItsHeadingsAndTables() {
        String page = page("docx", TestFiles.docx("<w:p><w:pPr><w:pStyle w:val=\"H1\"/></w:pPr><w:r><w:t>Returns</w:t></w:r></w:p>"
                + "<w:p><w:r><w:t>Within 30 days.</w:t></w:r><w:r><w:commentReference w:id=\"0\"/></w:r></w:p>"
                + "<w:p><w:r><w:t>By post.</w:t></w:r><w:r><w:footnoteReference w:id=\"2\"/></w:r></w:p><w:p><w:del w:id=\"1\" w:author=\"a\"><w:r><w:delText>Never.</w:delText></w:r></w:del></w:p>"
                + "<w:tbl><w:tr><w:tc>" + paragraph("Size") + "</w:tc><w:tc>" + paragraph("Price") + "</w:tc></w:tr></w:tbl>"));

        assertThat(page).contains("<h1>Returns</h1>", "Within 30 days.", "By post.", "From May on.").containsPattern("(?s)<td>.*Size.*</td>.*<td>.*Price.*</td>")
                .doesNotContain("Never.", "Every page", "Is this so?");
    }

    /** A line in Word ends where whoever wrote it wanted that, unlike one in a PDF. */
    @Test
    void theLinesOfAWordFileStayApart() {
        assertThat(page("docx", TestFiles.docx("<w:p><w:r><w:t>十時から</w:t><w:br/><w:t>水曜は休み</w:t></w:r></w:p>"))).containsPattern("十時から\\s+水曜は休み");
    }

    /**
     * Nothing in a file says which row is a table's header. So it is the first that has more than one cell, and after an empty
     * row another one may begin.
     */
    @Test
    void aSheetIsReadRowByRowBelowItsHeader() {
        Map<String, String> sheets = new LinkedHashMap<>();
        sheets.put("Fees", row(1, "Pottery class") + row(3, "Course", "Price") + row(4, "Clay", number("#,##0\"円\"", 1500)) + row(5, "", "free")
                + row(7, "Glaze", number("0", 800)) + row(9, "Shops") + row(10, "Shop", "Phone") + row(11, "Mito", "029-000-0000"));
        sheets.put("Nothing", "");
        sheets.put("Hours", row(1, "Day", "Hours", "", "") + row(2, "Monday", "10 to 19", "", "late in May"));

        assertThat(page("xlsx", TestFiles.xlsx(sheets)).replaceAll("(?s).*<body>|\\n|</body>.*", "")).isEqualTo("<h1>Fees</h1><p>Pottery class</p>"
                + "<table><tr><th>Course</th><th>Price</th></tr><tr><td>Clay</td><td>1,500円</td></tr><tr><td></td><td>free</td></tr>"
                + "<tr><td>Glaze</td><td>800</td></tr></table>"
                + "<p>Shops</p><table><tr><th>Shop</th><th>Phone</th></tr><tr><td>Mito</td><td>029-000-0000</td></tr></table>"
                + "<p>Closed on rainy days</p>"
                + "<h1>Hours</h1><table><tr><th>Day</th><th>Hours</th></tr><tr><td>Monday</td><td>10 to 19</td><td></td><td>late in May</td></tr></table>");
    }

    /** The upper row says what several columns have in common. Its words stand above the first of them alone. */
    @Test
    void aHeaderOfTwoRowsBecomesOne() {
        String page = page("xlsx", TestFiles.xlsx(Map.of("Fees", row(1, "Course", "Price", "", "Notes") + row(2, "", "Child", "Adult") + row(3, "Clay", "800", "1500"))));

        assertThat(page).contains("<table><tr><th>Course</th><th>Price Child</th><th>Adult</th><th>Notes</th></tr><tr><td>Clay</td><td>800</td><td>1500</td></tr></table>");
    }

    /** Such a header does not fit above each piece of the text that searches find, so each cell says what it is. */
    @Test
    void eachCellOfAWideTableSaysItsColumn() {
        String[] names = IntStream.rangeClosed(1, 26).mapToObj(column -> "Column " + column).toArray(String[]::new);
        String[] values = names.clone();
        Arrays.fill(values, "");
        values[0] = "Mug";
        values[25] = "blue";

        assertThat(page("xlsx", TestFiles.xlsx(Map.of("Stock", row(1, names) + row(2, values)))))
                .contains("<table><tr><td>Column 1: Mug</td><td>Column 26: blue</td></tr></table>");
    }

    /** Some of them Excel has in Japan alone, and says no more of them than a number. */
    @Test
    void theDatesOfASheetAreReadAsTheyAreMeant() {
        double newYear = 46388.4375;
        String page = page("xlsx", TestFiles.xlsx(Map.of("Days", row(1, tokyo(), number("14", newYear), number("20", newYear), number("56", newYear),
                number("57", newYear), number("[$-411]ggge\"年\"m\"月\"d\"日\";@", newYear), number("m\"月\"d\"日\"\\(aaa\\)", newYear)))));

        assertThat(page).contains("<th>東京</th><th>2027/1/1</th><th>10:30</th><th>1月1日</th><th>2027年1月1日</th><th>2027年1月1日</th><th>1月1日 金</th>");
    }

    @Test
    void aFileOfCommasIsATableToo() {
        assertThat(page("csv", "\uFEFF\"Name\",\"Notes\"\r\nMug,\"blue,\nlarge\"\r\n\r\nCup,\"12\"\" high\"\r\n".getBytes(StandardCharsets.UTF_8)).replace("\n", " "))
                .contains("<table><tr><th>Name</th><th>Notes</th></tr><tr><td>Mug</td><td>blue, large</td></tr><tr><td>Cup</td><td>12\" high</td></tr></table>");
        assertThat(page("csv", "Name\tPrice, tax\nMug\t1,200\n".getBytes(StandardCharsets.UTF_8)))
                .contains("<tr><th>Name</th><th>Price, tax</th></tr><tr><td>Mug</td><td>1,200</td></tr>");
        assertThat(page("csv", "Only words.\nNo table.".getBytes(StandardCharsets.UTF_8))).contains("<p>Only words.</p><p>No table.</p>");
    }

    /** What stands at the edge of each slide, such as its number, is no part of what it says. */
    @Test
    void slidesAreReadInTheirOrderBelowTheirTitles() {
        String table = "<p:graphicFrame><a:graphic><a:graphicData><a:tbl><a:tr>" + cell("Size") + cell("Price") + "</a:tr><a:tr>" + cell("S") + cell("800")
                + "</a:tr></a:tbl></a:graphicData></a:graphic></p:graphicFrame>";
        String page = page("pptx", TestFiles.pptx(box("sldNum", "77") + box("body", "Bring an apron.", "Classes\nin May") + box("title", "Classes\nin May") + box("ftr", "A shop"),
                box("body", "No title here.") + table));

        assertThat(page.replaceAll("(?s).*<body>|\\n|</body>.*", "")).isEqualTo("<h1>Classes in May</h1><p>Bring an apron.</p><p>Say hello.</p>"
                + "<h1>2</h1><p>No title here.</p><table><tr><th>Size</th><th>Price</th></tr><tr><td>S</td><td>800</td></tr></table>");
    }

    private static String cell(String text) {
        return "<a:tc><a:txBody><a:p><a:r><a:t>" + text + "</a:t></a:r></a:p></a:txBody></a:tc>";
    }

    @Test
    void aWebPageStaysAsItIsButForItsPictures() {
        assertThat(page("html", "<title></title><h1>Hours</h1><p>10 to 19<img src=\"data:image/png;base64,AAAA\" alt=\"Map\">".getBytes(StandardCharsets.UTF_8)))
                .contains("<h1>Hours</h1>", "<p>10 to 19<img src=\"\" alt=\"Map\"></p>");
    }

    @Test
    void aFileWithAPasswordIsRefused() {
        assertThat(parse("pdf", TestFiles.lockedPdf())).isEqualTo(new Parsed.Refused(Reason.ENCRYPTED));
        for (String office : List.of("docx", "xlsx", "pptx")) {
            assertThat(parse(office, TestFiles.lockedOffice())).as(office).isEqualTo(new Parsed.Refused(Reason.ENCRYPTED));
        }
    }

    @Test
    void aBrokenFileIsRefused() {
        assertThat(parse("pdf", "%PDF-1.7\nnothing".getBytes(StandardCharsets.UTF_8))).isEqualTo(new Parsed.Refused(Reason.UNREADABLE));
        for (String office : List.of("docx", "xlsx", "pptx")) {
            assertThat(parse(office, "PK nothing".getBytes(StandardCharsets.UTF_8))).as(office).isEqualTo(new Parsed.Refused(Reason.UNREADABLE));
        }
    }

    /** Half of it read as if that were all would make wrong answers, and nobody would know. */
    @Test
    void aFileOfWhichAPartIsBrokenIsRefused() {
        assertThat(parse("xlsx", TestFiles.xlsx(Map.of("Fees", row(1, "Course", "Price") + "<row")))).isEqualTo(new Parsed.Refused(Reason.UNREADABLE));
        assertThat(parse("pptx", TestFiles.pptx(box("title", "Fees"), "<p:sp"))).isEqualTo(new Parsed.Refused(Reason.UNREADABLE));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aFileThatIsTooLargeIsRefused() {
        assertThat(page("pdf", TestFiles.pdf(Collections.nCopies(1000, List.of("words")).toArray(List[]::new)))).contains("words");
        assertThat(parse("pdf", TestFiles.pdf(Collections.nCopies(1001, List.of("words")).toArray(List[]::new))))
                .isEqualTo(new Parsed.Refused(Reason.TOO_LARGE));
        assertThat(parse("html", ("<p>" + "words ".repeat(2_000_000)).getBytes(StandardCharsets.UTF_8))).isEqualTo(new Parsed.Refused(Reason.TOO_LARGE));
        Map<String, String> bomb = new LinkedHashMap<>();
        for (int i = 0; i < 4; i++) {
            bomb.put("word/" + i, "0".repeat(80 * 1024 * 1024));
        }
        for (String office : List.of("docx", "xlsx", "pptx")) {
            assertThat(parse(office, TestFiles.zip(bomb))).as(office).isEqualTo(new Parsed.Refused(Reason.TOO_LARGE));
        }
        assertThat(parse("pptx", TestFiles.pptx(Collections.nCopies(1001, box("body", "words")).toArray(String[]::new)))).isEqualTo(new Parsed.Refused(Reason.TOO_LARGE));
    }

    /** Whoever reads the next file is somebody else, and finds nothing of the one before. */
    @Test
    void nothingOfAFileIsLeftForTheNext() {
        List<String> before = answered("look");
        assertThat(before).hasSize(1);

        assertThat(answered("leave")).as("a piece of the kernel's memory and a process that hides are left").containsExactly("2", "1");

        List<String> after = answered("look");
        assertThat(after).hasSize(1).doesNotContainAnyElementsOf(before);
    }

    @Test
    void whatTheReaderStartedEndsWithIt() {
        tell("fork");

        assertThat(answered("look")).hasSize(1);
    }

    @Test
    void theReaderHasNoRights() {
        assertThat(answered("reach")).containsExactly("NoNewPrivs:\t1");
    }

    /** Else a hostile file could have itself read again and again, and keep the others' waiting for good. */
    @Test
    void aReaderCannotSendAFileItself() {
        assertThat(answered("ask")).containsExactly("refused", "refused");
        assertThat(answered("look")).hasSize(1);
    }

    @Test
    void aReaderThatTakesTooLongOrSaysTooMuchIsStopped() {
        answered("look"); // So that the next reader is there, or as good as.
        Map.of("sleep", 15, "talk", 15, "memory", 30).forEach((what, seconds) -> {
            long start = System.nanoTime();

            assertThat(tell(what)).as(what).isEqualTo(new Parsed.Refused(Reason.TOO_LARGE));
            assertThat(Duration.ofNanos(System.nanoTime() - start)).as(what).isLessThan(Duration.ofSeconds(seconds));
        });
        assertThat(answered("look")).hasSize(1);
    }

    /** Which takes more than once as much of the memory of the program that passes it on. */
    @Test
    void anAnswerMayBeAlmostAsLongAsAnyMayBe() {
        for (int i = 0; i < 3; i++) {
            assertThat(html(tell("much"))).hasSize(31 * 1024 * 1024);
        }
    }

    /** Each of two says something all the time, until its 20 seconds are over. The third does not wait for both. */
    /** A large page full of letters takes more than a minute to see them all. */
    @Test
    void aPageThatIsAPictureHasTheTimeOfAWholeFile() {
        assertThat(tell("pause")).isEqualTo(new Parsed.Refused(Reason.TOO_LARGE));
        assertThat(hostile.recognize(new ByteArrayInputStream("pause".getBytes(StandardCharsets.UTF_8)), 5, List.of(1))).isInstanceOf(Parsed.Pages.class);
    }

    @Test
    void oneFileIsReadAtATime() {
        List<CompletableFuture<Parsed>> said = Stream.of("drip", "drip", "drip").map(what -> CompletableFuture.supplyAsync(() -> tell(what))).toList();

        assertThat(said.stream().map(CompletableFuture::join)).containsExactlyInAnyOrder(
                new Parsed.Refused(Reason.TOO_LARGE), new Parsed.Refused(Reason.TOO_LARGE), new Parsed.Busy());
        assertThat(answered("look")).hasSize(1);
    }

    @Test
    void aReaderThatCrashesIsNoneForTheNextFile() {
        assertThat(tell("crash")).isEqualTo(new Parsed.Refused(Reason.UNREADABLE));
        assertThat(answered("look")).hasSize(1);
    }

    @Test
    void aFormatThatItDoesNotKnowIsAnError() {
        assertThatThrownBy(() -> parse("exe", new byte[1])).isInstanceOf(ParserException.class).hasMessageContaining("404");
    }

    @Test
    void noParserAtAllIsNotTheFilesFault() throws IOException {
        int free;
        try (ServerSocket socket = new ServerSocket(0)) {
            free = socket.getLocalPort();
        }
        try (TikaParser none = new TikaParser(URI.create("http://127.0.0.1:" + free))) {
            assertThat(none.parse("pdf", new ByteArrayInputStream(new byte[1]), 1)).isEqualTo(new Parsed.Absent());
        }
    }

    @Test
    void aParserThatIsSilentOrHangsUpIsAnError() throws IOException {
        try (ServerSocket silent = new ServerSocket(0);
                TikaParser waiting = new TikaParser(URI.create("http://127.0.0.1:" + silent.getLocalPort()), Duration.ofSeconds(1))) {
            assertThatThrownBy(() -> waiting.parse("pdf", new ByteArrayInputStream(new byte[1]), 1)).isInstanceOf(ParserException.class);
        }
        try (ServerSocket rude = new ServerSocket(0);
                TikaParser left = new TikaParser(URI.create("http://127.0.0.1:" + rude.getLocalPort()))) {
            Thread.ofVirtual().start(() -> {
                while (!rude.isClosed()) {
                    try {
                        rude.accept().close();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            assertThatThrownBy(() -> left.parse("pdf", new ByteArrayInputStream(new byte[1]), 1)).isInstanceOf(ParserException.class);
        }
    }
}
