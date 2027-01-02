package aie.adapters.parsertika;

import static aie.adapters.parsertika.TestFiles.paragraph;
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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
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
        assertThat(parsed).isInstanceOf(Parsed.Page.class);
        return ((Parsed.Page) parsed).html();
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

        assertThat(page.split("<div class=\"page\">")).hasSize(3);
        assertThat(page).contains("均等な機会を与えます。").containsPattern("taken for\\s+30 days");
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

    @Test
    void aWebPageStaysAsItIsButForItsPictures() {
        assertThat(page("html", "<title></title><h1>Hours</h1><p>10 to 19<img src=\"data:image/png;base64,AAAA\" alt=\"Map\">".getBytes(StandardCharsets.UTF_8)))
                .contains("<h1>Hours</h1>", "<p>10 to 19<img src=\"\" alt=\"Map\"></p>");
    }

    @Test
    void aFileWithAPasswordIsRefused() {
        assertThat(parse("pdf", TestFiles.lockedPdf())).isEqualTo(new Parsed.Refused(Reason.ENCRYPTED));
        assertThat(parse("docx", TestFiles.lockedDocx())).isEqualTo(new Parsed.Refused(Reason.ENCRYPTED));
    }

    @Test
    void aBrokenFileIsRefused() {
        assertThat(parse("pdf", "%PDF-1.7\nnothing".getBytes(StandardCharsets.UTF_8))).isEqualTo(new Parsed.Refused(Reason.UNREADABLE));
        assertThat(parse("docx", "PK nothing".getBytes(StandardCharsets.UTF_8))).isEqualTo(new Parsed.Refused(Reason.UNREADABLE));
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
        assertThat(parse("docx", TestFiles.zip(bomb))).isEqualTo(new Parsed.Refused(Reason.TOO_LARGE));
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
