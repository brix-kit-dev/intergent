package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.TestDatabase;
import aie.ports.DatabaseException;
import aie.ports.Tx;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Red line T-2. Builds a database with the real scripts, finds every tenant table in its catalog, and works on each one
 * as engine_app through the port, so a new table is covered without anyone listing it here.
 *
 * <p>A connection with no tenant is in one of two states, so those tests run on both: a reused one holds an empty
 * setting, like a pooled connection after a tenant transaction, and a fresh one holds no setting at all.
 */
@Testcontainers
class TenantIsolationTest {

    private static final String TENANT_A = "ten_a";
    private static final String TENANT_B = "ten_b";
    private static final String TENANT_C = "ten_c";
    private static final String EMPTY_TENANT = "";

    /**
     * How to add one row for any tenant, parents first. A tenant table with no sample fails every test here.
     *
     * <p>Every sample tenant is a child of ten_a, so reading only its own rows also proves a parent sees no more.
     */
    private static final List<Sample> SAMPLES = List.of(
            new Sample("tenancy_tenants", """
                    INSERT INTO tenancy_tenants (tenant_id, parent_tenant_id, cell_id) VALUES ('{tenant}', 'ten_a', 'jp1')
                    """),
            new Sample("tenancy_applications", """
                    INSERT INTO tenancy_applications (application_id, tenant_id, environment, api_version, default_data_class)
                    VALUES ('app_{tenant}', '{tenant}', 'test', '2026-11-05', 'internal')
                    """),
            new Sample("tenancy_idempotency_keys", """
                    INSERT INTO tenancy_idempotency_keys (tenant_id, application_id, idempotency_key, fingerprint)
                    VALUES ('{tenant}', 'app_{tenant}', 'key_1', 'fingerprint')
                    """),
            new Sample("tenancy_api_keys", """
                    INSERT INTO tenancy_api_keys (key_id, tenant_id, application_id, key_hash)
                    VALUES ('key_{tenant}', '{tenant}', 'app_{tenant}', md5('{tenant}') || md5('{tenant}'))
                    """),
            new Sample("tenancy_end_users", """
                    INSERT INTO tenancy_end_users (end_user_id, tenant_id, application_id, external_id)
                    VALUES ('eu_{tenant}', '{tenant}', 'app_{tenant}', 'user-1')
                    """),
            Sample.removable("tenancy_session_groups", """
                    INSERT INTO tenancy_session_groups (session_id, tenant_id, application_id, groups, expires_at)
                    VALUES ('ses_{tenant}', '{tenant}', 'app_{tenant}', '{staff}', now())
                    """),
            new Sample("tenancy_site_keys", """
                    INSERT INTO tenancy_site_keys (site_key_id, tenant_id, application_id, key_hash, origins)
                    VALUES ('site_{tenant}', '{tenant}', 'app_{tenant}', md5('{tenant}') || md5('{tenant}'), '{https://shop.example}')
                    """),
            Sample.wipesOwnRows("tenancy_model_keys", """
                    INSERT INTO tenancy_model_keys (model_key_id, tenant_id, application_id, provider, last4, master_key_id,
                        sealed, attested_version, attested_by)
                    VALUES ('mkey_{tenant}', '{tenant}', 'app_{tenant}', 'anthropic', 'abcd', '0123456789abcdef', repeat('A', 64),
                        '2026-12-08', 'key_' || repeat('0', 26))
                    """, """
                    UPDATE tenancy_model_keys SET master_key_id = NULL, sealed = NULL, ended_at = now() WHERE ended_at IS NULL
                    """),
            Sample.wipesOwnRows("tenancy_model_choices", """
                    INSERT INTO tenancy_model_choices (tenant_id, application_id, task, models, chosen_by)
                    VALUES ('{tenant}', 'app_{tenant}', 'customer_chat', '{anthropic/claude}', 'key_' || repeat('0', 26))
                    """, """
                    UPDATE tenancy_model_choices SET models = '{anthropic/other}', chosen_at = now() WHERE models = '{anthropic/claude}'
                    """),
            new Sample("conversation_assistants", """
                    INSERT INTO conversation_assistants (tenant_id, application_id, external_id, bases, filter, acl)
                    VALUES ('{tenant}', 'app_{tenant}', 'default', '{default}', '{}', '{public}')
                    """),
            new Sample("conversation_conversations", """
                    INSERT INTO conversation_conversations (conversation_id, tenant_id, application_id, end_user_id)
                    VALUES ('conv_{tenant}', '{tenant}', 'app_{tenant}', 'eu_{tenant}')
                    """),
            Sample.refusingChanges("conversation_messages", """
                    INSERT INTO conversation_messages (message_id, tenant_id, conversation_id, role, status, data_class)
                    VALUES ('msg_{tenant}', '{tenant}', 'conv_{tenant}', 'assistant', 'in_progress', 'public')
                    """, "A message changes only through its events"),
            Sample.voidsOnly("conversation_events", """
                    INSERT INTO conversation_events (tenant_id, message_id, type) VALUES ('{tenant}', 'msg_{tenant}', 'message.started')
                    """, "Events are only added"),
            Sample.appendOnly("conversation_cancel_requests", """
                    INSERT INTO conversation_cancel_requests (tenant_id, message_id) VALUES ('{tenant}', 'msg_{tenant}')
                    """),
            Sample.keptAndChanged("conversation_answer_leases", """
                    INSERT INTO conversation_answer_leases (tenant_id, message_id, expires_at)
                    VALUES ('{tenant}', 'msg_{tenant}', now() + interval '30 seconds')
                    """),
            Sample.keptAndChanged("conversation_retention", "INSERT INTO conversation_retention (tenant_id, days) VALUES ('{tenant}', 30)"),
            new Sample("jobs_jobs", """
                    INSERT INTO jobs_jobs (job_id, tenant_id, application_id, type)
                    VALUES ('job_{tenant}', '{tenant}', 'app_{tenant}', 'document_ingestion')
                    """),
            new Sample("knowledge_bases", """
                    INSERT INTO knowledge_bases (knowledge_base_id, tenant_id, application_id, external_id, name)
                    VALUES ('kb_{tenant}', '{tenant}', 'app_{tenant}', 'default', 'FAQ')
                    """),
            new Sample("knowledge_documents", """
                    INSERT INTO knowledge_documents (document_id, tenant_id, application_id, knowledge_base_id, external_id, version)
                    VALUES ('doc_{tenant}', '{tenant}', 'app_{tenant}', 'kb_{tenant}', 'faq', 1)
                    """),
            new Sample("knowledge_document_versions", """
                    INSERT INTO knowledge_document_versions (tenant_id, application_id, document_id, version, job_id, title,
                        data_class, acl, content, content_hash)
                    VALUES ('{tenant}', 'app_{tenant}', 'doc_{tenant}', 1, 'job_{tenant}', 'FAQ', 'public', '{public}', 'Open',
                        repeat('a', 64))
                    """),
            new Sample("knowledge_files", """
                    INSERT INTO knowledge_files (file_id, tenant_id, application_id, name, format, size, content_hash, expires_at)
                    VALUES ('file_{tenant}', '{tenant}', 'app_{tenant}', 'faq.txt', 'text', 4, repeat('a', 64), now() + interval '1 day')
                    """),
            Sample.keptAndChanged("knowledge_file_pages", """
                    INSERT INTO knowledge_file_pages (tenant_id, file_id, page, content) VALUES ('{tenant}', 'file_{tenant}', 1, 'Open')
                    """),
            new Sample("knowledge_chunks", """
                    INSERT INTO knowledge_chunks (tenant_id, document_id, version, position, content)
                    VALUES ('{tenant}', 'doc_{tenant}', 1, 1, 'Open')
                    """),
            Sample.removable("knowledge_readers", """
                    INSERT INTO knowledge_readers (tenant_id, application_id, knowledge_base_id, reader, document_id, version, data_class)
                    VALUES ('{tenant}', 'app_{tenant}', 'kb_{tenant}', 'public', 'doc_{tenant}', 1, 'public')
                    """),
            Sample.removable("knowledge_search_terms", """
                    INSERT INTO knowledge_search_terms (tenant_id, document_id, version, position, application_id, tokenizer, terms)
                    VALUES ('{tenant}', 'doc_{tenant}', 1, 1, 'app_{tenant}', 'cjk-bigrams-1', 'open:1')
                    """),
            Sample.keptAndChanged("knowledge_word_totals", """
                    INSERT INTO knowledge_word_totals (tenant_id, application_id, tokenizer, pieces, size, contents)
                    VALUES ('{tenant}', 'app_{tenant}', 'cjk-bigrams-1', 2, 1, 7)
                    """),
            Sample.removable("knowledge_word_counts", """
                    INSERT INTO knowledge_word_counts (tenant_id, application_id, tokenizer, term, pieces)
                    VALUES ('{tenant}', 'app_{tenant}', 'cjk-bigrams-1', 'open', 2)
                    """),
            Sample.appendOnly("knowledge_vectors", """
                    INSERT INTO knowledge_vectors (tenant_id, document_id, version, space, position, application_id, embedding)
                    VALUES ('{tenant}', 'doc_{tenant}', 1, 'fake/embedding/2', 1, 'app_{tenant}', '[1,0]')
                    """),
            Sample.appendOnly("knowledge_vector_jobs", """
                    INSERT INTO knowledge_vector_jobs (tenant_id, document_id, version, job_id)
                    VALUES ('{tenant}', 'doc_{tenant}', 1, 'job_{tenant}')
                    """),
            Sample.appendOnly("metering_usage", """
                    INSERT INTO metering_usage (use_id, tenant_id, application_id, message_id, task, model, input_tokens,
                        output_tokens, cost_usd, paid_by)
                    VALUES ('use_{tenant}', '{tenant}', 'app_{tenant}', 'msg_{tenant}', 'customer_chat', 'fake', 5, 2, 0.000045,
                        'platform')
                    """),
            Sample.removable("metering_open_calls", """
                    INSERT INTO metering_open_calls (use_id, tenant_id, application_id, message_id, task, model, input_tokens,
                        output_tokens, cost_usd, paid_by)
                    VALUES ('use_{tenant}', '{tenant}', 'app_{tenant}', 'msg_{tenant}', 'customer_chat', 'fake', 5, 0, 0.000015,
                        'platform')
                    """),
            Sample.withAnother("metering_usage_hours", """
                    INSERT INTO metering_usage_hours (tenant_id, hour, application_id, paid_by, model, part, input_tokens,
                        output_tokens, cost_usd)
                    VALUES ('{tenant}', '2026-11-15T00:00:00Z', 'app_{tenant}', 'platform', 'fake', 0, 5, 2, 0.000045)
                    """),
            Sample.keptAndChanged("metering_budgets", """
                    INSERT INTO metering_budgets (tenant_id, monthly_limit_usd) VALUES ('{tenant}', 100)
                    """),
            Sample.keptAndChanged("metering_own_key_budgets", """
                    INSERT INTO metering_own_key_budgets (tenant_id, application_id, monthly_limit_usd)
                    VALUES ('{tenant}', 'app_{tenant}', 100)
                    """),
            Sample.wipesOwnRows("trust_tenant_keys", """
                    INSERT INTO trust_tenant_keys (key_id, tenant_id, master_key_id, wrapped)
                    VALUES ('tk_{tenant}', '{tenant}', '0123456789abcdef', repeat('A', 80))
                    """, """
                    UPDATE trust_tenant_keys SET master_key_id = 'fedcba9876543210', wrapped = repeat('B', 80)
                    WHERE master_key_id = '0123456789abcdef'
                    """),
            Sample.appendOnly("trust_audit_records", """
                    INSERT INTO trust_audit_records (record_id, tenant_id, application_id, end_user_id, conv_id, task, event,
                        rule)
                    VALUES ('aud_{tenant}', '{tenant}', 'app_{tenant}', 'eu_{tenant}', 'conv_{tenant}', 'customer_chat',
                        'input_blocked', 'instruction_override')
                    """));

