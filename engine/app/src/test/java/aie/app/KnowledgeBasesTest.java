package aie.app;

import static aie.modules.knowledge.api.KnowledgeBases.DEFAULT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.PgSearch;
import aie.adapters.storepg.TestDatabase;
import aie.core.jobs.api.JobHandler;
import aie.core.jobs.api.Jobs;
import aie.core.jobs.internal.DatabaseJobs;
import aie.core.tenancy.api.Acl;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.internal.DatabaseApplications;
import aie.core.trust.api.DataClass;
import aie.modules.knowledge.api.Documents.Content;
import aie.modules.knowledge.api.Documents.Document;
import aie.modules.knowledge.api.Documents.Pushed;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.KnowledgeBases.KnowledgeBase;
import aie.modules.knowledge.api.KnowledgeBases.Put;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.modules.knowledge.internal.DatabaseDocuments;
import aie.modules.knowledge.internal.DatabaseKnowledgeBases;
import aie.modules.knowledge.internal.DocumentIngestion;
import aie.modules.knowledge.internal.RemovedKnowledgeBases;
import aie.ports.DatabasePort;
import aie.ports.JobPort;
import aie.ports.Tx;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Knowledge bases on the real scripts as engine_app (point 158), and the documents in them. */
@Testcontainers
class KnowledgeBasesTest {

    private static final Owner CALLER = new Owner("key_a", "ten_a", "app_a");
    private static final Owner SAME_TENANT = new Owner("key_a2", "ten_a", "app_a2");
    private static final Owner OTHER_TENANT = new Owner("key_b", "ten_b", "app_b");

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase database;

