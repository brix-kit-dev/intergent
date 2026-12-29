package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.modeltokens.TokenCount;
import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.PgSearch;
import aie.adapters.storepg.TestDatabase;
import aie.core.jobs.api.JobHandler;
import aie.core.jobs.api.Jobs;
import aie.core.jobs.internal.DatabaseJobs;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.internal.DatabaseApplications;
import aie.core.trust.api.DataClass;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.Documents.Content;
import aie.modules.knowledge.api.Documents.Document;
import aie.modules.knowledge.api.Documents.Pushed;
import aie.modules.knowledge.api.Retrieval;
import aie.modules.knowledge.api.Retrieval.Passage;
import aie.modules.knowledge.internal.DatabaseDocuments;
import aie.modules.knowledge.internal.DocumentIngestion;
import aie.modules.knowledge.internal.IndexRetrieval;
import aie.ports.SearchPort;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** What searches find, on the real scripts as engine_app (point 146), and that none finds what is another tenant's (T-3). */
@Testcontainers
class RetrievalTest {

    private static final Owner CALLER = new Owner("key_a", "ten_a", "app_a");
    private static final Owner SAME_TENANT = new Owner("key_a2", "ten_a", "app_a2");
    private static final Owner OTHER_TENANT = new Owner("key_b", "ten_b", "app_b");
    private static final String ID = "faq:returns";

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    /** With the pool and the times of an engine that runs. */
    private static PgPool database;

    private final PgSearch index = new PgSearch(database);
    private final Jobs jobs = new DatabaseJobs(database, (tenantId, jobId, ahead) -> { });
    private final Documents documents = new DatabaseDocuments(database, jobs, new DatabaseApplications(database), DataClass.SENSITIVE);
    private final DocumentIngestion ingestion = new DocumentIngestion(database, index, TokenCount::of, Optional.empty());
    private final Retrieval retrieval = new IndexRetrieval(database, index, DataClass.INTERNAL);

