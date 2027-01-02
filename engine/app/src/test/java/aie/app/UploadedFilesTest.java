package aie.app;

import static aie.modules.knowledge.api.KnowledgeBases.DEFAULT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.pagetext.PageText;
import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.PgSearch;
import aie.adapters.storepg.TestDatabase;
import aie.core.jobs.api.Jobs;
import aie.core.jobs.api.Jobs.Status;
import aie.core.jobs.internal.DatabaseJobs;
import aie.core.jobs.internal.JobRunner;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.internal.DatabaseApplications;
import aie.core.trust.api.DataClass;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.Documents.Content;
import aie.modules.knowledge.api.Documents.Document;
import aie.modules.knowledge.api.Documents.Pushed;
import aie.modules.knowledge.api.FileFormat;
import aie.modules.knowledge.api.UploadedFiles;
import aie.modules.knowledge.api.UploadedFiles.Kept;
import aie.modules.knowledge.api.UploadedFiles.Upload;
import aie.modules.knowledge.api.UploadedFiles.UploadedFile;
import aie.modules.knowledge.internal.DatabaseDocuments;
import aie.modules.knowledge.internal.DatabaseFiles;
import aie.modules.knowledge.internal.DocumentIngestion;
import aie.modules.knowledge.internal.FileTexts;
import aie.ports.BlobException;
import aie.ports.ParserPort.Parsed;
import aie.ports.ParserPort.Reason;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Uploaded files on the real scripts as engine_app (point 170): who may use one, what a push makes of it, and when it goes. The
 * storage is a stand-in that a test may bring down; FilesEndToEndTest has a real one.
 */
@Testcontainers
class UploadedFilesTest {

    private static final Owner CALLER = new Owner("key_a", "ten_a", "app_a");
    private static final Owner SAME_TENANT = new Owner("key_a2", "ten_a", "app_a2");
    private static final Owner OTHER_TENANT = new Owner("key_b", "ten_b", "app_b");

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase database;

    private final List<String[]> scheduled = Collections.synchronizedList(new ArrayList<>());
    private final Jobs jobs = new DatabaseJobs(database, (tenantId, jobId, ahead, line) -> scheduled.add(new String[] {tenantId, jobId, line.name()}));
    private final Documents documents = new DatabaseDocuments(database, jobs, new DatabaseApplications(database), DataClass.INTERNAL);
    private final StandInBlobs blobs = new StandInBlobs();
    private final StandInParser parser = new StandInParser();
    private final DatabaseFiles files = new DatabaseFiles(database, blobs);
    private final JobRunner runner = new JobRunner(database, List.of(new DocumentIngestion(database, new PgSearch(database), String::length,
            Optional.empty(), new FileTexts(blobs, parser, PageText::of))));
    @TempDir
    private Path directory;

