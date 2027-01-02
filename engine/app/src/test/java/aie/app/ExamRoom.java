package aie.app;

import static aie.modules.knowledge.api.KnowledgeBases.DEFAULT;

import aie.adapters.modeltokens.TokenCount;
import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.PgSearch;
import aie.adapters.storepg.PgVectors;
import aie.adapters.storepg.TestDatabase;
import aie.app.Exam.Question;
import aie.app.Exam.Shown;
import aie.core.LogContext;
import aie.core.gateway.api.Embeddings;
import aie.core.gateway.api.Gateway;
import aie.core.jobs.api.JobHandler;
import aie.core.jobs.internal.DatabaseJobs;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.internal.DatabaseApplications;
import aie.core.tenancy.internal.DatabaseEndUsers;
import aie.core.trust.api.DataClass;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.Retrieval;
import aie.modules.knowledge.internal.DatabaseDocuments;
import aie.modules.knowledge.internal.DocumentIngestion;
import aie.modules.knowledge.internal.DocumentVectors;
import aie.modules.knowledge.internal.IndexRetrieval;
import aie.ports.EmbeddingPort;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.MDC;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Where an {@link Exam} is sat: an application of a tenant of its own that has the exam's documents, taken in as a worker does.
 * It is asked as an answer's search asks, so what comes back is what the model is shown.
 */
final class ExamRoom {

    /** How many passages the model is shown, as in an answer. */
    static final int SHOWN = 10;

    private final Owner caller;
    private final DatabaseEndUsers endUsers;
    private final Embeddings embeddings;
    private final Retrieval byWords;
    private final Retrieval byBoth;

    private ExamRoom(Owner caller, DatabaseEndUsers endUsers, Embeddings embeddings, Retrieval byWords, Retrieval byBoth) {
        this.caller = caller;
        this.endUsers = endUsers;
        this.embeddings = embeddings;
        this.byWords = byWords;
        this.byBoth = byBoth;
    }

    /** @param vectors makes the vectors, which is shown the texts masked, as the gateway does it */
    static ExamRoom open(PostgreSQLContainer container, PgPool database, Exam exam, EmbeddingPort vectors) throws SQLException {
        Owner caller = new Owner("key_" + exam.name(), "ten_" + exam.name(), "app_" + exam.name());
        TestDatabase.asAdmin(container, """
                INSERT INTO engine.tenancy_tenants (tenant_id, cell_id) VALUES ('%1$s', 'jp1');
                INSERT INTO engine.tenancy_applications (application_id, tenant_id, environment, api_version, default_data_class)
                VALUES ('%2$s', '%1$s', 'test', '2026-11-05', 'internal');
                """.formatted(caller.tenantId(), caller.applicationId()));
        Embeddings embeddings = Models.embeddings(RegionPacks.read("jp"), vectors, (entry, content) -> { }, estimate -> used -> { },
                TestApi.WITHIN_BUDGET, TestApi.TELEMETRY, TestApi.TENANT_CALLS, database::insideTx);
        List<String> next = new ArrayList<>();
        DatabaseJobs jobs = new DatabaseJobs(database, (tenantId, jobId, ahead, line) -> next.add(jobId));
        DatabaseApplications applications = new DatabaseApplications(database);
        DatabaseEndUsers endUsers = new DatabaseEndUsers(database);
        PgSearch words = new PgSearch(database);
        PgVectors meanings = new PgVectors(database);
        Documents documents = new DatabaseDocuments(database, jobs, applications, DataClass.SENSITIVE);
        DocumentVectors making = new DocumentVectors(database, jobs, embeddings, meanings);
        DocumentIngestion ingestion = new DocumentIngestion(database, words, TokenCount::of, Optional.of(making), StandInBlobs.NO_FILES);
        for (Exam.Document document : exam.documents()) {
            Documents.Pushed pushed = documents.push(caller, DEFAULT, document.id().replace('/', ':'), new Documents.Content(
                    document.title(), document.text(), null, null, DataClass.PUBLIC, document.acl(), Map.of()));
            if (!(pushed instanceof Documents.Pushed.Taken taken)) {
                throw new IllegalStateException("The document " + document.id() + " was not taken: " + pushed);
            }
            next.clear();
            done(ingestion, caller, taken.document().jobId());
            done(making, caller, next.getFirst());
        }
        words.count(caller.tenantId());
        return new ExamRoom(caller, endUsers, embeddings,
                new IndexRetrieval(database, applications, endUsers, words, meanings, Optional.empty(), DataClass.INTERNAL),
                new IndexRetrieval(database, applications, endUsers, words, meanings, Optional.of(unchecked(embeddings)), DataClass.INTERNAL));
    }

    private static void done(JobHandler handler, Owner caller, String jobId) {
        JobHandler.Outcome outcome = handler.run(caller.tenantId(), jobId);
        while (outcome == JobHandler.Outcome.MORE) {
            outcome = handler.run(caller.tenantId(), jobId);
        }
        if (outcome != JobHandler.Outcome.DONE) {
            throw new IllegalStateException("The job " + handler.type() + " ended " + outcome);
        }
    }

    /** It makes the vectors of questions as of texts that are masked and not checked, as no gateway has checked these here. */
    static Embeddings unchecked(Embeddings embeddings) {
        return (Embeddings) Proxy.newProxyInstance(ExamRoom.class.getClassLoader(), new Class<?>[] {Embeddings.class},
                (proxy, method, arguments) -> method.getName().equals("ofQuestion") && arguments[0] instanceof Embeddings.Question question
                        ? embeddings.embed(new Embeddings.Request(question.tenantId(), question.applicationId(), question.dataClass(),
                                question.texts()))
                        : method.invoke(embeddings, arguments));
    }

    /** Has the vectors of these made together, as one by one takes long. */
    void prepare(List<Question> questions) {
        List<String> texts = questions.stream().flatMap(question -> new Embeddings.Question(caller.tenantId(), caller.applicationId(),
                DataClass.INTERNAL, question.text(), question.before(), Duration.ZERO, null).texts().stream()).toList();
        for (int from = 0; from < texts.size(); from += Embeddings.MOST_TEXTS) {
            embeddings.embed(new Embeddings.Request(caller.tenantId(), caller.applicationId(), DataClass.INTERNAL,
                    texts.subList(from, Math.min(texts.size(), from + Embeddings.MOST_TEXTS))));
        }
    }

    /** What a model is shown to answer this, the best first. */
    List<Shown> shown(Question question, int limit) {
        return shown(byBoth, question, limit);
    }

    /** What the words alone find. */
    List<Shown> shownByWords(Question question, int limit) {
        return shown(byWords, question, limit);
    }

    private List<Shown> shown(Retrieval retrieval, Question question, int limit) {
        String endUser = question.groups().isEmpty() ? endUsers.anonymous(caller) : endUsers.resolve(caller, "somebody");
        Gateway.Checked checked = (Gateway.Checked) Proxy.newProxyInstance(ExamRoom.class.getClassLoader(),
                new Class<?>[] {Gateway.Checked.class}, (proxy, method, arguments) -> question.text());
        try {
            return retrieval.find(caller, List.of(DEFAULT), endUser, question.groups(), null, checked, question.before(), DataClass.PUBLIC, limit)
                    .stream().map(passage -> new Shown(passage.externalId().replace(':', '/'), passage.text())).toList();
        } finally {
            MDC.remove(LogContext.DATA_CLASS);
        }
    }
}