    @BeforeAll
    static void createRolesAndMigrate() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        database = PgRuntime.pool(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD, 10);
    }

    @AfterAll
    static void closeThePool() {
        database.close();
    }

    @BeforeEach
    void startWithTwoApplicationsOfOneTenantAndOneOfAnother() throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                TRUNCATE engine.tenancy_tenants, engine.jobs_jobs, engine.knowledge_documents CASCADE;
                INSERT INTO engine.tenancy_tenants (tenant_id, cell_id) VALUES ('ten_a', 'jp1'), ('ten_b', 'jp1');
                INSERT INTO engine.tenancy_applications (application_id, tenant_id, environment, api_version, default_data_class)
                VALUES ('app_a', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_a2', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_b', 'ten_b', 'test', '2026-11-05', 'internal');
                """);
    }

    private static Content content(String title, String text, DataClass dataClass) {
        return new Content(title, text, null, null, dataClass, List.of(Documents.PUBLIC));
    }

    private Document push(Owner caller, String id, Content content) {
        return ((Pushed.Taken) documents.push(caller, id, content)).document();
    }

    /** Pushes a document and takes it in. */
    private Document add(Owner caller, String id, String title, String text) {
        Document pushed = push(caller, id, content(title, text, DataClass.PUBLIC));
        assertThat(ingestion.run(caller.tenantId(), pushed.jobId())).isEqualTo(JobHandler.Outcome.DONE);
        return pushed;
    }

    private List<String> found(Owner caller, String question) {
        return retrieval.find(caller, question, 10).stream().map(Passage::text).toList();
    }

    @Test
    void aPassageSaysWhereItIsFrom() {
        push(CALLER, ID, content("返品", "ignored", DataClass.PUBLIC));
        Document pushed = push(CALLER, ID, new Content("返品と交換", "商品の到着から7日以内なら返品できます。", "https://shop.example/returns", "ja",
                DataClass.INTERNAL, List.of(Documents.PUBLIC)));
        ingestion.run("ten_a", pushed.jobId());

        assertThat(retrieval.find(CALLER, "返品したい", 10)).containsExactly(
                new Passage(ID, "返品と交換", "https://shop.example/returns", "ja", 2, "商品の到着から7日以内なら返品できます。"));
        assertThat(retrieval.find(CALLER, "駐車場", 10)).isEmpty();
    }

    /** The title is searched with each piece, though it is in none, and the best comes first. */
    @Test
    void theBestComesFirst() {
        add(CALLER, "hours", "Opening hours", "We are here from 10 to 19.");
        add(CALLER, "parking", "Parking", "The car park opens an hour before the shop. Parking is free, and hours are long.");
        add(CALLER, "gifts", "Gift wrapping", "Wrapping takes a day.");

        assertThat(retrieval.find(CALLER, "opening hours", 10)).extracting(Passage::externalId).containsExactly("hours", "parking");
        assertThat(retrieval.find(CALLER, "opening hours", 1)).extracting(Passage::externalId).containsExactly("hours");
    }

    /**
     * T-3: one external ID and one question in two tenants, and in two applications of one of them. Each finds its own
     * document and nothing of the others', whatever it asks for, and what one has is no reason for another to find less.
     */
    @Test
    void aSearchFindsNothingOfAnotherTenant() {
        add(CALLER, ID, "Returns", "Returns within 7 days, code ALPHA.");
        add(SAME_TENANT, ID, "Returns", "Returns within 14 days, code BRAVO.");
        for (int i = 0; i < 30; i++) {
            add(OTHER_TENANT, i == 0 ? ID : "copy-" + i, "Returns returns returns", "Returns returns within 30 days, code CHARLIE.");
            add(SAME_TENANT, "copy-" + i, "Returns", "returns");
        }

        String question = "returns within days code alpha bravo charlie";
        assertThat(found(CALLER, question)).containsExactly("Returns within 7 days, code ALPHA.");
        assertThat(found(SAME_TENANT, question)).hasSize(10).startsWith("Returns within 14 days, code BRAVO.");
        assertThat(retrieval.find(CALLER, "returns", 1)).extracting(Passage::text).containsExactly("Returns within 7 days, code ALPHA.");
        assertThat(found(OTHER_TENANT, question)).hasSize(10).containsOnly("Returns returns within 30 days, code CHARLIE.");
        assertThat(found(CALLER, "charlie")).isEmpty();
        assertThat(found(CALLER, "bravo")).isEmpty();
        assertThat(found(new Owner("key_x", "ten_a", "app_b"), "charlie")).as("another tenant's application").isEmpty();

        documents.remove(CALLER, ID);
        assertThat(found(CALLER, question)).isEmpty();
        assertThat(found(SAME_TENANT, question)).hasSize(10);
    }

    /** What no model may read that answers, and what is not for everyone, takes no place among the passages either. */
    @Test
    void aSearchLeavesOutWhatTheAskerMayNotHave() throws SQLException {
        for (int i = 0; i < 5; i++) {
            Document secret = push(CALLER, "secret-" + i, content("Returns returns", "returns returns returns", DataClass.PERSONAL));
            ingestion.run("ten_a", secret.jobId());
            add(CALLER, "staff-" + i, "Returns returns", "returns returns staff");
        }
        TestDatabase.asAdmin(DATABASE, """
                UPDATE engine.knowledge_search_terms t SET acl = '{staff}' FROM engine.knowledge_documents d
                WHERE d.document_id = t.document_id AND d.external_id LIKE 'staff-%'
                """);
        Document internal = push(CALLER, "internal", content("Shipping", "No returns by ship.", DataClass.INTERNAL));
        ingestion.run("ten_a", internal.jobId());

        assertThat(retrieval.find(CALLER, "returns", 1)).extracting(Passage::externalId).containsExactly("internal");
        assertThat(new IndexRetrieval(database, index, DataClass.PUBLIC).find(CALLER, "returns", 10)).isEmpty();
        assertThat(new IndexRetrieval(database, index, DataClass.PERSONAL).find(CALLER, "returns", 10)).hasSize(6);
    }

    /**
     * The pieces of a new version are in the index before it is published, and there may be many: until then a search still
     * finds the version before, and from then on the new one alone.
     */
    @Test
    void aSearchFindsOneVersionWhole() {
        add(CALLER, ID, "Returns", "old: returns within 7 days");
        Document second = push(CALLER, ID, content("Returns", "new: returns returns within days. ".repeat(200), DataClass.PUBLIC));
        assertThat(found(CALLER, "returns within days")).containsExactly("old: returns within 7 days");

        List<String> between = new ArrayList<>();
        new DocumentIngestion(database, new Between(index, () -> { }, () ->
                retrieval.find(CALLER, "returns within days", 1).forEach(passage -> between.add(passage.text()))), TokenCount::of, Optional.empty())
                .run("ten_a", second.jobId());

        assertThat(between).as("the best are in the index, and not published").containsExactly("old: returns within 7 days");
        assertThat(found(CALLER, "returns within days")).hasSizeGreaterThan(3).allMatch(text -> text.startsWith("new: "));
    }

    /** A new version comes between the search and the reading of what it found: the search is made again. */
    @Test
    void aVersionPublishedDuringASearchIsFound() {
        add(CALLER, ID, "Returns", "old: returns");
        Between slow = new Between(index, () -> { }, () -> { });
        slow.afterFind = () -> {
            slow.afterFind = () -> { };
            add(CALLER, ID, "Returns", "new: returns");
        };

        assertThat(new IndexRetrieval(database, slow, DataClass.INTERNAL).find(CALLER, "returns", 10)).extracting(Passage::text)
                .containsExactly("new: returns");
    }

    /**
     * A version whose job stopped halfway is in the index and not published. A search leaves it out, but when its job goes on
     * and publishes it before the next search, it takes the place of the version before, and is found.
     */
    @Test
    void aVersionPublishedWhileItIsLeftOutIsFound() {
        add(CALLER, ID, "Returns", "old: returns");
        Document second = push(CALLER, ID, content("Returns", "new: returns returns", DataClass.PUBLIC));
        DocumentIngestion stopped = new DocumentIngestion(database, new Between(index, () -> { }, () -> {
            throw new IllegalStateException("stopped");
        }), TokenCount::of, Optional.empty());
        assertThatThrownBy(() -> stopped.run("ten_a", second.jobId())).hasMessage("stopped");
        assertThat(found(CALLER, "returns")).containsExactly("old: returns");

        List<Integer> left = new ArrayList<>();
        SearchPort slow = new SearchPort() {

            @Override
            public void add(String tenantId, Version version, List<String> pieces) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<Hit> find(String tenantId, Question question) {
                left.add(question.without().size());
                if (left.size() == 2) {
                    assertThat(ingestion.run("ten_a", second.jobId())).isEqualTo(JobHandler.Outcome.DONE);
                }
                return index.find(tenantId, question);
            }
        };
        assertThat(new IndexRetrieval(database, slow, DataClass.INTERNAL).find(CALLER, "returns", 10)).extracting(Passage::text)
                .containsExactly("new: returns returns");
        assertThat(left).startsWith(0, 1, 0);
    }

    /** The document is removed while its job cuts it: the index takes nothing in, and that is no failure of the job. */
    @Test
    void aDocumentRemovedWhileItIsCutLeavesNothingInTheIndex() throws SQLException {
        Document pushed = push(CALLER, ID, content("Returns", "returns", DataClass.PUBLIC));
        DocumentIngestion slow = new DocumentIngestion(database, new Between(index, () -> documents.remove(CALLER, ID), () -> { }),
                TokenCount::of, Optional.empty());

        assertThat(slow.run("ten_a", pushed.jobId())).isEqualTo(JobHandler.Outcome.MISSING);
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.knowledge_search_terms")).containsExactly("0");
    }

    /** A job that runs again puts the same into the index, in place of what was there. */
    @Test
    void aJobThatRunsAgainAddsNothingTwice() throws SQLException {
        Document pushed = add(CALLER, ID, "Returns", "returns ".repeat(2_000));
        List<String> before = TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.knowledge_search_terms");

        assertThat(ingestion.run("ten_a", pushed.jobId())).isEqualTo(JobHandler.Outcome.DONE);

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.knowledge_search_terms")).isEqualTo(before)
                .doesNotContain("0", "1");
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT DISTINCT tokenizer FROM engine.knowledge_search_terms"))
                .containsExactly("cjk-bigrams-1");
    }

    /** Whatever signs a question or a document has, the search takes them as text. */
    @ParameterizedTest
    @ValueSource(strings = {"it's", "a & b | !c:* <-> (d)", "\\' OR 1=1 --", "?!…", "\\\\", "''", "😀 returns", "％_"})
    void signsAreText(String text) {
        add(CALLER, ID, text, "returns: " + text);

        assertThat(found(CALLER, text + " returns")).hasSize(1);
        assertThat(found(CALLER, "?!…")).isEmpty();
    }

    /** The largest document that can come is in the index in time, and a question as long as a message is answered. */
    @Test
    void theLargestDocumentIsFound() {
        StringBuilder text = new StringBuilder();
        Random random = new Random(146);
        while (text.length() < 340_000) {
            text.append("発送");
            random.ints(40, 0x4E00, 0x9FA0).forEach(text::appendCodePoint);
            text.append('。');
        }
        Document pushed = push(CALLER, ID, content("規約", text.toString(), DataClass.PUBLIC));
        assertThat(ingestion.run("ten_a", pushed.jobId())).isEqualTo(JobHandler.Outcome.DONE);

        assertThat(retrieval.find(CALLER, "発送はいつですか。".repeat(3_500), Retrieval.MAX_PASSAGES)).hasSize(Retrieval.MAX_PASSAGES);
    }

    /** V-5: for 90 questions to a shop's 30 documents, the document with the answer is among the first five at least 72 times. */
    @Test
    void aShopsQuestionsFindTheirDocuments() throws IOException, URISyntaxException {
        Path shop = Path.of(Objects.requireNonNull(RetrievalTest.class.getResource("/shop")).toURI());
        try (Stream<Path> files = Files.walk(shop)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".md")).toList()) {
                String[] parts = Files.readString(file).split("\n", 2);
                add(CALLER, file.getParent().getFileName() + ":" + file.getFileName().toString().replace(".md", ""),
                        parts[0].replaceFirst("^#+ *", ""), parts[1]);
            }
        }
        List<String> missed = new ArrayList<>();
        int questions = 0;
        for (String line : Files.readAllLines(shop.resolve("questions.tsv"))) {
            String[] question = line.split("\t");
            questions++;
            if (retrieval.find(CALLER, question[2], Retrieval.MAX_PASSAGES).stream().map(Passage::externalId).distinct().limit(5)
                    .noneMatch(question[0].replace('/', ':')::equals)) {
                missed.add(line);
            }
        }

        assertThat(questions).isEqualTo(90);
        assertThat(missed).hasSizeLessThanOrEqualTo(18);
    }

    /** The index, with something that happens just before a version is added, after it was, and after a search. */
    private static final class Between implements SearchPort {

        private final SearchPort index;
        private final Runnable beforeAdd;
        private final Runnable afterAdd;
        private Runnable afterFind = () -> { };

        private Between(SearchPort index, Runnable beforeAdd, Runnable afterAdd) {
            this.index = index;
            this.beforeAdd = beforeAdd;
            this.afterAdd = afterAdd;
        }

        @Override
        public void add(String tenantId, Version version, List<String> pieces) {
            beforeAdd.run();
            index.add(tenantId, version, pieces);
            afterAdd.run();
        }

        @Override
        public List<Hit> find(String tenantId, Question question) {
            List<Hit> hits = index.find(tenantId, question);
            afterFind.run();
            return hits;
        }
    }
}