    @BeforeAll
    static void createRolesAndMigrate() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        database = new PgDatabase(new DriverManagerDataSource(DATABASE.getJdbcUrl(), "engine_app", TestDatabase.APP_PASSWORD),
                Duration.ofSeconds(30));
    }

    @BeforeEach
    void startWithTwoApplicationsOfOneTenantAndOneOfAnother() throws SQLException {
        sql("""
                DELETE FROM engine.knowledge_documents;
                DELETE FROM engine.knowledge_files;
                TRUNCATE engine.tenancy_tenants, engine.jobs_jobs CASCADE;
                INSERT INTO engine.tenancy_tenants (tenant_id, cell_id) VALUES ('ten_a', 'jp1'), ('ten_b', 'jp1');
                INSERT INTO engine.tenancy_applications (application_id, tenant_id, environment, api_version, default_data_class)
                VALUES ('app_a', 'ten_a', 'test', '2026-11-05', 'internal'), ('app_a2', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_b', 'ten_b', 'test', '2026-11-05', 'internal');
                """);
    }

    private static void sql(String script) throws SQLException {
        TestDatabase.asAdmin(DATABASE, script);
    }

    private static List<String> rows(String query) throws SQLException {
        return TestDatabase.firstColumn(DATABASE, query);
    }

    private Kept upload(Owner caller, String text) {
        try {
            byte[] content = text.getBytes(UTF_8);
            Path file = Files.write(Files.createTempFile(directory, "upload", null), content);
            return files.keep(caller, new Upload("a.txt", FileFormat.of(file, "a.txt").orElseThrow(), content.length,
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)), file));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String uploaded(String text) {
        return ((Kept.Done) upload(CALLER, text)).file().id();
    }

    private Pushed push(Owner caller, String id, String title, String fileId) {
        return documents.push(caller, DEFAULT, id, new Content(title, null, fileId, null, null, null, List.of("public"), Map.of()));
    }

    private Document pushed(String id, String title, String fileId) {
        return ((Pushed.Taken) push(CALLER, id, title, fileId)).document();
    }

    private Document pushedText(String id, String text) {
        return ((Pushed.Taken) documents.push(CALLER, DEFAULT, id, new Content("Hours", text, null, null, null, List.of("public"), Map.of())))
                .document();
    }

    /** Runs every job handed over so far, once. */
    private List<Optional<Duration>> runJobs() {
        List<String[]> due = List.copyOf(scheduled);
        scheduled.clear();
        return due.stream().map(job -> runner.run(job[0], job[1])).toList();
    }

    private Jobs.Job job(Document document) {
        return jobs.find(CALLER, document.jobId()).orElseThrow();
    }

    /** What searches would find, whoever's it is. */
    private static List<String> searchable() throws SQLException {
        return rows("""
                SELECT d.external_id || ' v' || c.version || ': ' || c.content FROM engine.knowledge_chunks c
                JOIN engine.knowledge_documents d USING (tenant_id, document_id) WHERE c.version = d.searchable_version ORDER BY 1
                """);
    }

    /** Which files there are a row of, each with the document's versions that are made of it. */
    private static List<String> kept() throws SQLException {
        return rows("""
                SELECT f.file_id || coalesce(' of ' || min(d.external_id) || ' ' || string_agg('v' || v.version, ', ' ORDER BY v.version), '')
                FROM engine.knowledge_files f LEFT JOIN engine.knowledge_document_versions v USING (tenant_id, file_id)
                LEFT JOIN engine.knowledge_documents d USING (tenant_id, document_id) GROUP BY f.file_id ORDER BY 1
                """);
    }

    private void assertNothingIsKept() throws SQLException {
        assertThat(kept()).isEmpty();
        assertThat(blobs.files).isEmpty();
        assertThat(files.size(CALLER)).isZero();
    }

    @Test
    void anUploadedFileIsADocumentOnceItIsPushed() throws SQLException {
        Instant before = Instant.now();
        UploadedFile file = ((Kept.Done) upload(CALLER, "\uFEFFOpen from ten.")).file();
        assertThat(file).returns("a.txt", UploadedFile::name).returns(17L, UploadedFile::size);
        assertThat(file.expiresAt()).isBetween(before.plus(Duration.ofHours(23)), before.plus(Duration.ofHours(25)));
        assertThat(files.size(CALLER)).isEqualTo(17);

        Document document = pushed("faq", "Hours", file.id());
        assertThat(document).returns(1, Document::version).returns(1, Document::pieces).returns(false, Document::isSearchable);
        assertThat(searchable()).isEmpty();
        runJobs();

        assertThat(job(document).status()).isEqualTo(Status.SUCCEEDED);
        assertThat(searchable()).as("without the mark at the start of the file").containsExactly("faq v1: Open from ten.");
        assertThat(kept()).containsExactly(file.id() + " of faq v1");
        assertThat(files.removeUnused("ten_a")).isZero();
        assertThat(blobs.files).containsOnlyKeys("ten_a/" + file.id());
    }

    @Test
    void ofAPageItsTextIsTakenIn() throws SQLException {
        pushed("faq", "Hours", uploaded("<!doctype html><nav>Menu</nav><main><p>Open from <b>ten</b>.</p></main>"));
        runJobs();

        assertThat(searchable()).containsExactly("faq v1: Open from ten.");
    }

    /** And nothing of such a push stays, not even a job that looks for it. */
    @Test
    void aFileIsItsApplicationsAlone() throws SQLException {
        String file = uploaded("Open from ten.");

        for (Owner other : List.of(SAME_TENANT, OTHER_TENANT)) {
            assertThat(push(other, "faq", "Hours", file)).isInstanceOf(Pushed.NoFile.class);
        }
        assertThat(push(CALLER, "faq", "Hours", "file_none")).isInstanceOf(Pushed.NoFile.class);

        assertThat(rows("SELECT external_id FROM engine.knowledge_documents")).isEmpty();
        assertThat(scheduled).isEmpty();
        assertThat(files.size(SAME_TENANT)).isZero();
        assertThat(kept()).containsExactly(file);
    }

    @Test
    void aFileIsForOneDocumentAlone() throws SQLException {
        String file = uploaded("Open from ten.");
        pushed("faq", "Hours", file);

        assertThat(push(CALLER, "other", "Hours", file)).isInstanceOf(Pushed.NoFile.class);

        assertThat(kept()).containsExactly(file + " of faq v1");
        assertThat(rows("SELECT external_id FROM engine.knowledge_documents")).containsExactly("faq");
    }

    /** Both found the file free, so the database decides which has it, and the other's push leaves nothing. */
    @Test
    void oneOfTwoDocumentsThatTakeAFileAtOnceHasIt() throws Exception {
        for (int round = 0; round < 5; round++) {
            startWithTwoApplicationsOfOneTenantAndOneOfAnother();
            scheduled.clear();
            String file = uploaded("Open from ten.");
            CyclicBarrier together = new CyclicBarrier(2);
            List<Pushed> outcomes = new ArrayList<>();
            try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
                List<Future<Pushed>> both = Stream.of("one", "two").map(id -> threads.submit(() -> {
                    together.await(10, TimeUnit.SECONDS);
                    return push(CALLER, id, "Hours", file);
                })).toList();
                for (Future<Pushed> each : both) {
                    outcomes.add(each.get(20, TimeUnit.SECONDS));
                }
            }
            runJobs();

            assertThat(outcomes).hasOnlyElementsOfTypes(Pushed.Taken.class, Pushed.NoFile.class).hasAtLeastOneElementOfType(Pushed.Taken.class)
                    .hasAtLeastOneElementOfType(Pushed.NoFile.class);
            assertThat(searchable()).hasSize(1);
            assertThat(rows("SELECT external_id FROM engine.knowledge_documents")).hasSize(1);
            assertThat(rows("SELECT status FROM engine.jobs_jobs WHERE status NOT IN ('succeeded', 'canceled')")).isEmpty();
        }
    }

    @Test
    void theSamePushedAgainIsNotDoneAgain() throws SQLException {
        String file = uploaded("Open from ten.");
        pushed("faq", "Hours", file);
        runJobs();

        assertThat(pushed("faq", "Hours", file).version()).isOne();

        assertThat(scheduled).isEmpty();
        assertThat(kept()).containsExactly(file + " of faq v1");
    }

    /** As a host that goes on sending the newer one must find it tomorrow too, and nothing else may take it. */
    @Test
    void aFileThatHoldsTheSameTakesThePlaceOfTheOneBefore() throws SQLException {
        String first = uploaded("Open from ten.");
        pushed("faq", "Hours", first);
        runJobs();
        String second = uploaded("Open from ten.");

        assertThat(pushed("faq", "Hours", second).version()).isOne();
        assertThat(scheduled).isEmpty();
        assertThat(kept()).containsExactlyInAnyOrder(first, second + " of faq v1");
        assertThat(push(CALLER, "other", "Hours", second)).isInstanceOf(Pushed.NoFile.class);
        assertThat(push(CALLER, "faq", "Hours", first)).as("the one that was given up").isInstanceOf(Pushed.NoFile.class);
        sql("UPDATE engine.knowledge_files SET expires_at = now() - interval '1 day'");
        assertThat(files.removeUnused("ten_a")).isOne();

        assertThat(pushed("faq", "Hours", second).version()).isOne();
        assertThat(blobs.files).containsOnlyKeys("ten_a/" + second);
    }

    /** Else two documents would have one file, and the one that is removed first would take it from the other. */
    @Test
    void theSameInAFileOfAnotherDocumentsIsRefused() throws SQLException {
        pushed("faq", "Hours", uploaded("Open from ten."));
        String others = uploaded("Open from ten.");
        pushed("other", "Hours", others);

        assertThat(push(CALLER, "faq", "Hours", others)).isInstanceOf(Pushed.NoFile.class);

        assertThat(kept()).contains(others + " of other v1").hasSize(2);
    }

    /** Both versions are made of it, and searches find the one before until the newer is taken in. */
    @Test
    void aFileGoesOverToTheNextVersion() throws SQLException {
        String file = uploaded("Open from ten.");
        pushed("faq", "Hours", file);
        runJobs();

        Document next = pushed("faq", "Opening hours", file);
        assertThat(next.version()).isEqualTo(2);
        assertThat(kept()).containsExactly(file + " of faq v1, v2");
        assertThat(searchable()).containsExactly("faq v1: Open from ten.");
        files.removeUnused("ten_a");
        runJobs();

        assertThat(searchable()).containsExactly("faq v2: Open from ten.");
        assertThat(kept()).containsExactly(file + " of faq v2");
    }

    /** Searches find it still, and nothing else has what the host sent of it. */
    @Test
    void theFileOfTheVersionInUseStaysWhateverIsPushedAfter() throws SQLException {
        String inUse = uploaded("Open from ten.");
        pushed("faq", "Hours", inUse);
        runJobs();
        pushed("faq", "Opening hours", inUse);
        String next = uploaded(" ");
        pushed("faq", "Hours", next);
        runJobs();

        assertThat(files.removeUnused("ten_a")).isZero();
        assertThat(kept()).containsExactlyInAnyOrder(inUse + " of faq v1", next + " of faq v3");
        assertThat(searchable()).containsExactly("faq v1: Open from ten.");
        pushed("faq", "Hours", inUse);
        runJobs();
        assertThat(searchable()).containsExactly("faq v4: Open from ten.");
    }

    /** A document has two files at most: that of the version in use, and that of the one to come. */
    @Test
    void theFileOfAnOlderVersionGoes() throws SQLException {
        String first = uploaded("Open from ten.");
        pushed("faq", "Hours", first);
        runJobs();
        String second = uploaded("Open from eleven.");
        pushed("faq", "Hours", second);
        String third = uploaded("Open from twelve.");
        pushed("faq", "Hours", third);

        assertThat(files.removeUnused("ten_a")).as("that of version 2, which was never in use").isOne();
        assertThat(kept()).containsExactlyInAnyOrder(first + " of faq v1", third + " of faq v3");
        assertThat(push(CALLER, "faq", "Hours", second)).as("one that was overtaken").isInstanceOf(Pushed.NoFile.class);
        runJobs();
        assertThat(files.removeUnused("ten_a")).isOne();

        assertThat(searchable()).containsExactly("faq v3: Open from twelve.");
        assertThat(blobs.files).containsOnlyKeys("ten_a/" + third);

        pushedText("faq", "Closed.");
        runJobs();
        assertThat(files.removeUnused("ten_a")).isOne();
        assertThat(searchable()).containsExactly("faq v4: Closed.");
        assertNothingIsKept();
    }

    @Test
    void theFileOfARemovedDocumentGoes() throws SQLException {
        pushed("faq", "Hours", uploaded("Open from ten."));
        runJobs();

        assertThat(documents.remove(CALLER, DEFAULT, "faq")).isTrue();
        assertThat(files.removeUnused("ten_b")).isZero();
        assertThat(files.removeUnused("ten_a")).isOne();

        assertNothingIsKept();
    }

    @Test
    void aFileThatNoDocumentTakesGoesAfterADay() throws SQLException {
        String file = uploaded("Open from ten.");
        sql("UPDATE engine.knowledge_files SET expires_at = now() - interval '9 minutes'");

        assertThat(push(CALLER, "faq", "Hours", file)).isInstanceOf(Pushed.NoFile.class);
        assertThat(files.removeUnused("ten_a")).as("while a push from just before may be under way").isZero();
        sql("UPDATE engine.knowledge_files SET expires_at = now() - interval '11 minutes'");
        assertThat(files.removeUnused("ten_a")).isOne();

        assertNothingIsKept();
    }

    /** The instance stopped between the row and the storage's answer. */
    @Test
    void aFileThatHasNotComeWholeIsNobodysToUse() throws SQLException {
        String file = uploaded("Open from ten.");
        sql("UPDATE engine.knowledge_files SET stored_at = NULL");

        assertThat(push(CALLER, "faq", "Hours", file)).isInstanceOf(Pushed.NoFile.class);
        sql("UPDATE engine.knowledge_files SET expires_at = now() - interval '1 day'");
        assertThat(files.removeUnused("ten_a")).isOne();

        assertNothingIsKept();
    }

    @Test
    void aFileThatTheStorageDoesNotTakeIsNotKept() throws SQLException {
        blobs.down = true;
        assertThat(upload(CALLER, "Open from ten.")).isInstanceOf(Kept.NoStorage.class);

        String file = rows("SELECT file_id FROM engine.knowledge_files WHERE expires_at <= now()").getFirst();
        assertThat(push(CALLER, "faq", "Hours", file)).isInstanceOf(Pushed.NoFile.class);
        blobs.down = false;
        sql("UPDATE engine.knowledge_files SET expires_at = expires_at - interval '10 minutes'");
        files.removeUnused("ten_a");

        assertNothingIsKept();
    }

    /** Else a file would stay in the storage that nothing knows of. */
    @Test
    void aFileThatTheStorageDoesNotRemoveIsLeftToTheNextRun() throws SQLException {
        String file = uploaded("Open from ten.");
        sql("UPDATE engine.knowledge_files SET expires_at = now() - interval '1 day'");
        blobs.down = true;

        assertThatThrownBy(() -> files.removeUnused("ten_a")).isInstanceOf(BlobException.class);
        assertThat(kept()).containsExactly(file);

        blobs.down = false;
        assertThat(files.removeUnused("ten_a")).isOne();
        assertNothingIsKept();
    }

    /** One that the storage never removes may not keep all the others there. */
    @Test
    void aFileThatTheStorageHoldsOnToIsNotInTheWayOfOthers() throws SQLException {
        String held = uploaded("Open from ten.");
        uploaded("Open from eleven.");
        blobs.held = held;
        sql("UPDATE engine.knowledge_files SET expires_at = now() - interval '1 day'");

        for (int run = 0; run < 60 && kept().size() > 1; run++) {
            try {
                files.removeUnused("ten_a");
            } catch (BlobException stuck) {
                // The next run may come to the other first.
            }
        }

        assertThat(kept()).containsExactly(held);
        assertThat(blobs.files).containsOnlyKeys("ten_a/" + held);
    }

    @Test
    void anApplicationsFilesHave10GiBInAll() throws SQLException {
        sql("""
                INSERT INTO engine.knowledge_files (file_id, tenant_id, application_id, name, format, size, content_hash, expires_at)
                SELECT 'file_' || n, 'ten_a', 'app_a', 'a.txt', 'text', CASE n WHEN 205 THEN 41943040 - 3 ELSE 52428800 END, repeat('a', 64),
                    now() + interval '1 day' FROM generate_series(1, 205) n
                """);

        assertThat(upload(CALLER, "four")).isEqualTo(new Kept.OverLimit(UploadedFiles.MAX_IN_ALL + 1));
        assertThat(blobs.files).isEmpty();
        assertThat(upload(SAME_TENANT, "four")).isInstanceOf(Kept.Done.class);
        assertThat(upload(CALLER, "two")).isInstanceOf(Kept.Done.class);
        assertThat(files.size(CALLER)).isEqualTo(UploadedFiles.MAX_IN_ALL);
    }

    static Stream<Arguments> unreadable() {
        return Stream.of(
                Arguments.of("spaces alone", " \n\t", "file_unreadable"),
                Arguments.of("a page that a script fills", "<!doctype html><div id=app></div><script>run()</script>", "file_unreadable"),
                Arguments.of("what is a page of more than 10 million characters", "<!doctype html>" + "<b>".repeat(3_500_000), "file_too_large"));
    }

    /** At once, as another run would find the same, and searches go on finding the version before. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("unreadable")
    void aFileThatCannotBeReadFailsItsJob(String what, String content, String code) throws SQLException {
        pushedText("faq", "Open from ten.");
        runJobs();

        Document document = pushed("faq", "Hours", uploaded(content));
        assertThat(runJobs()).containsExactly(Optional.empty());

        assertThat(job(document)).returns(Status.FAILED, Jobs.Job::status).returns(code, Jobs.Job::errorCode);
        assertThat(searchable()).containsExactly("faq v1: Open from ten.");

        pushed("faq", "Hours", uploaded("Open from eleven."));
        runJobs();
        files.removeUnused("ten_a");
        assertThat(searchable()).containsExactly("faq v3: Open from eleven.");
        assertThat(kept()).hasSize(1);
    }

    /** They wait in a line of their own, as the parser may take minutes. What the engine reads itself does not. */
    @Test
    void whatTheParserReadsWaitsInALineOfItsOwn() throws SQLException {
        pushed("text", "Hours", uploaded("Open from ten."));
        pushedText("pushed", "Open from ten.");
        pushed("page", "Hours", uploaded("<!doctype html><p>Open from eleven."));
        pushed("pdf", "Hours", uploaded("%PDF-1.7"));
        assertThat(scheduled).extracting(job -> job[2]).containsExactly("ORDINARY", "ORDINARY", "FILES", "FILES");

        parser.answer = StandInParser.page("<h1>Hours</h1><p>Open from twelve.</p>");
        runJobs();

        assertThat(parser.asked).containsExactly("html 35", "pdf 8");
        assertThat(searchable()).contains("pdf v1: # Hours\n\nOpen from twelve.", "text v1: Open from ten.").hasSize(4);
    }

    /** What is under way, each run's wait. */
    private List<Optional<Duration>> runUntilItEnds(Document document) {
        List<Optional<Duration>> runs = new ArrayList<>();
        do {
            runs.add(runner.run("ten_a", document.jobId()));
        } while (runs.getLast().isPresent() && runs.size() < 50);
        return runs;
    }

    private static Parsed.Pages pdf(int pages, IntPredicate isPicture) {
        List<Integer> all = IntStream.rangeClosed(1, pages).boxed().toList();
        return new Parsed.Pages(all.stream().map(page -> isPicture.test(page) ? "" : "<p>Said on " + page + "</p>").toList(),
                all.stream().filter(isPicture::test).toList());
    }

    /** Each run reads 20 of them, so that other files have their turn in between, and a new title needs none of it again. */
    @Test
    void thePicturesInAPdfAreReadSomeAtATime() throws SQLException {
        parser.answer = pdf(45, page -> page > 3);
        String file = uploaded("%PDF-1.7");
        Document document = pushed("rules", "Rules", file);

        assertThat(runUntilItEnds(document)).hasSize(5).startsWith(Optional.of(Duration.ZERO));
        assertThat(parser.asked).containsExactly("pdf 8", "pages 4 to 23", "pages 24 to 43", "pages 44 to 45", "pdf 8");
        assertThat(String.join("", searchable())).startsWith("rules v1: Said on 1\n\nSaid on 2\n\nSaid on 3\n\nSeen on 4\n\nSeen on 5").endsWith("Seen on 45");

        parser.asked.clear();
        runUntilItEnds(pushed("rules", "The rules", file));
        assertThat(parser.asked).containsExactly("pdf 8");
        assertThat(String.join("", searchable())).startsWith("rules v2: ").endsWith("Seen on 45");
    }

    /** What the file itself says is exact, such as a price, or what somebody typed into its form. It stays, and is not said twice. */
    @Test
    void whatTheFileSaysStaysBesideWhatOneSees() throws SQLException {
        parser.answer = new Parsed.Pages(List.of("<p>- 1 -</p>", "<p>- 2 -</p>", "<p>4,800 yen</p>", "<p>- 4 -</p><p>Name: Sato</p>"), List.of(1, 2, 3, 4));
        parser.recognized = new Parsed.Pages(List.of("<p>Open from ten.</p><p>-1 -</p>", "", "<p>4,300 yen</p>", "<p>Your name</p><p>- 4 -</p>"), List.of());

        assertThat(job(ended(pushed("faq", "Hours", uploaded("%PDF-1.7")))).status()).isEqualTo(Status.SUCCEEDED);
        assertThat(searchable()).containsExactly(
                "faq v1: Open from ten.\n\n-1 -\n\n- 2 -\n\n4,300 yen\n\n4,800 yen\n\nYour name\n\n- 4 -\n\nName: Sato");
    }

    /** On a slow machine, or when the pages are full of letters, the parser stops early, and the next run begins where it did. */
    @Test
    void theParserMayReadFewerPagesThanItIsAskedFor() throws SQLException {
        parser.answer = pdf(3, page -> true);
        parser.recognized = new Parsed.Pages(List.of("<p>Seen.</p>"), List.of());

        assertThat(job(ended(pushed("faq", "Hours", uploaded("%PDF-1.7")))).status()).isEqualTo(Status.SUCCEEDED);
        assertThat(parser.asked).containsExactly("pdf 8", "pages 1 to 3", "pages 2 to 3", "pages 3 to 3", "pdf 8");
        assertThat(searchable()).containsExactly("faq v1: Seen.\n\nSeen.\n\nSeen.");
    }

    /** A page of nothing but tags takes a hundred times its length in memory, so it is refused before anybody reads it. */
    @Test
    void whatIsSeenIsNotReadWhenItIsTooLong() {
        parser.answer = pdf(1, page -> true);
        parser.recognized = new Parsed.Pages(List.of("<p>Open from ten.</p>" + "<i></i>".repeat(50_000)), List.of());

        assertThat(job(ended(pushed("tags", "Hours", uploaded("%PDF-1.7"))))).returns("file_too_large", Jobs.Job::errorCode);
    }

    /** All pages together may not say more than those of any other file. */
    @Test
    void whatIsSeenCountsForHowMuchAFileMaySay() {
        parser.answer = pdf(600, page -> true);
        parser.recognized = new Parsed.Pages(Collections.nCopies(20, "<p>" + "a".repeat(20_000) + "</p>"), List.of());

        assertThat(job(ended(pushed("long", "Hours", uploaded("%PDF-1.7"))))).returns("file_too_large", Jobs.Job::errorCode);
    }

    private Document ended(Document document) {
        runUntilItEnds(document);
        return document;
    }

    @Test
    void picturesThatSayNothingOrTooMuchFailTheJob() {
        parser.answer = pdf(2, page -> true);
        parser.recognized = new Parsed.Pages(List.of("", ""), List.of());
        assertThat(job(ended(pushed("empty", "Hours", uploaded("%PDF-1.7"))))).returns("file_unreadable", Jobs.Job::errorCode);

        parser.recognized = new Parsed.Pages(List.of("", "<p>" + "a".repeat(20_001)), List.of());
        assertThat(job(ended(pushed("much", "Hours", uploaded("%PDF-1.7 "))))).returns("file_too_large", Jobs.Job::errorCode);

        parser.recognized = new Parsed.Refused(Reason.TOO_LARGE);
        assertThat(job(ended(pushed("long", "Hours", uploaded("%PDF-1.7  "))))).returns("file_too_large", Jobs.Job::errorCode);
    }

    /** What was read before the parser broke off, or was another's, stays. */
    @Test
    void picturesWaitForTheParserToo() {
        parser.answer = pdf(25, page -> true);
        Document document = pushed("rules", "Rules", uploaded("%PDF-1.7"));
        runner.run("ten_a", document.jobId());
        runner.run("ten_a", document.jobId());

        parser.recognized = new Parsed.Busy();
        assertThat(runner.run("ten_a", document.jobId())).contains(Duration.ofSeconds(10));
        parser.broken = true;
        assertThat(runner.run("ten_a", document.jobId())).contains(Duration.ofSeconds(10));
        parser.broken = false;
        parser.recognized = null;
        parser.asked.clear();

        assertThat(job(ended(document)).status()).isEqualTo(Status.SUCCEEDED);
        assertThat(parser.asked).containsExactly("pages 21 to 25", "pdf 8");
    }

    /** They are of no more use, and nothing of the file is to stay. */
    @Test
    void thePicturesOfADocumentThatIsRemovedAreNotReadAndGoWithItsFile() throws SQLException {
        parser.answer = pdf(25, page -> true);
        Document document = pushed("rules", "Rules", uploaded("%PDF-1.7"));
        runner.run("ten_a", document.jobId());
        runner.run("ten_a", document.jobId());
        assertThat(rows("SELECT count(*) || ' ' || count(content) FROM engine.knowledge_file_pages")).containsExactly("25 20");

        documents.remove(CALLER, DEFAULT, "rules");
        parser.asked.clear();
        runUntilItEnds(document);
        files.removeUnused("ten_a");

        assertThat(parser.asked).isEmpty();
        assertThat(rows("SELECT page::text FROM engine.knowledge_file_pages")).isEmpty();
        assertNothingIsKept();
    }

    @ParameterizedTest
    @CsvSource({"ENCRYPTED, file_encrypted", "UNREADABLE, file_unreadable", "TOO_LARGE, file_too_large"})
    void aFileThatTheParserRefusesFailsItsJob(Reason reason, String code) throws SQLException {
        parser.answer = new Parsed.Refused(reason);

        Document document = pushed("faq", "Hours", uploaded("%PDF-1.7"));
        assertThat(runJobs()).containsExactly(Optional.empty());

        assertThat(job(document)).returns(Status.FAILED, Jobs.Job::status).returns(code, Jobs.Job::errorCode);
        assertThat(searchable()).isEmpty();
    }

    /** Another worker may have the parser, or it may be starting anew. Neither is the file's fault, so the job waits however long. */
    @Test
    void aFileWaitsForTheParser() throws SQLException {
        Document document = pushed("faq", "Hours", uploaded("%PDF-1.7"));

        for (int run = 0; run < 8; run++) {
            parser.answer = new Parsed.Busy();
            assertThat(runner.run("ten_a", document.jobId())).contains(Duration.ofSeconds(10));
            parser.answer = new Parsed.Absent();
            assertThat(runner.run("ten_a", document.jobId())).contains(Duration.ofSeconds(10));
        }
        sql("UPDATE engine.jobs_jobs SET created_at = now() - interval '5 hours'");
        parser.answer = new Parsed.Absent();
        assertThat(runner.run("ten_a", document.jobId())).as("when one runs again that waits for long").contains(Duration.ofMinutes(1));
        parser.answer = StandInParser.page("Open from ten.");
        runJobs();

        assertThat(job(document).status()).isEqualTo(Status.SUCCEEDED);
    }

    /** The file may be what broke it, so that counts, and another try may do. */
    @Test
    void aFileIsReadAgainAfterTheParserBrokeOff() throws SQLException {
        Document document = pushed("faq", "Hours", uploaded("%PDF-1.7"));
        parser.broken = true;
        assertThat(runner.run("ten_a", document.jobId())).contains(Duration.ofSeconds(10));
        assertThat(job(document).status().underWay()).isTrue();

        parser.broken = false;
        parser.answer = StandInParser.page("Open from ten.");
        runJobs();

        assertThat(job(document).status()).isEqualTo(Status.SUCCEEDED);
    }

    /** That shows only as the file is read. As with a text, a document that had as many pieces may have them again. */
    @Test
    void aFileThatIsTooMuchForTheApplicationFailsItsJob() throws SQLException {
        pushedText("faq", "Open from ten.");
        runJobs();
        sql("""
                INSERT INTO engine.knowledge_documents (document_id, tenant_id, application_id, knowledge_base_id, external_id, version, pieces)
                SELECT 'doc_full', tenant_id, application_id, knowledge_base_id, 'full', 1, 9999 FROM engine.knowledge_documents
                """);

        Document document = pushed("faq", "Hours", uploaded("Open from ten. ".repeat(1000)));
        assertThat(runJobs()).containsExactly(Optional.empty());
        assertThat(job(document)).returns(Status.FAILED, Jobs.Job::status).returns("knowledge_limit_exceeded", Jobs.Job::errorCode);
        assertThat(searchable()).containsExactly("faq v1: Open from ten.");

        // By the count of its letters it is a quarter of that, as this test's tokens are single letters.
        sql("UPDATE engine.knowledge_documents SET pieces = 9950 WHERE external_id = 'full'");
        Document dense = pushed("faq", "Hours", uploaded("a\n".repeat(20_000)));
        runJobs();
        assertThat(job(dense)).returns(Status.FAILED, Jobs.Job::status).returns("knowledge_limit_exceeded", Jobs.Job::errorCode);
        assertThat(searchable()).containsExactly("faq v1: Open from ten.");

        Document fits = pushed("faq", "Hours", uploaded("Open from eleven."));
        runJobs();
        assertThat(job(fits).status()).isEqualTo(Status.SUCCEEDED);
    }

    /** However long that takes, as the host has done all it can. */
    @Test
    void aStorageThatDoesNotAnswerIsAskedAgain() throws SQLException {
        Document document = pushed("faq", "Hours", uploaded("Open from ten."));
        List<String[]> due = List.copyOf(scheduled);
        blobs.down = true;

        for (int run = 0; run < 8; run++) {
            assertThat(runner.run("ten_a", document.jobId())).as("when it runs again").contains(Duration.ofMinutes(1));
        }
        assertThat(job(document).status().underWay()).isTrue();
        blobs.down = false;
        scheduled.addAll(due);
        runJobs();

        assertThat(job(document).status()).isEqualTo(Status.SUCCEEDED);
        assertThat(searchable()).containsExactly("faq v1: Open from ten.");
    }

    /** No waiting brings it back, so the host gets to know. */
    @Test
    void aFileThatTheStorageHasLostFailsItsJobInTheEnd() throws SQLException {
        Document document = pushed("faq", "Hours", uploaded("Open from ten."));
        blobs.files.clear();

        for (int run = 0; run < 4; run++) {
            assertThat(runner.run("ten_a", document.jobId())).isPresent();
        }
        assertThat(runner.run("ten_a", document.jobId())).isEmpty();

        assertThat(job(document)).returns(Status.FAILED, Jobs.Job::status).returns("internal_error", Jobs.Job::errorCode);
    }

    @Test
    void aRemovalWhileItsFileIsReadLeavesNothing() throws Exception {
        pushed("faq", "Hours", uploaded("Open from ten."));
        blobs.onOpen = () -> documents.remove(CALLER, DEFAULT, "faq");

        runJobs();
        files.removeUnused("ten_a");

        assertThat(rows("SELECT document_id FROM engine.knowledge_chunks UNION ALL SELECT document_id FROM engine.knowledge_search_terms")).isEmpty();
        assertNothingIsKept();
    }

    /** A worker has room in its memory for one large file at a time. Small ones go on beside it. */
    @Test
    void largeFilesAreTakenInOneAfterTheOther() throws Exception {
        String large = " ".repeat(1024 * 1024) + "Open from ten.";
        Document first = pushed("one", "Large", uploaded(large));
        Document second = pushed("two", "Large", uploaded(large + " And eleven."));
        Document small = pushed("small", "Hours", uploaded("Open from ten."));
        List<String[]> due = List.copyOf(scheduled);
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        blobs.onOpen = () -> {
            blobs.onOpen = null;
            reading.countDown();
            assertThat(go.await(30, TimeUnit.SECONDS)).isTrue();
        };
        try (ExecutorService threads = Executors.newFixedThreadPool(1)) {
            Future<Optional<Duration>> running = threads.submit(() -> runner.run("ten_a", due.get(0)[1]));
            try {
                assertThat(reading.await(20, TimeUnit.SECONDS)).isTrue();
                assertThat(runner.run("ten_a", due.get(1)[1])).as("when the second runs again").contains(Duration.ofSeconds(10));
                assertThat(job(second).status().underWay()).isTrue();
                assertThat(runner.run("ten_a", due.get(2)[1])).isEmpty();
                assertThat(job(small).status()).isEqualTo(Status.SUCCEEDED);
            } finally {
                go.countDown();
            }
            assertThat(running.get(60, TimeUnit.SECONDS)).isEmpty();
        }
        assertThat(job(first).status()).isEqualTo(Status.SUCCEEDED);
        assertThat(runner.run("ten_a", due.get(1)[1])).isEmpty();
        assertThat(job(second).status()).isEqualTo(Status.SUCCEEDED);
    }
}
