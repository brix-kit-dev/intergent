package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.TestDatabase;
import aie.core.metering.api.Metering;
import aie.core.metering.internal.DatabaseMetering;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.IdempotencyKeys.Claim;
import aie.core.tenancy.api.IdempotencyKeys.Key;
import aie.core.tenancy.api.ModelKey;
import aie.core.tenancy.api.ModelKeys.PlacedKey;
import aie.core.tenancy.internal.DatabaseEndUsers;
import aie.core.tenancy.internal.DatabaseIdempotencyKeys;
import aie.core.tenancy.internal.DatabaseModelKeys;
import aie.core.tenancy.internal.DatabaseProvisioning;
import aie.core.trust.api.Audit.Content;
import aie.core.trust.api.Audit.Entry;
import aie.core.trust.api.Audit.Event;
import aie.core.trust.api.DataClass;
import aie.core.trust.internal.DatabaseAudit;
import aie.modules.conversation.api.EventSignals;
import aie.modules.conversation.api.Messages;
import aie.modules.conversation.api.Messages.Ask;
import aie.modules.conversation.api.Messages.Asked;
import aie.modules.conversation.api.Messages.Message;
import aie.modules.conversation.api.Messages.Status;
import aie.modules.conversation.api.Messages.Usage;
import aie.modules.conversation.api.Messages.Written;
import aie.modules.conversation.internal.DatabaseConversations;
import aie.modules.conversation.internal.DatabaseMessages;
import aie.ports.DatabasePort;
import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A transaction that waits too long for a lock is rolled back, and its work done again from its start (point 112). Here the
 * engine's own operations meet a lock on the runtime's times, most of them after they have written something: in the end each
 * is done, and done once.
 */
@Testcontainers
class RedoneTransactionsTest {

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    /** The answers whose readers were told of an event, in order. */
    private static final List<String> RUNG = new CopyOnWriteArrayList<>();

    private static DatabasePort database;
    private static Messages messages;
    private static Owner caller;
    private static String conversation;