    /** A part of a table is reached through that table alone, as engine_app is granted nothing on it. */
    private static final String TENANT_TABLES = """
            SELECT c.relname
            FROM pg_class c
            JOIN pg_namespace n ON n.oid = c.relnamespace
            JOIN pg_attribute a ON a.attrelid = c.oid
            WHERE n.nspname = 'engine' AND c.relkind IN ('r', 'p') AND NOT c.relispartition AND a.attname = 'tenant_id'
                AND NOT a.attisdropped
            ORDER BY c.relname
            """;

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase reused;
    private static PgDatabase fresh;

    /** What engine_app may do to a tenant's own rows of a table, besides adding them. */
    private enum Writes {
        /** Change and delete them, its own rows only. */
        OWN_ROWS,
        /** Change them, its own rows only, but never delete them: the table grants engine_app UPDATE and no DELETE. */
        CHANGES_OWN_ROWS,
        /** Delete them, its own rows only, but never change them: the table grants engine_app DELETE and no UPDATE. */
        DELETES_OWN_ROWS,
        /** Neither: the table grants engine_app no UPDATE and no DELETE. */
        ADD_ONLY,
        /**
         * Neither by hand: the table grants UPDATE because its own rules need it, and refuses every change engine_app asks
         * for. It grants no DELETE.
         */
        REFUSES_CHANGES,
        /**
         * Neither by hand: the table grants no UPDATE, and DELETE because its own rules need it, and refuses every delete
         * engine_app asks for itself; only message.blocked voids deltas (V9).
         */
        VOIDS_ONLY,
        /**
         * Neither by hand, nor adding one: its rows come with another table's, whose trigger writes them as engine_app. So the
         * table grants INSERT, and UPDATE on the columns the trigger changes alone, but refuses what engine_app writes there
         * itself. It grants no DELETE (point 55-1).
         */
        COMES_WITH_ANOTHER,
        /**
         * Only wipe what they keep secret, its own rows only, and never move or delete them: the table grants engine_app
         * UPDATE on the columns that hold the secret alone, and no DELETE, so every row stays where it is (point 53-2-1).
         */
        WIPES_OWN_ROWS
    }

