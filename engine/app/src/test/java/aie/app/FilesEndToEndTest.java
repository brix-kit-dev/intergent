package aie.app;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import aie.adapters.blobs3.S3Blobs;
import aie.adapters.blobs3.TestStorage;
import aie.adapters.parsertika.TestFiles;
import aie.adapters.parsertika.TestParser;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.TestDatabase;
import aie.core.tenancy.api.Provisioning;
import aie.core.tenancy.internal.DatabaseProvisioning;
import aie.http.api.model.Document;
import aie.http.api.model.Job;
import aie.http.api.model.UploadedFile;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/** Point 170 from end to end: an api and a worker as they run, a real database, and a real storage of files. */
@Testcontainers
@ExtendWith(QuietOutput.class)
class FilesEndToEndTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration SOON = Duration.ofSeconds(30);

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();
    @Container
    private static final GenericContainer<?> STORAGE = TestStorage.container();

    @Container
    private static final GenericContainer<?> PARSER = TestParser.container();

    @TempDir
    private static Path directory;
    private static ConfigurableApplicationContext api;
    private static ConfigurableApplicationContext worker;
    private static S3Blobs storage;
    private static int port;
    private static String tenant;
    private static String key;

    @BeforeAll
    static void start() throws IOException, InterruptedException, SQLException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        storage = new S3Blobs(TestStorage.settings(STORAGE), () -> false);
        List<String> both = new ArrayList<>(TestStorage.arguments(STORAGE));
        both.addAll(List.of("--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.app.password=" + TestDatabase.APP_PASSWORD,
                TestApi.REGION_SETTING, TestApi.BUDGET_SETTING));
        api = ApiRole.start(Stream.concat(both.stream(), Stream.of("--server.port=0", TestApi.SESSION_KEY_SETTING,
                TestApi.ANTHROPIC_ADDRESS_SETTING, TestApi.AUDIT_KEY_SETTING, TestApi.MODEL_KEYS_KEY_SETTING)).toArray(String[]::new));
        port = TestApi.port(api);
        Provisioning provisioning = new DatabaseProvisioning(PgRuntime.connect(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD));
        tenant = provisioning.createTenant("jp1", null);
        String application = provisioning.createApplication(tenant, "test", "internal");
        key = provisioning.createKey(tenant, application).key();
        addOldFile(application);
        worker = WorkerRole.start(Stream.concat(both.stream(), Stream.of("--role=worker", "--engine.parser.url=" + TestParser.address(PARSER)))
                .toArray(String[]::new));
    }

    /** One that no document took within its day, for the worker to remove as it starts. */
    private static void addOldFile(String application) throws IOException, SQLException {
        storage.put(tenant, "file_old", Files.writeString(directory.resolve("old"), "old"));
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.knowledge_files
                    (file_id, tenant_id, application_id, name, format, size, content_hash, stored_at, expires_at)
                VALUES ('file_old', '%s', '%s', 'old.txt', 'text', 3, repeat('a', 64), now(), now() - interval '1 day')
                """.formatted(tenant, application));
    }

    @AfterAll
    static void stop() {
        Stream.of(worker, api, storage).filter(each -> each != null).forEach(each -> {
            try {
                each.close();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static HttpResponse<String> send(String method, String path, String type, byte[] body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + key).timeout(Duration.ofSeconds(60))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofByteArray(body));
        if (type != null) {
            request.header("Content-Type", type);
        }
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> upload(String boundary, String name, byte[] content, String... headers) throws Exception {
        ByteArrayOutputStream form = new ByteArrayOutputStream();
        form.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + name
                + "\"\r\nContent-Type: text/html\r\n\r\n").getBytes(UTF_8));
        form.writeBytes(content);
        form.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(UTF_8));
        return send("POST", "/v1/files", "multipart/form-data; boundary=" + boundary, form.toByteArray(), headers);
    }

    private static HttpResponse<String> upload(String boundary, String name, String content, String... headers) throws Exception {
        return upload(boundary, name, content.getBytes(UTF_8), headers);
    }

    private static String uploaded(String name, String content) throws Exception {
        return uploaded(name, content.getBytes(UTF_8));
    }

    private static String uploaded(String name, byte[] content) throws Exception {
        HttpResponse<String> response = upload("edge", name, content);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readValue(response.body(), UploadedFile.class).getFileId();
    }

    /** The job's end, of the document pushed from this file. */
    private static Job takenIn(String id, String fileId) throws Exception {
        HttpResponse<String> pushed = send("PUT", "/v1/knowledge-bases/default/documents/" + id, "application/json",
                "{\"title\":\"Hours\",\"file_id\":\"%s\",\"acl\":[\"public\"]}".formatted(fileId).getBytes(UTF_8));
        assertThat(pushed.statusCode()).as(pushed.body()).isEqualTo(202);
        String job = "/v1/jobs/" + JSON.readValue(pushed.body(), Document.class).getJobId();
        return await().atMost(SOON).until(() -> JSON.readValue(send("GET", job, null, null).body(), Job.class),
                ended -> ended.getFinishedAt() != null);
    }

    private static String found(String query) throws Exception {
        return send("POST", "/v1/retrieve", "application/json", "{\"query\":\"%s\"}".formatted(query).getBytes(UTF_8)).body();
    }

    private static boolean isStored(String fileId) throws IOException {
        Optional<InputStream> file = storage.open(tenant, fileId);
        if (file.isPresent()) {
            file.get().close();
        }
        return file.isPresent();
    }

    /** Uploaded, pushed, taken in, found, and after the document's removal gone: from the database and from the storage. */
    @Test
    void anUploadedFileIsFoundAndGoesWithItsDocument() throws Exception {
        String file = uploaded("hours.md", "# Opening hours\n\nThe lighthouse opens at ten.\n");
        assertThat(isStored(file)).isTrue();
        assertThat(found("When does the lighthouse open?")).doesNotContain("opens at ten");

        assertThat(takenIn("lighthouse", file).getStatus()).isEqualTo("succeeded");
        assertThat(found("When does the lighthouse open?")).contains("The lighthouse opens at ten.").contains("lighthouse");

        assertThat(send("DELETE", "/v1/knowledge-bases/default/documents/lighthouse", null, null).statusCode()).isEqualTo(204);
        assertThat(found("When does the lighthouse open?")).doesNotContain("opens at ten");
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.jobs_scheduled_tasks SET execution_time = now() WHERE task_name = 'remove-unused-files'");
        await().atMost(SOON).until(() -> !isStored(file));
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT file_id FROM engine.knowledge_files WHERE file_id = '" + file + "'")).isEmpty();
    }

    /** A page with a picture inside it, as some programs write them, which are most of it. */
    @Test
    void aLargePageIsTakenIn() throws Exception {
        String file = uploaded("map.html", "<!doctype html><main><h1>The way</h1><p>From the harbour, turn left.</p><img alt=\"A map\" src=\""
                + "data:image/png;base64," + "iVBORw0K".repeat(3 * 1024 * 1024) + "\"></main>");

        assertThat(takenIn("way", file).getStatus()).isEqualTo("succeeded");
        assertThat(found("From the harbour, where do I turn?")).contains("turn left").doesNotContain("iVBORw0K");
    }

    @Test
    void aFileWithNothingToReadSaysSo() throws Exception {
        Job job = takenIn("empty", uploaded("empty.txt", " \n "));

        assertThat(job).returns("failed", Job::getStatus);
        assertThat(job.getErrorCode()).hasToString("file_unreadable");
    }

    /** As PDF and as Word, each through the container that reads them. */
    @Test
    void whatAPdfAndAWordFileSayIsFound() throws Exception {
        assertThat(takenIn("lift", uploaded("lift.pdf", TestFiles.pdf(List.of("館内のエレベーターは、点検のため火曜日の午前", "中は止まります。"), List.of("The lift carries nine people."))))
                .getStatus()).isEqualTo("succeeded");
        assertThat(found("エレベーターはいつ止まりますか")).contains("火曜日の午前中は止まります。");
        assertThat(found("How many people does the lift carry?")).contains("nine people");

        assertThat(takenIn("parking", uploaded("parking.docx", TestFiles.docx("<w:p><w:pPr><w:pStyle w:val=\"H1\"/></w:pPr><w:r><w:t>Parking</w:t></w:r></w:p>"
                + "<w:tbl><w:tr><w:tc>" + TestFiles.paragraph("Motorcycle") + "</w:tc><w:tc>" + TestFiles.paragraph("400 yen") + "</w:tc></w:tr></w:tbl>")))
                .getStatus()).isEqualTo("succeeded");
        assertThat(found("How much is it to park a motorcycle?")).contains("# Parking", "Motorcycle | 400 yen");
    }

    /** One page has its words in the file, and of the other one sees them alone. */
    @Test
    void whatOneSeesOnAScannedPageIsFound() throws Exception {
        assertThat(takenIn("classes", uploaded("classes.pdf", TestFiles.pdf(List.of("The pottery kiln stands behind the shop."),
                List.of(TestFiles.picture("across.png", TestFiles.WHOLE_PAGE)))))).returns("succeeded", Job::getStatus);

        assertThat(found("陶芸教室は何時に始まりますか")).contains("陶芸教室は毎週土曜日の午前十時に始まります。エプロンとタオルをお持ちください。");
        assertThat(found("Where is the kiln?")).contains("The pottery kiln stands behind the shop.");
    }

    /** The rows that searches find have their header above them, however far down the sheet they are. */
    @Test
    void whatSheetsAndSlidesSayIsFound() throws Exception {
        String rows = IntStream.rangeClosed(2, 150).mapToObj(row -> TestFiles.row(row, "Locker " + row, "Floor " + row / 50, TestFiles.number("#,##0\"円\"", row * 10)))
                .collect(Collectors.joining());
        assertThat(takenIn("lockers", uploaded("lockers.xlsx", TestFiles.xlsx(Map.of("Lockers", TestFiles.row(1, "Name", "Place", "Price per day") + rows))))
                .getStatus()).isEqualTo("succeeded");
        assertThat(found("What does Locker 137 cost?")).contains("# Lockers\\nName | Place | Price per day\\n--- | --- | ---\\n", "Locker 137 | Floor 2 | 1,370円");

        assertThat(takenIn("umbrellas", uploaded("umbrellas.csv", "色,貸し出し\n紺,\"1日,200円\"\n")).getStatus()).isEqualTo("succeeded");
        assertThat(found("紺の傘の貸し出しはいくらですか")).contains("色 | 貸し出し\\n--- | ---\\n紺 | 1日,200円");

        assertThat(takenIn("fire", uploaded("fire.pptx", TestFiles.pptx(TestFiles.box("body", "避難階段は東側にあります。") + TestFiles.box("title", "火災のとき"))))
                .getStatus()).isEqualTo("succeeded");
        assertThat(found("避難階段はどこですか")).contains("# 火災のとき", "避難階段は東側にあります。", "Say hello.").doesNotContain("Is this so?");
    }

    @Test
    void aFileWithAPasswordSaysSo() throws Exception {
        for (byte[] locked : List.of(TestFiles.lockedPdf(), TestFiles.lockedOffice())) {
            assertThat(takenIn("locked", uploaded("locked", locked)).getErrorCode()).hasToString("file_encrypted");
        }
    }

    /** The boundary is the client's own each time, so what the file holds and its name stand for the request. */
    @Test
    void theSameUploadAgainIsTheSameFile() throws Exception {
        HttpResponse<String> first = upload("one", "a.txt", "text", "Idempotency-Key", "k-1");
        HttpResponse<String> again = upload("two", "a.txt", "text", "Idempotency-Key", "k-1");
        HttpResponse<String> other = upload("one", "a.txt", "test", "Idempotency-Key", "k-1");
        HttpResponse<String> renamed = upload("one", "b.txt", "text", "Idempotency-Key", "k-1");

        assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
        assertThat(again).returns(201, HttpResponse::statusCode).returns(first.body(), HttpResponse::body);
        for (HttpResponse<String> refused : List.of(other, renamed)) {
            assertThat(refused.statusCode()).isEqualTo(422);
            assertThat(refused.body()).contains("idempotency_key_reused");
        }
    }

    @Test
    void aFileThatNobodyTookIsRemoved() {
        await().atMost(SOON).until(() -> !isStored("file_old"));
        await().atMost(SOON).untilAsserted(() -> assertThat(TestDatabase.firstColumn(DATABASE,
                "SELECT file_id FROM engine.knowledge_files WHERE file_id = 'file_old'")).isEmpty());
    }
}