    @BeforeAll
    static void migrate() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        database = PgRuntime.connect(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD);
        messages = new DatabaseMessages(database, new EventSignals() {

            @Override
            public CompletableFuture<Void> next(String messageId) {
                return new CompletableFuture<>();
            }

            @Override
            public void ring(String messageId) {
                RUNG.add(messageId);
            }

            @Override
            public void forget(String messageId, CompletableFuture<Void> signal) {
            }
        });
    }

    @BeforeEach
    void startAConversation() {
        DatabaseProvisioning provisioning = new DatabaseProvisioning(database);
        String tenant = provisioning.createTenant("jp1", null);
        String application = provisioning.createApplication(tenant, "test", "internal");
        caller = new Owner(provisioning.createKey(tenant, application).keyId(), tenant, application);
        conversation = new DatabaseConversations(database)
                .start(caller, new DatabaseEndUsers(database).resolve(caller, "user-1"), "default", null).conversationId();
        RUNG.clear();
    }

    /** The question and its answer are written before the answer's lease, which meets the lock. */
    @Test
    void aQuestionIsAskedOnce() throws Exception {
        Ask asked = redone(locked("conversation_answer_leases"), () -> messages.ask(caller, conversation, "Hello?",
                DataClass.PUBLIC, DataClass.SENSITIVE, "msg_answer_" + caller.tenantId()));

        assertThat(asked).isInstanceOf(Asked.class);
        assertThat(messages.list(caller, conversation)).extracting(Message::messageId)
                .containsExactly(((Asked) asked).question().messageId(), ((Asked) asked).answer().messageId());
    }

    /** The answer's readers are told of its ending once, and no earlier than it is written. */
    @Test
    void anAnswerEndsOnceAndItsReadersAreToldOnce() throws Exception {
        String answer = messages.startAssistantMessage(caller, conversation).orElseThrow().messageId();

        Written ended = redone(locked("conversation_events"),
                () -> messages.complete(caller, conversation, answer, new Usage(12, 34)));

        assertThat(ended).isEqualTo(new Written.Added(2));
        assertThat(messages.find(caller, conversation, answer).orElseThrow().status()).isEqualTo(Status.COMPLETED);
        assertThat(RUNG).containsExactly(answer);
    }

    /**
     * The key is written before its application is looked at, which meets the lock. Were it still there as its request tries
     * again, that request would be refused for its own key.
     */
    @Test
    void anIdempotencyKeyIsTakenByItsOwnRequest() throws Exception {
        DatabaseIdempotencyKeys keys = new DatabaseIdempotencyKeys(database);
        Key key = new Key(caller.tenantId(), caller.applicationId(), "key_1");

        assertThat(redone("SELECT 1 FROM engine.tenancy_applications FOR UPDATE", () -> keys.claim(key, "a request")))
                .isEqualTo(new Claim.Acquired());
        assertThat(keys.claim(key, "a request")).isEqualTo(new Claim.InUse());
    }

    /** The open call is taken away and its use written before the sum of the use's hour, which meets the lock. */
    @Test
    void aUseIsMeteredOnce() throws Exception {
        Metering.Use use = new Metering.Use("req_1", caller.tenantId(), caller.applicationId(), "msg_a", "customer_chat", "fake",
                12, 34, new BigDecimal("0.5"), Metering.Payer.PLATFORM);

        Metering.Open call = new DatabaseMetering(database).begin(use);

        redone(locked("metering_usage_hours"), () -> {
            call.end(use);
            return null;
        });

        assertThat(ofTheTenant("use_id", "metering_open_calls")).isEmpty();
        assertThat(ofTheTenant("input_tokens || ' ' || output_tokens || ' ' || cost_usd", "metering_usage"))
                .isEqualTo(ofTheTenant("input_tokens || ' ' || output_tokens || ' ' || cost_usd", "metering_usage_hours"))
                .containsExactly("12 34 0.5");
    }

    /** The tenant's audit key is made with its first sensitive entry, and before it. */
    @Test
    void aSensitiveQuestionIsAuditedOnceWithTheTenantsOneKey() throws Exception {
        Entry entry = new Entry("req_1", caller.tenantId(), caller.applicationId(), "eu_a", conversation, "msg_a", "customer_chat",
                Event.MODEL_CALLED, DataClass.SENSITIVE, "fake", "customer_chat/fake/v1", null, null);

        redone(locked("trust_audit_records"), () -> {
            new DatabaseAudit(database, TestApi.AUDIT_MASTER_KEY).add(entry, new Content("Hello?", null));
            return null;
        });

        assertThat(ofTheTenant("key_id", "trust_audit_records")).hasSize(1).isEqualTo(ofTheTenant("key_id", "trust_tenant_keys"));
    }

    /** The key in use before ends first, and the new one waits for the lock on it. */
    @Test
    void aModelKeyReplacesTheOneBeforeOnce() throws Exception {
        DatabaseModelKeys keys = new DatabaseModelKeys(database, TestApi.MODEL_KEYS_MASTER_KEY);
        keys.place(caller, "anthropic", ModelKey.of(FakeModelKeys.anthropic(1)), "2026-12-08");

        PlacedKey placed = redone("SELECT 1 FROM engine.tenancy_model_keys FOR UPDATE",
                () -> keys.place(caller, "anthropic", ModelKey.of(FakeModelKeys.anthropic(2)), "2026-12-08"));

        assertThat(keys.list(caller)).containsExactly(placed);
        assertThat(ofTheTenant("model_key_id", "tenancy_model_keys")).hasSize(2);
    }

    private static String locked(String table) {
        return "LOCK TABLE engine." + table + " IN ACCESS EXCLUSIVE MODE";
    }

    /** What the operation returns, whose first try met the lock and was given up. */
    private static <T> T redone(String lock, Callable<T> operation) throws Exception {
        try (Connection other = TestDatabase.admin(DATABASE); Statement statement = other.createStatement();
                ExecutorService thread = Executors.newSingleThreadExecutor()) {
            other.setAutoCommit(false);
            statement.execute(lock);
            Future<T> done = thread.submit(operation);
            await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofSeconds(10)).until(() -> someoneWaits(statement));
            // A statement waits 50 ms for a lock, so the try that was seen to wait has been given up by then.
            Thread.sleep(100);
            assertThat(done).isNotDone();
            other.rollback();
            return done.get(10, TimeUnit.SECONDS);
        }
    }

    private static boolean someoneWaits(Statement statement) throws SQLException {
        try (ResultSet waiting = statement.executeQuery("SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted)")) {
            return waiting.next() && waiting.getBoolean(1);
        }
    }

    private static List<String> ofTheTenant(String column, String table) throws SQLException {
        return TestDatabase.firstColumn(DATABASE,
                "SELECT " + column + " FROM engine." + table + " WHERE tenant_id = '" + caller.tenantId() + "'");
    }
}
