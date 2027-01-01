package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.TestDatabase;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.IdempotencyKeys.Claim;
import aie.core.tenancy.api.IdempotencyKeys.Key;
import aie.core.tenancy.api.Provisioning;
import aie.core.tenancy.internal.DatabaseEndUsers;
import aie.core.tenancy.internal.DatabaseEveryTenant;
import aie.core.tenancy.internal.DatabaseIdempotencyKeys;
import aie.core.tenancy.internal.DatabaseProvisioning;
import aie.modules.conversation.api.Conversations;
import aie.modules.conversation.api.Messages;
import aie.modules.conversation.internal.ConversationRetention;
import aie.modules.conversation.internal.DatabaseConversations;
import aie.modules.conversation.internal.DatabaseMessages;
import aie.ports.DatabaseException;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Point 156: conversations go once they have been idle for as long as their tenant keeps them, whole, and no others. */
@Testcontainers
class ConversationRetentionTest {

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase database;
    private static Messages messages;
    private static Conversations conversations;
    private static Provisioning provisioning;
    private static DatabaseIdempotencyKeys keys;
    private static ConversationRetention retention;

    @BeforeAll
    static void createRolesAndMigrate() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        database = new PgDatabase(
                new DriverManagerDataSource(DATABASE.getJdbcUrl(), "engine_app", TestDatabase.APP_PASSWORD), Duration.ofSeconds(30));
        messages = new DatabaseMessages(database);
        conversations = new DatabaseConversations(database);
        provisioning = new DatabaseProvisioning(database);
        keys = new DatabaseIdempotencyKeys(database);
        retention = new ConversationRetention(database, keys);
    }

    @BeforeEach
    void emptyTheTables() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.tenancy_tenants, engine.conversation_conversations, engine.conversation_retention CASCADE");
    }

    private static Owner newApplication() {
        String tenant = provisioning.createTenant("jp1", null);
        return new Owner("key_unused", tenant, provisioning.createApplication(tenant, "test", "internal"));
    }

    private static String newConversation(Owner caller) {
        return conversations.start(caller, new DatabaseEndUsers(database).resolve(caller, "user-1"), "default", null).conversationId();
    }

    /** A question and its answer, both this long ago, and the ID of the answer. */
    private static String asked(Owner caller, String conversation, String ago) throws SQLException {
        String question = messages.addUserMessage(caller, conversation, "Until when are you open?").orElseThrow().messageId();
        String answer = messages.startAssistantMessage(caller, conversation).orElseThrow().messageId();
        messages.addDelta(caller, conversation, answer, "Until 19.");
        messages.complete(caller, conversation, answer, new Messages.Usage(3, 4), List.of());
        for (String message : List.of(question, answer)) {
            TestDatabase.asAdmin(DATABASE, """
                    SET session_replication_role = replica;
                    UPDATE engine.conversation_messages SET created_at = now() - interval '%1$s', completed_at = now() - interval '%1$s'
                    WHERE message_id = '%2$s'
                    """.formatted(ago, message));
        }
        return answer;
    }

    private static void started(String conversation, String ago) throws SQLException {
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.conversation_conversations SET created_at = now() - interval '" + ago
                + "' WHERE conversation_id = '" + conversation + "'");
    }

    private static List<String> left() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT conversation_id FROM engine.conversation_conversations");
    }

    private static int removeOld() {
        return new DatabaseEveryTenant(database).sum("old conversations", retention::removeOld);
    }

    /** It is the last message that counts, and not the start. Everything of a conversation goes, in every tenant. */
    @Test
    void conversationsWithoutAMessageForAYearGoWhole() throws SQLException {
        Owner caller = newApplication();
        String old = newConversation(caller);
        String answer = asked(caller, old, "365 days");
        started(old, "400 days");
        String stillUsed = newConversation(caller);
        asked(caller, stillUsed, "3 years");
        String last = asked(caller, stillUsed, "364 days 23 hours 59 minutes");
        started(stillUsed, "3 years");
        String neverUsed = newConversation(caller);
        started(neverUsed, "365 days");
        String fresh = newConversation(caller);
        Owner other = newApplication();
        String others = newConversation(other);
        String cancelled = messages.startAssistantMessage(other, others).orElseThrow().messageId();
        messages.requestCancel(other, others, cancelled);
        TestDatabase.asAdmin(DATABASE, "SET session_replication_role = replica; UPDATE engine.conversation_messages SET created_at ="
                + " now() - interval '2 years' WHERE message_id = '" + cancelled + "'");
        started(others, "2 years");

        assertThat(removeOld()).isEqualTo(3);

        assertThat(left()).containsExactlyInAnyOrder(stillUsed, fresh);
        assertThat(conversations.find(caller, old)).isEmpty();
        assertThat(messages.find(caller, old, answer)).isEmpty();
        assertThat(messages.find(caller, stillUsed, last)).isPresent();
        for (String table : List.of("messages", "events", "answer_leases", "cancel_requests")) {
            assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.conversation_" + table + " t WHERE NOT EXISTS ("
                    + "SELECT FROM engine.conversation_messages m JOIN engine.conversation_conversations USING (conversation_id)"
                    + " WHERE m.message_id = t.message_id)")).as(table).containsExactly("0");
        }
        assertThat(messages.list(caller, stillUsed)).hasSize(4);
        assertThat(removeOld()).isZero();
    }

    /** A tenant that wants less keeps its own for fewer days. The others' stay. */
    @Test
    void aTenantMayKeepThemForLess() throws SQLException {
        Owner caller = newApplication();
        Owner other = newApplication();
        assertThat(retention.kept(caller.tenantId())).isEqualTo(new ConversationRetention.Kept(365, false));
        retention.set(caller.tenantId(), 200);
        retention.set(caller.tenantId(), 30);
        String old = newConversation(caller);
        started(old, "30 days");
        String younger = newConversation(caller);
        started(younger, "29 days 23 hours 59 minutes");
        String others = newConversation(other);
        started(others, "300 days");

        assertThat(removeOld()).isEqualTo(1);

        assertThat(left()).containsExactlyInAnyOrder(younger, others);
        assertThat(retention.kept(caller.tenantId())).isEqualTo(new ConversationRetention.Kept(30, true));
        assertThat(retention.kept(other.tenantId())).isEqualTo(new ConversationRetention.Kept(365, false));
    }

    /** The database holds to the same range, whatever its SQL asks for. */
    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 6, 366})
    void noTenantKeepsThemForLessThanAWeekOrMoreThanAYear(int days) {
        String tenant = newApplication().tenantId();

        assertThatThrownBy(() -> retention.set(tenant, days)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Conversations are kept for 7 to 365 days, not " + days);
        assertThatThrownBy(() -> database.inTenantTx(tenant, tx -> tx.update(
                "INSERT INTO conversation_retention (tenant_id, days) VALUES (?, ?)", tenant, days)))
                .hasStackTraceContaining("conversation_retention_days_check");
    }

    /** A key promises its answer to every retry, and each retry gives it another day. */
    @Test
    void aConversationStaysWhileAKeyNamesAnAnswerInIt() throws SQLException {
        Owner caller = newApplication();
        Owner other = newApplication();
        String named = newConversation(caller);
        String answer = asked(caller, named, "400 days");
        started(named, "400 days");
        Key key = new Key(caller.tenantId(), caller.applicationId(), "k-1");
        assertThat(keys.claim(key, "f", answer)).isInstanceOf(Claim.Acquired.class);

        assertThat(removeOld()).isZero();
        assertThat(keys.claim(key, "f", "msg_other")).isEqualTo(new Claim.Answer(answer));

        TestDatabase.asAdmin(DATABASE, "UPDATE engine.tenancy_idempotency_keys SET expires_at = now()");
        // Another tenant's key, which cannot know the answer, keeps nothing.
        keys.claim(new Key(other.tenantId(), other.applicationId(), "k-1"), "f", answer);
        assertThat(removeOld()).isEqualTo(1);
        assertThat(left()).isEmpty();
    }

    /**
     * However many are due, and however many of the oldest stay, one run removes all that are to go. Each statement looks at
     * 500 at most, whether they stay or go: were it to look for so many that go, a tenant with enough old conversations that
     * are still used would run out of its time in every run.
     */
    @Test
    void manyGoInOneRunPastThoseThatStay() throws SQLException {
        Owner caller = newApplication();
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.conversation_conversations (conversation_id, tenant_id, application_id, end_user_id, created_at)
                SELECT 'conv_' || n, '%1$s', '%2$s', 'eu_a', now() - interval '2 years' + n / 7 * interval '1 second' FROM generate_series(1, 1200) n;
                INSERT INTO engine.conversation_messages (message_id, tenant_id, conversation_id, role, status, text, completed_at, data_class)
                SELECT 'msg_' || n, '%1$s', 'conv_' || n, 'user', 'completed', 'Hello', now(), 'public' FROM generate_series(1, 1200) n
                WHERE mod(n, 10) <> 0;
                """.formatted(caller.tenantId(), caller.applicationId()));

        RecordingDatabase recording = new RecordingDatabase(database);

        assertThat(new ConversationRetention(recording, keys).removeOld(caller.tenantId())).isEqualTo(120);

        assertThat(left()).hasSize(1080);
        assertThat(recording.statements).filteredOn(statement -> statement.sql().contains("ORDER BY c.created_at")).hasSize(3);
    }

    /** Someone who comes back in the very moment keeps the conversation, and the run waits for no one. */
    @Test
    @Timeout(60)
    void aMessageThatComesJustNowKeepsIt() throws SQLException {
        Owner caller = newApplication();
        String conversation = newConversation(caller);
        started(conversation, "2 years");
        try (Connection back = TestDatabase.admin(DATABASE); Statement ask = back.createStatement()) {
            back.setAutoCommit(false);
            ask.executeUpdate("INSERT INTO engine.conversation_messages (message_id, tenant_id, conversation_id, role, status, text,"
                    + " completed_at, data_class) VALUES ('msg_back', '" + caller.tenantId() + "', '" + conversation
                    + "', 'user', 'completed', 'Hello again', now(), 'public')");

            assertThat(removeOld()).isZero();

            back.commit();
        }
        assertThat(removeOld()).isZero();
        assertThat(left()).containsExactly(conversation);
    }

    /** Nor does the run remove one that took a question after it was found to be old, before it was locked. */
    @Test
    void aMessageThatCameSinceTheLookKeepsIt() throws SQLException {
        Owner caller = newApplication();
        String conversation = newConversation(caller);
        String answer = asked(caller, conversation, "2 years");
        started(conversation, "2 years");
        List<List<String>> looked = new ArrayList<>();
        ConversationRetention interrupted = new ConversationRetention(database, (tenant, answers) -> {
            looked.add(answers);
            messages.addUserMessage(caller, conversation, "I am back").orElseThrow();
            return false;
        });

        assertThat(interrupted.removeOld(caller.tenantId())).isZero();

        assertThat(looked).containsExactly(List.of(answer));
        assertThat(messages.list(caller, conversation)).hasSize(3);
    }

    /** A tenant that wants them for longer again, as its days were set wrong, loses none from that moment on. */
    @Test
    void whatIsSetWhileARunIsUnderWayCountsForTheRestOfIt() throws SQLException {
        Owner caller = newApplication();
        retention.set(caller.tenantId(), 7);
        started(newConversation(caller), "40 days");
        started(newConversation(caller), "30 days");
        AtomicInteger looked = new AtomicInteger();
        ConversationRetention corrected = new ConversationRetention(database, (tenant, answers) -> {
            if (looked.incrementAndGet() == 2) {
                retention.set(tenant, 365);
            }
            return false;
        });

        assertThat(corrected.removeOld(caller.tenantId())).isEqualTo(1);

        assertThat(left()).hasSize(1);
    }

    /** One that cannot be removed stops neither its tenant's others nor another tenant's. */
    @Test
    void oneThatCannotBeRemovedStopsNoOther() throws SQLException {
        Owner caller = newApplication();
        String refused = newConversation(caller);
        String next = newConversation(caller);
        String others = newConversation(newApplication());
        started(refused, "3 years");
        started(next, "2 years");
        started(others, "2 years");
        TestDatabase.asAdmin(DATABASE, """
                CREATE FUNCTION engine.refuse() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE ''not this one''; END';
                CREATE TRIGGER refuse BEFORE DELETE ON engine.conversation_conversations
                    FOR EACH ROW WHEN (OLD.conversation_id = '%s') EXECUTE FUNCTION engine.refuse();
                """.formatted(refused));
        try {
            assertThatThrownBy(ConversationRetentionTest::removeOld).isInstanceOf(DatabaseException.class)
                    .hasMessageContaining("old conversations of 1 tenant(s)").hasStackTraceContaining("not this one");
        } finally {
            TestDatabase.asAdmin(DATABASE, "DROP FUNCTION engine.refuse CASCADE");
        }

        assertThat(left()).containsExactly(refused);
    }

    /** A tenant's whole history is not read: the look goes by the age, and finds each one's last message by its index. */
    @Test
    void theLookGoesByTheAge() throws SQLException {
        Owner caller = newApplication();
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.conversation_conversations (conversation_id, tenant_id, application_id, end_user_id)
                SELECT 'conv_' || n, '%1$s', '%2$s', 'eu_a' FROM generate_series(1, 5000) n;
                INSERT INTO engine.conversation_messages (message_id, tenant_id, conversation_id, role, status, text, completed_at, data_class)
                SELECT 'msg_' || n, '%1$s', 'conv_' || n, 'user', 'completed', 'Hello', now(), 'public' FROM generate_series(1, 5000) n;
                ANALYZE engine.conversation_conversations;
                ANALYZE engine.conversation_messages;
                """.formatted(caller.tenantId(), caller.applicationId()));
        RecordingDatabase recording = new RecordingDatabase(database);

        assertThat(new ConversationRetention(recording, keys).removeOld(caller.tenantId())).isZero();

        String plan = recording.plan(caller.tenantId(), "ORDER BY c.created_at").toString();
        assertThat(plan).contains("conversation_conversations_by_age", "conversation_messages_conversation_order")
                .doesNotContain("Seq Scan", "\"Sort\"");
    }
}
