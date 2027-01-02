package aie.app;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.parsertika.TestFiles;
import aie.http.BodyLimits;
import aie.http.api.model.Problem;
import aie.http.api.model.UploadedFile;
import aie.modules.knowledge.api.FileFormat;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/** Point 170 over HTTP, without a database: uploading a file, and pushing it. UploadedFilesTest has the rest. */
@Timeout(60)
@ExtendWith(QuietOutput.class)
class FilesControllerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String FAQ = "/v1/knowledge-bases/default/documents/faq:1";
    private static final String ONE_FIELD = "The form must come whole, and have one field, file, with a file and its name";
    private static final String NAME_RULE = "The file must have a name of 1 to 255 characters, in UTF-8 and without control characters";
    private static final int MIB = 1024 * 1024;
    /** A file has a second to come, and the instance holds 8 MiB of files, of which servers have half and a tenant's half of that. */
    private static final BodyLimits SMALL = new BodyLimits(BodyLimits.DEFAULT.room(), Duration.ofSeconds(1), 8L * MIB, Duration.ofSeconds(2));

    private static ConfigurableApplicationContext context;
    private static ConfigurableApplicationContext small;
    private static int port;

    @BeforeAll
    static void start() {
        context = TestApi.start("--server.port=0");
        port = TestApi.port(context);
        small = TestApi.start(SMALL, "--server.port=0");
    }

    @AfterAll
    static void stop() {
        context.close();
        small.close();
        TestApi.FILES.reset();
        TestApi.DOCUMENTS.reset();
    }

    @BeforeEach
    void startWithoutFilesAndDocuments() {
        TestApi.FILES.reset();
        TestApi.DOCUMENTS.reset();
    }

    /** One part of a form, with these headers as they are. */
    private static byte[] part(String headers, byte[] content) {
        return join(("--edge\r\n" + headers + "\r\n\r\n").getBytes(UTF_8), content, "\r\n".getBytes(UTF_8));
    }

    private static byte[] file(String name, byte[] content) {
        return part("Content-Disposition: form-data; name=\"file\"; filename=\"" + name + "\"\r\nContent-Type: application/octet-stream", content);
    }

    private static byte[] form(byte[]... parts) {
        return join(join(parts), "--edge--\r\n".getBytes(UTF_8));
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        Stream.of(parts).forEach(all::writeBytes);
        return all.toByteArray();
    }

    private static HttpResponse<String> send(int to, byte[] form, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + to + "/v1/files"))
                .header("Authorization", TestApi.AUTHORIZATION).header("Content-Type", "multipart/form-data; boundary=edge")
                .timeout(Duration.ofSeconds(30)).POST(BodyPublishers.ofByteArray(form));
        for (int i = 0; i < headers.length; i += 2) {
            request.setHeader(headers[i], headers[i + 1]);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> upload(String name, byte[] content) throws Exception {
        return send(port, form(file(name, content)));
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code, String detail) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readValue(response.body(), Problem.class)).returns(code, Problem::getCode).returns(detail, Problem::getDetail);
    }

    /** Refused before anything was asked to keep it. */
    private static void assertRefused(HttpResponse<String> response, int status, String detail) {
        assertProblem(response, status, "invalid_request", detail);
        assertThat(TestApi.FILES.calls).isEmpty();
    }

    @Test
    void anUploadedFileIsKeptAsItCame() throws Exception {
        byte[] content = "# 営業時間\r\n\r\n--edg は境界ではありません。\r\n10時から19時です。\r\n".getBytes(UTF_8);

        HttpResponse<String> response = upload("営業 時間.md", content);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(JSON.readValue(response.body(), UploadedFile.class)).isEqualTo(new UploadedFile("file_1", "営業 時間.md",
                (long) content.length, TestApi.StandInFiles.EXPIRES_AT.atOffset(ZoneOffset.UTC)));
        assertThat(TestApi.FILES.calls).containsExactly("keep ten_test/app_test 営業 時間.md");
        assertThat(TestApi.FILES.kept.get("file_1")).isEqualTo(content);
        assertThat(TestApi.FILES.came.format()).isEqualTo(FileFormat.TEXT);
        assertThat(TestApi.FILES.came.hash()).isEqualTo("%064x".formatted(new java.math.BigInteger(1,
                java.security.MessageDigest.getInstance("SHA-256").digest(content))));
        assertThat(TestApi.FILES.came.content()).as("what was on the instance's disk").doesNotExist();
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            C:\\\\Users\\\\a\\\\手引き.txt, 手引き.txt
            'a \\"b\\".txt', 'a "b".txt'
            /home/a/guide.txt, guide.txt
            ../../etc/passwd, passwd
            ' guide.txt ', guide.txt
            """)
    void ofANameWithFoldersTheLastPartIsKept(String sent, String kept) throws Exception {
        assertThat(upload(sent, "text".getBytes(UTF_8)).statusCode()).isEqualTo(201);

        assertThat(TestApi.FILES.came.name()).isEqualTo(kept);
    }

    /** As clients send it that take the form's header for one in plain letters alone (RFC 5987). */
    @Test
    void aNameMayComeInPercentSigns() throws Exception {
        HttpResponse<String> response = send(port, form(part(
                "Content-Disposition: form-data; name=\"file\"; filename*=UTF-8''%E6%89%8B%E5%BC%95%E3%81%8D.txt", "text".getBytes(UTF_8))));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(TestApi.FILES.came.name()).isEqualTo("手引き.txt");
    }

    @Test
    void aNameHas255CharactersAtMost() throws Exception {
        assertThat(upload("𠮷".repeat(255), "text".getBytes(UTF_8)).statusCode()).isEqualTo(201);
        TestApi.FILES.reset();

        assertRefused(upload("𠮷".repeat(256), "text".getBytes(UTF_8)), 400, NAME_RULE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "folder/", "a\tb.txt", "a\u0085b.txt"})
    void aFileHasAProperName(String name) throws Exception {
        assertRefused(upload(name, "text".getBytes(UTF_8)), 400, NAME_RULE);
    }

    @Test
    void aNameInAnotherCharsetIsRefused() throws Exception {
        byte[] name = "手引き.txt".getBytes(Charset.forName("Shift_JIS"));

        assertRefused(send(port, join("--edge\r\nContent-Disposition: form-data; name=\"file\"; filename=\"".getBytes(UTF_8), name,
                "\"\r\n\r\ntext\r\n--edge--\r\n".getBytes(UTF_8))), 400, NAME_RULE);
    }

    static Stream<Arguments> otherForms() {
        byte[] text = "text".getBytes(UTF_8);
        return Stream.of(
                Arguments.of("no field", form()),
                Arguments.of("two files", form(file("a.txt", text), file("b.txt", text))),
                Arguments.of("another field first", form(part("Content-Disposition: form-data; name=\"title\"", text), file("a.txt", text))),
                Arguments.of("another field after", form(file("a.txt", text), part("Content-Disposition: form-data; name=\"title\"", text))),
                Arguments.of("another name", form(part("Content-Disposition: form-data; name=\"files\"; filename=\"a.txt\"", text))),
                Arguments.of("no name of a file", form(part("Content-Disposition: form-data; name=\"file\"", text))),
                Arguments.of("no name at all", form(part("Content-Type: text/plain", text))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("otherForms")
    void aFormHasOneFileAndNothingElse(String what, byte[] form) throws Exception {
        assertRefused(send(port, form), 400, ONE_FIELD);
    }

    static Stream<Arguments> brokenForms() {
        byte[] whole = form(file("a.txt", "text".getBytes(UTF_8)));
        return Stream.of(
                Arguments.of("nothing", new byte[0]),
                Arguments.of("no boundary in it", "text".getBytes(UTF_8)),
                Arguments.of("the end is missing", Arrays.copyOf(whole, whole.length - "\r\n--edge--\r\n".length())),
                Arguments.of("the headers break off", "--edge\r\nContent-Disposition: form-data; na".getBytes(UTF_8)),
                Arguments.of("a line in it that looks like its end", form(file("a.txt", "one\r\n--edge--\r\ntwo".getBytes(UTF_8)))),
                Arguments.of("a line in it that begins as a boundary", form(file("a.txt", "one\r\n--edges\r\ntwo".getBytes(UTF_8)))),
                Arguments.of("something before it", join("x\r\n".getBytes(UTF_8), whole)),
                Arguments.of("something after it", join(whole, "more".getBytes(UTF_8))),
                Arguments.of("two dispositions", form(part("Content-Disposition: form-data; name=\"file\"; filename=\"a.txt\"\r\n"
                        + "Content-Disposition: form-data; name=\"file\"; filename=\"b.txt\"", "text".getBytes(UTF_8)))),
                Arguments.of("too long a header", form(file("a".repeat(20_000), "text".getBytes(UTF_8)))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("brokenForms")
    void aFormThatBreaksOffIsRefused(String what, byte[] form) throws Exception {
        assertRefused(send(port, form), 400, ONE_FIELD);
    }

    @Test
    void whatIsNoFormIsRefused() throws Exception {
        byte[] form = form(file("a.txt", "text".getBytes(UTF_8)));

        for (String type : List.of("application/json", "text/plain", "application/x-www-form-urlencoded")) {
            assertRefused(send(port, form, "Content-Type", type), 415, "A file is uploaded as multipart/form-data");
        }
        assertRefused(send(port, form, "Content-Type", "multipart/form-data"), 400, ONE_FIELD);
    }

    @Test
    void anEmptyFileIsRefused() throws Exception {
        assertRefused(upload("a.txt", new byte[0]), 400, "The file is empty");
    }

    static Stream<Arguments> files() {
        return Stream.of(
                Arguments.of("text", "営業時間".getBytes(UTF_8), FileFormat.TEXT),
                Arguments.of("text with a mark", "\uFEFF営業時間".getBytes(UTF_8), FileFormat.TEXT),
                Arguments.of("Markdown with tags", "# Hours\n<b>10</b>".getBytes(UTF_8), FileFormat.TEXT),
                Arguments.of("Markdown that begins with a tag", "<details><summary>More</summary></details>".getBytes(UTF_8), FileFormat.TEXT),
                Arguments.of("a text on pages", "The tag <html> begins a page".getBytes(UTF_8), FileFormat.TEXT),
                Arguments.of("a page", "<!DOCTYPE html><title>Hours</title>".getBytes(UTF_8), FileFormat.HTML),
                Arguments.of("a page with a mark and a comment", "\uFEFF\n<!-- a -- b -->\n<HTML lang=ja>".getBytes(UTF_8), FileFormat.HTML),
                Arguments.of("a page in XML", "<?xml version=\"1.0\"?>\n<!DOCTYPE html PUBLIC \"x\">".getBytes(UTF_8), FileFormat.HTML),
                Arguments.of("PDF", TestFiles.pdf(List.of("営業時間")), FileFormat.PDF),
                Arguments.of("PDF of other bytes", join("%PDF-1.7\n%".getBytes(UTF_8), new byte[] {-30, -29, 0}), FileFormat.PDF),
                Arguments.of("PDF with something before it", join(new byte[1000], "%PDF-1.7\n".getBytes(UTF_8)), FileFormat.PDF),
                Arguments.of("a text on PDF", "Such a file begins with %PDF-1.7".getBytes(UTF_8), FileFormat.TEXT),
                Arguments.of("Word", TestFiles.docx(TestFiles.paragraph("営業時間")), FileFormat.DOCX),
                Arguments.of("Word with a password", TestFiles.lockedOffice(), FileFormat.DOCX),
                Arguments.of("Word of before 2007", Arrays.copyOf(TestFiles.lockedOffice(), 2048), null),
                Arguments.of("Excel", TestFiles.xlsx(Map.of("料金", TestFiles.row(1, "大人", "子供"))), FileFormat.XLSX),
                Arguments.of("PowerPoint", TestFiles.pptx(TestFiles.box("title", "営業時間")), FileFormat.PPTX),
                Arguments.of("Excel with macros", TestFiles.zip(Map.of("[Content_Types].xml", "<Types><Override PartName=\"/xl/workbook.xml\""
                        + " ContentType=\"application/vnd.ms-excel.sheet.macroEnabled.main+xml\"/></Types>")), null),
                Arguments.of("values with commas under another name", "大人,子供\n500,300".getBytes(UTF_8), FileFormat.TEXT),
                Arguments.of("Word that ends within its first part", brokenOff(TestFiles.docx("")), null),
                Arguments.of("an archive", TestFiles.zip(Map.of("a.txt", "営業時間")), null),
                Arguments.of("RTF", "{\\rtf1 text}".getBytes(UTF_8), null),
                Arguments.of("the start of an archive", new byte[] {'P', 'K', 3, 4, 0, 0}, null),
                Arguments.of("UTF-16", "営業時間".getBytes(java.nio.charset.StandardCharsets.UTF_16), null),
                Arguments.of("Shift_JIS", "営業時間".getBytes(Charset.forName("Shift_JIS")), null),
                Arguments.of("ISO-2022-JP, which is in letters alone", "営業時間".getBytes(Charset.forName("ISO-2022-JP")), null),
                Arguments.of("a byte 0 far inside", join("a".repeat(100_000).getBytes(UTF_8), new byte[1]), null));
    }

    /** The list of an archive's parts stands at its end. Here it says that the first part is shorter than it is. */
    private static byte[] brokenOff(byte[] archive) {
        ByteBuffer file = ByteBuffer.wrap(archive).order(ByteOrder.LITTLE_ENDIAN);
        int list = file.getInt(archive.length - 22 + 16);
        file.putInt(list + 20, 5);
        return archive;
    }

    /** Nothing in such a file tells it from other text. Both are read by programs that take any text, so a name that lies does no harm. */
    @ParameterizedTest
    @ValueSource(strings = {"prices.csv", "PRICES.CSV", "prices.tsv"})
    void aTextIsCsvByItsNameAlone(String name) throws Exception {
        assertThat(upload(name, "大人,子供\n500,300".getBytes(UTF_8)).statusCode()).isEqualTo(201);
        assertThat(TestApi.FILES.came.format()).isEqualTo(FileFormat.CSV);
        TestApi.FILES.reset();

        assertThat(upload(name, "<!DOCTYPE html><title>Hours</title>".getBytes(UTF_8)).statusCode()).isEqualTo(201);
        assertThat(TestApi.FILES.came.format()).isEqualTo(FileFormat.HTML);
    }

    /** Whatever its name says. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("files")
    void theFormatIsSeenByWhatAFileHolds(String what, byte[] content, FileFormat format) throws Exception {
        HttpResponse<String> response = upload("a.pdf", content);

        if (format == null) {
            assertRefused(response, 415, "The engine takes PDF, Word (docx), Excel (xlsx), PowerPoint (pptx), and plain text, CSV, Markdown and HTML in UTF-8, and this file holds something else");
        } else {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
            assertThat(TestApi.FILES.came.format()).isEqualTo(format);
        }
    }

    @Test
    void aFileHas50MiBAtMost() throws Exception {
        byte[] largest = new byte[50 * MIB];
        Arrays.fill(largest, (byte) 'a');
        HttpResponse<String> kept = upload("large.txt", largest);
        assertThat(kept.statusCode()).as(kept.body()).isEqualTo(201);
        assertThat(TestApi.FILES.came.size()).isEqualTo(largest.length);
        TestApi.FILES.reset();

        assertRefused(upload("large.txt", Arrays.copyOf(largest, largest.length + 1)), 413, "A file may have at most 50 MiB");
    }

    /** Refused by what the request says of itself, and then by what comes, before the end of it. */
    @Test
    void aFormThatIsTooLargeIsRefusedBeforeItHasCome() throws Exception {
        for (String length : List.of("Content-Length: 60000000", "Transfer-Encoding: chunked")) {
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(20_000);
                head(socket, length);
                if (length.startsWith("Transfer")) {
                    byte[] chunk = new byte[MIB];
                    Arrays.fill(chunk, (byte) 'a');
                    try {
                        for (int i = 0; i < 51; i++) {
                            socket.getOutputStream().write(join("100000\r\n".getBytes(UTF_8), i == 0 ? start(chunk) : chunk, "\r\n".getBytes(UTF_8)));
                        }
                    } catch (IOException closed) {
                        // It may hang up before it has read all of this.
                    }
                }
                assertThat(firstLine(socket)).contains(" 413 ");
            }
        }
        assertThat(TestApi.FILES.calls).isEmpty();
    }

    /** The chunk with the start of a form in the place of its first bytes. */
    private static byte[] start(byte[] chunk) {
        byte[] start = "--edge\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.txt\"\r\n\r\n".getBytes(UTF_8);
        byte[] first = chunk.clone();
        System.arraycopy(start, 0, first, 0, start.length);
        return first;
    }

    private static void head(Socket socket, String length) throws IOException {
        socket.getOutputStream().write(("POST /v1/files HTTP/1.1\r\nHost: a\r\nAuthorization: " + TestApi.AUTHORIZATION
                + "\r\nContent-Type: multipart/form-data; boundary=edge\r\n" + length + "\r\n\r\n").getBytes(UTF_8));
    }

    private static String firstLine(Socket socket) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int b = socket.getInputStream().read(); b >= 0 && b != '\n'; b = socket.getInputStream().read()) {
            line.append((char) b);
        }
        return line.toString();
    }

    /** One that keeps coming a little at a time, and one that stops. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFileThatComesTooSlowlyIsRefused(boolean coming) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", TestApi.port(small))) {
            socket.setSoTimeout(20_000);
            head(socket, "Content-Length: 100000");
            socket.getOutputStream().write(start(new byte[200]));
            for (int i = 0; coming && i < 11; i++) {
                Thread.sleep(200);
                try {
                    socket.getOutputStream().write('a');
                } catch (IOException closed) {
                    break;
                }
            }
            assertThat(firstLine(socket)).contains(" 408 ");
        }
        assertThat(TestApi.FILES.calls).isEmpty();
    }

    /** What one tenant's uploads hold of the disk is bounded, and is free again once each request has ended. */
    @Test
    void theFilesOnTheDiskAreBounded() throws Exception {
        byte[] large = form(file("a.txt", "a".repeat(5 * MIB).getBytes(UTF_8)));
        HttpResponse<String> refused = send(TestApi.port(small), large);
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(429);
        assertThat(refused.headers().firstValue("Retry-After")).isPresent();
        assertThat(TestApi.FILES.calls).isEmpty();

        byte[] fits = form(file("a.txt", "a".repeat(MIB).getBytes(UTF_8)));
        for (int i = 0; i < 5; i++) {
            assertThat(send(TestApi.port(small), fits).statusCode()).isEqualTo(201);
        }
    }

    @Test
    void whenTheApplicationsFilesAreFullNoneIsKept() throws Exception {
        TestApi.FILES.full = true;

        assertProblem(upload("a.txt", "text".getBytes(UTF_8)), 422, "knowledge_limit_exceeded", "With this file the application's files would have "
                + "10737418241 bytes, and they may have 10737418240, so it was not kept. Remove documents that came as files first");
        assertThat(TestApi.FILES.came.content()).doesNotExist();
    }

    @Test
    void whenTheStorageIsDownTheSameMayComeAgain() throws Exception {
        TestApi.FILES.down = true;
        HttpResponse<String> response = upload("a.txt", "text".getBytes(UTF_8));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
        assertThat(response.headers().firstValue("Retry-After")).isPresent();
        assertThat(response.body()).doesNotContain("storage");
        assertThat(TestApi.FILES.came.content()).doesNotExist();
    }

    /** Nothing of its body is kept on the disk for whoever may not upload. */
    @Test
    void onlyAServerKeyUploads() throws Exception {
        byte[] form = form(file("a.txt", "text".getBytes(UTF_8)));

        assertThat(send(port, form, "Authorization", "Bearer " + TestApi.sessionToken("eu_1")).statusCode()).isEqualTo(403);
        assertThat(send(port, form, "Authorization", "Bearer aie_test_dev_nobody").statusCode()).isEqualTo(401);
        assertThat(TestApi.FILES.calls).isEmpty();
    }

    private static HttpResponse<String> push(String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + FAQ))
                .header("Authorization", TestApi.AUTHORIZATION).header("Content-Type", "application/json").timeout(Duration.ofSeconds(20))
                .PUT(BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void anUploadedFileIsPushedAsADocument() throws Exception {
        upload("a.txt", "text".getBytes(UTF_8));

        HttpResponse<String> response = push("""
                {"title":"営業時間","file_id":"file_1","acl":["public"]}""");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(TestApi.DOCUMENTS.pushed).returns("file_1", pushed -> pushed.fileId()).returns(null, pushed -> pushed.text())
                .returns("営業時間", pushed -> pushed.title());
    }

    @Test
    void aFileThatIsNotThereIsNotFound() throws Exception {
        assertProblem(push("""
                {"title":"営業時間","file_id":"file_2","acl":["public"]}"""), 404, "not_found", "There is no such file for this document:"
                + " none was uploaded under this file_id, its 24 hours are over, or another document has taken it");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            "acl":["public"]                                                | the body must have exactly one of content and file_id
            "acl":["public"],"content":"text","file_id":"file_1"            | the body must have exactly one of content and file_id
            "acl":["public"],"format":"html","file_id":"file_1"             | format goes with content alone: what a file is written in the engine sees by itself
            """)
    void aPushHasItsTextOrAFile(String rest, String detail) throws Exception {
        assertProblem(push("{\"title\":\"営業時間\"," + rest.strip() + "}"), 400, "invalid_request", detail);
        assertThat(TestApi.DOCUMENTS.calls).isEmpty();
    }

    /** Point 142: how much room is left. */
    @Test
    void theUsageTellsTheFilesBytes() throws Exception {
        upload("a.txt", "text".getBytes(UTF_8));

        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/v1/knowledge-usage")).header("Authorization", TestApi.AUTHORIZATION).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.body()).contains("\"files\":{\"limit\":10737418240,\"used\":4}");
    }
}