    /**
     * How to add one row of a table for any tenant. Where engine_app may not change its own rows, the tests check that
     * the database refuses with the sample's refusal instead.
     */
    private record Sample(String table, String insert, Writes writes, String refusal, String deleteRefusal, String wipe) {

        Sample(String table, String insert) {
            this(table, insert, Writes.OWN_ROWS, null, null, null);
        }

        static Sample appendOnly(String table, String insert) {
            return new Sample(table, insert, Writes.ADD_ONLY, "permission denied", "permission denied", null);
        }

        static Sample refusingChanges(String table, String insert, String refusal) {
            return new Sample(table, insert, Writes.REFUSES_CHANGES, refusal, "permission denied", null);
        }

        static Sample keptAndChanged(String table, String insert) {
            return new Sample(table, insert, Writes.CHANGES_OWN_ROWS, "permission denied", "permission denied", null);
        }

        static Sample removable(String table, String insert) {
            return new Sample(table, insert, Writes.DELETES_OWN_ROWS, "permission denied", null, null);
        }

        /** No UPDATE, and a DELETE that the table's own rules refuse for engine_app with this reason. */
        static Sample voidsOnly(String table, String insert, String deleteRefusal) {
            return new Sample(table, insert, Writes.VOIDS_ONLY, "permission denied", deleteRefusal, null);
        }

