package aie.app;

import static aie.modules.knowledge.api.KnowledgeBases.DEFAULT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.PgSearch;
import aie.adapters.storepg.TestDatabase;
import aie.core.jobs.api.JobHandler;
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
import aie.modules.knowledge.internal.Chunks;
import aie.modules.knowledge.internal.DatabaseDocuments;
import aie.modules.knowledge.internal.DocumentIngestion;
import aie.ports.DatabaseBusyException;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Documents on the real scripts as engine_app (point 144): what a push keeps, and what its job makes of it. A test runs the
 * jobs itself, so it can stand between a push and its job.
 */
@Testcontainers
class DocumentsTest {

    private static final Owner CALLER = new Owner("key_a", "ten_a", "app_a");
    private static final Owner SAME_TENANT = new Owner("key_a2", "ten_a", "app_a2");
    private static final Owner OTHER_TENANT = new Owner("key_b", "ten_b", "app_b");
    private static final String ID = "faq:opening-hours";

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase database;

    private final List<String[]> scheduled = Collections.synchronizedList(new ArrayList<>());
    private final Jobs jobs = new DatabaseJobs(database, (tenantId, jobId, ahead) -> scheduled.add(new String[] {tenantId, jobId}));
    private final Documents documents = new DatabaseDocuments(database, jobs, new DatabaseApplications(database), DataClass.INTERNAL);
    private final DocumentIngestion ingestion = new DocumentIngestion(database, new PgSearch(database), String::length, Optional.empty());
    private final JobRunner runner = new JobRunner(database, List.of(ingestion));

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
        TestDatabase.asAdmin(DATABASE, """
                -- Row by row, as to TRUNCATE the 64 parts of the index takes a tenth of a second.
                DELETE FROM engine.knowledge_documents;
                TRUNCATE engine.tenancy_tenants, engine.jobs_jobs CASCADE;
                INSERT INTO engine.tenancy_tenants (tenant_id, cell_id) VALUES ('ten_a', 'jp1'), ('ten_b', 'jp1');
                INSERT INTO engine.tenancy_applications (application_id, tenant_id, environment, api_version, default_data_class)
                VALUES ('app_a', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_a2', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_b', 'ten_b', 'test', '2026-11-05', 'public');
                """);
    }

    private static Content content(String text) {
        return new Content("営業時間", text, "https://shop.example/hours", "ja", DataClass.PUBLIC, List.of("public"));
    }

    private Document push(Owner caller, String id, Content content) {
        return ((Pushed.Taken) documents.push(caller, DEFAULT, id, content)).document();
    }

    /** Runs every job handed over so far, once. */
    private void runJobs() {
        List<String[]> due = List.copyOf(scheduled);
        scheduled.clear();
        due.forEach(job -> runner.run(job[0], job[1]));
    }

    private Status status(Document document) {
        return jobs.find(CALLER, document.jobId()).orElseThrow().status();
    }

    /** The pieces that searches would find, whoever's they are. */
    private static List<String> searchable() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, """
                SELECT d.application_id || ' ' || d.external_id || ' v' || c.version || ' #' || c.position || ': ' || c.content
                FROM engine.knowledge_chunks c JOIN engine.knowledge_documents d USING (tenant_id, document_id)
                WHERE c.version = d.searchable_version ORDER BY 1
                """);
    }

    private static List<String> rows(String table) throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine." + table);
    }

    @Test
    void aPushedDocumentIsSearchableOnceItsJobIsDone() throws SQLException {
        Document pushed = push(CALLER, ID, content("10時から19時です。"));

        assertThat(pushed).returns(DEFAULT, Document::knowledgeBase).returns(ID, Document::externalId).returns("営業時間", Document::title)
                .returns("https://shop.example/hours", Document::url).returns("ja", Document::locale)
                .returns(DataClass.PUBLIC, Document::dataClass).returns(List.of("public"), Document::acl)
                .returns(1, Document::version).returns(null, Document::searchableVersion);
        assertThat(status(pushed)).isEqualTo(Status.QUEUED);
        assertThat(searchable()).isEmpty();

        runJobs();

        assertThat(status(pushed)).isEqualTo(Status.SUCCEEDED);
        assertThat(documents.find(CALLER, DEFAULT, ID)).get().returns(1, Document::searchableVersion).returns(true, Document::isSearchable);
        assertThat(searchable()).containsExactly("app_a faq:opening-hours v1 #1: 10時から19時です。");
    }

    /** ADR-0006: the version before is found until the new one is taken in, and then nothing of it is left. */
    @Test
    void theVersionBeforeIsFoundUntilTheNewOneIsTakenIn() throws SQLException {
        push(CALLER, ID, content("古い".repeat(400)));
        runJobs();
        assertThat(searchable()).hasSize(2);

        Document second = push(CALLER, ID, content("新しい時間は11時から。"));

        assertThat(second).returns(2, Document::version).returns(1, Document::searchableVersion);
        assertThat(second.updatedAt()).isAfter(second.createdAt());
        assertThat(searchable()).allMatch(chunk -> chunk.contains(" v1 ")).hasSize(2);

        runJobs();

        assertThat(searchable()).containsExactly("app_a faq:opening-hours v2 #1: 新しい時間は11時から。");
        assertThat(rows("knowledge_document_versions")).containsExactly("1");
        assertThat(rows("knowledge_chunks")).containsExactly("1");
    }

    /** ADR-0006: what is pushed again unchanged is not done again, neither while its job is at it nor afterwards. */
    @Test
    void theSamePushedAgainIsNotDoneAgain() {
        Document first = push(CALLER, ID, content("10時から"));

        assertThat(push(CALLER, ID, content("10時から"))).isEqualTo(first);
        runJobs();
        assertThat(push(CALLER, ID, content("10時から"))).returns(1, Document::version).returns(first.jobId(), Document::jobId)
                .returns(true, Document::isSearchable);
        assertThat(scheduled).isEmpty();
    }

    /** Whatever of a push changes makes a new version, not its text alone. */
    @Test
    void anyChangeMakesANewVersion() {
        List<Content> changes = List.of(
                new Content("t", "c", null, null, null, List.of("public")),
                new Content("tc", "c", null, null, null, List.of("public")),
                new Content("t", "c", "https://a.example/", null, null, List.of("public")),
                new Content("t", "c", null, "ja", null, List.of("public")),
                new Content("t", "c", null, "ja", DataClass.PUBLIC, List.of("public")),
                new Content("t", "c", null, "ja", DataClass.PUBLIC, List.of("user:a user:b")),
                new Content("t", "c", null, "ja", DataClass.PUBLIC, List.of("user:a", "user:b")),
                new Content("t", "user:bc", null, "ja", DataClass.PUBLIC, List.of("user:a")));

        assertThat(changes).extracting(change -> push(CALLER, ID, change).version()).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
        assertThat(push(CALLER, ID, changes.getLast()).version()).isEqualTo(8);
    }

    /** Point 159: a host may have its list from a set, which comes in another order each night. Taking a document in costs money. */
    @Test
    void theSameAclInAnotherOrderIsTheSame() {
        Document first = push(CALLER, ID, new Content("t", "c", null, null, null, List.of("user:b c", "group:a", "user:b c", "user:B C")));
        assertThat(first.acl()).containsExactly("group:a", "user:B C", "user:b c");
        runJobs();

        Document again = push(CALLER, ID, new Content("t", "c", null, null, null, List.of("user:B C", "user:b c", "group:a")));

        assertThat(again).returns(1, Document::version).returns(first.acl(), Document::acl);
        assertThat(scheduled).isEmpty();
    }

    /** Point 159: who may see a document stands beside the version that searches find, with what else a search goes by. */
    @Test
    void whoMaySeeADocumentIsKeptForTheVersionThatSearchesFind() throws SQLException {
        push(CALLER, ID, new Content("t", "c", null, null, DataClass.INTERNAL, List.of("user:b c", "group:a")));
        assertThat(readers()).as("nobody finds it before it is in").isEmpty();
        runJobs();
        List<String> first = List.of("ten_a app_a default 1 internal group:a", "ten_a app_a default 1 internal user:b c");
        assertThat(readers()).isEqualTo(first);

        push(CALLER, ID, new Content("t", "c", null, null, DataClass.PUBLIC, List.of("public")));
        assertThat(readers()).isEqualTo(first);
        runJobs();
        assertThat(readers()).containsExactly("ten_a app_a default 2 public public");

        documents.remove(CALLER, DEFAULT, ID);
        assertThat(readers()).isEmpty();
    }

    private static List<String> readers() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, """
                SELECT concat_ws(' ', r.tenant_id, r.application_id, b.external_id, r.version, r.data_class, r.reader)
                FROM engine.knowledge_readers r JOIN engine.knowledge_bases b USING (knowledge_base_id) ORDER BY 1
                """);
    }

    /** A document whose job failed for good is taken in again when the host pushes it again as it was. */
    @Test
    void theSamePushedAgainAfterAFailureIsDoneAgain() throws SQLException {
        Document first = push(CALLER, ID, content("10時から"));
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.jobs_jobs SET status = 'failed', error_code = 'internal_error', finished_at = now()");

        Document again = push(CALLER, ID, content("10時から"));
        runJobs();

        assertThat(again.jobId()).isNotEqualTo(first.jobId());
        assertThat(documents.find(CALLER, DEFAULT, ID).orElseThrow().isSearchable()).isTrue();
    }

    /** A job overtaken by a newer push is canceled at once, and publishes nothing even if it runs. */
    @Test
    void anOvertakenJobPublishesNothing() throws SQLException {
        Document first = push(CALLER, ID, content("一"));
        Document second = push(CALLER, ID, content("二"));

        assertThat(rows("knowledge_document_versions")).as("the version overtaken is gone").containsExactly("1");
        assertThat(status(first)).isEqualTo(Status.CANCELED);
        assertThat(ingestion.run("ten_a", first.jobId())).isEqualTo(JobHandler.Outcome.MISSING);
        assertThat(searchable()).isEmpty();

        runner.run("ten_a", second.jobId());
        assertThat(searchable()).containsExactly("app_a faq:opening-hours v2 #1: 二");
        assertThat(status(second)).isEqualTo(Status.SUCCEEDED);

        push(CALLER, ID, content("三"));
        assertThat(status(second)).as("a job that is done stays so").isEqualTo(Status.SUCCEEDED);
    }

    /**
     * The same new document pushed twice at the same moment, as by a host that lost patience: both pushes have started a job
     * before either writes. The document has one version, both are told of its job, and the other job is canceled.
     */
    @Test
    void theSamePushedTwiceAtOnceIsDoneOnce() throws Exception {
        CyclicBarrier bothStarted = new CyclicBarrier(2);
        List<String> started = Collections.synchronizedList(new ArrayList<>());
        Jobs together = new DatabaseJobs(database, (tenantId, jobId, ahead) -> {
            started.add(jobId);
            try {
                bothStarted.await(20, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        Documents hosts = new DatabaseDocuments(database, together, new DatabaseApplications(database), DataClass.INTERNAL);
        try (ExecutorService pushes = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 10; round++) {
                String id = "faq-" + round;
                started.clear();
                List<Future<Pushed>> both = List.of(pushes.submit(() -> hosts.push(CALLER, DEFAULT, id, content("same"))),
                        pushes.submit(() -> hosts.push(CALLER, DEFAULT, id, content("same"))));

                Document one = ((Pushed.Taken) both.getFirst().get()).document();
                assertThat(((Pushed.Taken) both.getLast().get()).document()).isEqualTo(one);
                assertThat(one.version()).isEqualTo(1);
                assertThat(started).hasSize(2).contains(one.jobId());
                started.remove(one.jobId());
                assertThat(jobs.find(CALLER, started.getFirst()).orElseThrow().status()).isEqualTo(Status.CANCELED);
                assertThat(status(one)).isEqualTo(Status.QUEUED);
            }
        }
    }

    /** All of a new version comes in one transaction: when a piece of it fails, the version before is there as it was. */
    @Test
    void aVersionThatFailsHalfwayLeavesTheOneBefore() throws SQLException {
        push(CALLER, ID, content("古い"));
        runJobs();
        Document second = push(CALLER, ID, content("新".repeat(200_000)));
        TestDatabase.asAdmin(DATABASE, "ALTER TABLE engine.knowledge_chunks ADD CONSTRAINT no_more CHECK (position <= 250)");
        try {
            runJobs();
            assertThat(status(second)).as("it is to be tried again").isEqualTo(Status.QUEUED);
            assertThat(searchable()).containsExactly("app_a faq:opening-hours v1 #1: 古い");
            assertThat(rows("knowledge_chunks")).containsExactly("1");
        } finally {
            TestDatabase.asAdmin(DATABASE, "ALTER TABLE engine.knowledge_chunks DROP CONSTRAINT no_more");
        }

        runner.run("ten_a", second.jobId());
        assertThat(searchable()).hasSizeGreaterThan(250).allMatch(chunk -> chunk.contains(" v2 "));
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT max(position) - count(*) FROM engine.knowledge_chunks")).containsExactly("0");
    }

    /** The push comes after the job has read its version and before it publishes that. */
    @Test
    void aPushWhileItsJobRunsWins() throws SQLException {
        Document first = push(CALLER, ID, content("一"));
        DocumentIngestion slow = new DocumentIngestion(database, new PgSearch(database), text -> {
            push(CALLER, ID, content("二"));
            return text.length();
        }, Optional.empty());

        assertThat(slow.run("ten_a", first.jobId())).isEqualTo(JobHandler.Outcome.MISSING);
        assertThat(searchable()).isEmpty();

        runJobs();
        assertThat(searchable()).containsExactly("app_a faq:opening-hours v2 #1: 二");
    }

    /** A job may run twice, one after the other or at once: the pieces are there once. */
    @Test
    void aJobThatRunsTwicePublishesOnce() throws Exception {
        Document pushed = push(CALLER, ID, content("一".repeat(3_000)));
        CyclicBarrier together = new CyclicBarrier(2);
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            List<Future<?>> runs = new ArrayList<>();
            for (int worker = 0; worker < 2; worker++) {
                runs.add(workers.submit(() -> {
                    together.await();
                    return ingestion.run("ten_a", pushed.jobId());
                }));
            }
            for (Future<?> run : runs) {
                run.get();
            }
        }
        List<String> once = searchable();
        ingestion.run("ten_a", pushed.jobId());

        assertThat(once).hasSizeGreaterThan(5).doesNotHaveDuplicates();
        assertThat(searchable()).isEqualTo(once);
    }

    /** Pushes of one new document at the same moment: each is kept or found to be the same, and none fails. */
    @Test
    void pushesAtTheSameMomentAreOneAfterTheOther() throws Exception {
        int hosts = 6;
        CyclicBarrier together = new CyclicBarrier(hosts);
        try (ExecutorService pushes = Executors.newFixedThreadPool(hosts)) {
            List<Future<Document>> pushed = new ArrayList<>();
            for (int host = 0; host < hosts; host++) {
                String text = host % 2 == 0 ? "same" : "other " + host;
                pushed.add(pushes.submit(() -> {
                    together.await();
                    return push(CALLER, ID, content(text));
                }));
            }
            for (Future<Document> push : pushed) {
                push.get();
            }
        }
        runJobs();

        Document last = documents.find(CALLER, DEFAULT, ID).orElseThrow();
        assertThat(last.isSearchable()).isTrue();
        assertThat(searchable()).singleElement().asString().contains(" v" + last.version() + " ");
        assertThat(rows("knowledge_documents")).containsExactly("1");
        assertThat(rows("knowledge_document_versions")).containsExactly("1");
    }

    private static void assertNothingLeft() throws SQLException {
        for (String table : List.of("knowledge_documents", "knowledge_document_versions", "knowledge_chunks", "knowledge_search_terms",
                "knowledge_vectors", "knowledge_vector_jobs", "knowledge_readers")) {
            assertThat(rows(table)).as(table).containsExactly("0");
        }
    }

    /** Point 147: an application that is full takes nothing more, and nothing of it is kept, until there is room again. */
    @Test
    void aFullApplicationTakesNoMore() throws SQLException {
        push(CALLER, "large", content("a"));
        runJobs();
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.knowledge_documents SET pieces = 9999");
        push(CALLER, "last", content("fits"));
        List<String> jobsBefore = rows("jobs_jobs");

        assertThat(documents.push(CALLER, DEFAULT, "more", content("does not"))).isEqualTo(new Pushed.OverLimit(10_001));
        assertThat(documents.push(CALLER, DEFAULT, "last", content("x".repeat(20_000)))).isInstanceOf(Pushed.OverLimit.class);
        assertThat(documents.find(CALLER, DEFAULT, "more")).isEmpty();
        assertThat(documents.find(CALLER, DEFAULT, "last").orElseThrow().version()).isEqualTo(1);
        assertThat(rows("jobs_jobs")).isEqualTo(jobsBefore);

        assertThat(push(CALLER, "last", content("corrected, and longer")).version()).as("in place of one with as many").isEqualTo(2);
        assertThat(push(SAME_TENANT, "more", content("b")).version()).as("another application of the tenant").isEqualTo(1);
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.knowledge_documents SET pieces = 10500 WHERE external_id = 'large'");
        assertThat(push(CALLER, "last", content("corrected again, and longer still")).version()).as("however full it is").isEqualTo(3);
        assertThat(documents.push(CALLER, DEFAULT, "last", content("x".repeat(2_100)))).as("one more").isEqualTo(new Pushed.OverLimit(10_502));
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.knowledge_documents SET pieces = 9999 WHERE external_id = 'large'");
        documents.remove(CALLER, DEFAULT, "last");
        assertThat(push(CALLER, "more", content("now it fits")).version()).isEqualTo(1);
        assertThat(push(CALLER, "large", content("shorter")).version()).isEqualTo(2);
        assertThat(push(CALLER, "again", content("x".repeat(20_000))).version()).isEqualTo(1);
    }

    /** A push knows about how many pieces there will be, and its job how many there are. */
    @Test
    void thePiecesAreCountedOnceTheyAreCut() throws SQLException {
        String text = "営業時間は10時からです。".repeat(1_000);
        push(CALLER, ID, content(text));
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT pieces FROM engine.knowledge_documents"))
                .containsExactly(String.valueOf(Chunks.about(text)));

        runJobs();
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT pieces FROM engine.knowledge_documents")).isEqualTo(rows("knowledge_chunks"));
    }

    /** Point 145: nothing of a removed document is left, whether it was found, being taken in, or both. */
    @Test
    void aRemovedDocumentIsGone() throws SQLException {
        push(CALLER, ID, content("一"));
        runJobs();
        Document second = push(CALLER, ID, content("二"));

        assertThat(documents.remove(CALLER, DEFAULT, ID)).isTrue();

        assertNothingLeft();
        assertThat(documents.find(CALLER, DEFAULT, ID)).isEmpty();
        assertThat(status(second)).isEqualTo(Status.CANCELED);
        assertThat(documents.remove(CALLER, DEFAULT, ID)).as("a second time").isFalse();
        runJobs();
        assertNothingLeft();
    }

    /** The document is removed after its job has read it and before the job publishes it: the job brings nothing back. */
    @Test
    void aJobUnderWayBringsNothingBack() throws SQLException {
        Document pushed = push(CALLER, ID, content("一"));
        JobRunner slow = new JobRunner(database, List.of(new DocumentIngestion(database, new PgSearch(database), text -> {
            documents.remove(CALLER, DEFAULT, ID);
            return text.length();
        }, Optional.empty())));

        slow.run("ten_a", pushed.jobId());

        assertNothingLeft();
        assertThat(status(pushed)).isEqualTo(Status.CANCELED);
    }

    /**
     * The same, but the ID was pushed again meanwhile. The new document has the same version number, and still the old job
     * does not publish what it read as the new one's.
     */
    @Test
    void aJobUnderWayPublishesNothingUnderANewDocument() throws SQLException {
        Document old = push(CALLER, ID, content("old"));
        List<Document> pushedAgain = new ArrayList<>();
        JobRunner slow = new JobRunner(database, List.of(new DocumentIngestion(database, new PgSearch(database), text -> {
            if (pushedAgain.isEmpty()) {
                documents.remove(CALLER, DEFAULT, ID);
                pushedAgain.add(push(CALLER, ID, content("new")));
            }
            return text.length();
        }, Optional.empty())));

        slow.run("ten_a", old.jobId());

        assertThat(pushedAgain).singleElement().returns(1, Document::version);
        assertThat(searchable()).isEmpty();
        assertThat(status(old)).isEqualTo(Status.CANCELED);
        runJobs();
        assertThat(searchable()).containsExactly("app_a faq:opening-hours v1 #1: new");
    }

    /** The document is gone by the time its job is to be canceled, so a database that is busy then changes the answer no more. */
    @Test
    void aRemovalWhoseJobCannotBeCanceledIsStillOne() throws SQLException {
        Document pushed = push(CALLER, ID, content("一"));
        Jobs busy = new Jobs() {
            @Override
            public String start(Owner caller, String type) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void cancel(Owner caller, String jobId) {
                throw new DatabaseBusyException("busy", null);
            }

            @Override
            public Optional<Job> find(Owner caller, String jobId) {
                throw new UnsupportedOperationException();
            }
        };

        assertThat(new DatabaseDocuments(database, busy, new DatabaseApplications(database), DataClass.INTERNAL).remove(CALLER, DEFAULT, ID))
                .isTrue();

        assertNothingLeft();
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.jobs_jobs SET created_at = now() - interval '11 minutes'");
        runJobs();
        assertThat(status(pushed)).as("it ends by itself").isEqualTo(Status.CANCELED);
    }

    /** A document removed and pushed again is a new one, even with what it said before. */
    @Test
    void aRemovedDocumentCanBePushedAgain() throws SQLException {
        push(CALLER, ID, content("一"));
        push(CALLER, ID, content("二"));
        runJobs();
        documents.remove(CALLER, DEFAULT, ID);

        Document again = push(CALLER, ID, content("二"));
        assertThat(again).returns(1, Document::version).returns(null, Document::searchableVersion);
        runJobs();

        assertThat(searchable()).containsExactly("app_a faq:opening-hours v1 #1: 二");
    }

    /** Pushes, removals and jobs of one document at the same moment: none fails, and what is left is whole. */
    @Test
    void pushesAndRemovalsAtTheSameMomentLeaveOneOrNone() throws Exception {
        for (int round = 0; round < 10; round++) {
            Document before = push(CALLER, ID, content("before " + round));
            CyclicBarrier together = new CyclicBarrier(5);
            List<Callable<Object>> all = List.of(() -> documents.remove(CALLER, DEFAULT, ID), () -> documents.remove(CALLER, DEFAULT, ID),
                    () -> push(CALLER, ID, content("same")), () -> push(CALLER, ID, content("same")),
                    () -> runner.run("ten_a", before.jobId()));
            try (ExecutorService threads = Executors.newFixedThreadPool(all.size())) {
                List<Future<Object>> done = new ArrayList<>();
                for (Callable<Object> each : all) {
                    done.add(threads.submit(() -> {
                        together.await();
                        return each.call();
                    }));
                }
                for (Future<Object> each : done) {
                    each.get();
                }
            }
            runJobs();

            Optional<Document> left = documents.find(CALLER, DEFAULT, ID);
            if (left.isEmpty()) {
                assertNothingLeft();
            } else {
                assertThat(left.get().isSearchable()).isTrue();
                assertThat(searchable()).containsExactly("app_a faq:opening-hours v" + left.get().version() + " #1: same");
                assertThat(rows("knowledge_document_versions")).containsExactly("1");
            }
            assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.jobs_jobs WHERE finished_at IS NULL"))
                    .as("every job has ended").containsExactly("0");
        }
    }

    /** Nobody but its application removes a document (T-3). */
    @Test
    void aDocumentIsRemovedByItsApplicationAlone() throws SQLException {
        push(CALLER, ID, content("a"));
        runJobs();

        assertThat(documents.remove(SAME_TENANT, DEFAULT, ID)).isFalse();
        assertThat(documents.remove(OTHER_TENANT, DEFAULT, ID)).isFalse();
        assertThat(searchable()).hasSize(1);

        push(SAME_TENANT, ID, content("a2"));
        push(OTHER_TENANT, ID, content("b"));
        runJobs();
        assertThat(documents.remove(CALLER, DEFAULT, ID)).isTrue();
        assertThat(searchable()).containsExactlyInAnyOrder("app_a2 faq:opening-hours v1 #1: a2", "app_b faq:opening-hours v1 #1: b");
    }

    /** One ID in two applications of a tenant and in another tenant names three documents (T-3). */
    @Test
    void anIdBelongsToItsApplication() throws SQLException {
        push(CALLER, ID, content("a"));
        push(OTHER_TENANT, ID, content("b"));
        runJobs();

        assertThat(documents.find(SAME_TENANT, DEFAULT, ID)).isEmpty();
        assertThat(push(SAME_TENANT, ID, content("a2")).version()).isEqualTo(1);
        runJobs();

        assertThat(searchable()).containsExactlyInAnyOrder("app_a faq:opening-hours v1 #1: a", "app_a2 faq:opening-hours v1 #1: a2",
                "app_b faq:opening-hours v1 #1: b");
        assertThat(documents.find(OTHER_TENANT, DEFAULT, ID).orElseThrow().version()).isEqualTo(1);
    }

    /** ADR-0006: without a class a document has the application's default; above what the models take it is refused. */
    @Test
    void theClassIsTheDefaultOrTheOneGivenUpToTheModels() throws SQLException {
        Content unnamed = new Content("t", "c", null, null, null, List.of("public"));

        assertThat(push(CALLER, "a", unnamed).dataClass()).isEqualTo(DataClass.INTERNAL);
        assertThat(push(OTHER_TENANT, "a", unnamed).dataClass()).isEqualTo(DataClass.PUBLIC);
        assertThat(push(CALLER, "b", content("c")).dataClass()).as("below the default").isEqualTo(DataClass.PUBLIC);
        assertThat(documents.push(CALLER, DEFAULT, "c", new Content("t", "c", null, null, DataClass.PERSONAL, List.of("public"))))
                .isEqualTo(new Pushed.AboveCeiling(DataClass.PERSONAL, DataClass.INTERNAL));
        assertThat(documents.find(CALLER, DEFAULT, "c")).isEmpty();
        assertThat(scheduled).hasSize(3);
    }

    /** An instance that stops after it started the job and before it wrote the document leaves a job that ends by itself. */
    @Test
    void aJobWithoutItsDocumentEnds() throws SQLException {
        String jobId = jobs.start(CALLER, DocumentIngestion.TYPE);

        assertThat(runner.run("ten_a", jobId)).isPresent();
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.jobs_jobs SET created_at = now() - interval '11 minutes'");

        assertThat(runner.run("ten_a", jobId)).isEmpty();
        assertThat(jobs.find(CALLER, jobId).orElseThrow().status()).isEqualTo(Status.CANCELED);
    }

    /** The module refuses what the web layer should have, so that no other caller of it can let such a document in. */
    @Test
    void anotherAclOrIdIsRefused() {
        List<String> many = IntStream.rangeClosed(1, 101).mapToObj(n -> "user:" + n).toList();
        for (List<String> acl : List.of(List.<String>of(), many, List.of("staff"), List.of("user:"), List.of("Public"),
                List.of("public", "role:1"), List.of("user:" + "a".repeat(256)))) {
            Content content = new Content("t", "c", null, null, null, acl);
            assertThatThrownBy(() -> documents.push(CALLER, DEFAULT, ID, content)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(push(CALLER, ID, new Content("t", "c", null, null, null, many.subList(0, 100))).acl()).hasSize(100);
        assertThat(push(CALLER, ID, new Content("t", "c", null, null, null, List.of("user:" + "😀".repeat(255)))).acl()).hasSize(1);
        for (String id : List.of("a/b", ".", "..", "")) {
            assertThatThrownBy(() -> documents.push(CALLER, DEFAULT, id, content("c"))).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
