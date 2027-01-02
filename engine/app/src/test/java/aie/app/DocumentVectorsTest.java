package aie.app;

import static aie.modules.knowledge.api.KnowledgeBases.DEFAULT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.PgSearch;
import aie.adapters.storepg.PgVectors;
import aie.adapters.storepg.TestDatabase;
import aie.core.gateway.api.Embeddings;
import aie.core.jobs.api.Jobs;
import aie.core.jobs.internal.DatabaseJobs;
import aie.core.jobs.internal.JobRunner;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.internal.DatabaseApplications;
import aie.core.trust.api.DataClass;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.Documents.Change;
import aie.modules.knowledge.api.Documents.Content;
import aie.modules.knowledge.api.Documents.Pushed;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.modules.knowledge.internal.DatabaseDocuments;
import aie.modules.knowledge.internal.DatabaseKnowledgeBases;
import aie.modules.knowledge.internal.DocumentIngestion;
import aie.modules.knowledge.internal.DocumentVectors;
import aie.ports.DatabaseException;
import aie.ports.JobPort;
import aie.ports.VectorStorePort;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Point 148: a document that searches find by its words gets its vectors by a job of its own, a call of the model a run. */
@Testcontainers
class DocumentVectorsTest {

    private static final Owner CALLER = new Owner("key_a", "ten_a", "app_a");
    private static final String ID = "faq:opening-hours";
    private static final String SPACE = "test/vectors/2";
    /** Each stored vector as the document, its version, the position and what it is made of. */
    private static final String STORED = """
            SELECT d.external_id || ' v' || k.version || ' #' || k.position || ' ' || k.space || ' ' || k.application_id || ' '
                || k.embedding
            FROM engine.knowledge_vectors k JOIN engine.knowledge_documents d USING (tenant_id, document_id)
            ORDER BY d.external_id, k.version, k.position
            """;

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase database;