    private final KnowledgeBases bases = new DatabaseKnowledgeBases(database);
    private final Jobs jobs = new DatabaseJobs(database, (tenantId, jobId, ahead, line) -> { });
    private final Documents documents = new DatabaseDocuments(database, jobs, new DatabaseApplications(database), DataClass.INTERNAL);
    private final DocumentIngestion ingestion = new DocumentIngestion(database, new PgSearch(database), String::length, Optional.empty(), StandInBlobs.NO_FILES);
    private final RemovedKnowledgeBases removed = new RemovedKnowledgeBases(database);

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
                DELETE FROM engine.knowledge_documents;
                DELETE FROM engine.knowledge_bases;
                TRUNCATE engine.tenancy_tenants, engine.jobs_jobs CASCADE;
                INSERT INTO engine.tenancy_tenants (tenant_id, cell_id) VALUES ('ten_a', 'jp1'), ('ten_b', 'jp1');
                INSERT INTO engine.tenancy_applications (application_id, tenant_id, environment, api_version, default_data_class)
                VALUES ('app_a', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_a2', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_b', 'ten_b', 'test', '2026-11-05', 'internal');
                """);
    }

    private static Content content(String text) {
        return new Content("Title", text, null, null, null, List.of(Acl.PUBLIC), Map.of());
    }

    /** Pushes a document and takes it in. */
    private Document add(Owner caller, String base, String id, String text) {
        Document pushed = ((Pushed.Taken) documents.push(caller, base, id, content(text))).document();
        assertThat(ingestion.run(caller.tenantId(), pushed.jobId())).isEqualTo(JobHandler.Outcome.DONE);
        return pushed;
    }

    private static List<String> ids(List<KnowledgeBase> bases) {
        return bases.stream().map(KnowledgeBase::externalId).toList();
    }

    /** What searches would find, whoever's it is. */
    private static List<String> searchable() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, """
                SELECT concat_ws(' ', d.application_id, b.external_id, d.external_id, c.content)
                FROM engine.knowledge_chunks c JOIN engine.knowledge_documents d USING (tenant_id, document_id)
                JOIN engine.knowledge_bases b USING (tenant_id, application_id, knowledge_base_id)
                WHERE c.version = d.searchable_version ORDER BY 1
                """);
    }

    @Test
    void everyApplicationHasDefaultFromTheStart() {
        assertThat(bases.list(CALLER, "", 10)).extracting(KnowledgeBase::externalId, KnowledgeBase::name)
                .containsExactly(tuple("default", "default"));
        assertThat(bases.put(SAME_TENANT, DEFAULT, "FAQ")).isInstanceOfSatisfying(Put.Named.class,
                named -> assertThat(named.base().name()).isEqualTo("FAQ"));
        add(OTHER_TENANT, DEFAULT, "hours", "From 10.");

        assertThat(bases.find(CALLER, DEFAULT)).get().extracting(KnowledgeBase::name).isEqualTo("default");
        assertThat(bases.find(SAME_TENANT, DEFAULT)).get().extracting(KnowledgeBase::name).isEqualTo("FAQ");
        assertThat(ids(bases.list(OTHER_TENANT, "", 10))).containsExactly("default");
    }

    @Test
    void aKnowledgeBaseIsMadeAndThenGivenAnotherName() {
        KnowledgeBase made = ((Put.Made) bases.put(CALLER, "staff", "For staff")).base();

        assertThat(made).returns("staff", KnowledgeBase::externalId).returns("For staff", KnowledgeBase::name);
        assertThat(bases.find(CALLER, "staff")).contains(made);
        KnowledgeBase named = new KnowledgeBase("staff", "社員用", made.createdAt());
        assertThat(bases.put(CALLER, "staff", "社員用")).isEqualTo(new Put.Named(named));
        assertThat(bases.find(CALLER, "staff")).contains(named);
    }

    /** The module refuses what the web layer should have, so that no other caller of it can make such a one. */
    @Test
    void anIdThatIsAnotherPathIsRefused() {
        for (String id : List.of("a/b", ".", "..", "")) {
            assertThatThrownBy(() -> bases.put(CALLER, id, "Name")).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void theListGoesOnBehindAnId() {
        List.of("it", "IT", "hr", "a-1", "a.1", "_").forEach(id -> bases.put(CALLER, id, id));
        bases.put(SAME_TENANT, "other", "other");

        assertThat(ids(bases.list(CALLER, "", 10))).containsExactly("IT", "_", "a-1", "a.1", "default", "hr", "it");
        assertThat(ids(bases.list(CALLER, "", 3))).containsExactly("IT", "_", "a-1");
        assertThat(ids(bases.list(CALLER, "a-1", 3))).containsExactly("a.1", "default", "hr");
        assertThat(ids(bases.list(CALLER, "it", 3))).isEmpty();
    }

    /** T-3, in another application of the tenant and in another tenant. */
    @Test
    void aKnowledgeBaseIsOfItsApplicationAlone() throws SQLException {
        bases.put(CALLER, "staff", "For staff");
        add(CALLER, "staff", "hours", "From 9.");

        for (Owner other : List.of(SAME_TENANT, OTHER_TENANT)) {
            assertThat(bases.find(other, "staff")).isEmpty();
            assertThat(ids(bases.list(other, "", 10))).containsExactly("default");
            assertThat(documents.push(other, "staff", "hours", content("no"))).isEqualTo(new Pushed.NoKnowledgeBase());
            assertThat(documents.find(other, "staff", "hours")).isEmpty();
            assertThat(documents.remove(other, "staff", "hours")).isFalse();
            assertThat(bases.remove(other, "staff")).isFalse();
            assertThat(bases.put(other, "staff", "Another")).isInstanceOf(Put.Made.class);
            assertThat(documents.find(other, "staff", "hours")).isEmpty();
            assertThat(bases.remove(other, "staff")).isTrue();
            removed.delete(other.tenantId());
        }
        assertThat(bases.find(CALLER, "staff")).get().extracting(KnowledgeBase::name).isEqualTo("For staff");
        assertThat(searchable()).containsExactly("app_a staff hours From 9.");
    }

    /** What a document is in, and what is of it, is its application's. The database takes nothing else, whoever writes it. */
    @Test
    void theDatabaseTakesNothingAcrossApplications() throws SQLException {
        add(CALLER, DEFAULT, "hours", "From 9.");
        add(SAME_TENANT, DEFAULT, "hours", "From 10.");

        assertThatThrownBy(() -> TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.knowledge_documents (document_id, tenant_id, application_id, knowledge_base_id, external_id, version)
                SELECT 'doc_1', 'ten_a', 'app_a', knowledge_base_id, 'more', 1 FROM engine.knowledge_bases WHERE application_id = 'app_a2'
                """)).hasMessageContaining("knowledge_documents_knowledge_base_fkey");
        assertThatThrownBy(() -> TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.knowledge_document_versions
                    (tenant_id, application_id, document_id, version, job_id, title, data_class, acl, content, content_hash)
                SELECT 'ten_a', 'app_a', document_id, 2, 'job_1', 'Title', 'public', '{public}', 'From 11.', repeat('a', 64)
                FROM engine.knowledge_documents WHERE application_id = 'app_a2'
                """)).hasMessageContaining("knowledge_document_versions_document_fkey");
    }

    /** So that a slip in an address makes no new one, whose documents nobody would find. */
    @Test
    void nothingIsKeptInAKnowledgeBaseThatIsNotThere() throws SQLException {
        assertThat(documents.push(CALLER, "stuff", "hours", content("From 9."))).isEqualTo(new Pushed.NoKnowledgeBase());

        assertThat(bases.find(CALLER, "stuff")).isEmpty();
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT document_id FROM engine.knowledge_documents")).isEmpty();
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT job_id FROM engine.jobs_jobs")).isEmpty();
    }

    /** ADR-0007: two websites may both have a post-12. */
    @Test
    void oneIdNamesADocumentInEachKnowledgeBase() throws SQLException {
        bases.put(CALLER, "blog", "Blog");
        add(CALLER, DEFAULT, "post-12", "From the shop.");
        assertThat(documents.find(CALLER, "blog", "post-12")).isEmpty();

        assertThat(add(CALLER, "blog", "post-12", "From the blog.")).returns(1, Document::version).returns("blog", Document::knowledgeBase);
        add(CALLER, "blog", "post-12", "From the blog, corrected.");

        assertThat(documents.find(CALLER, DEFAULT, "post-12")).get().returns(1, Document::version).returns(DEFAULT, Document::knowledgeBase);
        assertThat(searchable()).containsExactly("app_a blog post-12 From the blog, corrected.", "app_a default post-12 From the shop.");
        assertThat(documents.remove(CALLER, DEFAULT, "post-12")).isTrue();
        assertThat(searchable()).containsExactly("app_a blog post-12 From the blog, corrected.");
    }

    /** The limit of pieces is the application's, however many knowledge bases they are in. */
    @Test
    void theKnowledgeBasesOfAnApplicationShareItsLimit() throws SQLException {
        bases.put(CALLER, "blog", "Blog");
        add(CALLER, "blog", "post-12", "a");
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.knowledge_documents SET pieces = 9999");

        assertThat(add(CALLER, DEFAULT, "post-12", "fits").version()).isEqualTo(1);

        assertThat(documents.push(CALLER, DEFAULT, "post-13", content("does not"))).isEqualTo(new Pushed.OverLimit(10_001));
        assertThat(add(CALLER, "blog", "post-12", "in place of 9,999").version()).isEqualTo(2);
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.knowledge_documents SET pieces = 9999 WHERE version = 2");
        bases.remove(CALLER, "blog");
        assertThat(add(CALLER, DEFAULT, "post-13", "fits, as blog counts no more").version()).isEqualTo(1);
    }

    @Test
    void anApplicationHasAHundredAtMost() throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.knowledge_bases (knowledge_base_id, tenant_id, application_id, external_id, name)
                SELECT 'kb_' || n, 'ten_a', 'app_a', 'b-' || n, 'B' FROM generate_series(1, 98) n
                """);

        assertThat(bases.put(CALLER, "b-99", "Last")).isInstanceOf(Put.Made.class);

        assertThat(bases.put(CALLER, "b-100", "One more")).isEqualTo(new Put.OverLimit());
        assertThat(bases.find(CALLER, "b-100")).isEmpty();
        assertThat(bases.put(CALLER, "b-99", "Another name")).isInstanceOf(Put.Named.class);
        assertThat(bases.put(SAME_TENANT, "b-100", "Of another application")).isInstanceOf(Put.Made.class);
        assertThat(bases.put(CALLER, DEFAULT, "There from the start")).isInstanceOf(Put.Named.class);
        assertThat(bases.list(CALLER, "", 200)).hasSize(KnowledgeBases.MOST);
        bases.remove(CALLER, "b-99");
        assertThat(bases.put(CALLER, "b-100", "In its place")).isInstanceOf(Put.Made.class);
    }

    /** From the moment the removal returns, though the worker has deleted nothing yet. */
    @Test
    void aRemovedKnowledgeBaseIsGoneAtOnceWithItsDocuments() throws SQLException {
        bases.put(CALLER, "staff", "For staff");
        add(CALLER, "staff", "hours", "From 9.");

        assertThat(bases.remove(CALLER, "staff")).isTrue();

        assertThat(searchable()).as("still there").hasSize(1);
        assertThat(bases.find(CALLER, "staff")).isEmpty();
        assertThat(ids(bases.list(CALLER, "", 10))).containsExactly("default");
        assertThat(documents.find(CALLER, "staff", "hours")).isEmpty();
        assertThat(documents.remove(CALLER, "staff", "hours")).isFalse();
        assertThat(documents.push(CALLER, "staff", "hours", content("From 8."))).isEqualTo(new Pushed.NoKnowledgeBase());
        assertThat(bases.remove(CALLER, "staff")).isFalse();
    }

    @Test
    void theIdOfARemovedKnowledgeBaseNamesANewEmptyOne() throws SQLException {
        bases.put(CALLER, "staff", "For staff");
        add(CALLER, "staff", "hours", "From 9.");
        bases.remove(CALLER, "staff");

        assertThat(bases.put(CALLER, "staff", "Made anew")).isInstanceOf(Put.Made.class);
        assertThat(documents.find(CALLER, "staff", "hours")).isEmpty();
        assertThat(add(CALLER, "staff", "hours", "From 8.").version()).isEqualTo(1);
        assertThat(removed.delete("ten_a")).isEqualTo(1);

        assertThat(searchable()).containsExactly("app_a staff hours From 8.");
        assertThat(bases.find(CALLER, "staff")).get().extracting(KnowledgeBase::name).isEqualTo("Made anew");
    }

    /** All that it held goes, a few documents at a time, and nothing of any other one. */
    @Test
    void theWorkerDeletesWhatARemovedKnowledgeBaseHeld() throws SQLException {
        for (Owner caller : List.of(CALLER, SAME_TENANT, OTHER_TENANT)) {
            bases.put(caller, "staff", "For staff");
            add(caller, "staff", "hours", "From 9.");
        }
        add(CALLER, DEFAULT, "hours", "From 10.");
        for (int i = 0; i < 20; i++) {
            add(CALLER, "staff", "more-" + i, "More.");
        }
        bases.put(CALLER, "new", "Nothing in it yet");
        bases.remove(CALLER, "staff");
        bases.remove(OTHER_TENANT, "staff");

        assertThat(removed.delete("ten_a")).isEqualTo(21);

        assertThat(removed.delete("ten_a")).isZero();
        for (String table : List.of("documents", "document_versions", "chunks", "search_terms")) {
            assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.knowledge_" + table)).as(table).containsExactly("3");
        }
        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT application_id || ' ' || external_id || ' ' || (removed_at IS NULL) FROM engine.knowledge_bases ORDER BY 1
                """)).containsExactly("app_a default true", "app_a new true", "app_a2 staff true", "app_b staff false");
    }

    /** As when one of them stood still for so long that the other took over. */
    @Test
    void twoWorkersMayDeleteItTogether() throws Exception {
        bases.put(CALLER, "staff", "For staff");
        for (int i = 0; i < 25; i++) {
            add(CALLER, "staff", "hours-" + i, "From 9.");
        }
        bases.remove(CALLER, "staff");

        assertThat(atOnce(() -> removed.delete("ten_a"), () -> removed.delete("ten_a")).stream().mapToInt(Integer::intValue).sum())
                .isEqualTo(25);

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT external_id FROM engine.knowledge_bases")).isEmpty();
    }

    /** Its document would be in a knowledge base that is gone, so that one stays until the document is there to be deleted. */
    @Test
    void aKnowledgeBaseStaysWhileAPushIsAddingToIt() throws Exception {
        bases.put(CALLER, "staff", "For staff");
        try (Connection push = TestDatabase.admin(DATABASE); Statement statement = push.createStatement()) {
            push.setAutoCommit(false);
            statement.execute("""
                    INSERT INTO engine.knowledge_documents
                        (document_id, tenant_id, application_id, knowledge_base_id, external_id, version, pieces)
                    SELECT 'doc_1', tenant_id, application_id, knowledge_base_id, 'hours', 1, 1 FROM engine.knowledge_bases
                    """);
            assertThat(bases.remove(CALLER, "staff")).isTrue();

            assertThat(removed.delete("ten_a")).isZero();

            push.commit();
        }
        assertThat(removed.delete("ten_a")).isEqualTo(1);
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT external_id FROM engine.knowledge_bases")).isEmpty();
    }

    /** What is removed is not read any more, not even to be taken in. */
    @Test
    void theJobOfARemovedDocumentDoesNothing() throws SQLException {
        bases.put(CALLER, "staff", "For staff");
        Document pushed = ((Pushed.Taken) documents.push(CALLER, "staff", "hours", content("From 9."))).document();
        bases.remove(CALLER, "staff");

        assertThat(ingestion.run("ten_a", pushed.jobId())).isEqualTo(JobHandler.Outcome.MISSING);

        assertThat(searchable()).isEmpty();
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.knowledge_search_terms")).containsExactly("0");
    }

    /** A worker that is told to stop leaves the rest to another. */
    @Test
    void aWorkerThatIsStoppedLeavesTheRest() throws SQLException {
        bases.put(CALLER, "staff", "For staff");
        for (int i = 0; i < 11; i++) {
            add(CALLER, "staff", "hours-" + i, "From 9.");
        }
        bases.remove(CALLER, "staff");

        Thread.currentThread().interrupt();
        int deleted = removed.delete("ten_a");

        assertThat(Thread.interrupted()).isTrue();
        assertThat(deleted).isEqualTo(10);
        assertThat(removed.delete("ten_a")).isEqualTo(1);
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT external_id FROM engine.knowledge_bases")).isEmpty();
    }

    @Test
    void defaultIsNotRemoved() {
        assertThatThrownBy(() -> bases.remove(CALLER, DEFAULT)).isInstanceOf(IllegalArgumentException.class);
    }

    /** It was there when the push came, and is gone when the document would be written. */
    @Test
    void aPushKeepsNothingInAKnowledgeBaseThatIsRemovedMeanwhile() throws SQLException {
        bases.put(CALLER, "staff", "For staff");
        Jobs removing = new Jobs() {

            @Override
            public String start(Owner caller, String type, JobPort.Line line) {
                bases.remove(CALLER, "staff");
                return jobs.start(caller, type, line);
            }

            @Override
            public void cancel(Owner caller, String jobId) {
                jobs.cancel(caller, jobId);
            }

            @Override
            public Optional<Job> find(Owner caller, String jobId) {
                return jobs.find(caller, jobId);
            }
        };

        assertThat(new DatabaseDocuments(database, removing, new DatabaseApplications(database), DataClass.INTERNAL)
                .push(CALLER, "staff", "hours", content("From 9."))).isEqualTo(new Pushed.NoKnowledgeBase());

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT document_id FROM engine.knowledge_documents")).isEmpty();
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT status FROM engine.jobs_jobs")).containsExactly("canceled");
    }

    /** Whoever names it while it is removed comes after the removal, and so makes a new one. */
    @Test
    void oneThatIsNamedWhileItIsRemovedIsMadeAnew() throws Exception {
        bases.put(CALLER, "staff", "For staff");
        try (Connection removal = TestDatabase.admin(DATABASE); Statement statement = removal.createStatement();
                ExecutorService callers = Executors.newSingleThreadExecutor()) {
            removal.setAutoCommit(false);
            statement.execute("UPDATE engine.knowledge_bases SET removed_at = now() WHERE external_id = 'staff'");
            Future<Put> put = callers.submit(() -> bases.put(CALLER, "staff", "Another name"));
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(TestDatabase.firstColumn(DATABASE, """
                    SELECT count(*) FROM pg_stat_activity WHERE usename = 'engine_app' AND wait_event_type = 'Lock'
                    """)).containsExactly("1"));

            removal.commit();

            assertThat(put.get()).isInstanceOfSatisfying(Put.Made.class, made -> assertThat(made.base().name()).isEqualTo("Another name"));
        }
    }

    /** Two instances may be asked for one at the same moment, or be the first that need default. */
    @Test
    void oneThatIsAskedForTwiceAtOnceIsMadeOnce() throws Exception {
        for (int round = 0; round < 5; round++) {
            String id = "b-" + round;
            assertThat(atOnce(() -> bases.put(CALLER, id, "Name"), () -> bases.put(CALLER, id, "Name")))
                    .extracting(Object::getClass).containsExactlyInAnyOrder(Put.Made.class, Put.Named.class);
            TestDatabase.asAdmin(DATABASE, "DELETE FROM engine.knowledge_bases WHERE external_id = 'default'");
            assertThat(atOnce(() -> bases.find(CALLER, DEFAULT).orElseThrow(), () -> bases.find(CALLER, DEFAULT).orElseThrow()).stream()
                    .distinct()).hasSize(1);
        }
        assertThat(bases.list(CALLER, "", 10)).hasSize(6);
    }

    /** Such as a host that waited too long and asks again: it is not told that there is no room for the one that it made. */
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void theLastOneIsNotRefusedForItself(int queries) throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.knowledge_bases (knowledge_base_id, tenant_id, application_id, external_id, name)
                SELECT 'kb_' || n, 'ten_a', 'app_a', 'b-' || n, 'B' FROM generate_series(1, 98) n
                """);
        KnowledgeBases interrupted = new DatabaseKnowledgeBases(after(queries, () -> bases.put(CALLER, "b-99", "Last")));

        assertThat(interrupted.put(CALLER, "b-99", "Last")).isInstanceOf(Put.Named.class);
    }

    /** The database, in which another request does this once a transaction has asked so many queries. */
    private static DatabasePort after(int queries, Runnable another) {
        AtomicInteger asked = new AtomicInteger();
        ClassLoader loader = KnowledgeBasesTest.class.getClassLoader();
        return (DatabasePort) Proxy.newProxyInstance(loader, new Class<?>[] {DatabasePort.class}, (proxy, method, arguments) -> {
            @SuppressWarnings("unchecked")
            Function<Tx, Object> work = (Function<Tx, Object>) arguments[1];
            return database.inTenantTx((String) arguments[0], tx -> work.apply((Tx) Proxy.newProxyInstance(loader, new Class<?>[] {Tx.class},
                    (unused, statement, values) -> {
                        Object answer = statement.invoke(tx, values);
                        if (statement.getName().equals("query") && asked.incrementAndGet() == queries) {
                            CompletableFuture.runAsync(another).join();
                        }
                        return answer;
                    })));
        });
    }

    private static <T> List<T> atOnce(Callable<T> one, Callable<T> other) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        try (ExecutorService callers = Executors.newFixedThreadPool(2)) {
            List<Future<T>> under = new ArrayList<>();
            for (Callable<T> each : List.of(one, other)) {
                under.add(callers.submit(() -> {
                    start.await();
                    return each.call();
                }));
            }
            return List.of(under.getFirst().get(), under.getLast().get());
        }
    }
}