        /** Its rows come with another table's sample. This insert, by hand, is refused for engine_app, whoever's it is. */
        static Sample withAnother(String table, String insert) {
            return new Sample(table, insert, Writes.COMES_WITH_ANOTHER, "permission denied", "permission denied", null);
        }

        /** UPDATE of some columns alone, such as a secret's, which this statement changes once in every row it reaches. */
        static Sample wipesOwnRows(String table, String insert, String wipe) {
            return new Sample(table, insert, Writes.WIPES_OWN_ROWS, "permission denied", "permission denied", wipe);
        }

        /** Whether engine_app may update tenant_id, whether or not its rules then refuse the rows it reaches. */
        boolean grantsUpdateOfTenantId() {
            return writes != Writes.ADD_ONLY && writes != Writes.VOIDS_ONLY && writes != Writes.WIPES_OWN_ROWS
                    && writes != Writes.COMES_WITH_ANOTHER && writes != Writes.DELETES_OWN_ROWS;
        }

        /** Whether engine_app holds DELETE on the table at all, whether or not its rules then refuse the rows it reaches. */
        boolean holdsDelete() {
            return grantsDelete() || writes == Writes.VOIDS_ONLY;
        }

        boolean grantsDelete() {
            return writes == Writes.OWN_ROWS || writes == Writes.DELETES_OWN_ROWS;
        }

        /** Whether a row is added by its insert, and not with another table's row. */
        boolean isAddedItself() {
            return writes != Writes.COMES_WITH_ANOTHER;
        }

        String insertFor(String tenant) {
            return insert.replace("{tenant}", tenant);
        }
    }

