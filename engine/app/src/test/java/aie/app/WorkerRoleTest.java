package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import aie.adapters.modeltokens.TokenCount;
import aie.adapters.storepg.PgJobs;
import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.TestDatabase;
import aie.core.jobs.api.Jobs;
import aie.core.jobs.internal.DatabaseJobs;
import aie.core.tenancy.api.Acl;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.internal.DatabaseApplications;
import aie.core.tenancy.internal.DatabaseEndUsers;
import aie.core.trust.api.DataClass;
import aie.modules.conversation.api.Messages;
import aie.modules.conversation.internal.DatabaseConversations;
import aie.modules.conversation.internal.DatabaseMessages;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.modules.knowledge.internal.Chunks;
import aie.modules.knowledge.internal.DatabaseDocuments;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The worker role as it runs, on the real scripts (point 20). */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class WorkerRoleTest {

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static final Duration SOON = Duration.ofSeconds(15);
    private static final String KEYS = "SELECT idempotency_key FROM engine.tenancy_idempotency_keys ORDER BY 1";

    @BeforeAll
    static void createRoles() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(WorkerRole.run(arguments())).as("before migrate has run").isEqualTo(EngineApplication.EXIT_FAILED);
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
    }

    @BeforeEach
    void startWithOneExpiredKeyOfTwo() throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                TRUNCATE engine.tenancy_tenants CASCADE;
                TRUNCATE engine.jobs_scheduled_tasks;
                INSERT INTO engine.tenancy_tenants (tenant_id, cell_id) VALUES ('ten_a', 'jp1');
                INSERT INTO engine.tenancy_applications (application_id, tenant_id, environment, api_version, default_data_class)
                VALUES ('app_a', 'ten_a', 'test', '2026-11-05', 'internal');
                """);
        addKey("new", "1 hour");
        addKey("old", "-1 second");
    }

    @Test
    void aWorkerRemovesExpiredKeysAndSaysHowMany(CapturedOutput output) {
        try (ConfigurableApplicationContext worker = WorkerRole.start(arguments())) {
            await().atMost(SOON).untilAsserted(() -> assertThat(keys()).containsExactly("new"));
            await().atMost(SOON).untilAsserted(() -> assertThat(output).contains("Removed 1 expired idempotency keys"));
        }
    }

    /** Point 154: an answer whose writer has gone away and that nobody reads. */
    @Test
    void aWorkerEndsTheAnswersThatNobodyReads(CapturedOutput output) throws SQLException {
        Owner caller = new Owner("key_a", "ten_a", "app_a");
        try (PgPool api = PgRuntime.pool(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD, 2)) {
            Messages messages = new DatabaseMessages(api);
            String conversation = new DatabaseConversations(api).start(caller, new DatabaseEndUsers(api).resolve(caller, "user-1"), "default", null)
                    .conversationId();
            String answer = messages.startAssistantMessage(caller, conversation).orElseThrow().messageId();
            TestDatabase.asAdmin(DATABASE, "UPDATE engine.conversation_answer_leases SET expires_at = now() - interval '1 minute'");
            try (ConfigurableApplicationContext worker = WorkerRole.start(arguments())) {
                await().atMost(SOON).untilAsserted(() -> assertThat(messages.find(caller, conversation, answer).orElseThrow().status())
                        .isEqualTo(Messages.Status.FAILED));
                await().atMost(SOON).untilAsserted(() -> assertThat(output).contains("Ended 1 answers whose writers had gone away"));
            }
        }
    }

    /** Point 27: a visitor without an account, whose last token is long over. */
    @Test
    void aWorkerRemovesOldVisitors(CapturedOutput output) throws SQLException {
        TestDatabase.asAdmin(DATABASE, "INSERT INTO engine.tenancy_end_users (end_user_id, tenant_id, application_id, created_at)"
                + " VALUES ('eu_old', 'ten_a', 'app_a', now() - interval '32 days'), ('eu_new', 'ten_a', 'app_a', now())");
        try (ConfigurableApplicationContext worker = WorkerRole.start(arguments())) {
            await().atMost(SOON).untilAsserted(() -> assertThat(TestDatabase.firstColumn(DATABASE,
                    "SELECT end_user_id FROM engine.tenancy_end_users")).containsExactly("eu_new"));
            await().atMost(SOON).untilAsserted(() -> assertThat(output).contains("Removed 1 anonymous end users"));
        }
    }

    /** Point 160: the groups of a session whose token has ended. */
    @Test
    void aWorkerRemovesTheGroupsOfEndedSessions(CapturedOutput output) throws SQLException {
        TestDatabase.asAdmin(DATABASE, "INSERT INTO engine.tenancy_session_groups (session_id, tenant_id, application_id, groups, expires_at)"
                + " VALUES ('ses_old', 'ten_a', 'app_a', '{staff}', now()), ('ses_new', 'ten_a', 'app_a', '{staff}', now() + interval '1 hour')");
        try (ConfigurableApplicationContext worker = WorkerRole.start(arguments())) {
            await().atMost(SOON).untilAsserted(() -> assertThat(TestDatabase.firstColumn(DATABASE,
                    "SELECT session_id FROM engine.tenancy_session_groups")).containsExactly("ses_new"));
            await().atMost(SOON).untilAsserted(() -> assertThat(output).contains("Removed the groups of 1 sessions that have ended"));
        }
    }

    /** Point 156: a conversation that its tenant keeps no longer. */
    @Test
    void aWorkerRemovesOldConversations(CapturedOutput output) throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.conversation_conversations (conversation_id, tenant_id, application_id, end_user_id, created_at)
                VALUES ('conv_old', 'ten_a', 'app_a', 'eu_a', now() - interval '366 days'), ('conv_new', 'ten_a', 'app_a', 'eu_a', now())
                """);
        try (ConfigurableApplicationContext worker = WorkerRole.start(arguments())) {
            await().atMost(SOON).untilAsserted(() -> assertThat(TestDatabase.firstColumn(DATABASE,
                    "SELECT conversation_id FROM engine.conversation_conversations WHERE conversation_id IN ('conv_old', 'conv_new')"))
                    .containsExactly("conv_new"));
            await().atMost(SOON).untilAsserted(() -> assertThat(output).contains("Removed 1 conversations that were kept long enough"));
        }
    }

    /** Point 158-3: beside one that has the same ID now. */
    @Test
    void aWorkerDeletesRemovedKnowledgeBases(CapturedOutput output) throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.knowledge_bases (knowledge_base_id, tenant_id, application_id, external_id, name, removed_at)
                VALUES ('kb_old', 'ten_a', 'app_a', 'staff', 'Staff', now()), ('kb_new', 'ten_a', 'app_a', 'staff', 'Staff', NULL);
                INSERT INTO engine.knowledge_documents (document_id, tenant_id, application_id, knowledge_base_id, external_id, version)
                VALUES ('doc_old', 'ten_a', 'app_a', 'kb_old', 'faq', 1), ('doc_new', 'ten_a', 'app_a', 'kb_new', 'faq', 1)
                """);
        try (ConfigurableApplicationContext worker = WorkerRole.start(arguments())) {
            await().atMost(SOON).untilAsserted(() -> assertThat(TestDatabase.firstColumn(DATABASE,
                    "SELECT knowledge_base_id FROM engine.knowledge_bases WHERE external_id = 'staff'")).containsExactly("kb_new"));
            assertThat(TestDatabase.firstColumn(DATABASE, "SELECT document_id FROM engine.knowledge_documents WHERE external_id = 'faq'"))
                    .containsExactly("doc_new");
            await().atMost(SOON).untilAsserted(() -> assertThat(output).contains("Deleted 1 documents of removed knowledge bases"));
        }
    }

    /** Point 186: for searches to go more by the rare ones. */
    @Test
    void aWorkerCountsTheWordsOfDocuments(CapturedOutput output) throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                TRUNCATE engine.knowledge_documents CASCADE;
                INSERT INTO engine.knowledge_bases (knowledge_base_id, tenant_id, application_id, external_id, name)
                VALUES ('kb_words', 'ten_a', 'app_a', 'words', 'Words');
                INSERT INTO engine.knowledge_documents
                    (document_id, tenant_id, application_id, knowledge_base_id, external_id, version, searchable_version)
                VALUES ('doc_words', 'ten_a', 'app_a', 'kb_words', 'words', 1, 1);
                INSERT INTO engine.knowledge_document_versions
                    (tenant_id, application_id, document_id, version, job_id, title, data_class, acl, content, content_hash)
                VALUES ('ten_a', 'app_a', 'doc_words', 1, 'job_words', 'Words', 'public', '{public}', 'Open', repeat('a', 64));
                INSERT INTO engine.knowledge_search_terms (tenant_id, application_id, document_id, version, tokenizer, position, terms)
                VALUES ('ten_a', 'app_a', 'doc_words', 1, 'cjk-bigrams-1', 1, 'open:1 early:2'), ('ten_a', 'app_a', 'doc_words', 1,
                    'cjk-bigrams-1', 2, 'open:1')
                """);
        try (ConfigurableApplicationContext worker = WorkerRole.start(arguments())) {
            await().atMost(SOON).untilAsserted(() -> assertThat(TestDatabase.firstColumn(DATABASE,
                    "SELECT application_id || ' ' || term || ' ' || pieces FROM engine.knowledge_word_counts")).containsExactly("app_a open 2"));
            await().atMost(SOON).untilAsserted(() -> assertThat(output).contains("Counted the words in the documents of 1 applications"));
        }
    }

    /** Each of the worker's own tasks has run at once, and comes again after its time. */
    @Test
    void theWorkersTasksComeAgain() throws SQLException {
        try (ConfigurableApplicationContext worker = WorkerRole.start(arguments())) {
            await().atMost(SOON).untilAsserted(() -> assertThat(TestDatabase.firstColumn(DATABASE, """
                    SELECT task_name || ' ' || round(extract(epoch FROM execution_time - last_success) / 60) || ' min'
                    FROM engine.jobs_scheduled_tasks WHERE last_success IS NOT NULL ORDER BY 1
                    """)).containsExactly("count-words 1 min", "delete-removed-knowledge-bases 1 min",
                    "end-unattended-answers 1 min", "remove-anonymous-end-users 60 min",
                    "remove-expired-idempotency-keys 60 min", "remove-groups-of-ended-sessions 60 min", "remove-old-conversations 60 min",
                    "remove-old-events 60 min", "remove-unused-files 1 min"));
        }
    }

    /** Point 155: the events of an answer that ended days ago. */
    @Test
    void aWorkerRemovesTheEventsOfOldAnswers(CapturedOutput output) throws SQLException {
        Owner caller = new Owner("key_a", "ten_a", "app_a");
        try (PgPool api = PgRuntime.pool(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD, 2)) {
            Messages messages = new DatabaseMessages(api);
            String conversation = new DatabaseConversations(api).start(caller, new DatabaseEndUsers(api).resolve(caller, "user-2"), "default", null)
                    .conversationId();
            String answer = messages.startAssistantMessage(caller, conversation).orElseThrow().messageId();
            messages.fail(caller, conversation, answer, Messages.ErrorCode.MODEL_FAILED);
            TestDatabase.asAdmin(DATABASE, """
                    SET session_replication_role = replica;
                    UPDATE engine.conversation_messages SET completed_at = now() - interval '4 days' WHERE message_id = '%1$s';
                    UPDATE engine.conversation_events SET created_at = now() - interval '4 days' WHERE message_id = '%1$s';
                    """.formatted(answer));
            try (ConfigurableApplicationContext worker = WorkerRole.start(arguments())) {
                await().atMost(SOON).untilAsserted(() -> assertThat(messages.eventsAfter(caller, conversation, answer, 0, 10)).isEmpty());
                await().atMost(SOON).untilAsserted(() -> assertThat(output).contains("Removed the events of 1 answers"));
            }
        }
    }

    /** Point 144: what an api instance pushes, the worker takes in, with the real count of tokens. */
    @Test
    void aWorkerTakesPushedDocumentsIn() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.jobs_jobs, engine.knowledge_documents, engine.trust_audit_records, engine.metering_usage,"
                + " engine.metering_usage_hours CASCADE");
        Owner caller = new Owner("key_a", "ten_a", "app_a");
        try (PgPool api = PgRuntime.pool(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD, 2);
                ConfigurableApplicationContext worker = WorkerRole.start(arguments())) {
            Jobs jobs = new DatabaseJobs(api, new PgJobs(api));
            Documents documents = new DatabaseDocuments(api, jobs, new DatabaseApplications(api), DataClass.INTERNAL);
            String text = "10時から19時です。".repeat(200);
            int pieces = Chunks.of(text, TokenCount::of).size();
            assertThat(pieces).isGreaterThan(1);
            for (int i = 0; i < 20; i++) {
                documents.push(caller, KnowledgeBases.DEFAULT, "faq-" + i, new Documents.Content("営業時間", text, null, "ja", null,
                        List.of(Acl.PUBLIC), Map.of()));
            }

            await().atMost(SOON).untilAsserted(() -> assertThat(TestDatabase.firstColumn(DATABASE, """
                    SELECT count(*) || ' ' || min(chunks) || ' ' || max(chunks) FROM (
                        SELECT count(*) AS chunks FROM engine.knowledge_chunks GROUP BY document_id) d
                    """)).containsExactly("20 " + pieces + " " + pieces));
            // Point 148: and then makes their vectors, with the dev pack's model.
            await().atMost(SOON).untilAsserted(() -> assertThat(TestDatabase.firstColumn(DATABASE, """
                    SELECT type || ' ' || status || ' ' || count(*) FROM engine.jobs_jobs GROUP BY type, status ORDER BY 1
                    """)).containsExactly("document_ingestion succeeded 20", "document_vectors succeeded 20"));
            assertThat(TestDatabase.firstColumn(DATABASE, """
                    SELECT space || ' ' || count(*) || ' ' || min(extensions.vector_dims(embedding)) FROM engine.knowledge_vectors GROUP BY space
                    """)).containsExactly("fake/embedding/1024 " + 20 * pieces + " 1024");
            // Each call is in the audit and the metering by its job, and is about no one's message.
            assertThat(TestDatabase.firstColumn(DATABASE, """
                    SELECT a.event || ' ' || a.data_class || ' ' || a.model || ' ' || count(*) FROM engine.trust_audit_records a
                    JOIN engine.jobs_jobs j ON j.job_id = a.request_id AND j.type = 'document_vectors'
                    WHERE a.message_id IS NULL AND a.task = 'text_embedding' GROUP BY a.event, a.data_class, a.model ORDER BY 1
                    """)).containsExactly("completed internal fake/embedding 20", "model_called internal fake/embedding 20");
            assertThat(TestDatabase.firstColumn(DATABASE, """
                    SELECT count(*) || ' ' || bool_and(u.input_tokens > 0) FROM engine.metering_usage u
                    JOIN engine.jobs_jobs j ON j.job_id = u.request_id WHERE u.message_id IS NULL
                    """)).containsExactly("20 true");
            await().atMost(SOON).untilAsserted(() -> assertThat(column("task_name")).containsExactly("remove-expired-idempotency-keys"));
        }
    }

    /** A run that fails, here for a grant that is gone, is logged, and the next one does the work. */
    @Test
    void aRunThatFailsIsLoggedAndTheNextOneWorks(CapturedOutput output) throws SQLException {
        TestDatabase.asAdmin(DATABASE, "REVOKE DELETE ON engine.tenancy_idempotency_keys FROM engine_app");
        try (ConfigurableApplicationContext worker = WorkerRole.start(arguments())) {
            await().atMost(SOON).untilAsserted(() -> assertThat(column("consecutive_failures")).containsExactly("1"));
            assertThat(output).contains("remove-expired-idempotency-keys").contains("permission denied");
            assertThat(keys()).containsExactly("new", "old");

            TestDatabase.asAdmin(DATABASE, "GRANT DELETE ON engine.tenancy_idempotency_keys TO engine_app");
            TestDatabase.asAdmin(DATABASE, "UPDATE engine.jobs_scheduled_tasks SET execution_time = now()");

            await().atMost(SOON).untilAsserted(() -> assertThat(keys()).containsExactly("new"));
        } finally {
            TestDatabase.asAdmin(DATABASE, "GRANT DELETE ON engine.tenancy_idempotency_keys TO engine_app");
        }
    }

    /** A task that the database did not take would never run, and nobody would know: such a worker refuses the start. */
    @Test
    void aWorkerWhoseTasksCannotBeKeptIsRefused(CapturedOutput output) throws SQLException {
        try (Connection migration = TestDatabase.admin(DATABASE); Statement lock = migration.createStatement()) {
            migration.setAutoCommit(false);
            lock.execute("LOCK TABLE engine.jobs_scheduled_tasks IN SHARE ROW EXCLUSIVE MODE");

            assertThat(WorkerRole.run(arguments())).isEqualTo(EngineApplication.EXIT_FAILED);
        }
        assertThat(output.getErr()).contains("Startup refused: The task remove-expired-idempotency-keys");
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT pid FROM pg_stat_activity WHERE usename = 'engine_app'")).isEmpty();
    }

    /** What a worker that died was at is taken over by another, once it has been silent for long enough. */
    @Test
    void theTaskOfADeadWorkerIsTakenOver() throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.jobs_scheduled_tasks (task_name, task_instance, execution_time, picked, picked_by, last_heartbeat,
                    version)
                VALUES ('remove-expired-idempotency-keys', 'recurring', now() - interval '3 minutes', true, 'gone',
                    now() - interval '3 minutes', 1)
                """);
        try (ConfigurableApplicationContext worker = WorkerRole.start(arguments())) {
            await().atMost(SOON.multipliedBy(3)).untilAsserted(() -> assertThat(keys()).containsExactly("new"));
        }
    }

    /** Blueprint 7.6: a role that may not serve traffic never starts, and the message says why. */
    @Test
    void aRoleThatReadsAcrossTenantsIsRefused(CapturedOutput output) throws SQLException {
        TestDatabase.asAdmin(DATABASE, "GRANT engine_system TO engine_app");
        try {
            assertThat(WorkerRole.run(arguments())).isEqualTo(EngineApplication.EXIT_FAILED);
        } finally {
            TestDatabase.asAdmin(DATABASE, "REVOKE engine_system FROM engine_app");
        }
        assertThat(output.getErr()).contains("Startup refused: engine_app may not serve traffic: it belongs to engine_system");
        assertThat(keys()).containsExactly("new", "old");
    }

    /** A worker that is told to stop does so soon, though its task waits for a lock, and leaves no connection behind. */
    @Test
    void aWorkerStopsSoonThoughItsTaskWaitsForALock() throws SQLException {
        try (Connection migration = TestDatabase.admin(DATABASE); Statement lock = migration.createStatement()) {
            migration.setAutoCommit(false);
            lock.execute("LOCK TABLE engine.tenancy_idempotency_keys");
            ConfigurableApplicationContext worker = WorkerRole.start(arguments());
            await().atMost(SOON).untilAsserted(() -> assertThat(column("picked")).containsExactly("t"));

            long asked = System.nanoTime();
            worker.close();

            assertThat(Duration.ofNanos(System.nanoTime() - asked)).isLessThan(Duration.ofSeconds(20));
            // The server ends a connection on its own time once the worker has closed it.
            await().atMost(SOON).untilAsserted(() -> assertThat(TestDatabase.firstColumn(DATABASE,
                    "SELECT pid FROM pg_stat_activity WHERE usename = 'engine_app'")).isEmpty());
        }
    }

    private static void addKey(String key, String expiresIn) throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_idempotency_keys (tenant_id, application_id, idempotency_key, fingerprint, expires_at)
                VALUES ('ten_a', 'app_a', '%s', 'f', now() + interval '%s')
                """.formatted(key, expiresIn));
    }

    private static List<String> keys() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, KEYS);
    }

    private static List<String> column(String name) throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT " + name
                + " FROM engine.jobs_scheduled_tasks WHERE task_name = 'remove-expired-idempotency-keys'");
    }

    private static String[] arguments() {
        return new String[] {"--role=worker", "--engine.database.url=" + DATABASE.getJdbcUrl(),
                "--engine.app.password=" + TestDatabase.APP_PASSWORD, "--deploy.region=" + TestApi.REGION,
                TestApi.BUDGET_SETTING};
    }
}