    /** The jobs handed over and not yet run, each its tenant and its ID. */
    private final List<String[]> scheduled = new ArrayList<>();
    private final Jobs jobs = new DatabaseJobs(database, (tenantId, jobId, ahead, line) -> scheduled.add(new String[] {tenantId, jobId}));
    private final Documents documents = new DatabaseDocuments(database, jobs, new DatabaseApplications(database), DataClass.INTERNAL);
    private final List<Embeddings.Request> asked = new ArrayList<>();
    /** A vector tells how long its text is and how many texts came with it. */
    private Function<Embeddings.Request, Embeddings.Result> model = request -> new Embeddings.Vectors(request.texts().stream()
            .map(text -> new float[] {text.length(), request.texts().size()}).toList());
    private DataClass ceiling = DataClass.INTERNAL;
    private String space = SPACE;
    private final Embeddings embeddings = new Embeddings() {
        @Override
        public String space() {
            return space;
        }

        @Override
        public DataClass ceiling() {
            return ceiling;
        }

        @Override
        public Result embed(Request request) {
            assertThat(database.insideTx()).isFalse();
            asked.add(request);
            return model.apply(request);
        }

        @Override
        public Result ofQuestion(Question question) {
            throw new UnsupportedOperationException("Only a search asks");
        }
    };
    private final DocumentVectors vectors = new DocumentVectors(database, jobs, embeddings, new PgVectors(database));
    /** Each sentence is a piece of its own, so that a test says how many there are. */
    private final JobRunner runner = new JobRunner(database, List.of(vectors,
            new DocumentIngestion(database, new PgSearch(database), text -> text.chars().filter(c -> c == '.').count() * 300, Optional.of(vectors), StandInBlobs.NO_FILES)));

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
    void startWithoutDocuments() throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                -- Row by row, as to TRUNCATE the 64 parts of the index takes a tenth of a second.
                DELETE FROM engine.knowledge_documents;
                TRUNCATE engine.tenancy_tenants, engine.jobs_jobs CASCADE;
                INSERT INTO engine.tenancy_tenants (tenant_id, cell_id) VALUES ('ten_a', 'jp1');
                INSERT INTO engine.tenancy_applications (application_id, tenant_id, environment, api_version, default_data_class)
                VALUES ('app_a', 'ten_a', 'test', '2026-11-05', 'internal');
                """);
    }

    private void push(String text, DataClass dataClass) {
        assertThat(documents.push(CALLER, DEFAULT, ID, new Content("Hours", text, null, "en", dataClass, List.of("public"), Map.of())))
                .isInstanceOf(Pushed.Taken.class);
    }

    /** Runs the next job that was handed over, and says when it wants to run again. */
    private Optional<Duration> runNext() {
        String[] job = scheduled.removeFirst();
        Optional<Duration> again = runner.run(job[0], job[1]);
        again.ifPresent(wait -> scheduled.add(job));
        return again;
    }

    private static List<String> stored() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, STORED);
    }

    private static List<String> statuses() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT type || ' ' || status FROM engine.jobs_jobs ORDER BY created_at, job_id");
    }

    private static String sentences(int count) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) {
            text.append("Rule %03d. ".formatted(i));
        }
        return text.toString();
    }

    @Test
    void aSearchableDocumentGetsAVectorForEachPieceWithItsTitle() throws SQLException {
        push("Open from nine.", DataClass.PUBLIC);
        assertThat(runNext()).isEmpty();
        assertThat(documents.find(CALLER, DEFAULT, ID).orElseThrow().isSearchable()).as("found by its words at once").isTrue();
        assertThat(stored()).isEmpty();

        assertThat(runNext()).isEmpty();

        assertThat(asked).extracting(Embeddings.Request::tenantId, Embeddings.Request::applicationId, Embeddings.Request::dataClass,
                Embeddings.Request::texts).containsExactly(tuple("ten_a", "app_a", DataClass.PUBLIC, List.of("Hours\nOpen from nine.")));
        assertThat(stored()).containsExactly("faq:opening-hours v1 #1 " + SPACE + " app_a [21,1]");
        assertThat(statuses()).containsExactly("document_ingestion succeeded", "document_vectors succeeded");
        assertThat(scheduled).isEmpty();
    }

    /** One run is one call of the model, and what it made stays when the next one fails. */
    @Test
    void aLongDocumentIsDoneACallAtATime() throws SQLException {
        push(sentences(300), DataClass.PUBLIC);
        runNext();

        assertThat(runNext()).contains(Duration.ZERO);
        assertThat(stored()).hasSize(128);
        Function<Embeddings.Request, Embeddings.Result> well = model;
        model = request -> new Embeddings.NoVectors(Embeddings.Why.FAILED);
        assertThat(runNext()).hasValueSatisfying(wait -> assertThat(wait).isGreaterThanOrEqualTo(Duration.ofMinutes(1)));
        assertThat(stored()).hasSize(128);
        model = well;
        assertThat(runNext()).contains(Duration.ZERO);
        assertThat(runNext()).isEmpty();

        assertThat(asked).extracting(request -> request.texts().size()).containsExactly(128, 128, 128, 44);
        assertThat(asked.getLast().texts().getLast()).isEqualTo("Hours\nRule 299.");
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) || ' ' || max(position) FROM engine.knowledge_vectors"))
                .containsExactly("300 300");
        assertThat(statuses()).containsExactly("document_ingestion succeeded", "document_vectors succeeded");
    }

    /** ADR-0006: a tenant that spent its budget has its documents found by their words, and gets the vectors in time. */
    @Test
    void withoutABudgetOrAModelTheJobWaitsAndNeverFails() throws SQLException {
        push("Open from nine.", DataClass.PUBLIC);
        runNext();
        model = request -> new Embeddings.NoVectors(Embeddings.Why.OVER_BUDGET);

        for (int i = 0; i < 20; i++) {
            assertThat(runNext()).contains(Duration.ofMinutes(1));
        }
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.jobs_jobs SET created_at = now() - interval '20 days'");
        assertThat(runNext()).contains(Duration.ofHours(1));

        assertThat(statuses()).containsExactlyInAnyOrder("document_ingestion succeeded", "document_vectors queued");
        assertThat(documents.find(CALLER, DEFAULT, ID).orElseThrow().isSearchable()).isTrue();
    }

    /** ADR-0007: the host sees that it is the money that a document waits for, and for no longer than it does. */
    @Test
    void aDocumentSaysThatItWaitsForTheBudgetUntilItDoesNot() {
        push("Open from nine.", DataClass.INTERNAL);
        runNext();
        assertThat(waitsForTheBudget()).containsExactly(false, false);

        Function<Embeddings.Request, Embeddings.Result> well = model;
        model = request -> new Embeddings.NoVectors(Embeddings.Why.OVER_BUDGET);
        runNext();
        assertThat(waitsForTheBudget()).containsExactly(true, true);
        model = request -> new Embeddings.NoVectors(Embeddings.Why.FAILED);
        runNext();
        assertThat(waitsForTheBudget()).as("it is the model now").containsExactly(false, false);
        model = request -> new Embeddings.NoVectors(Embeddings.Why.OVER_BUDGET);
        runNext();
        ceiling = DataClass.PUBLIC;
        runNext();
        assertThat(waitsForTheBudget()).as("it is its class now, which no money changes").containsExactly(false, false);
        ceiling = DataClass.INTERNAL;
        runNext();
        push("Open from ten.", DataClass.INTERNAL);
        assertThat(waitsForTheBudget()).as("what searches find waits still").containsExactly(true, true);
        model = well;
        while (!scheduled.isEmpty()) {
            runNext();
        }
        assertThat(waitsForTheBudget()).containsExactly(false, false);
    }

    /** As the document itself says it, and as the list of them does. */
    private List<Boolean> waitsForTheBudget() {
        return List.of(documents.find(CALLER, DEFAULT, ID).orElseThrow().waitsForBudget(),
                documents.list(CALLER, DEFAULT, "", 10).orElseThrow().getFirst().waitsForBudget());
    }

    /**
     * A model that refuses pieces of this length is set up wrongly, as for vectors of a length it does not make. Once that
     * is put right, the vectors come, as no one would push the document again for them.
     */
    @Test
    void piecesThatTheModelRefusesWaitUntilItIsPutRight() throws SQLException {
        push("Open from nine.", DataClass.PUBLIC);
        runNext();
        Function<Embeddings.Request, Embeddings.Result> well = model;
        model = request -> new Embeddings.NoVectors(Embeddings.Why.REJECTED);
        for (int i = 0; i < 8; i++) {
            assertThat(runNext()).contains(Duration.ofMinutes(1));
        }
        model = well;

        assertThat(runNext()).isEmpty();
        assertThat(stored()).hasSize(1);
    }

    /** So does a document of a class that the model took when the job started, and takes no more. */
    @Test
    void aDocumentOfAClassThatTheModelTakesNoMoreWaits() throws SQLException {
        push("Open from nine.", DataClass.INTERNAL);
        runNext();
        ceiling = DataClass.PUBLIC;

        assertThat(runNext()).contains(Duration.ofMinutes(1));
        assertThat(asked).isEmpty();
    }

    /**
     * A vector is as long as PostgreSQL likes a whole row to be. Left to itself it would move the other columns out of the row,
     * and a search that looks at them would read each from elsewhere, which took ten times as long (V-5).
     */
    @Test
    void aRowKeepsAllOfItsColumns() throws SQLException {
        space = "openai/text-embedding-3-large/1024";
        model = request -> new Embeddings.Vectors(List.of(new float[1_024]));
        push("Open from nine.", DataClass.PUBLIC);
        runNext();
        runNext();

        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT length(document_id) || ' ' || num_nulls(pg_column_toast_chunk_id(document_id), pg_column_toast_chunk_id(space),
                    pg_column_toast_chunk_id(embedding)) FROM engine.knowledge_vectors
                """)).containsExactly("30 3");
    }

    /**
     * Point 161: the job of what is of too high a class for the model waits, and makes its vectors once the host says that it is
     * of a lower one. Nothing else has to start it, which could fail after the change is kept.
     */
    @Test
    void aDocumentWhoseClassIsLoweredGetsItsVectors() throws SQLException {
        ceiling = DataClass.PUBLIC;
        push("Open from nine.", DataClass.INTERNAL);
        runNext();
        assertThat(runNext()).contains(Duration.ofMinutes(1));
        assertThat(asked).isEmpty();

        documents.change(CALLER, DEFAULT, ID, new Change(null, null, DataClass.PUBLIC, null, null));

        assertThat(runNext()).isEmpty();
        assertThat(stored()).containsExactly("faq:opening-hours v1 #1 " + SPACE + " app_a [21,1]");
        assertThat(statuses()).containsExactly("document_ingestion succeeded", "document_vectors succeeded");
    }

    /** Its job is there and has not run when the host says that the document is of a class that the model may not read: it waits. */
    @Test
    void aDocumentWhoseClassIsRaisedIsShownToTheModelNoMore() throws SQLException {
        push("Open from nine.", DataClass.PUBLIC);
        runNext();
        documents.change(CALLER, DEFAULT, ID, new Change(null, null, DataClass.PERSONAL, null, null));

        assertThat(runNext()).isPresent();
        assertThat(asked).isEmpty();

        documents.change(CALLER, DEFAULT, ID, new Change(null, null, DataClass.PUBLIC, null, null));
        runNext();
        assertThat(stored()).hasSize(1);
    }

    /** As after a worker that died before it could say that it was done. */
    @Test
    void anIngestionThatRunsAgainStartsNoSecondJob() throws SQLException {
        push("Open from nine.", DataClass.PUBLIC);
        String[] ingestion = scheduled.getFirst();
        runNext();
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.jobs_jobs SET status = 'running', finished_at = NULL WHERE type = 'document_ingestion'");

        runner.run(ingestion[0], ingestion[1]);

        assertThat(scheduled).hasSize(1);
        assertThat(statuses()).containsExactly("document_ingestion succeeded", "document_vectors queued");
    }

    /** The new version is found with its own vectors, and those of the one before go with it. */
    @Test
    void aNewVersionGetsItsOwnVectorsAndTheOldOnesGo() throws SQLException {
        push("Open from nine.", DataClass.PUBLIC);
        runNext();
        runNext();
        push("Open from ten now.", DataClass.PUBLIC);
        assertThat(stored()).as("until the new version is found").hasSize(1);
        runNext();
        assertThat(stored()).isEmpty();
        runNext();

        assertThat(stored()).containsExactly("faq:opening-hours v2 #1 " + SPACE + " app_a [24,1]");
    }

    /** No model reads its text any more, though a worker has yet to delete it. */
    @Test
    void aDocumentInARemovedKnowledgeBaseGetsNone() throws SQLException {
        KnowledgeBases bases = new DatabaseKnowledgeBases(database);
        bases.put(CALLER, "staff", "For staff");
        documents.push(CALLER, "staff", ID, new Content("Hours", "Open from nine.", null, "en", DataClass.PUBLIC, List.of("public"), Map.of()));
        runNext();
        bases.remove(CALLER, "staff");

        assertThat(runNext()).as("it looks again, as for a document that is not there").isPresent();

        assertThat(asked).isEmpty();
        assertThat(stored()).isEmpty();
    }

    /** The job of its vectors starts before it is told which version it is for, and the document may go in between. */
    @Test
    void aDocumentThatGoesAsItsJobStartsLeavesNoneBehind() throws SQLException {
        Jobs overtaken = new Jobs() {
            @Override
            public String start(Owner caller, String type, JobPort.Line line) {
                String job = jobs.start(caller, type, line);
                assertThat(documents.remove(CALLER, DEFAULT, ID)).isTrue();
                return job;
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
        push("Open from nine.", DataClass.PUBLIC);
        String[] ingestion = scheduled.removeFirst();
        new JobRunner(database, List.of(new DocumentIngestion(database, new PgSearch(database), text -> 300,
                Optional.of(new DocumentVectors(database, overtaken, embeddings, new PgVectors(database))), StandInBlobs.NO_FILES))).run(ingestion[0], ingestion[1]);

        assertThat(statuses()).contains("document_vectors canceled");
        assertThat(asked).isEmpty();
    }

    /** The document is removed or replaced while the model works: nothing is kept, and the job ends. */
    @Test
    void vectorsOfAVersionThatIsGoneAreNotKept() throws SQLException {
        push("Open from nine.", DataClass.PUBLIC);
        runNext();
        Function<Embeddings.Request, Embeddings.Result> well = model;
        model = request -> {
            assertThat(documents.remove(CALLER, DEFAULT, ID)).isTrue();
            return well.apply(request);
        };

        assertThat(runNext()).as("it looks again soon, as nothing failed").contains(Duration.ofSeconds(1));
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT failures FROM engine.jobs_jobs WHERE type = 'document_vectors'")).containsExactly("0");
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.knowledge_vectors")).containsExactly("0");
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.knowledge_vector_jobs")).containsExactly("0");

        TestDatabase.asAdmin(DATABASE, "UPDATE engine.jobs_jobs SET created_at = now() - interval '11 minutes'");
        assertThat(runNext()).isEmpty();
        assertThat(asked).hasSize(1);
        assertThat(statuses()).contains("document_vectors canceled");
    }

    /** Blueprint 8.8: vectors of two models are kept apart. */
    @Test
    void vectorsOfAnotherSpaceDoNotCountAsItsOwn() throws SQLException {
        push("Open from nine.", DataClass.PUBLIC);
        runNext();
        PgVectors store = new PgVectors(database);
        String document = TestDatabase.firstColumn(DATABASE, "SELECT document_id FROM engine.knowledge_documents").getFirst();
        VectorStorePort.Version first = new VectorStorePort.Version("app_a", document, 1);
        store.add("ten_a", first, "test/others/3", 1, List.of(new float[] {1, 2, 3}));

        runNext();

        assertThat(store.last("ten_a", first, SPACE)).isEqualTo(1);
        assertThat(stored()).hasSize(2);
    }

    @Test
    void theStoreKeepsWhatItHasAndRefusesWhatHasNoVersion() throws SQLException {
        push("Open from nine.", DataClass.PUBLIC);
        PgVectors store = new PgVectors(database);
        String document = TestDatabase.firstColumn(DATABASE, "SELECT document_id FROM engine.knowledge_documents").getFirst();
        VectorStorePort.Version first = new VectorStorePort.Version("app_a", document, 1);

        store.add("ten_a", first, SPACE, 1, List.of(new float[] {1, 2}, new float[] {0.1f, -3.5e-5f}));
        store.add("ten_a", first, SPACE, 2, List.of(new float[] {9, 9}, new float[] {5, 6}));

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT position || ' ' || round((embedding::extensions.vector::real[])[1]::numeric, 2)"
                + " FROM engine.knowledge_vectors ORDER BY position")).containsExactly("1 1.00", "2 0.10", "3 5.00");
        assertThat(store.last("ten_a", first, SPACE)).isEqualTo(3);
        assertThat(store.last("ten_b", first, SPACE)).as("another tenant").isZero();
        assertThatThrownBy(() -> store.add("ten_a", new VectorStorePort.Version("app_a", document, 2),
                SPACE, 1, List.of(new float[] {1, 2}))).isInstanceOf(DatabaseException.class);
        assertThatThrownBy(() -> store.add("ten_b", first, SPACE, 1, List.of(new float[] {1, 2}))).isInstanceOf(DatabaseException.class);
    }
}