    @BeforeAll
    static void createRolesAndMigrate() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        Duration timeout = Duration.ofSeconds(30);
        reused = new PgDatabase(
                new SingleConnectionDataSource(DATABASE.getJdbcUrl(), "engine_app", TestDatabase.APP_PASSWORD, true), timeout);
        fresh = new PgDatabase(
                new DriverManagerDataSource(DATABASE.getJdbcUrl(), "engine_app", TestDatabase.APP_PASSWORD), timeout);
    }

    /**
     * The rows go in through the port as each tenant, so this also proves a tenant can add its own rows. A row that comes with
     * another table's is there once that one is.
     */
    @BeforeEach
    void giveBothTenantsARowInEveryTable() throws SQLException {
        List<String> tables = tenantTables();
        // Row by row, as to TRUNCATE them takes a quarter of a second. As a replica, so that no rule of a table refuses it.
        TestDatabase.asAdmin(DATABASE, "SET session_replication_role = replica; " + tables.stream()
                .map(table -> "DELETE FROM engine." + table).collect(Collectors.joining("; ")));
        for (String tenant : List.of(TENANT_A, TENANT_B)) {
            for (Sample sample : SAMPLES.stream().filter(Sample::isAddedItself).toList()) {
                asTenant(tenant, sample.insertFor(tenant));
            }
        }
        List<String> rows = TestDatabase.firstColumn(DATABASE, tables.stream()
                .map(table -> "SELECT '" + table + " ' || tenant_id FROM engine." + table).collect(Collectors.joining(" UNION ALL ")));
        assertThat(rows).as("The rows of every tenant table. A new one needs an entry in SAMPLES").containsExactlyInAnyOrderElementsOf(
                tables.stream().flatMap(table -> Stream.of(table + " " + TENANT_A, table + " " + TENANT_B)).toList());
    }

    static List<String> tenantTables() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, TENANT_TABLES).stream()
                .filter(table -> !SystemObjects.TABLES.contains(table))
                .toList();
    }

    /** The tenant tables whose rows engine_app may change, each tenant its own. */
    static List<String> changeableTables() throws SQLException {
        return tenantTables().stream().filter(table -> isChangeable(sampleOf(table).writes())).toList();
    }

    static List<String> unchangeableTables() throws SQLException {
        return tenantTables().stream().filter(table -> !isChangeable(sampleOf(table).writes())).toList();
    }

    /** The tenant tables whose rows engine_app may only wipe, each tenant its own. */
    static List<String> wipeableTables() throws SQLException {
        return tenantTables().stream().filter(table -> sampleOf(table).wipe() != null).toList();
    }

    /** The tenant tables whose rows engine_app may never delete, not even its own. */
    static List<String> undeletableTables() throws SQLException {
        return tenantTables().stream().filter(table -> !sampleOf(table).grantsDelete()).toList();
    }

    /** The tenant tables whose rows come with another table's, so that engine_app adds none itself. */
    static List<String> tablesFilledWithAnother() throws SQLException {
        return tenantTables().stream().filter(table -> !sampleOf(table).isAddedItself()).toList();
    }

    private static boolean isChangeable(Writes writes) {
        return writes == Writes.OWN_ROWS || writes == Writes.CHANGES_OWN_ROWS;
    }

    /** What is really in the table, whatever row-level security lets the engine see. */
    private static List<String> rowsIn(String table) throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT tenant_id FROM engine." + table + " ORDER BY tenant_id");
    }

    private static List<String> tenantIds(Tx tx, String table) {
        return tx.query("SELECT tenant_id FROM " + table + " ORDER BY tenant_id", row -> row.string("tenant_id"));
    }

    private static List<String> seenBy(String tenant, String table) {
        return reused.inTenantTx(tenant, tx -> tenantIds(tx, table));
    }

    private static List<String> seenWithoutAContext(PgDatabase connection, String table) {
        return connection.inSystemTx("a test", tx -> tenantIds(tx, table));
    }

    private static int asTenant(String tenant, String sql) {
        return reused.inTenantTx(tenant, tx -> tx.update(sql));
    }

    private static int withoutAContext(PgDatabase connection, String sql) {
        return connection.inSystemTx("a test", tx -> tx.update(sql));
    }

    private static String settingOn(PgDatabase connection) {
        return connection.inSystemTx("a test", tx -> tx.query(
                "SELECT current_setting('app.tenant_id', true) AS value", row -> row.string("value")).get(0));
    }

    private static Sample sampleOf(String table) {
        return SAMPLES.stream().filter(sample -> sample.table().equals(table)).findFirst().orElseThrow();
    }

    private static void assertRefusedByRowSecurity(ThrowingCallable write) {
        assertThatThrownBy(write).isInstanceOf(DatabaseException.class).hasStackTraceContaining("row-level security");
    }

    private static void assertRefused(ThrowingCallable write, String reason) {
        assertThatThrownBy(write).isInstanceOf(DatabaseException.class).hasStackTraceContaining(reason);
    }

    /**
     * The statements have no filter, so only row-level security decides what they reach. A missing grant refuses a change
     * or a delete before any row is looked at; a table that refuses changes itself never sees a row out of reach.
     */
    private static void assertNothingInReach(PgDatabase connection, String table) {
        Sample sample = sampleOf(table);
        assertThat(seenWithoutAContext(connection, table)).isEmpty();
        String update = "UPDATE " + table + " SET tenant_id = 'ten_c'";
        if (sample.grantsUpdateOfTenantId()) {
            assertThat(withoutAContext(connection, update)).isZero();
        } else {
            assertRefused(() -> withoutAContext(connection, update), "permission denied");
        }
        if (sample.wipe() != null) {
            assertThat(withoutAContext(connection, sample.wipe())).isZero();
        }
        String delete = "DELETE FROM " + table;
        if (sample.holdsDelete()) {
            assertThat(withoutAContext(connection, delete)).isZero();
        } else {
            assertRefused(() -> withoutAContext(connection, delete), "permission denied");
        }
    }

    /** The rows go in as the superuser, because nothing else may write them. */
    private static void addRowsWithAnEmptyTenantId() throws SQLException {
        for (Sample sample : SAMPLES.stream().filter(Sample::isAddedItself).toList()) {
            TestDatabase.asAdmin(DATABASE, "SET search_path = engine; " + sample.insertFor(EMPTY_TENANT));
        }
    }

    @Test
    void everyTenantTableHasASampleAndEverySampleATable() throws SQLException {
        assertThat(tenantTables()).containsExactlyInAnyOrderElementsOf(SAMPLES.stream().map(Sample::table).toList());
    }

    @Test
    void theTwoConnectionsAreInTheTwoStates() {
        assertThat(settingOn(reused)).isEmpty();
        assertThat(settingOn(fresh)).isNull();
    }

    @ParameterizedTest
    @MethodSource("tenantTables")
    void aTenantSeesOnlyItsOwnRows(String table) {
        assertThat(seenBy(TENANT_A, table)).containsExactly(TENANT_A);
        assertThat(seenBy(TENANT_B, table)).containsExactly(TENANT_B);
    }

    /** With no filter it would take over every row, so changing exactly one proves both directions. */
    @ParameterizedTest
    @MethodSource("changeableTables")
    void anUpdateReachesOnlyTheTenantsOwnRows(String table) throws SQLException {
        assertThat(asTenant(TENANT_A, "UPDATE " + table + " SET tenant_id = 'ten_a'")).isOne();

        assertThat(rowsIn(table)).containsExactly(TENANT_A, TENANT_B);
    }

    /**
     * The wipe has no filter but the secret, so it would wipe every row in reach. It wipes the tenant's own row once, and
     * the other tenant's row still holds its secret afterwards.
     */
    @ParameterizedTest
    @MethodSource("wipeableTables")
    void aWipeReachesOnlyTheTenantsOwnRows(String table) throws SQLException {
        String wipe = sampleOf(table).wipe();

        assertThat(asTenant(TENANT_A, wipe)).isOne();
        assertThat(asTenant(TENANT_A, wipe)).isZero();
        assertThat(asTenant(TENANT_B, wipe)).isOne();
        assertThat(rowsIn(table)).containsExactly(TENANT_A, TENANT_B);
    }

    /**
     * Children first, because a parent row cannot go while its children stay. engine_app cannot delete from some tables at
     * all, as the next test shows, so the superuser takes those rows away to let the parents go.
     */
    @Test
    void aDeleteReachesOnlyTheTenantsOwnRows() throws SQLException {
        for (Sample sample : SAMPLES.reversed()) {
            if (!sample.grantsDelete()) {
                TestDatabase.asAdmin(DATABASE, "DELETE FROM engine." + sample.table() + " WHERE tenant_id = '" + TENANT_A + "'");
            } else {
                assertThat(asTenant(TENANT_A, "DELETE FROM " + sample.table())).isOne();
            }

            assertThat(rowsIn(sample.table())).containsExactly(TENANT_B);
        }
    }

    /**
     * Not even its own rows: the grant is missing, or the table refuses the change itself. Whether one may be deleted, the
     * tests above and below tell.
     */
    @ParameterizedTest
    @MethodSource("unchangeableTables")
    void anUnchangeableTableRefusesEveryChange(String table) throws SQLException {
        Sample sample = sampleOf(table);

        assertRefused(() -> asTenant(TENANT_A, "UPDATE " + table + " SET tenant_id = 'ten_a'"), sample.refusal());
        assertRefused(() -> asTenant(TENANT_A, "UPDATE " + table + " SET tenant_id = 'ten_b'"), sample.refusal());

        assertThat(rowsIn(table)).containsExactly(TENANT_A, TENANT_B);
    }

    /** Not even its own rows, also where it may change them: the grant is missing, or the table's rules refuse it. */
    @ParameterizedTest
    @MethodSource("undeletableTables")
    void anUndeletableTableRefusesEveryDelete(String table) throws SQLException {
        assertRefused(() -> asTenant(TENANT_A, "DELETE FROM " + table), sampleOf(table).deleteRefusal());

        assertThat(rowsIn(table)).containsExactly(TENANT_A, TENANT_B);
    }

    /** Not even for itself: the table's own rules refuse a row that did not come with the other table's (point 55-1). */
    @ParameterizedTest
    @MethodSource("tablesFilledWithAnother")
    void aRowThatComesWithAnotherCannotBeAddedByHand(String table) throws SQLException {
        assertRefused(() -> asTenant(TENANT_A, sampleOf(table).insertFor(TENANT_A)), "change only with its uses");

        assertThat(rowsIn(table)).containsExactly(TENANT_A, TENANT_B);
    }

    @ParameterizedTest
    @MethodSource("tenantTables")
    void aTenantCannotAddARowForAnotherTenant(String table) {
        assertRefusedByRowSecurity(() -> asTenant(TENANT_A, sampleOf(table).insertFor(TENANT_C)));
    }

    @ParameterizedTest
    @MethodSource("changeableTables")
    void aTenantCannotMoveItsRowToAnotherTenant(String table) {
        assertRefusedByRowSecurity(() -> asTenant(TENANT_A, "UPDATE " + table + " SET tenant_id = 'ten_b'"));
    }

    /** Row-level security does not apply to TRUNCATE, so only the missing grant stops one tenant emptying the table. */
    @ParameterizedTest
    @MethodSource("tenantTables")
    void aTenantCannotEmptyATable(String table) {
        assertThatThrownBy(() -> asTenant(TENANT_A, "TRUNCATE " + table))
                .isInstanceOf(DatabaseException.class)
                .hasStackTraceContaining("permission denied");
    }

    @ParameterizedTest
    @MethodSource("tenantTables")
    void withoutAContextNoRowIsInReach(String table) {
        assertNothingInReach(reused, table);
        assertNothingInReach(fresh, table);
    }

    @ParameterizedTest
    @MethodSource("tenantTables")
    void withoutAContextNoRowCanBeAdded(String table) {
        String insert = sampleOf(table).insertFor(TENANT_C);

        assertRefusedByRowSecurity(() -> withoutAContext(reused, insert));
        assertRefusedByRowSecurity(() -> withoutAContext(fresh, insert));
    }

    /** On a reused connection the setting is an empty string too, so only NULLIF in the policy keeps these rows out. */
    @ParameterizedTest
    @MethodSource("tenantTables")
    void aRowWithAnEmptyTenantIdIsOutOfReachWithoutAContext(String table) throws SQLException {
        addRowsWithAnEmptyTenantId();

        assertNothingInReach(reused, table);
        assertNothingInReach(fresh, table);
    }

    @ParameterizedTest
    @MethodSource("tenantTables")
    void aRowWithAnEmptyTenantIdCannotBeAddedWithoutAContext(String table) {
        String insert = sampleOf(table).insertFor(EMPTY_TENANT);

        assertRefusedByRowSecurity(() -> withoutAContext(reused, insert));
        assertRefusedByRowSecurity(() -> withoutAContext(fresh, insert));
    }
}
