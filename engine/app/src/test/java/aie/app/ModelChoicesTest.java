package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.TestDatabase;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ModelChoices;
import aie.core.tenancy.api.ModelKey;
import aie.core.tenancy.api.ModelKeys;
import aie.core.tenancy.api.Provisioning;
import aie.core.tenancy.api.Provisioning.IssuedKey;
import aie.core.tenancy.internal.DatabaseModelChoices;
import aie.core.tenancy.internal.DatabaseModelKeys;
import aie.core.tenancy.internal.DatabaseProvisioning;
import aie.ports.DatabasePort;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Point 53-7-2: which models an application chose for each task, kept on the real database. */
@Testcontainers
class ModelChoicesTest {

    private static final String CHAT = "customer_chat";
    private static final String HAIKU = "anthropic/claude-haiku-5-5";
    private static final String SONNET = "anthropic/claude-sonnet-5-5";
    private static final Set<String> ANTHROPIC = Set.of("anthropic");

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase database;
    private static ModelChoices choices;
    private static ModelKeys keys;
    private static Provisioning provisioning;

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
        choices = new DatabaseModelChoices(database);
        keys = new DatabaseModelKeys(database, TestApi.MODEL_KEYS_MASTER_KEY);
        provisioning = new DatabaseProvisioning(database);
    }

    @BeforeEach
    void emptyTheTables() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.tenancy_tenants CASCADE");
    }

    private static Owner newApplicationOf(String tenantId) {
        String applicationId = provisioning.createApplication(tenantId, "test", "internal");
        IssuedKey issued = provisioning.createKey(tenantId, applicationId);
        return new Owner(issued.keyId(), tenantId, applicationId);
    }

    /** A new application of a new tenant, which placed its own key for anthropic. */
    private static Owner withItsOwnKey() {
        Owner owner = newApplicationOf(provisioning.createTenant("jp1", null));
        place(owner);
        return owner;
    }

    private static void place(Owner owner) {
        keys.place(owner, "anthropic", ModelKey.of(FakeModelKeys.anthropic(5372)), "2026-12-08");
    }

    private static List<String> chosen(Owner owner, String task) {
        return choices.chosen(owner.tenantId(), owner.applicationId(), task);
    }

    /** The lines that DatabaseModelKeys logs from now on, until {@link #stopListening}. */
    private static ListAppender<ILoggingEvent> listening() {
        ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        ((Logger) LoggerFactory.getLogger(DatabaseModelKeys.class)).addAppender(lines);
        return lines;
    }

    private static void stopListening(ListAppender<ILoggingEvent> lines) {
        ((Logger) LoggerFactory.getLogger(DatabaseModelKeys.class)).detachAppender(lines);
    }

    /** The choice is kept in its order, with the server key that made it, and a new one takes its place. */
    @Test
    void aChoiceIsKeptInItsOrderAndANewOneTakesItsPlace() throws SQLException {
        Owner owner = withItsOwnKey();
        assertThat(chosen(owner, CHAT)).isEmpty();
        assertThat(choices.list(owner)).isEmpty();

        assertThat(choices.choose(owner, CHAT, List.of(SONNET, HAIKU), ANTHROPIC)).isEmpty();
        assertThat(choices.choose(owner, "summary", List.of(HAIKU), ANTHROPIC)).isEmpty();

        assertThat(chosen(owner, CHAT)).containsExactly(SONNET, HAIKU);
        assertThat(choices.list(owner)).containsExactly(Map.entry(CHAT, List.of(SONNET, HAIKU)), Map.entry("summary", List.of(HAIKU)));

        Owner another = new Owner(provisioning.createKey(owner.tenantId(), owner.applicationId()).keyId(), owner.tenantId(), owner.applicationId());
        assertThat(choices.choose(another, CHAT, List.of(HAIKU), ANTHROPIC)).isEmpty();

        assertThat(chosen(owner, CHAT)).containsExactly(HAIKU);
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT concat_ws(' ', task, models, chosen_by) FROM engine.tenancy_model_choices"
                + " ORDER BY task")).containsExactly(CHAT + " {" + HAIKU + "} " + another.keyId(), "summary {" + HAIKU + "} " + owner.keyId());
    }

    /**
     * An application chooses only models that it has its own key for. Without one nothing is kept, and what it chose before
     * stays. A key removed later leaves the choice, which counts again once a key is placed.
     */
    @Test
    void aChoiceNeedsTheApplicationsOwnKeyForEachProviderAndOutlivesIt() {
        Owner owner = newApplicationOf(provisioning.createTenant("jp1", null));
        assertThat(choices.choose(owner, CHAT, List.of(HAIKU), ANTHROPIC)).containsExactly("anthropic");
        assertThat(choices.list(owner)).isEmpty();
        place(owner);
        assertThat(choices.choose(owner, CHAT, List.of(HAIKU), ANTHROPIC)).isEmpty();

        assertThat(choices.choose(owner, CHAT, List.of(SONNET, "other/a", "third/b"), Set.of("anthropic", "other", "third")))
                .containsExactly("other", "third");
        assertThat(chosen(owner, CHAT)).containsExactly(HAIKU);

        assertThat(keys.remove(owner, "anthropic")).isTrue();
        assertThat(chosen(owner, CHAT)).containsExactly(HAIKU);
        assertThat(choices.choose(owner, CHAT, List.of(SONNET), ANTHROPIC)).containsExactly("anthropic");
        assertThat(chosen(owner, CHAT)).containsExactly(HAIKU);
    }

    /**
     * Point 53-7-2: an application that removes its last key while it chose models is told of in the log, once, with the
     * tasks, as its choices count no more. One that keeps another key, or chose nothing, is not.
     */
    @Test
    void theLastKeyRemovedWhileModelsWereChosenIsLoggedOnce() {
        Owner owner = withItsOwnKey();
        assertThat(choices.choose(owner, CHAT, List.of(SONNET, HAIKU), ANTHROPIC)).isEmpty();
        assertThat(choices.choose(owner, "summary", List.of(HAIKU), ANTHROPIC)).isEmpty();
        keys.place(owner, "other", ModelKey.of(FakeModelKeys.anthropic(5373)), "2026-12-08");
        Owner choosingNothing = withItsOwnKey();
        ListAppender<ILoggingEvent> lines = new ListAppender<>();
        Logger logger = (Logger) LoggerFactory.getLogger(DatabaseModelKeys.class);
        lines.start();
        logger.addAppender(lines);
        try {
            assertThat(keys.remove(owner, "anthropic")).isTrue();
            assertThat(keys.remove(choosingNothing, "anthropic")).isTrue();
            assertThat(lines.list).as("another key is in use, or nothing was chosen").isEmpty();

            assertThat(keys.remove(owner, "other")).isTrue();
            assertThat(keys.remove(owner, "other")).isFalse();

            assertThat(lines.list).singleElement().satisfies(line -> {
                assertThat(line.getLevel()).isEqualTo(Level.INFO);
                assertThat(line.getFormattedMessage()).contains(owner.applicationId(), "key for other", "[" + CHAT + ", summary]",
                        "the route's models do, with the platform's keys");
            });
        } finally {
            logger.detachAppender(lines);
        }
    }

    /**
     * The line is read after the removal is kept, so a table it cannot read, as a migration may hold it, leaves the key
     * removed all the same, with a WARN in place of the line. The database waits 2 s for a lock, as the runtime's does
     * (point 82).
     */
    @Test
    void aRemovalStandsWhenItsLineCannotReadTheChoices() throws Exception {
        Owner owner = withItsOwnKey();
        assertThat(choices.choose(owner, CHAT, List.of(HAIKU), ANTHROPIC)).isEmpty();
        PGSimpleDataSource waitingBriefly = new PGSimpleDataSource();
        waitingBriefly.setUrl(DATABASE.getJdbcUrl());
        waitingBriefly.setUser("engine_app");
        waitingBriefly.setPassword(TestDatabase.APP_PASSWORD);
        waitingBriefly.setOptions("-c lock_timeout=2000");
        ModelKeys removing = new DatabaseModelKeys(new PgDatabase(waitingBriefly, Duration.ofSeconds(30)), TestApi.MODEL_KEYS_MASTER_KEY);
        ListAppender<ILoggingEvent> lines = listening();
        try (Connection migrating = DriverManager.getConnection(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())) {
            migrating.setAutoCommit(false);
            try (Statement statement = migrating.createStatement()) {
                statement.execute("LOCK TABLE engine.tenancy_model_choices IN ACCESS EXCLUSIVE MODE");
            }
            assertThat(removing.remove(owner, "anthropic")).isTrue();
            migrating.rollback();
        } finally {
            stopListening(lines);
        }

        assertThat(keys.list(owner)).isEmpty();
        assertThat(lines.list).singleElement().satisfies(line -> {
            assertThat(line.getLevel()).isEqualTo(Level.WARN);
            assertThat(line.getFormattedMessage()).contains(owner.applicationId(), "key for anthropic", "could not be read",
                    "did not get its lock in time");
            assertThat(line.getThrowableProxy()).as("a busy database leaves one line, with no stack trace").isNull();
        });
    }

    /**
     * Point 53-7-2: the reads before an answer's first call share one time to go on trying a busy database, so each read
     * here goes on for as long as it is given, and one given no time for as long as an answer under way may.
     */
    @Test
    void aReadGoesOnTryingABusyDatabaseForAsLongAsItIsGiven() {
        Owner owner = withItsOwnKey();
        assertThat(choices.choose(owner, CHAT, List.of(HAIKU), ANTHROPIC)).isEmpty();
        List<Duration> tried = new ArrayList<>();
        DatabasePort timed = (DatabasePort) Proxy.newProxyInstance(DatabasePort.class.getClassLoader(), new Class<?>[] {DatabasePort.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("inTenantTx") && arguments.length == 3) {
                        tried.add((Duration) arguments[1]);
                    }
                    try {
                        return method.invoke(database, arguments);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        ModelKeys timedKeys = new DatabaseModelKeys(timed, TestApi.MODEL_KEYS_MASTER_KEY);
        ModelChoices timedChoices = new DatabaseModelChoices(timed);

        assertThat(timedKeys.read(owner.tenantId(), owner.applicationId(), "anthropic", Duration.ofSeconds(3))).isPresent();
        assertThat(timedChoices.chosen(owner.tenantId(), owner.applicationId(), CHAT, Duration.ZERO)).containsExactly(HAIKU);
        assertThat(timedKeys.read(owner.tenantId(), owner.applicationId(), "anthropic")).isPresent();
        assertThat(timedChoices.chosen(owner.tenantId(), owner.applicationId(), CHAT)).containsExactly(HAIKU);

        assertThat(tried).containsExactly(Duration.ofSeconds(3), Duration.ZERO, DatabasePort.UNDER_WAY, DatabasePort.UNDER_WAY);
    }

    /**
     * A removal whose commit was never answered may have been kept or not, so its line waits for a removal known to be
     * kept, and none comes here.
     */
    @Test
    void aRemovalNotKnownToBeKeptLeavesNoLine() {
        Owner owner = withItsOwnKey();
        assertThat(choices.choose(owner, CHAT, List.of(HAIKU), ANTHROPIC)).isEmpty();
        IllegalStateException unanswered = new IllegalStateException("The commit was sent and never answered");
        DatabasePort lost = (DatabasePort) Proxy.newProxyInstance(DatabasePort.class.getClassLoader(), new Class<?>[] {DatabasePort.class},
                (proxy, method, arguments) -> {
                    Object result;
                    try {
                        result = method.invoke(database, arguments);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (method.getName().equals("inTenantTx")) {
                        throw unanswered;
                    }
                    return result;
                });
        ListAppender<ILoggingEvent> lines = listening();
        try {
            assertThatThrownBy(() -> new DatabaseModelKeys(lost, TestApi.MODEL_KEYS_MASTER_KEY).remove(owner, "anthropic"))
                    .isSameAs(unanswered);
        } finally {
            stopListening(lines);
        }

        assertThat(lines.list).isEmpty();
        assertThat(keys.list(owner)).as("the commit went through all the same").isEmpty();
    }

    /**
     * A choice made at the same moment as a removal is kept before it or after it: here the choice has begun, and holds
     * the application's row, so the removal waits for it, and its line then names the task.
     */
    @Test
    void aRemovalWaitsForAChoiceBeingMadeAndThenTellsOfIt() throws Exception {
        Owner owner = withItsOwnKey();
        ListAppender<ILoggingEvent> lines = listening();
        CompletableFuture<Boolean> removing;
        try {
            try (Connection choosing = DriverManager.getConnection(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())) {
                choosing.setAutoCommit(false);
                try (Statement statement = choosing.createStatement()) {
                    statement.execute("SELECT 1 FROM engine.tenancy_applications WHERE application_id = '" + owner.applicationId()
                            + "' FOR NO KEY UPDATE");
                    statement.execute("INSERT INTO engine.tenancy_model_choices (tenant_id, application_id, task, models, chosen_by)"
                            + " VALUES ('" + owner.tenantId() + "', '" + owner.applicationId() + "', '" + CHAT + "', '{" + HAIKU + "}', '"
                            + owner.keyId() + "')");
                }
                removing = CompletableFuture.supplyAsync(() -> keys.remove(owner, "anthropic"));
                Thread.sleep(300);
                assertThat(removing).as("waits for the choice").isNotDone();
                choosing.commit();
            }
            assertThat(removing.get()).isTrue();
        } finally {
            stopListening(lines);
        }

        assertThat(lines.list).singleElement().satisfies(line -> {
            assertThat(line.getLevel()).isEqualTo(Level.INFO);
            assertThat(line.getFormattedMessage()).contains(owner.applicationId(), "key for anthropic", "[" + CHAT + "]");
        });
    }

    /** Another application of the tenant and another tenant see nothing of it, and choose for themselves alone. */
    @Test
    void aChoiceIsItsApplicationsAlone() {
        Owner owner = withItsOwnKey();
        Owner neighbour = newApplicationOf(owner.tenantId());
        place(neighbour);
        Owner stranger = withItsOwnKey();
        choices.choose(owner, CHAT, List.of(SONNET), ANTHROPIC);

        assertThat(choices.list(neighbour)).isEmpty();
        assertThat(chosen(neighbour, CHAT)).isEmpty();
        assertThat(choices.list(stranger)).isEmpty();
        assertThat(choices.chosen(stranger.tenantId(), owner.applicationId(), CHAT)).isEmpty();
        assertThat(choices.choose(neighbour, CHAT, List.of(HAIKU), ANTHROPIC)).isEmpty();
        assertThat(chosen(owner, CHAT)).containsExactly(SONNET);
        assertThatThrownBy(() -> choices.choose(new Owner(owner.keyId(), stranger.tenantId(), owner.applicationId()), CHAT,
                List.of(HAIKU), ANTHROPIC)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Application " + owner.applicationId() + " does not exist in tenant " + stranger.tenantId());
    }

    @Test
    void aChoiceIsOfOneToThreeModelsEachOnce() {
        Owner owner = withItsOwnKey();

        for (List<String> wrong : Arrays.asList(null, List.<String>of(), List.of("a/a", "a/b", "a/c", "a/d"), List.of(HAIKU, HAIKU),
                Arrays.asList(HAIKU, null))) {
            assertThatThrownBy(() -> choices.choose(owner, CHAT, wrong, ANTHROPIC)).as(String.valueOf(wrong))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("An application chooses 1 to 3 models for a task, each once");
        }
        assertThat(choices.choose(owner, CHAT, List.of("a/a", "a/b", "a/c"), ANTHROPIC)).isEmpty();
        assertThat(chosen(owner, CHAT)).containsExactly("a/a", "a/b", "a/c");
    }

    /** The table holds the form of a choice by itself, whatever the code does. */
    @ParameterizedTest
    @ValueSource(strings = {"'{}'", "'{a/a,a/b,a/c,a/d}'", "'{a/a,a/a}'", "'{a/a,a/b,a/a}'", "'{a/a,a/b,a/b}'", "ARRAY['a/a', NULL]", "'{a a}'",
        "'{\"\"}'", "'{A/a}'", "NULL"})
    void theTableRefusesAMalformedChoice(String models) {
        Owner owner = withItsOwnKey();

        assertThatThrownBy(() -> TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_model_choices (tenant_id, application_id, task, models, chosen_by)
                VALUES ('%s', '%s', 'customer_chat', %s, '%s')
                """.formatted(owner.tenantId(), owner.applicationId(), models, owner.keyId()))).isInstanceOf(SQLException.class)
                .message().containsAnyOf("tenancy_model_choices_models_check", "null value in column \"models\"");
    }

    /**
     * A key removed at the same moment is removed before the choice or after it: here the removal has begun, and holds the
     * application's row, so the choice waits for it, and then finds no key.
     */
    @Test
    void aChoiceWaitsForAKeyThatIsBeingRemoved() throws Exception {
        Owner owner = withItsOwnKey();
        CompletableFuture<Set<String>> choosing;
        try (Connection removing = DriverManager.getConnection(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())) {
            removing.setAutoCommit(false);
            try (Statement statement = removing.createStatement()) {
                statement.execute("SELECT 1 FROM engine.tenancy_applications WHERE application_id = '" + owner.applicationId() + "' FOR NO KEY UPDATE");
                statement.execute("UPDATE engine.tenancy_model_keys SET master_key_id = NULL, sealed = NULL, ended_at = now()"
                        + " WHERE application_id = '" + owner.applicationId() + "'");
            }
            choosing = CompletableFuture.supplyAsync(() -> choices.choose(owner, CHAT, List.of(HAIKU), ANTHROPIC));
            Thread.sleep(300);
            assertThat(choosing).as("waits for the removal").isNotDone();
            removing.commit();
        }

        assertThat(choosing.get()).containsExactly("anthropic");
        assertThat(choices.list(owner)).isEmpty();
    }
}
