package aie.app;

import static aie.modules.knowledge.api.KnowledgeBases.DEFAULT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import aie.adapters.modeltokens.TokenCount;
import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.PgSearch;
import aie.adapters.storepg.PgVectors;
import aie.adapters.storepg.TestDatabase;
import aie.core.LogContext;
import aie.core.gateway.api.Embeddings;
import aie.core.gateway.api.Gateway;
import aie.core.jobs.api.JobHandler;
import aie.core.jobs.api.Jobs;
import aie.core.jobs.internal.DatabaseJobs;
import aie.core.tenancy.api.Acl;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.Applications;
import aie.core.tenancy.api.EndUsers;
import aie.core.tenancy.internal.DatabaseApplications;
import aie.core.tenancy.internal.DatabaseEndUsers;
import aie.core.trust.api.DataClass;
import aie.modules.knowledge.api.Documents.Change;
import aie.modules.knowledge.api.Documents.Content;
import aie.modules.knowledge.api.Documents.Document;
import aie.modules.knowledge.api.Documents.Pushed;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.Filter.Comparison;
import aie.modules.knowledge.api.Filter;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.modules.knowledge.api.Retrieval.Passage;
import aie.modules.knowledge.api.Retrieval;
import aie.modules.knowledge.internal.DatabaseDocuments;
import aie.modules.knowledge.internal.DatabaseKnowledgeBases;
import aie.modules.knowledge.internal.DocumentIngestion;
import aie.modules.knowledge.internal.DocumentVectors;
import aie.modules.knowledge.internal.IndexRetrieval;
import aie.ports.DatabaseBusyException;
import aie.ports.DatabaseException;
import aie.ports.DocumentFilter;
import aie.ports.SearchPort;
import aie.ports.SearchPort.Hit;
import aie.ports.SearchScope;
import aie.ports.VectorStorePort;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** What searches find, on the real scripts as engine_app (point 146), and that none finds what is another tenant's (T-3). */
@Testcontainers
class RetrievalTest {

    private static final Owner CALLER = new Owner("key_a", "ten_a", "app_a");
    private static final Owner SAME_TENANT = new Owner("key_a2", "ten_a", "app_a2");
    private static final Owner OTHER_TENANT = new Owner("key_b", "ten_b", "app_b");
    /** An end user whom nobody has checked. */
    private static final String VISITOR = "eu_visitor";
    private static final String ID = "faq:returns";
    /** The groups of somebody whom a document may let in by each of them. */
    private static final List<String> IN_MANY = IntStream.range(0, 9).mapToObj(number -> "team " + number).toList();
    private static final Path SHOP = Path.of("src/test/resources/shop");

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    /** With the pool and the times of an engine that runs. */
    private static PgPool database;

    private final PgSearch index = new PgSearch(database);
    private final Jobs jobs = new DatabaseJobs(database, (tenantId, jobId, ahead, line) -> { });
    private final Documents documents = new DatabaseDocuments(database, jobs, new DatabaseApplications(database), DataClass.SENSITIVE);
    private final DocumentIngestion ingestion = new DocumentIngestion(database, index, TokenCount::of, Optional.empty(), StandInBlobs.NO_FILES);
    private final Applications applications = new DatabaseApplications(database);
    private final EndUsers endUsers = new DatabaseEndUsers(database);
    /** By words alone, as where the region offers no vectors. */
    private final Retrieval retrieval = byWords(index, DataClass.INTERNAL);
    /** What a text means here: the vector it gets, or null for none. */
    private Function<String, float[]> meaning = text -> null;
    private final List<Embeddings.Question> asked = new ArrayList<>();
    private String space = "test/vectors/2";
    private final Embeddings embeddings = new Embeddings() {
        @Override
        public String space() {
            return space;
        }

        @Override
        public DataClass ceiling() {
            return DataClass.SENSITIVE;
        }

        @Override
        public Result embed(Request request) {
            return new Vectors(request.texts().stream().map(meaning).toList());
        }

        @Override
        public Result ofQuestion(Question question) {
            assertThat(database.insideTx()).isFalse();
            asked.add(question);
            List<float[]> made = question.texts().stream().map(meaning).toList();
            return made.contains(null) ? new NoVectors(Why.FAILED) : new Vectors(made);
        }
    };
    private final PgVectors vectors = new PgVectors(database);
    private final Retrieval byBoth = new IndexRetrieval(database, applications, endUsers, index, vectors, Optional.of(embeddings), DataClass.INTERNAL);

    private Retrieval byWords(SearchPort index, DataClass ceiling) {
        return new IndexRetrieval(database, applications, endUsers, index, vectors, Optional.empty(), ceiling);
    }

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
                -- Row by row, as to TRUNCATE the 64 parts of the index takes a tenth of a second.
                DELETE FROM engine.knowledge_documents;
                DELETE FROM engine.knowledge_bases;
                DELETE FROM engine.knowledge_word_totals;
                DELETE FROM engine.knowledge_word_counts;
                TRUNCATE engine.tenancy_tenants, engine.jobs_jobs CASCADE;
                INSERT INTO engine.tenancy_tenants (tenant_id, cell_id) VALUES ('ten_a', 'jp1'), ('ten_b', 'jp1');
                INSERT INTO engine.tenancy_applications (application_id, tenant_id, environment, api_version, default_data_class)
                VALUES ('app_a', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_a2', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_b', 'ten_b', 'test', '2026-11-05', 'internal');
                """);
    }

    private static Content content(String title, String text, DataClass dataClass) {
        return content(title, text, dataClass, Acl.PUBLIC);
    }

    private static Content content(String title, String text, DataClass dataClass, String... acl) {
        return new Content(title, text, null, null, dataClass, List.of(acl), Map.of());
    }

    private Document push(Owner caller, String id, Content content) {
        return push(caller, DEFAULT, id, content);
    }

    private Document push(Owner caller, String base, String id, Content content) {
        return ((Pushed.Taken) documents.push(caller, base, id, content)).document();
    }

    /** Pushes a document and takes it in. */
    private Document add(Owner caller, String id, String title, String text) {
        Document pushed = push(caller, id, content(title, text, DataClass.PUBLIC));
        assertThat(ingestion.run(caller.tenantId(), pushed.jobId())).isEqualTo(JobHandler.Outcome.DONE);
        return pushed;
    }

    private Document addWithVectors(Owner caller, String id, Content content, Embeddings model) {
        return addWithVectors(caller, DEFAULT, id, content, model);
    }

    /** Pushes a document, takes it in, and makes its vectors with {@link #meaning}. */
    private Document addWithVectors(Owner caller, String base, String id, Content content, Embeddings model) {
        List<String> next = new ArrayList<>();
        Jobs following = new DatabaseJobs(database, (tenantId, jobId, ahead, line) -> next.add(jobId));
        DocumentVectors job = new DocumentVectors(database, following, model, vectors);
        Document pushed = push(caller, base, id, content);
        assertThat(new DocumentIngestion(database, index, TokenCount::of, Optional.of(job), StandInBlobs.NO_FILES).run(caller.tenantId(), pushed.jobId()))
                .isEqualTo(JobHandler.Outcome.DONE);
        assertThat(job.run(caller.tenantId(), next.getFirst())).isEqualTo(JobHandler.Outcome.DONE);
        return pushed;
    }

    private Document addWithVectors(Owner caller, String id, String title, String text) {
        return addWithVectors(caller, id, content(title, text, DataClass.PUBLIC), embeddings);
    }

    /** What a search of the default knowledge base finds. */
    private static List<Passage> find(Retrieval retrieval, Owner caller, String question, int limit) {
        return find(retrieval, caller, List.of(DEFAULT), question, limit);
    }

    private static List<Passage> find(Retrieval retrieval, Owner caller, List<String> bases, String question, int limit) {
        return findFor(null, retrieval, caller, bases, question, limit);
    }

    /** What the host's search for a user finds. */
    private static List<Passage> findFor(String user, Retrieval retrieval, Owner caller, List<String> bases, String question, int limit) {
        return findFor(user, List.of(), retrieval, caller, bases, question, limit);
    }

    private static List<Passage> findFor(String user, List<String> groups, Retrieval retrieval, Owner caller, List<String> bases,
            String question, int limit) {
        return ((Retrieval.Result.Found) retrieval.find(caller, bases, user, groups, null, question, limit)).passages();
    }

    private static List<String> ids(Retrieval retrieval, Owner caller, String question, int limit) {
        return find(retrieval, caller, question, limit).stream().map(Passage::externalId).toList();
    }

    private List<String> found(Owner caller, String question) {
        return find(retrieval, caller, question, 10).stream().map(Passage::text).toList();
    }

    @Test
    void aPassageSaysWhereItIsFrom() {
        push(CALLER, ID, content("返品", "ignored", DataClass.PUBLIC));
        Document pushed = push(CALLER, ID, new Content("返品と交換", "商品の到着から7日以内なら返品できます。", "https://shop.example/returns", "ja",
                DataClass.INTERNAL, List.of(Acl.PUBLIC), Map.of("year", new BigDecimal("2026"))));
        ingestion.run("ten_a", pushed.jobId());

        assertThat(find(retrieval, CALLER, "返品したい", 10)).containsExactly(
                new Passage(DEFAULT, ID, "返品と交換", "https://shop.example/returns", "ja", Map.of("year", new BigDecimal("2026")), 2,
                        "商品の到着から7日以内なら返品できます。", DataClass.INTERNAL));
        assertThat(find(retrieval, CALLER, "駐車場", 10)).isEmpty();
    }

    /** The title is searched with each piece, though it is in none, and the best comes first. */
    @Test
    void theBestComesFirst() {
        add(CALLER, "hours", "Opening hours", "We are here from 10 to 19.");
        add(CALLER, "parking", "Parking", "The car park opens an hour before the shop. Parking is free, and hours are long.");
        add(CALLER, "gifts", "Gift wrapping", "Wrapping takes a day.");

        assertThat(find(retrieval, CALLER, "opening hours", 10)).extracting(Passage::externalId).containsExactly("hours", "parking");
        assertThat(find(retrieval, CALLER, "opening hours", 1)).extracting(Passage::externalId).containsExactly("hours");
    }

    /** Point 186: what the pieces have in common says little of which is meant. Until the words are counted, they all say as much. */
    @Test
    void aRareWordSaysMoreThanManyCommonOnes() {
        for (int i = 0; i < 20; i++) {
            add(CALLER, "costs-" + i, "Costs", "What shipping costs is said here.");
        }
        add(CALLER, "alpha", "Model", "The alpha is made of steel.");
        // Where alpha is common, which is nobody else's business.
        for (Owner other : List.of(SAME_TENANT, OTHER_TENANT)) {
            for (int i = 0; i < 20; i++) {
                add(other, "alpha-" + i, "Alpha", "All about the alpha.");
            }
            add(other, "costs", "Model", "What shipping costs is said here.");
        }

        String question = "What does shipping of an alpha costs?";
        assertThat(ids(retrieval, CALLER, question, 50)).hasSize(21).last().isEqualTo("alpha");
        assertThat(index.count("ten_b")).isEqualTo(1);
        assertThat(ids(retrieval, CALLER, question, 50)).as("another tenant's count").hasSize(21).last().isEqualTo("alpha");

        assertThat(index.count("ten_a")).as("of its two applications").isEqualTo(2);
        assertThat(ids(retrieval, CALLER, question, 50)).hasSize(21).first().isEqualTo("alpha");
        assertThat(ids(retrieval, SAME_TENANT, question, 50)).hasSize(21).first().isEqualTo("costs");
        assertThat(ids(retrieval, OTHER_TENANT, question, 50)).hasSize(21).first().isEqualTo("costs");
        assertThat(ids(retrieval, CALLER, "said", 50)).as("a word of nearly all is found").hasSize(20).doesNotContain("alpha");

        // What came since is found too, by words that nobody has counted.
        add(CALLER, "bravo", "Model", "The bravo is made of copper.");
        assertThat(ids(retrieval, CALLER, "bravo costs", 50)).hasSize(21).first().isEqualTo("bravo");
    }

    /** Point 186: of two pieces that say a word as often, the one that says less else is more about it. */
    @Test
    void aLongPieceCountsForLess() {
        add(CALLER, "long", "Notes", "The alpha is steel. " + IntStream.range(0, 100).mapToObj(i -> "word" + i).collect(Collectors.joining(" "))
                + " And alpha and alpha.");
        add(CALLER, "short", "Notes", "The alpha is steel.");

        for (int counted = 0; counted < 2; counted++) {
            assertThat(ids(retrieval, CALLER, "alpha", 10)).containsExactly("short", "long");
            index.count("ten_a");
        }
    }

    /** Point 186: each count reads all the pieces, so it is done where it may change the order, and where something was deleted. */
    @Test
    void theWordsAreCountedOnceTheDocumentsHaveChanged() throws SQLException {
        String words = "SELECT term || ' ' || pieces FROM engine.knowledge_word_counts ORDER BY 1";
        assertThat(index.count("ten_a")).as("nothing there").isZero();
        for (int i = 0; i < 10; i++) {
            add(CALLER, "faq-" + i, "Hours", i < 3 ? "early" : "late" + i);
        }
        assertThat(index.count("ten_a")).isEqualTo(1);
        assertThat(TestDatabase.firstColumn(DATABASE, words)).as("rare ones are not kept").containsExactly("early 3", "hours 10");
        assertThat(index.count("ten_a")).as("nothing has changed").isZero();

        add(CALLER, "faq-10", "Hours", "early");
        push(CALLER, "much", content("Hours", "early ".repeat(5_000), DataClass.PUBLIC));
        assertThat(index.count("ten_a")).as("one more, and one that is still to come").isZero();
        String aDayLater = "UPDATE engine.knowledge_word_totals SET counted_at = counted_at - interval '25 hours'";
        TestDatabase.asAdmin(DATABASE, aDayLater);
        assertThat(index.count("ten_a")).isEqualTo(1);
        assertThat(TestDatabase.firstColumn(DATABASE, words)).containsExactly("early 4", "hours 11");
        TestDatabase.asAdmin(DATABASE, aDayLater);
        assertThat(index.count("ten_a")).as("each day, as what came and went during a count would stay in it").isEqualTo(1);

        add(CALLER, "faq-10", "Hours", "late");
        add(CALLER, "faq-9", "Hours", "late");
        assertThat(index.count("ten_a")).as("other texts of as many pieces").isZero();
        TestDatabase.asAdmin(DATABASE, aDayLater);
        assertThat(index.count("ten_a")).isEqualTo(1);
        assertThat(TestDatabase.firstColumn(DATABASE, words)).containsExactly("early 3", "hours 11", "late 2");

        for (int i = 11; i < 14; i++) {
            add(CALLER, "faq-" + i, "Hours", "late");
        }
        assertThat(index.count("ten_a")).as("a fifth more").isEqualTo(1);
        for (int i = 0; i < 14; i++) {
            documents.remove(CALLER, DEFAULT, "faq-" + i);
        }
        assertThat(index.count("ten_a")).as("none left").isEqualTo(1);
        assertThat(TestDatabase.firstColumn(DATABASE, words)).isEmpty();
        assertThat(index.count("ten_a")).isZero();
        add(CALLER, "faq", "Hours", "early");
        assertThat(ids(retrieval, CALLER, "early", 10)).as("what comes after all was deleted").containsExactly("faq");
    }

    /** Point 186: what keeps one from being counted, here somebody who holds its row, is no matter to the others. */
    @Test
    void anApplicationThatCannotBeCountedHoldsUpNoOther() throws SQLException {
        add(CALLER, ID, "Hours", "early");
        add(SAME_TENANT, ID, "Hours", "late");
        assertThat(index.count("ten_a")).isEqualTo(2);
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.knowledge_word_totals SET counted_at = counted_at - interval '25 hours'");
        String today = "SELECT application_id FROM engine.knowledge_word_totals WHERE counted_at > now() - interval '1 hour' ORDER BY 1";
        try (Connection other = TestDatabase.admin(DATABASE); Statement statement = other.createStatement()) {
            other.setAutoCommit(false);
            statement.execute("SELECT FROM engine.knowledge_word_totals WHERE application_id = 'app_a' FOR UPDATE");

            assertThatThrownBy(() -> index.count("ten_a")).isInstanceOf(DatabaseException.class).hasMessageContaining("app_a");
            assertThat(TestDatabase.firstColumn(DATABASE, today)).containsExactly("app_a2");
        }
        assertThat(index.count("ten_a")).isEqualTo(1);
        assertThat(TestDatabase.firstColumn(DATABASE, today)).containsExactly("app_a", "app_a2");
    }

    /** As when a worker went silent, and another took its tasks. */
    @Test
    void twoWorkersCountTheSame() throws Exception {
        for (int i = 0; i < 3; i++) {
            add(CALLER, "faq-" + i, "Hours", "We are here early.");
        }
        try (ExecutorService workers = Executors.newFixedThreadPool(4)) {
            List<Future<Integer>> counts = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                counts.add(workers.submit(() -> new PgSearch(database).count("ten_a")));
            }
            for (Future<Integer> count : counts) {
                assertThat(count.get()).isBetween(0, 1);
            }
        }
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT term || ' ' || pieces FROM engine.knowledge_word_counts ORDER BY 1"))
                .containsExactly("early 3", "here 3", "hours 3", "we 3");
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
        assertThat(find(retrieval, CALLER, "returns", 1)).extracting(Passage::text).containsExactly("Returns within 7 days, code ALPHA.");
        assertThat(found(OTHER_TENANT, question)).hasSize(10).containsOnly("Returns returns within 30 days, code CHARLIE.");
        assertThat(found(CALLER, "charlie")).isEmpty();
        assertThat(found(CALLER, "bravo")).isEmpty();
        assertThat(found(new Owner("key_x", "ten_a", "app_b"), "charlie")).as("another tenant's application").isEmpty();

        documents.remove(CALLER, DEFAULT, ID);
        assertThat(found(CALLER, question)).isEmpty();
        assertThat(found(SAME_TENANT, question)).hasSize(10);
    }

    /** What no model may read that answers, and what is not for everyone, takes no place among the passages either. */
    @Test
    void aSearchLeavesOutWhatTheAskerMayNotHave() {
        for (int i = 0; i < 5; i++) {
            Document secret = push(CALLER, "secret-" + i, content("Returns returns", "returns returns returns", DataClass.PERSONAL));
            ingestion.run("ten_a", secret.jobId());
            Document staff = push(CALLER, "staff-" + i, content("Returns returns", "returns returns staff", DataClass.PUBLIC, "group:staff"));
            ingestion.run("ten_a", staff.jobId());
        }
        Document internal = push(CALLER, "internal", content("Shipping", "No returns by ship.", DataClass.INTERNAL));
        ingestion.run("ten_a", internal.jobId());

        assertThat(find(retrieval, CALLER, "returns", 1)).extracting(Passage::externalId).containsExactly("internal");
        assertThat(find(byWords(index, DataClass.PUBLIC), CALLER, "returns", 10)).isEmpty();
        assertThat(find(byWords(index, DataClass.PERSONAL), CALLER, "returns", 10)).hasSize(6);
    }

    /**
     * Point 159, ADR-0007 rule 1: a document is for whoever is in any entry of its acl. IDs are compared as they are, whatever
     * signs they hold, and a group's ID is no user's.
     */
    @ParameterizedTest
    @ValueSource(strings = {"42", "Jane Doe", "jane doe", "a,b", "{a}", "\"a\"", "\\", "NULL", "public", "group:staff", "it's ％_", " ", "😀"})
    void aDocumentIsFoundByWhomItsAclNames(String user) {
        meaning = text -> new float[] {1, 0};
        addWithVectors(CALLER, "everyone", content("Returns", "returns, for everyone", DataClass.PUBLIC), embeddings);
        addWithVectors(CALLER, "one", content("Returns", "returns, for one user", DataClass.PUBLIC, "user:" + user), embeddings);
        addWithVectors(CALLER, "two", content("Returns", "returns, for two users", DataClass.PUBLIC, "user:43", "user:" + user), embeddings);
        addWithVectors(CALLER, "group", content("Returns", "returns, for a group", DataClass.PUBLIC, "group:" + user, "group:staff"), embeddings);

        for (Retrieval search : List.of(retrieval, byBoth)) {
            assertThat(findFor(user, search, CALLER, List.of(DEFAULT), "returns", 10)).extracting(Passage::externalId)
                    .containsExactlyInAnyOrder("everyone", "one", "two");
            assertThat(findFor("43", search, CALLER, List.of(DEFAULT), "returns", 10)).extracting(Passage::externalId)
                    .containsExactlyInAnyOrder("everyone", "two");
            assertThat(find(search, CALLER, "returns", 10)).as("nobody it knows").extracting(Passage::externalId).containsExactly("everyone");
        }
    }

    /** Point 160: and by whoever is in a group that its acl names, once, however many of their groups it names. */
    @Test
    void aDocumentIsFoundByTheGroupsThatItsAclNames() {
        meaning = text -> new float[] {1, 0};
        List<String> many = IntStream.range(0, 200).mapToObj(number -> "team " + number).toList();
        for (Map.Entry<String, List<String>> document : Map.of("staff", List.of("group:staff"), "both", List.of("group:staff", "group:Staff"),
                "user", List.of("user:staff"), "many", many.subList(0, 100).stream().map(each -> "group:" + each).toList()).entrySet()) {
            addWithVectors(CALLER, document.getKey(), content("Returns", "returns for " + document.getKey(), DataClass.PUBLIC,
                    document.getValue().toArray(String[]::new)), embeddings);
        }

        for (Retrieval search : List.of(retrieval, byBoth)) {
            for (Map.Entry<List<String>, List<String>> groups : Map.of(List.of("staff"), List.of("staff", "both"), List.of("Staff"), List.of("both"),
                    List.of("staff", "Staff", "others"), List.of("staff", "both"), many, List.of("many"), List.of("user:staff", "group:staff", "public"),
                    List.<String>of(), List.<String>of(), List.<String>of()).entrySet()) {
                assertThat(findFor("jane", groups.getKey(), search, CALLER, List.of(DEFAULT), "returns", 10)).as("in " + groups.getKey())
                        .extracting(Passage::externalId).containsExactlyInAnyOrderElementsOf(groups.getValue());
                assertThat(findFor(null, groups.getKey(), search, CALLER, List.of(DEFAULT), "returns", 10)).as("nobody it knows").isEmpty();
            }
        }
    }

    /** ADR-0007 rule 4: anyone can say that they are a user whom the host has not checked. */
    @Test
    void onlyAUserWhomTheHostHasCheckedIsThatUser() {
        ingestion.run("ten_a", push(CALLER, "one", content("Returns", "returns, for Jane", DataClass.PUBLIC, "user:jane")).jobId());
        ingestion.run("ten_b", push(OTHER_TENANT, "one", content("Returns", "returns, for their Jane", DataClass.PUBLIC, "user:jane")).jobId());
        ingestion.run("ten_a", push(CALLER, "staff", content("Returns", "returns, for the staff", DataClass.PUBLIC, "group:staff")).jobId());
        String checked = endUsers.resolve(CALLER, "jane");

        assertThat(foundBy(CALLER, checked)).containsExactly("returns, for Jane");
        assertThat(foundBy(CALLER, checked, "staff")).containsExactlyInAnyOrder("returns, for Jane", "returns, for the staff");
        assertThat(foundBy(CALLER, endUsers.resolveUnverified(CALLER, "jane"), "staff")).as("in no group either").isEmpty();
        assertThat(foundBy(CALLER, endUsers.anonymous(CALLER), "staff")).isEmpty();
        assertThat(foundBy(SAME_TENANT, checked, "staff")).isEmpty();
        assertThat(foundBy(CALLER, endUsers.resolveUnverified(CALLER, "jane"))).isEmpty();
        assertThat(foundBy(CALLER, endUsers.anonymous(CALLER))).isEmpty();
        assertThat(foundBy(CALLER, endUsers.resolve(CALLER, "john"))).isEmpty();
        assertThat(foundBy(CALLER, "jane")).as("the host's ID is not the engine's").isEmpty();
        assertThat(foundBy(SAME_TENANT, checked)).as("another application's user").isEmpty();
        assertThat(foundBy(OTHER_TENANT, checked)).as("another tenant's user").isEmpty();
    }

    /** What an answer to this end user would draw on. */
    private List<String> foundBy(Owner caller, String endUserId, String... groups) {
        try {
            return retrieval.find(caller, List.of(DEFAULT), endUserId, List.of(groups), null, checked("returns"), "", DataClass.PUBLIC, 10).stream()
                    .map(Passage::text).toList();
        } finally {
            MDC.remove(LogContext.DATA_CLASS);
        }
    }

    /** Point 161: once a text is in, what the host says of it counts for the next search, whether it lets in more or fewer. */
    @Test
    void aChangeCountsFromTheNextSearchOn() {
        meaning = text -> new float[] {1, 0};
        addWithVectors(CALLER, ID, content("Returns", "returns", DataClass.PUBLIC, "user:jane"), embeddings);
        addWithVectors(SAME_TENANT, ID, content("Returns", "returns", DataClass.PUBLIC, "user:jane"), embeddings);

        change(null, "group:staff");
        assertThat(textsFor("jane")).isEmpty();
        assertThat(textsFor("john", "staff")).containsExactly("returns");
        change(null, "public");
        assertThat(textsFor(null)).containsExactly("returns");
        change(DataClass.PERSONAL);
        assertThat(textsFor("jane", "staff")).as("no model that answers may read it").isEmpty();
        change(DataClass.PUBLIC);
        assertThat(textsFor(null)).containsExactly("returns");
        documents.change(CALLER, DEFAULT, ID, new Change("https://shop.example/returns", "en", null, null, null));
        assertThat(find(retrieval, CALLER, "returns", 10)).extracting(Passage::url, Passage::locale)
                .containsExactly(tuple("https://shop.example/returns", "en"));
        assertThat(find(retrieval, SAME_TENANT, "returns", 10)).as("another application's document of the same ID").isEmpty();
    }

    /**
     * Point 161, ADR-0007 rule 7: until a newer text is in, searches find the one before, for those alone whom every acl lets in
     * that was sent since. It may be a different entry of each that does.
     */
    @Test
    void untilANewerTextIsInTheOneBeforeIsForThoseWhomEachAclLetsIn() {
        meaning = text -> new float[] {1, 0};
        addWithVectors(CALLER, ID, content("Returns", "old returns", DataClass.PUBLIC, "user:jane", "user:john", "group:staff"), embeddings);
        Document newer = push(CALLER, ID, content("Returns", "new returns", DataClass.PUBLIC, "user:jane", "user:mary", "group:shop"));

        assertThat(textsFor("jane")).as("in both").containsExactly("old returns");
        assertThat(textsFor("john")).as("in the first alone").isEmpty();
        assertThat(textsFor("mary")).as("in the second alone").isEmpty();
        assertThat(textsFor("john", "shop")).containsExactly("old returns");
        assertThat(textsFor("mary", "staff")).containsExactly("old returns");
        assertThat(textsFor("ann", "staff", "shop")).containsExactly("old returns");
        assertThat(textsFor("ann", "staff")).isEmpty();
        assertThat(textsFor(null)).isEmpty();

        change(null, "public");
        assertThat(textsFor("jane")).containsExactly("old returns");
        assertThat(textsFor("mary")).as("nobody new").isEmpty();
        assertThat(textsFor(null)).isEmpty();

        change(null, "user:mary");
        assertThat(textsFor("jane")).isEmpty();
        assertThat(textsFor("mary")).isEmpty();
        assertThat(textsFor("mary", "staff")).containsExactly("old returns");

        ingestion.run("ten_a", newer.jobId());
        assertThat(found("mary")).containsExactly("new returns");
        assertThat(found("jane", "staff", "shop")).isEmpty();
    }

    /**
     * ADR-0007 rule 7: a host takes a paragraph out, and then opens the document to everyone. Nobody new sees the paragraph, and
     * not either when the newer text does not come in.
     */
    @Test
    void whatTheHostTookOutIsSeenByNobodyNew() throws SQLException {
        Document before = push(CALLER, ID, content("Returns", "returns, and a secret", DataClass.PUBLIC, "group:staff"));
        ingestion.run("ten_a", before.jobId());
        push(CALLER, ID, content("Returns", "returns", DataClass.PUBLIC, "group:staff"));
        change(null, "public");
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.jobs_jobs SET status = 'failed', error_code = 'internal_error', finished_at = now()"
                + " WHERE status = 'queued'");

        assertThat(found(null)).isEmpty();
        assertThat(found("jane", "staff")).containsExactly("returns, and a secret");

        Document again = push(CALLER, ID, content("Returns", "returns", DataClass.PUBLIC));
        assertThat(found(null)).isEmpty();
        ingestion.run("ten_a", again.jobId());
        assertThat(found(null)).containsExactly("returns");
    }

    /** A version brings its own acl. Until it is in, the one before is for nobody whom that does not name. */
    @Test
    void aNewVersionIsForThoseItNames() {
        add(CALLER, ID, "Returns", "returns, for everyone");
        Document second = push(CALLER, ID, content("Returns", "returns, for Jane", DataClass.PUBLIC, "user:jane"));
        assertThat(found(null)).as("taken back at once").isEmpty();
        assertThat(found("jane")).containsExactly("returns, for everyone");

        ingestion.run("ten_a", second.jobId());

        assertThat(found(null)).isEmpty();
        assertThat(found("jane")).containsExactly("returns, for Jane");
    }

    /** One acl after another while no newer text comes in, and none holds another: from the eleventh on the text is for nobody. */
    @Test
    void aTextThatTooManyAclsNarrowIsForNobody() {
        String[] groups = IntStream.rangeClosed(0, 10).mapToObj(number -> "g" + number).toArray(String[]::new);
        Document before = push(CALLER, ID, content("Returns", "old returns", DataClass.PUBLIC, "group:g0"));
        ingestion.run("ten_a", before.jobId());
        Document newer = push(CALLER, ID, content("Returns", "new returns", DataClass.PUBLIC, "group:g1"));
        for (int i = 2; i <= 9; i++) {
            change(null, "group:g" + i);
        }
        assertThat(found("jane", groups)).containsExactly("old returns");
        assertThat(found("jane", Arrays.copyOfRange(groups, 1, 11))).as("all but the first").isEmpty();
        assertThat(found("jane", Arrays.copyOfRange(groups, 0, 9))).as("all but the last").isEmpty();

        change(null, "group:g10");
        assertThat(found("jane", groups)).isEmpty();
        change(null, "public");
        assertThat(found("jane", groups)).isEmpty();

        ingestion.run("ten_a", newer.jobId());
        assertThat(found(null)).containsExactly("new returns");
    }

    /** ADR-0007 rule 7: by the highest class that was named since. The newer text comes in with the one named last. */
    @Test
    void untilANewerTextIsInTheClassOfTheOneBeforeOnlyRises() {
        Document before = push(CALLER, ID, content("Returns", "old returns", DataClass.INTERNAL));
        ingestion.run("ten_a", before.jobId());
        Document newer = push(CALLER, ID, content("Returns", "new returns", DataClass.PUBLIC));
        assertThat(classes(DataClass.INTERNAL)).containsExactly(DataClass.INTERNAL);

        change(DataClass.PERSONAL);
        assertThat(classes(DataClass.INTERNAL)).isEmpty();
        change(DataClass.PUBLIC);
        assertThat(classes(DataClass.INTERNAL)).isEmpty();
        assertThat(classes(DataClass.PERSONAL)).containsExactly(DataClass.PERSONAL);

        ingestion.run("ten_a", newer.jobId());
        assertThat(classes(DataClass.PUBLIC)).containsExactly(DataClass.PUBLIC);
    }

    /** So a text that turns out to hold what no model may read is in no answer from the push of the newer one on. */
    @Test
    void aNewerTextOfAHigherClassRaisesTheOneBeforeAtOnce() {
        Document before = push(CALLER, ID, content("Returns", "old returns", DataClass.INTERNAL));
        ingestion.run("ten_a", before.jobId());

        push(CALLER, ID, content("Returns", "new returns", DataClass.PERSONAL));

        assertThat(classes(DataClass.INTERNAL)).isEmpty();
        assertThat(classes(DataClass.PERSONAL)).containsExactly(DataClass.PERSONAL);
    }

    /** Changes the document's acl, and nothing else when it names none, and its class unless that is null. */
    private void change(DataClass dataClass, String... acl) {
        assertThat(documents.change(CALLER, DEFAULT, ID, new Change(null, null, dataClass, acl.length == 0 ? null : List.of(acl), null))).isPresent();
    }

    /** What this user finds who is in these groups, by words. */
    private List<String> found(String user, String... groups) {
        return findFor(user, List.of(groups), retrieval, CALLER, List.of(DEFAULT), "returns", 10).stream().map(Passage::text).toList();
    }

    /** What this user finds by words, which is also what they find by meaning alone. */
    private List<String> textsFor(String user, String... groups) {
        List<String> byWords = found(user, groups);
        assertThat(findFor(user, List.of(groups), byBoth, CALLER, List.of(DEFAULT), "zzz", 10)).as("by meaning").extracting(Passage::text)
                .isEqualTo(byWords);
        return byWords;
    }

    /** Of which class the passages are that models up to this one are shown. */
    private List<DataClass> classes(DataClass ceiling) {
        return find(byWords(index, ceiling), CALLER, "returns", 10).stream().map(Passage::dataClass).toList();
    }

    /**
     * The text is read after the search, and by then a document may be for others, be of another class or be replaced. So its
     * readers are asked once more, and the search goes on without what may no longer be seen.
     */
    @ParameterizedTest
    @ValueSource(strings = {"reader = 'user:jane'", "data_class = 'personal'", "version = r.version + 1", "all_lists = 3"})
    void whatMayNoLongerBeSeenIsNotReadThoughTheSearchFoundIt(String change) throws SQLException {
        add(CALLER, "first", "Returns", "returns returns");
        add(CALLER, "second", "Parcels", "returns");
        assertThat(ids(retrieval, CALLER, "returns", 1)).containsExactly("first");
        Between slow = new Between(index, () -> { }, () -> { });
        slow.afterFind = () -> changeReaders(change);

        assertThat(ids(byWords(slow, DataClass.INTERNAL), CALLER, "returns", 1)).containsExactly("second");
    }

    private static void changeReaders(String change) {
        try {
            TestDatabase.asAdmin(DATABASE, "ALTER TABLE engine.knowledge_readers DISABLE TRIGGER ALL; UPDATE engine.knowledge_readers r SET "
                    + change + " FROM engine.knowledge_documents d WHERE d.document_id = r.document_id AND d.external_id = 'first';"
                    + " ALTER TABLE engine.knowledge_readers ENABLE TRIGGER ALL");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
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
                find(retrieval, CALLER, "returns within days", 1).forEach(passage -> between.add(passage.text()))), TokenCount::of, Optional.empty(), StandInBlobs.NO_FILES)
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

        assertThat(find(byWords(slow, DataClass.INTERNAL), CALLER, "returns", 10)).extracting(Passage::text)
                .containsExactly("new: returns");
    }

    /** The document is removed while its job cuts it: the index takes nothing in, and that is no failure of the job. */
    @Test
    void aDocumentRemovedWhileItIsCutLeavesNothingInTheIndex() throws SQLException {
        Document pushed = push(CALLER, ID, content("Returns", "returns", DataClass.PUBLIC));
        DocumentIngestion slow = new DocumentIngestion(database, new Between(index, () -> documents.remove(CALLER, DEFAULT, ID), () -> { }),
                TokenCount::of, Optional.empty(), StandInBlobs.NO_FILES);

        assertThat(slow.run("ten_a", pushed.jobId())).isEqualTo(JobHandler.Outcome.MISSING);
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.knowledge_search_terms")).containsExactly("0");
    }

    /**
     * Point 162, ADR-0007 rule 6: what does not fit the filter takes no place among the hits, by its words or by its meaning. An
     * attribute that a document does not have, or has in another type, fits nothing, and not even what it is different from.
     */
    @Test
    void aSearchGoesThroughTheDocumentsWhoseAttributesFit() {
        addWithAttributes("old", Map.of("year", number("2025"), "region", "jp", "draft", false));
        addWithAttributes("new", Map.of("year", number("2026.50"), "region", "eu", "draft", true));
        addWithAttributes("text", Map.of("year", "2026", "region", "JP", "draft", "true"));
        addWithAttributes("below", Map.of("year", number("-3"), "region", "😀", "day", "2026-01-31"));
        addWithAttributes("none", Map.of());

        Map<Filter, List<String>> fitting = new LinkedHashMap<>();
        fitting.put(null, List.of("below", "new", "none", "old", "text"));
        fitting.put(is("region", Comparison.EQ, "jp"), List.of("old"));
        fitting.put(is("region", Comparison.NE, "jp"), List.of("below", "new", "text"));
        fitting.put(is("year", Comparison.EQ, number("2026.5")), List.of("new"));
        fitting.put(is("year", Comparison.EQ, "2026"), List.of("text"));
        fitting.put(is("year", Comparison.NE, number("2025")), List.of("below", "new"));
        fitting.put(is("year", Comparison.GT, number("2025")), List.of("new"));
        fitting.put(is("year", Comparison.GTE, number("2025")), List.of("new", "old"));
        fitting.put(is("year", Comparison.LT, number("2025")), List.of("below"));
        fitting.put(is("year", Comparison.LTE, number("-3")), List.of("below"));
        fitting.put(is("day", Comparison.GTE, "2026-01-30"), List.of("below"));
        fitting.put(is("day", Comparison.LT, "2026-01-31"), List.of());
        // By code points, an emoji comes after the last of the characters that take one unit of UTF-16.
        fitting.put(is("region", Comparison.GT, "\uffe5"), List.of("below"));
        fitting.put(is("draft", Comparison.EQ, true), List.of("new"));
        fitting.put(is("draft", Comparison.NE, true), List.of("old"));
        fitting.put(is("region", Comparison.IN, "jp", "eu", "us"), List.of("new", "old"));
        fitting.put(is("region", Comparison.NIN, "jp", "eu", "us"), List.of("below", "text"));
        fitting.put(is("year", Comparison.IN, number("2025"), number("2.0265e3")), List.of("new", "old"));
        fitting.put(is("nobody", Comparison.NIN, "a"), List.of());
        Filter japan = is("region", Comparison.EQ, "jp");
        Filter late = is("year", Comparison.GT, number("2025"));
        fitting.put(new Filter.All(List.of(japan, late)), List.of());
        fitting.put(new Filter.Any(List.of(japan, late)), List.of("new", "old"));
        fitting.put(new Filter.All(List.of(new Filter.Any(List.of(japan, late)), is("draft", Comparison.EQ, false))), List.of("old"));
        fitting.put(new Filter.Any(List.of(new Filter.All(List.of(japan, late)), is("draft", Comparison.EQ, "true"))), List.of("text"));
        fitting.put(new Filter.Any(List.of(new Filter.All(List.of(japan)))), List.of("old"));

        fitting.forEach((filter, ids) -> {
            assertThat(fitting(retrieval, null, filter)).as("by words: %s", filter).containsExactlyElementsOf(ids);
            assertThat(fitting(byBoth, null, filter)).as("by meaning too: %s", filter).containsExactlyElementsOf(ids);
        });
    }

    /** A name or a value may hold what means something in the language that the database is asked in. */
    @Test
    void aFilterTakesEveryCharacterAsItIs() {
        List<String> hostile = List.of("\"", "\\", "\\\"", "'", "a\" == \"a", "\" || 1 == 1 || \"", "x\") || exists($.\"y", "$", "$.*", "@", "%", "%s", "?",
                "\\u0041", "\n", "\t", "\u0001", "\u007f", "a b", "}", "💡", "é", "e\u0301", "{\"a\":1}", "::text", "--", "/*");
        for (int i = 0; i < hostile.size(); i += Documents.MAX_ATTRIBUTES) {
            List<String> some = hostile.subList(i, Math.min(hostile.size(), i + Documents.MAX_ATTRIBUTES));
            addWithAttributes("doc-" + i, some.stream().collect(Collectors.toMap(each -> each, each -> each)));
        }

        for (int i = 0; i < hostile.size(); i++) {
            String each = hostile.get(i);
            String holder = "doc-" + i / Documents.MAX_ATTRIBUTES * Documents.MAX_ATTRIBUTES;
            assertThat(fitting(retrieval, null, is(each, Comparison.EQ, each))).as(each).containsExactly(holder);
            assertThat(fitting(retrieval, null, is(each, Comparison.IN, "else", each))).as(each).containsExactly(holder);
            assertThat(fitting(retrieval, null, is(each, Comparison.NE, each))).as(each).isEmpty();
            assertThat(fitting(retrieval, null, is(each + "x", Comparison.NE, each))).as(each).isEmpty();
        }
    }

    /** As deep as a filter may be, and with as many values as it may compare with. */
    @Test
    void theLargestFilterIsAnswered() {
        addWithAttributes("old", Map.of("year", number("99")));
        Filter deep = is("year", Comparison.IN, IntStream.range(0, Filter.MAX_COMPARED).mapToObj(n -> number("" + n)).toArray());
        for (int level = 0; level < Filter.MAX_JOINED; level++) {
            deep = level % 2 == 0 ? new Filter.All(List.of(deep)) : new Filter.Any(List.of(deep));
        }

        assertThat(fitting(retrieval, null, deep)).containsExactly("old");
        assertThat(fitting(retrieval, null, is("year", Comparison.LT, number("1e308")))).containsExactly("old");
        assertThat(fitting(retrieval, null, is("year", Comparison.GT, number("1e-300")))).containsExactly("old");
    }

    /** ADR-0007, rule 6: attributes are no permission, so nobody sees more by any filter, and less is no secret kept. */
    @Test
    void aFilterLetsNobodySeeMore() {
        addWithAttributes("open", Map.of("region", "jp"));
        Document closed = push(CALLER, "closed", new Content("Hours", "From 10 to 19.", null, null, DataClass.PUBLIC, List.of("user:jane"),
                Map.of("region", "jp")));
        ingestion.run("ten_a", closed.jobId());
        for (Owner other : List.of(SAME_TENANT, OTHER_TENANT)) {
            Document theirs = push(other, "theirs", new Content("Hours", "From 10 to 19.", null, null, DataClass.PUBLIC, List.of("public"),
                    Map.of("region", "jp")));
            ingestion.run(other.tenantId(), theirs.jobId());
        }
        Filter any = new Filter.Any(List.of(is("region", Comparison.EQ, "jp"), is("region", Comparison.NE, "jp")));

        assertThat(fitting(retrieval, null, any)).containsExactly("open");
        assertThat(fitting(retrieval, "jane", any)).containsExactly("closed", "open");
    }

    /** Each search is narrowed before it ranks: neither what the asker may not see nor what does not fit takes a place among the hits. */
    @Test
    void whatDoesNotFitOrMayNotBeSeenTakesNoPlaceAmongTheHits() throws SQLException {
        meaning = text -> text.startsWith("Shipping") ? new float[] {1, 1} : new float[] {1, 0};
        Map.of("for-staff", List.of("group:staff", "jp"), "elsewhere", List.of("public", "eu")).forEach((closer, said) ->
                addWithVectors(CALLER, closer, new Content("Returns", "returns returns", null, null, DataClass.PUBLIC, said.subList(0, 1),
                        Map.of("region", said.get(1))), embeddings));
        addWithVectors(CALLER, "fits", new Content("Shipping", "No returns by ship.", null, null, DataClass.PUBLIC, List.of("public"),
                Map.of("region", "jp")), embeddings);
        Hit fits = new Hit(TestDatabase.firstColumn(DATABASE, "SELECT document_id FROM engine.knowledge_documents WHERE external_id = 'fits'")
                .getFirst(), 1, 1);
        List<String> bases = TestDatabase.firstColumn(DATABASE, "SELECT knowledge_base_id FROM engine.knowledge_bases");
        SearchScope scope = new SearchScope("app_a", bases, List.of("public"), List.of("public"), new DocumentFilter.In("region", List.of("jp")));

        assertThat(index.find("ten_a", new SearchPort.Question(scope, "returns", 1))).containsExactly(fits);
        assertThat(vectors.find("ten_a", new VectorStorePort.Question(scope, space, new float[] {1, 0}, 1))).containsExactly(fits);
    }

    /** A question to answer goes by a filter too. But the model is not told the attributes, and the answer holds its passages long. */
    @Test
    void aQuestionToAnswerGoesByAFilterAndIsNotToldTheAttributes() {
        addWithAttributes("plan", Map.of("note", "n".repeat(Documents.MAX_ATTRIBUTE_TEXT)));
        addWithAttributes("draft", Map.of("note", "draft"));
        Filter noDraft = is("note", Comparison.NE, "draft");

        assertThat(fitting(byBoth, null, noDraft)).containsExactly("plan");
        for (Retrieval search : List.of(retrieval, byBoth)) {
            try {
                assertThat(search.find(CALLER, List.of(DEFAULT), endUsers.anonymous(CALLER), List.of(), noDraft, checked("hours"), "hours",
                        DataClass.PUBLIC, 10)).singleElement().returns("plan", Passage::externalId).returns(Map.of(), Passage::attributes);
            } finally {
                MDC.remove(LogContext.DATA_CLASS);
            }
        }
    }

    /**
     * ADR-0007, rule 7: a change of the attributes counts from the next search on, and does so for the text in use while a newer
     * one is still to come. Those that are pushed with a newer text come with it, as they may say nothing true of the one before.
     */
    @Test
    void attributesCountFromTheNextSearchOnAndThoseOfANewerTextWithIt() {
        addWithAttributes("plan", Map.of("year", number("2025")));
        Filter before = is("year", Comparison.EQ, number("2025"));
        Filter after = is("year", Comparison.EQ, number("2026"));

        documents.change(CALLER, DEFAULT, "plan", new Change(null, null, null, null, Map.of("year", number("2026"))));
        assertThat(fitting(retrieval, null, before)).isEmpty();
        assertThat(fitting(retrieval, null, after)).containsExactly("plan");

        Document newer = push(CALLER, "plan", new Content("Hours", "Newer hours.", null, null, DataClass.PUBLIC, List.of("public"),
                Map.of("year", number("2025"))));
        assertThat(fitting(retrieval, null, before)).as("the newer text is still to come").isEmpty();
        assertThat(fitting(retrieval, null, after)).containsExactly("plan");
        documents.change(CALLER, DEFAULT, "plan", new Change(null, null, null, null, Map.of("year", number("2027"))));
        assertThat(fitting(retrieval, null, after)).as("a change waits for no text").isEmpty();
        assertThat(fitting(retrieval, null, is("year", Comparison.EQ, number("2027")))).containsExactly("plan");
        ingestion.run("ten_a", newer.jobId());
        assertThat(fitting(retrieval, null, is("year", Comparison.EQ, number("2027")))).containsExactly("plan");
    }

    private void addWithAttributes(String id, Map<String, Object> attributes) {
        meaning = text -> new float[] {1, 0};
        addWithVectors(CALLER, id, new Content("Hours", "From 10 to 19.", null, null, DataClass.PUBLIC, List.of(Acl.PUBLIC), attributes),
                embeddings);
    }

    /** The documents that a search with this filter finds, in the order of their IDs. */
    private static List<String> fitting(Retrieval retrieval, String user, Filter filter) {
        return ((Retrieval.Result.Found) retrieval.find(CALLER, List.of(DEFAULT), user, List.of(), filter, "hours", 50)).passages().stream()
                .map(Passage::externalId).sorted().toList();
    }

    private static Filter is(String attribute, Comparison comparison, Object... values) {
        return new Filter.Compared(comparison, attribute, List.of(values));
    }

    private static BigDecimal number(String number) {
        return new BigDecimal(number);
    }

    /**
     * Point 158-2: a search goes through the knowledge bases that it names. What is in another takes no place among the hits,
     * by its words or by its meaning.
     */
    @Test
    void aSearchGoesThroughTheKnowledgeBasesItNames() {
        KnowledgeBases bases = new DatabaseKnowledgeBases(database);
        meaning = text -> new float[] {1, 0};
        assertThat(byBoth.find(CALLER, List.of(DEFAULT), null, List.of(), null, "hours", 10)).as("before it has a row")
                .isEqualTo(new Retrieval.Result.Found(List.of()));
        for (String base : List.of("staff", "blog", DEFAULT)) {
            bases.put(CALLER, base, base);
            for (int i = 0; i < 12; i++) {
                addWithVectors(CALLER, base, "hours-" + i, content("Hours", "The hours of " + base, DataClass.PUBLIC), embeddings);
            }
        }
        bases.put(CALLER, "empty", "Empty");
        bases.put(OTHER_TENANT, "theirs", "Theirs");

        for (Retrieval search : List.of(retrieval, byBoth)) {
            assertThat(find(search, CALLER, "hours", 10)).hasSize(10).extracting(Passage::knowledgeBase, Passage::text)
                    .containsOnly(tuple(DEFAULT, "The hours of default"));
            assertThat(find(search, CALLER, List.of("staff"), "hours", 10)).hasSize(10).extracting(Passage::knowledgeBase, Passage::text)
                    .containsOnly(tuple("staff", "The hours of staff"));
            assertThat(find(search, CALLER, List.of("staff", "empty", "blog"), "hours", 50)).hasSize(24).extracting(Passage::knowledgeBase)
                    .containsOnly("staff", "blog");
            assertThat(find(search, CALLER, List.of("empty"), "hours", 10)).isEmpty();
            assertThat(search.find(CALLER, List.of("staff", "stuff", "theirs"), null, List.of(), null, "hours", 10))
                    .isEqualTo(new Retrieval.Result.NoKnowledgeBase("stuff"));
            assertThat(search.find(CALLER, List.of("theirs"), null, List.of(), null, "hours", 10))
                    .isEqualTo(new Retrieval.Result.NoKnowledgeBase("theirs"));
        }
    }

    /** Nobody is there to be told that an assistant names a knowledge base which is gone, so its visitor still gets an answer. */
    @Test
    void aQuestionToAnswerPassesByAKnowledgeBaseThatIsGone() {
        add(CALLER, "hours", "Hours", "From 10 to 19.");
        try {
            assertThat(retrieval.find(CALLER, List.of("gone", DEFAULT), VISITOR, List.of(), null, checked("hours"), "", DataClass.PUBLIC, 10))
                    .extracting(Passage::text).containsExactly("From 10 to 19.");
            assertThat(retrieval.find(CALLER, List.of("gone"), VISITOR, List.of(), null, checked("hours"), "", DataClass.PUBLIC, 10)).isEmpty();
        } finally {
            MDC.remove(LogContext.DATA_CLASS);
        }
    }

    /**
     * Point 158-3: a knowledge base is removed between the search and the reading of what it found. It had more than a search
     * looks at, and all better, so the others are searched once more.
     */
    @Test
    void nothingIsFoundOfAKnowledgeBaseThatIsRemovedDuringTheSearch() {
        KnowledgeBases bases = new DatabaseKnowledgeBases(database);
        bases.put(CALLER, "staff", "For staff");
        for (int i = 0; i < 51; i++) {
            ingestion.run("ten_a", push(CALLER, "staff", ID + i, content("Returns", "returns, for staff", DataClass.PUBLIC)).jobId());
        }
        add(CALLER, ID, "Parcels", "returns");
        assertThat(find(retrieval, CALLER, List.of("staff", DEFAULT), "returns", 1)).extracting(Passage::knowledgeBase)
                .containsExactly("staff");
        Between slow = new Between(index, () -> { }, () -> { });
        slow.afterFind = () -> bases.remove(CALLER, "staff");

        assertThat(find(byWords(slow, DataClass.INTERNAL), CALLER, List.of("staff", DEFAULT), "returns", 1))
                .extracting(Passage::knowledgeBase).containsExactly(DEFAULT);

        assertThat(retrieval.find(CALLER, List.of("staff", DEFAULT), null, List.of(), null, "returns", 1))
                .isEqualTo(new Retrieval.Result.NoKnowledgeBase("staff"));
    }

    /**
     * Right after many documents came, PostgreSQL has counted none of them. A search must not go through all of them for
     * each piece then, which took half a minute for as many as these, nor for each hit. Nor may it do so once they are counted,
     * beside many smaller tenants.
     */
    @Test
    void aSearchAmongManyDocumentsIsNotSlow() throws SQLException {
        meaning = RetrievalTest::eastForHours;
        // Each document lets somebody in by 10 entries, but is once in the list of what they may see.
        List<String> acl = new ArrayList<>(List.of("public"));
        IN_MANY.forEach(group -> acl.add("group:" + group));
        addWithVectors(CALLER, "hours", new Content("Hours", "We are here from 10 to 19.", null, null, DataClass.PUBLIC, acl,
                Map.of("year", number("2026"), "region", "jp")), embeddings);
        TestDatabase.asAdmin(DATABASE, """
                SET search_path = engine, extensions;
                INSERT INTO knowledge_documents
                    (document_id, tenant_id, application_id, knowledge_base_id, external_id, version, searchable_version, pieces)
                SELECT 'doc_' || n, tenant_id, application_id, knowledge_base_id, 'gifts-' || n, 1, 1, 1
                FROM knowledge_documents, generate_series(1, 9999) n;
                INSERT INTO knowledge_document_versions
                    (tenant_id, application_id, document_id, version, job_id, title, data_class, acl, attributes, content, content_hash)
                SELECT tenant_id, application_id, 'doc_' || n, 1, 'job_' || n, 'Gifts', data_class, acl, attributes, 'We wrap them.',
                    repeat('a', 64)
                FROM knowledge_document_versions, generate_series(1, 9999) n;
                INSERT INTO knowledge_chunks (tenant_id, document_id, version, position, content)
                SELECT tenant_id, 'doc_' || n, 1, 1, 'We wrap them.' FROM knowledge_chunks, generate_series(1, 9999) n;
                INSERT INTO knowledge_readers
                    (tenant_id, application_id, knowledge_base_id, reader, document_id, version, data_class)
                SELECT tenant_id, application_id, knowledge_base_id, reader, 'doc_' || n, 1, data_class
                FROM knowledge_readers, generate_series(1, 9999) n;
                INSERT INTO knowledge_search_terms (tenant_id, application_id, document_id, version, tokenizer, position, terms)
                SELECT tenant_id, application_id, 'doc_' || n, 1, tokenizer, 1, 'gifts:1A wrap:2'
                FROM knowledge_search_terms, generate_series(1, 9999) n;
                INSERT INTO knowledge_vectors (tenant_id, application_id, document_id, version, space, position, embedding)
                SELECT tenant_id, application_id, 'doc_' || n, 1, space, 1, '[0,1]'
                FROM knowledge_vectors, generate_series(1, 9999) n;
                """);
        assertSearchedInTime();
        assertThat(index.count("ten_a")).isEqualTo(1);
        assertSearchedInTime();

        TestDatabase.asAdmin(DATABASE, """
                SET search_path = engine, extensions;
                SET session_replication_role = replica;
                INSERT INTO knowledge_documents
                    (document_id, tenant_id, application_id, knowledge_base_id, external_id, version, searchable_version, pieces)
                SELECT document_id || '_' || n, 'ten_' || n, 'app_' || n, 'kb_' || n, external_id, 1, 1, 1
                FROM knowledge_documents, generate_series(1, 100) n WHERE external_id LIKE 'gifts-%00';
                INSERT INTO knowledge_document_versions
                    (tenant_id, application_id, document_id, version, job_id, title, data_class, acl, content, content_hash)
                SELECT 'ten_' || n, 'app_' || n, document_id || '_' || n, 1, job_id || '_' || n, title, data_class, acl, content, content_hash
                FROM knowledge_document_versions, generate_series(1, 100) n WHERE document_id LIKE 'doc_%00';
                INSERT INTO knowledge_readers
                    (tenant_id, application_id, knowledge_base_id, reader, document_id, version, data_class)
                SELECT 'ten_' || n, 'app_' || n, 'kb_' || n, reader, document_id || '_' || n, 1, data_class
                FROM knowledge_readers, generate_series(1, 100) n WHERE document_id LIKE 'doc_%00' AND reader = 'public';
                ANALYZE;
                """);
        assertSearchedInTime();
    }

    /**
     * That a search is done in 5 seconds, and gets to what it found by the primary key of each table. It has a quarter of the
     * usual memory, which a list with every entry in it does not fit into, as one of 40 entries for each does not otherwise.
     */
    private void assertSearchedInTime() {
        PgDatabase impatient = new PgDatabase(new DriverManagerDataSource(DATABASE.getJdbcUrl() + "&options=-c%20work_mem=1MB", "engine_app",
                TestDatabase.APP_PASSWORD), Duration.ofSeconds(5));
        RecordingDatabase recording = new RecordingDatabase(impatient);
        Retrieval search = new IndexRetrieval(recording, applications, endUsers, new PgSearch(impatient), new PgVectors(impatient),
                Optional.of(embeddings), DataClass.INTERNAL);

        assertThat(find(search, CALLER, "Hours", 50)).hasSize(50).first().returns("hours", Passage::externalId);
        assertThat(findFor("jane", IN_MANY, search, CALLER, List.of(DEFAULT), "Hours", 50)).as("somebody in many groups").hasSize(50)
                .first().returns("hours", Passage::externalId);
        assertThat(((Retrieval.Result.Found) search.find(CALLER, List.of(DEFAULT), "jane", IN_MANY, is("year", Comparison.GTE, number("2026")),
                "Hours", 50)).passages()).as("with a filter that all fit").hasSize(50).first().returns("hours", Passage::externalId);
        assertThat(recording.plan("ten_a", "AS hit").findValuesAsString("Index Name")).contains("knowledge_documents_pkey",
                "knowledge_document_versions_pkey", "knowledge_chunks_pkey", "knowledge_readers_pkey");
    }

    private static SearchScope publicOf(String applicationId, List<String> bases) {
        return new SearchScope(applicationId, bases, List.of("public"), List.of("public"), null);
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

    /** V-8: a question's words say nothing of those that were cut another way, as while an index is made anew. */
    @Test
    void wordsCutAnotherWayAreNotCompared() throws SQLException {
        add(CALLER, ID, "Returns", "returns");
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.knowledge_search_terms SET tokenizer = 'cjk-bigrams-0'");

        assertThat(found(CALLER, "returns")).isEmpty();
    }

    /**
     * Point 158-1: every statement names the application, so it reads the one part of the index that has it, whatever goes on
     * in the others, such as a lock on all of one. Each runs on a connection of its own here: for a statement that came often,
     * PostgreSQL keeps one plan for all applications, and then locks every part before it reads the one.
     */
    @Test
    void anotherApplicationsPartOfTheIndexIsNotTouched() throws SQLException {
        meaning = RetrievalTest::eastForHours;
        addWithVectors(CALLER, "hours", "Hours", "We are here from 10 to 19.");
        addWithVectors(OTHER_TENANT, "hours", "Hours", "We are here from 11 to 20.");
        String id = TestDatabase.firstColumn(DATABASE, "SELECT document_id FROM engine.knowledge_documents WHERE application_id = 'app_a'")
                .getFirst();
        String base = TestDatabase.firstColumn(DATABASE, "SELECT knowledge_base_id FROM engine.knowledge_bases WHERE application_id = 'app_a'")
                .getFirst();
        List<String> parts = TestDatabase.firstColumn(DATABASE, """
                SELECT DISTINCT tableoid::regclass::text FROM engine.knowledge_search_terms WHERE application_id = 'app_b'
                UNION SELECT DISTINCT tableoid::regclass::text FROM engine.knowledge_vectors WHERE application_id = 'app_b'
                """);
        PgDatabase fresh = new PgDatabase(new DriverManagerDataSource(DATABASE.getJdbcUrl(), "engine_app", TestDatabase.APP_PASSWORD),
                Duration.ofSeconds(30));
        PgSearch words = new PgSearch(fresh);
        PgVectors store = new PgVectors(fresh);
        VectorStorePort.Version version = new VectorStorePort.Version("app_a", id, 1);
        try (Connection other = TestDatabase.admin(DATABASE); Statement statement = other.createStatement()) {
            other.setAutoCommit(false);
            statement.execute("LOCK TABLE " + String.join(", ", parts) + " IN ACCESS EXCLUSIVE MODE");

            SearchScope scope = publicOf("app_a", List.of(base));
            assertThat(words.find("ten_a", new SearchPort.Question(scope, "hours", 10))).containsExactly(new Hit(id, 1, 1));
            assertThat(store.find("ten_a", new VectorStorePort.Question(scope, space, new float[] {1, 0}, 10)))
                    .containsExactly(new Hit(id, 1, 1));
            assertThat(store.last("ten_a", version, space)).isEqualTo(1);
            words.add("ten_a", new SearchPort.Version("app_a", id, 1, "Hours"), List.of("From 9 to 18."));
            store.add("ten_a", version, space, 2, List.of(new float[] {1, 0}));
            assertThat(new DatabaseDocuments(fresh, jobs, applications, DataClass.SENSITIVE).remove(CALLER, DEFAULT, "hours")).isTrue();
        }
        assertThat(ids(byBoth, OTHER_TENANT, "too late?", 10)).containsExactly("hours");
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

        assertThat(find(retrieval, CALLER, "発送はいつですか。".repeat(3_500), Retrieval.MAX_PASSAGES)).hasSize(Retrieval.MAX_PASSAGES);
    }

    /** East for what is said of hours, north for the rest: a stand-in for what a model knows of meanings. */
    private static float[] eastForHours(String text) {
        return text.matches("(?s).*(Hours|closed|late).*") ? new float[] {1, 0.1F} : new float[] {0.1F, 1};
    }

    /** Point 149: the question shares no word with the document that answers it. */
    @Test
    void whatMeansTheSameIsFoundInOtherWords() {
        meaning = RetrievalTest::eastForHours;
        addWithVectors(CALLER, "hours", "Hours", "We are here from 10 to 19.");
        addWithVectors(CALLER, "gifts", "Gift wrapping", "Wrapping takes a day.");

        assertThat(ids(retrieval, CALLER, "too late?", 10)).isEmpty();
        assertThat(ids(byBoth, CALLER, "too late?", 10)).as("the closest first, and however far, the rest").containsExactly("hours", "gifts");
        assertThat(ids(byBoth, CALLER, "too late?", 1)).containsExactly("hours");
        assertThat(asked).hasSize(2).allSatisfy(question -> {
            assertThat(question.tenantId()).isEqualTo("ten_a");
            assertThat(question.applicationId()).isEqualTo("app_a");
            assertThat(question.dataClass()).as("the application's own").isEqualTo(DataClass.INTERNAL);
            assertThat(question.within()).isEqualTo(Duration.ofSeconds(2));
        });
    }

    /** A piece that both searches find comes before one that either finds alone. */
    @Test
    void whatBothSearchesFindComesFirst() {
        meaning = RetrievalTest::eastForHours;
        addWithVectors(CALLER, "both", "Hours", "Is the shop open late? Until 19.");
        addWithVectors(CALLER, "meaning", "Hours", "We are here from 10.");
        addWithVectors(CALLER, "words", "Shipping", "The shop ships until noon, and is open to is the open.");

        assertThat(ids(byBoth, CALLER, "is the shop open late", 10).getFirst()).isEqualTo("both");
        assertThat(ids(byBoth, CALLER, "is the shop open late", 10)).containsExactlyInAnyOrder("both", "meaning", "words");
    }

    /** ADR-0006: without a vector, as when the budget is spent or the model is down, the words are searched all the same. */
    @Test
    void aQuestionWithoutAVectorIsSearchedForByItsWords() {
        meaning = RetrievalTest::eastForHours;
        addWithVectors(CALLER, "hours", "Hours", "We are here from 10 to 19.");
        addWithVectors(CALLER, "gifts", "Gift wrapping", "Wrapping takes a day.");
        meaning = text -> null;

        assertThat(ids(byBoth, CALLER, "wrapping", 10)).containsExactly("gifts");
        assertThat(ids(byBoth, CALLER, "too late?", 10)).isEmpty();
    }

    /** Most applications may have none, and each of their visitors' questions would cost a call. */
    @Test
    void anApplicationWithoutDocumentsAsksForNoVector() {
        meaning = RetrievalTest::eastForHours;
        addWithVectors(SAME_TENANT, "hours", "Hours", "We are here from 10 to 19.");
        push(CALLER, ID, content("Hours", "Not taken in yet.", DataClass.PUBLIC));
        addWithVectors(CALLER, "staff", content("Hours", "For the staff from 9.", DataClass.PUBLIC, "user:jane"), embeddings);

        assertThat(find(byBoth, CALLER, "too late?", 10)).as("nor does one whose documents are not for who asks").isEmpty();
        assertThat(asked).isEmpty();
    }

    /** A document whose vectors are still to be made is found by its words meanwhile, beside those that have theirs. */
    @Test
    void aDocumentWithoutVectorsIsFoundByItsWords() {
        meaning = RetrievalTest::eastForHours;
        addWithVectors(CALLER, "hours", "Hours", "We are here from 10 to 19.");
        add(CALLER, "gifts", "Gift wrapping", "Wrapping takes a day.");

        assertThat(ids(byBoth, CALLER, "wrapping", 10)).as("what it means counts more than its words").containsExactly("hours", "gifts");
        assertThat(ids(byBoth, CALLER, "too late?", 10)).containsExactly("hours");
    }

    /**
     * As many pieces mean something as there are, so what the words alone find, such as an article's number, or the only
     * document that was just changed and has no vectors yet, needs a place of its own among them.
     */
    @Test
    void whatTheWordsAloneFindIsAmongTheFirstFiveOfManyThatMeanSomething() {
        meaning = text -> new float[] {1, 0.1F};
        for (int i = 0; i < 60; i++) {
            addWithVectors(CALLER, "other-" + i, "Other", "Something else.");
        }
        add(CALLER, "part", "Spare part", "The kettle's lid is ZX-9000.");

        assertThat(ids(byBoth, CALLER, "ZX-9000", 5)).hasSize(5).contains("part");
    }

    /** ADR-0006, when the vectors cannot be searched, as while the database is busy: what the words found is not lost. */
    @Test
    void whileTheVectorsCannotBeSearchedTheWordsAre() {
        meaning = RetrievalTest::eastForHours;
        addWithVectors(CALLER, "hours", "Hours", "We are here from 10 to 19.");
        addWithVectors(CALLER, "gifts", "Gift wrapping", "Wrapping takes a day.");
        List<VectorStorePort.Question> searched = new ArrayList<>();
        VectorStorePort broken = new VectorStorePort() {
            @Override
            public void add(String tenantId, Version version, String space, long first, List<float[]> vectors) {
                throw new UnsupportedOperationException();
            }

            @Override
            public long last(String tenantId, Version version, String space) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<Hit> find(String tenantId, Question question) {
                searched.add(question);
                throw new DatabaseBusyException("made up by the test", null);
            }
        };

        // A document that goes while it is found has the words searched once more.
        Between leaving = new Between(index, () -> { }, () -> { });
        add(CALLER, "leaving", "Wrapping", "Wrapping paper.");
        leaving.afterFind = () -> documents.remove(CALLER, DEFAULT, "leaving");

        assertThat(ids(new IndexRetrieval(database, applications, endUsers, leaving, broken, Optional.of(embeddings), DataClass.INTERNAL), CALLER,
                "wrapping", 10)).containsExactly("gifts");
        assertThat(searched).as("the vectors are tried once, as each try may wait").hasSize(1);
    }

    /** S-6: from here on the lines of the request say its class, as an answer's do, since its words are looked for by SQL. */
    @Test
    void theLogContextSaysTheClassOfTheSearch() {
        add(CALLER, "gifts", "Gift wrapping", "Wrapping takes a day.");
        try {
            find(retrieval, CALLER, "wrapping", 10);

            assertThat(MDC.get(LogContext.DATA_CLASS)).isEqualTo("internal");
        } finally {
            MDC.remove(LogContext.DATA_CLASS);
        }
    }

    /**
     * Point 151: a question that is to be answered is of the class of its call, whatever the application's default is, and
     * comes with the receipt of its check. Each passage says the class of its document, which the call goes by.
     */
    @Test
    void aQuestionToAnswerIsOfTheClassOfItsCall() {
        meaning = RetrievalTest::eastForHours;
        addWithVectors(CALLER, "hours", content("Hours", "We are here from 10 to 19.", DataClass.PUBLIC), embeddings);
        Gateway.Checked checked = checked("too late?");
        asked.clear();
        try {
            assertThat(byBoth.find(CALLER, List.of(DEFAULT), VISITOR, List.of(), null, checked, "", DataClass.PERSONAL, 10)).singleElement()
                    .extracting(Passage::externalId, Passage::dataClass).containsExactly("hours", DataClass.PUBLIC);

            assertThat(asked).singleElement().satisfies(question -> {
                assertThat(question.text()).isEqualTo("too late?");
                assertThat(question.dataClass()).isEqualTo(DataClass.PERSONAL);
                assertThat(question.checked()).isSameAs(checked);
            });
            assertThat(MDC.get(LogContext.DATA_CLASS)).isEqualTo("personal");
        } finally {
            MDC.remove(LogContext.DATA_CLASS);
        }
    }

    private static Gateway.Checked checked(String question) {
        return (Gateway.Checked) Proxy.newProxyInstance(RetrievalTest.class.getClassLoader(), new Class<?>[] {Gateway.Checked.class},
                (proxy, method, arguments) -> question);
    }

    private static List<String> follow(Retrieval retrieval, String before, String question, int limit) {
        try {
            return retrieval.find(CALLER, List.of(DEFAULT), VISITOR, List.of(), null, checked(question), before, DataClass.PUBLIC, limit).stream()
                    .map(Passage::text).toList();
        } finally {
            MDC.remove(LogContext.DATA_CLASS);
        }
    }

    /** Point 153: a question that says little by itself is about what was said before it, by its words and by its meaning. */
    @Test
    void aQuestionIsAlsoAboutWhatWasSaidBeforeIt() {
        add(CALLER, "pans", "Frying pans", "Small 4,400 yen, big 5,500 yen.");
        add(CALLER, "kettles", "Kettles", "Boil water twice before the first use.");

        assertThat(follow(retrieval, "", "And that?", 10)).isEmpty();
        assertThat(follow(retrieval, "Do you sell frying pans?\nYes, in two sizes.", "And that?", 10))
                .containsExactly("Small 4,400 yen, big 5,500 yen.");

        meaning = text -> text.contains("sizes") ? new float[] {1, 0} : text.startsWith("Frying") ? new float[] {1, 0.1f}
                : text.startsWith("Gifts") ? new float[] {1, 1} : new float[] {0, 1};
        addWithVectors(CALLER, "pans", "Frying pans", "The big one is 26 cm wide.");
        addWithVectors(CALLER, "gifts", "Gifts", "We wrap them.");
        addWithVectors(CALLER, "hours", "Hours", "From 10 to 19.");
        assertThat(follow(byBoth, "", "And that?", 2)).containsExactly("From 10 to 19.", "We wrap them.");
        assertThat(follow(byBoth, "Yes, in two sizes.", "And that?", 2)).containsExactly("From 10 to 19.", "The big one is 26 cm wide.");
    }

    /** What the question asks by itself comes first, when what was said before it was about something else. */
    @Test
    void aQuestionOfSomethingElseStillFindsWhatItAsks() {
        for (int i = 0; i < 20; i++) {
            add(CALLER, "pans-" + i, "Frying pans", "Frying pans, sizes and prices, part " + i + ".");
        }
        add(CALLER, "hours", "Opening hours", "From 10 to 19.");

        assertThat(follow(retrieval, "Do you sell frying pans in two sizes?\nYes, frying pans of all sizes and prices.", "opening hours?", 3))
                .contains("From 10 to 19.");
    }

    /** Blueprint 8.8: the vectors of another model say nothing about this one's, and may be of another length. */
    @Test
    void onlyVectorsOfTheQuestionsOwnSpaceAreCompared() {
        meaning = RetrievalTest::eastForHours;
        addWithVectors(CALLER, "hours", "Hours", "We are here from 10 to 19.");
        space = "test/other/3";
        meaning = text -> new float[] {1, 0, 0};

        assertThat(ids(byBoth, CALLER, "too late?", 10)).isEmpty();
        addWithVectors(CALLER, "gifts", "Gift wrapping", "Wrapping takes a day.");
        assertThat(ids(byBoth, CALLER, "too late?", 10)).containsExactly("gifts");
    }

    /** T-3 for the vectors: every document means the same as the question, and each asker still finds its own alone. */
    @Test
    void aSearchByMeaningFindsNothingOfAnotherTenant() throws SQLException {
        meaning = text -> new float[] {1, 0};
        addWithVectors(CALLER, ID, "Returns", "ALPHA");
        for (int i = 0; i < 12; i++) {
            addWithVectors(SAME_TENANT, i == 0 ? ID : "copy-" + i, "Returns", "BRAVO");
            addWithVectors(OTHER_TENANT, i == 0 ? ID : "copy-" + i, "Returns", "CHARLIE");
        }

        assertThat(find(byBoth, CALLER, "Send it back", 10)).extracting(Passage::text).containsExactly("ALPHA");
        assertThat(find(byBoth, CALLER, "Send it back", 1)).extracting(Passage::text).containsExactly("ALPHA");
        assertThat(find(byBoth, SAME_TENANT, "Send it back", 10)).hasSize(10).extracting(Passage::text).containsOnly("BRAVO");
        assertThat(find(byBoth, OTHER_TENANT, "Send it back", 10)).hasSize(10).extracting(Passage::text).containsOnly("CHARLIE");
        assertThat(find(byBoth, new Owner("key_x", "ten_a", "app_b"), "Send it back", 10)).as("another tenant's application").isEmpty();
        List<String> bases = TestDatabase.firstColumn(DATABASE, "SELECT knowledge_base_id FROM engine.knowledge_bases");
        assertThat(bases).hasSize(3);
        SearchScope theirs = publicOf("app_b", bases);
        assertThat(vectors.find("ten_a", new VectorStorePort.Question(theirs, space, new float[] {1, 0}, 10))).isEmpty();
        assertThat(index.find("ten_a", new SearchPort.Question(theirs, "returns", 10))).isEmpty();

        documents.remove(CALLER, DEFAULT, ID);
        assertThat(find(byBoth, CALLER, "Send it back", 10)).isEmpty();
    }

    /** What the asker may not have takes no place among the closest either. */
    @Test
    void aSearchByMeaningLeavesOutWhatTheAskerMayNotHave() {
        meaning = text -> text.startsWith("Shipping") ? new float[] {1, 1} : new float[] {1, 0};
        for (int i = 0; i < 5; i++) {
            addWithVectors(CALLER, "secret-" + i, content("Returns", "secret", DataClass.PERSONAL), embeddings);
            addWithVectors(CALLER, "staff-" + i, content("Returns", "staff", DataClass.PUBLIC, "group:staff"), embeddings);
        }
        addWithVectors(CALLER, "internal", content("Shipping", "By ship.", DataClass.INTERNAL), embeddings);

        assertThat(ids(byBoth, CALLER, "Send it back", 1)).containsExactly("internal");
        assertThat(ids(byBoth, CALLER, "Send it back", 10)).containsExactly("internal");
    }

    /** A new version is found by its words from when it is published, and what the version before it meant counts no more. */
    @Test
    void theMeaningOfAVersionThatWasReplacedCountsNoMore() {
        meaning = RetrievalTest::eastForHours;
        addWithVectors(CALLER, ID, "Hours", "old: from 10 to 19");
        add(CALLER, ID, "Hours", "new: from 11 to 20");

        assertThat(find(byBoth, CALLER, "too late?", 10)).isEmpty();
        assertThat(find(byBoth, CALLER, "from 10 to 19", 10)).extracting(Passage::text).containsExactly("new: from 11 to 20");
    }

    /** V-5: for 90 questions to a shop's 30 documents, the document with the answer is among the first five at least 72 times. */
    @Test
    void aShopsQuestionsFindTheirDocuments() throws IOException {
        for (String[] document : shop()) {
            add(CALLER, document[0], document[1], document[2]);
        }

        assertThat(index.count("ten_a")).isEqualTo(1);

        assertThat(missed(retrieval)).hasSizeLessThanOrEqualTo(18);
    }

    /**
     * V-5 with what the documents mean (point 149), by vectors that the model of jp made: at least 86 times. The gateway
     * masks and checks here as it does in the api.
     */
    @Test
    void aShopsQuestionsFindTheirDocumentsInOtherWords() throws IOException {
        Embeddings model = Models.embeddings(RegionPacks.read("jp"), new RecordedVectors(RecordedVectors.SHOP), (entry, content) -> { },
                estimate -> used -> { }, TestApi.WITHIN_BUDGET, TestApi.TELEMETRY, TestApi.TENANT_CALLS, database::insideTx);
        for (String[] document : shop()) {
            addWithVectors(CALLER, document[0], content(document[1], document[2], DataClass.PUBLIC), model);
        }
        index.count("ten_a");

        assertThat(missed(new IndexRetrieval(database, applications, endUsers, index, vectors, Optional.of(model), DataClass.INTERNAL)))
                .hasSizeLessThanOrEqualTo(4);
    }

    /**
     * Point 153: of 44 questions asked behind another one, each finds the passage with its answer among the ten that the model is
     * shown. In 8 of them the visitor goes on to something else. By themselves 4 would not.
     */
    @Test
    void theQuestionsThatFollowFindTheirPassages() throws IOException {
        Embeddings model = Models.embeddings(RegionPacks.read("jp"), new RecordedVectors(RecordedVectors.SHOP), (entry, content) -> { },
                estimate -> used -> { }, TestApi.WITHIN_BUDGET, TestApi.TELEMETRY, TestApi.TENANT_CALLS, database::insideTx);
        for (String[] document : shop()) {
            addWithVectors(CALLER, document[0], content(document[1], document[2], DataClass.PUBLIC), model);
        }
        index.count("ten_a");
        Retrieval shop = new IndexRetrieval(database, applications, endUsers, index, vectors,
                Optional.of(ExamRoom.unchecked(model)), DataClass.INTERNAL);
        List<String[]> questions = Files.readAllLines(SHOP.resolve("follow-ups.tsv")).stream().map(line -> line.split("\t")).toList();
        assertThat(questions).hasSize(44);

        assertThat(questions).filteredOn(asked -> follow(shop, asked[1] + "\n" + asked[2], asked[3], 10).stream()
                .noneMatch(text -> text.contains(asked[4]))).extracting(asked -> asked[3]).isEmpty();
        assertThat(questions).filteredOn(asked -> follow(shop, "", asked[3], 10).stream()
                .noneMatch(text -> text.contains(asked[4]))).as("by themselves").hasSizeGreaterThan(2);
    }

    /** The shop's documents, each its ID, its title and its text. */
    private static List<String[]> shop() throws IOException {
        List<String[]> documents = new ArrayList<>();
        try (Stream<Path> files = Files.walk(SHOP)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".md")).sorted().toList()) {
                String[] parts = Files.readString(file).split("\n", 2);
                documents.add(new String[] {file.getParent().getFileName() + ":" + file.getFileName().toString().replace(".md", ""),
                        parts[0].replaceFirst("^#+ *", ""), parts[1]});
            }
        }
        return documents;
    }

    /** The shop's questions that do not find the document with their answer among the first five. */
    private static List<String> missed(Retrieval retrieval) throws IOException {
        List<String> questions = Files.readAllLines(SHOP.resolve("questions.tsv"));
        assertThat(questions).hasSize(90);
        return questions.stream().filter(line -> {
            String[] question = line.split("\t");
            return ids(retrieval, CALLER, question[2], Retrieval.MAX_PASSAGES).stream().distinct().limit(5)
                    .noneMatch(question[0].replace('/', ':')::equals);
        }).toList();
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

        @Override
        public int count(String tenantId) {
            return index.count(tenantId);
        }
    }
}
