package aie.app;

import static aie.modules.conversation.api.Assistants.DEFAULT;
import static aie.modules.conversation.api.Assistants.DEFAULT_SETTINGS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.TestDatabase;
import aie.core.tenancy.api.Acl;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.EndUsers;
import aie.core.tenancy.internal.DatabaseEndUsers;
import aie.modules.conversation.api.Assistants;
import aie.modules.conversation.api.Assistants.Assistant;
import aie.modules.conversation.api.Assistants.Put;
import aie.modules.conversation.api.Assistants.Settings;
import aie.modules.conversation.internal.DatabaseAssistants;
import aie.modules.knowledge.api.Filter;
import aie.modules.knowledge.api.Filter.Comparison;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.modules.knowledge.internal.DatabaseKnowledgeBases;
import java.io.IOException;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The assistants of an application on the real scripts as engine_app (point 164, ADR-0007 rule 9). */
@Testcontainers
class AssistantsTest {

    private static final Owner CALLER = new Owner("key_a", "ten_a", "app_a");
    private static final Owner SAME_TENANT = new Owner("key_a2", "ten_a", "app_a2");
    private static final Owner OTHER_TENANT = new Owner("key_b", "ten_b", "app_b");
    private static final Filter IN_JAPAN = new Filter.Compared(Comparison.EQ, "region", List.of("jp"));
    /** For everyone, from the knowledge base that every application has, as DEFAULT_SETTINGS are, and yet not the same. */
    private static final Settings FOR_ALL = new Settings(List.of(KnowledgeBases.DEFAULT), IN_JAPAN, List.of(Acl.PUBLIC));

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase database;

    private final EndUsers endUsers = new DatabaseEndUsers(database);
    private final KnowledgeBases bases = new DatabaseKnowledgeBases(database);
    private final Assistants assistants = new DatabaseAssistants(database, endUsers, bases);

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
                DELETE FROM engine.conversation_assistants;
                DELETE FROM engine.knowledge_bases;
                TRUNCATE engine.tenancy_tenants CASCADE;
                INSERT INTO engine.tenancy_tenants (tenant_id, cell_id) VALUES ('ten_a', 'jp1'), ('ten_b', 'jp1');
                INSERT INTO engine.tenancy_applications (application_id, tenant_id, environment, api_version, default_data_class)
                VALUES ('app_a', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_a2', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_b', 'ten_b', 'test', '2026-11-05', 'internal');
                """);
        bases.put(CALLER, "hr", "For staff");
    }

    /** An assistant that answers those of this acl from what is for staff. */
    private static Settings staff(String... acl) {
        return new Settings(List.of("hr", KnowledgeBases.DEFAULT), IN_JAPAN, List.of(acl));
    }

    private static List<String> ids(List<Assistant> assistants) {
        return assistants.stream().map(Assistant::externalId).toList();
    }

    private static List<String> rows() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT application_id || ' ' || external_id FROM engine.conversation_assistants ORDER BY 1");
    }

    /** It is as ADR-0007 says until the host sets it, and a question writes nothing. */
    @Test
    void everyApplicationHasDefaultFromTheStart() throws SQLException {
        assertThat(assistants.open(CALLER, DEFAULT, endUsers.anonymous(CALLER), List.of())).contains(DEFAULT_SETTINGS);
        assertThat(rows()).isEmpty();

        assertThat(assistants.find(CALLER, DEFAULT)).get().extracting(Assistant::settings).isEqualTo(DEFAULT_SETTINGS);
        assertThat(ids(assistants.list(SAME_TENANT, "", 10))).containsExactly(DEFAULT);
        assertThat(assistants.put(OTHER_TENANT, DEFAULT, FOR_ALL)).isInstanceOfSatisfying(Put.Changed.class,
                changed -> assertThat(changed.assistant().settings()).isEqualTo(FOR_ALL));
        assertThat(rows()).containsExactly("app_a default", "app_a2 default", "app_b default");
        assertThat(assistants.open(OTHER_TENANT, DEFAULT, endUsers.anonymous(OTHER_TENANT), List.of())).contains(FOR_ALL);
    }

    /** What the host leaves out the second time is not there any more. */
    @Test
    void anAssistantIsMadeAndThenSetAnew() {
        Assistant made = ((Put.Made) assistants.put(CALLER, "staff", staff("group:hr", "user:jane", "group:hr"))).assistant();

        assertThat(made.externalId()).isEqualTo("staff");
        assertThat(made.settings()).isEqualTo(staff("group:hr", "user:jane"));
        assertThat(made.updatedAt()).isEqualTo(made.createdAt());
        assertThat(assistants.find(CALLER, "staff")).contains(made);

        Settings everything = new Settings(List.of("hr"), null, List.of(Acl.PUBLIC));
        Assistant changed = ((Put.Changed) assistants.put(CALLER, "staff", everything)).assistant();

        assertThat(changed.settings()).isEqualTo(everything);
        assertThat(changed.createdAt()).isEqualTo(made.createdAt());
        assertThat(changed.updatedAt()).isAfter(made.updatedAt());
        assertThat(assistants.find(CALLER, "staff")).contains(changed);
    }

    /** As after a newer version of the engine, which compared in a way that this one does not know. */
    @Test
    void anAssistantThatCannotBeReadIsSetAnew() throws SQLException {
        assistants.put(CALLER, "staff", staff(Acl.PUBLIC));
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.conversation_assistants SET filter = '{contains,region,1,string,jp}'");
        assertThatThrownBy(() -> assistants.find(CALLER, "staff")).isInstanceOf(IllegalArgumentException.class);

        assertThat(assistants.put(CALLER, "staff", FOR_ALL)).isInstanceOf(Put.Changed.class);

        assertThat(assistants.find(CALLER, "staff")).get().extracting(Assistant::settings).isEqualTo(FOR_ALL);
    }

    static Stream<Filter> filters() {
        Filter largest = new Filter.Compared(Comparison.IN, "year", IntStream.range(0, Filter.MAX_COMPARED)
                .<Object>mapToObj(BigDecimal::valueOf).toList());
        for (int level = 0; level < Filter.MAX_JOINED; level++) {
            largest = level % 2 == 0 ? new Filter.All(List.of(largest)) : new Filter.Any(List.of(largest));
        }
        return Stream.of(largest,
                new Filter.Compared(Comparison.NE, "and, 2", List.of("")),
                new Filter.Compared(Comparison.IN, "部署", List.of("営業", "string", "{\"a\",b}", "two\nlines")),
                new Filter.Compared(Comparison.NIN, "price", List.of(new BigDecimal("19.9"), new BigDecimal("-3"), new BigDecimal("12345678901234567890"))),
                new Filter.Compared(Comparison.EQ, "open", List.of(false)),
                new Filter.All(List.of(new Filter.Compared(Comparison.GTE, "year", List.of(new BigDecimal("2026"))),
                        new Filter.Any(List.of(new Filter.Compared(Comparison.LT, "year", List.of(new BigDecimal("2030"))),
                                new Filter.All(List.of(new Filter.Compared(Comparison.LTE, "level", List.of(new BigDecimal("2"))))))),
                        new Filter.Compared(Comparison.GT, "level", List.of(new BigDecimal("0.5"))))));
    }

    @ParameterizedTest
    @MethodSource("filters")
    void aFilterIsKeptAsItCame(Filter filter) {
        assistants.put(CALLER, "staff", new Settings(List.of("hr"), filter, List.of(Acl.PUBLIC)));

        assertThat(assistants.find(CALLER, "staff")).get().extracting(found -> found.settings().filter()).isEqualTo(filter);
        assertThat(assistants.open(CALLER, "staff", endUsers.anonymous(CALLER), List.of())).get().extracting(Settings::filter)
                .isEqualTo(filter);
    }

    /** Rules 1, 2 and 4: whoever the host has not checked is let in by public alone, whatever anybody says of their groups. */
    @Test
    void anAssistantOpensToThoseOfItsAclAlone() {
        assistants.put(CALLER, "staff", staff("group:hr", "user:jane"));
        String jane = endUsers.resolve(CALLER, "jane");
        String john = endUsers.resolve(CALLER, "john");
        String hr = endUsers.resolve(CALLER, "hr");
        String unchecked = endUsers.resolveUnverified(CALLER, "jane");
        String visitor = endUsers.anonymous(CALLER);

        assertThat(assistants.open(CALLER, "staff", jane, List.of())).contains(staff("group:hr", "user:jane"));
        assertThat(assistants.open(CALLER, "staff", john, List.of("sales", "hr"))).contains(staff("group:hr", "user:jane"));
        assertThat(assistants.open(CALLER, "staff", john, List.of("sales"))).as("since he left the group").isEmpty();
        assertThat(assistants.open(CALLER, "staff", hr, List.of("jane", "HR"))).as("a user is no group, nor the other way").isEmpty();
        assertThat(assistants.open(CALLER, "staff", unchecked, List.of("hr"))).isEmpty();
        assertThat(assistants.open(CALLER, "staff", visitor, List.of("hr"))).isEmpty();
        assertThat(assistants.open(CALLER, "stuff", jane, List.of("hr"))).as("one that is not there").isEmpty();

        assistants.put(CALLER, "staff", staff(Acl.PUBLIC));
        assertThat(assistants.open(CALLER, "staff", visitor, List.of())).as("at once").contains(staff(Acl.PUBLIC));
        assistants.put(CALLER, DEFAULT, staff("group:hr"));
        assertThat(assistants.open(CALLER, DEFAULT, visitor, List.of())).as("default is set like any other").isEmpty();
    }

    /** T-3, in another application of the tenant and in another tenant. */
    @Test
    void anAssistantIsOfItsApplicationAlone() {
        assistants.put(CALLER, "staff", staff(Acl.PUBLIC));

        for (Owner other : List.of(SAME_TENANT, OTHER_TENANT)) {
            assertThat(assistants.find(other, "staff")).isEmpty();
            assertThat(ids(assistants.list(other, "", 10))).containsExactly(DEFAULT);
            assertThat(assistants.open(other, "staff", endUsers.resolve(other, "jane"), List.of())).isEmpty();
            assertThat(assistants.answeringFrom(other, "hr")).isEmpty();
            assertThat(assistants.remove(other, "staff")).isFalse();
            assertThat(assistants.put(other, "staff", FOR_ALL)).isInstanceOf(Put.Made.class);
            assertThat(assistants.remove(other, "staff")).isTrue();
        }
        assertThat(assistants.find(CALLER, "staff")).get().extracting(Assistant::settings).isEqualTo(staff(Acl.PUBLIC));
    }

    /** So that a slip in an ID makes no assistant that finds nothing. One removed later counts as empty. */
    @Test
    void anAssistantIsSetToKnowledgeBasesThatAreThere() {
        bases.put(OTHER_TENANT, "theirs", "Of another tenant");
        Settings slip = new Settings(List.of("hr", "theirs", "stuff"), null, List.of(Acl.PUBLIC));
        assertThat(assistants.put(CALLER, "staff", slip)).isEqualTo(new Put.NoKnowledgeBase("theirs"));
        assertThat(assistants.find(CALLER, "staff")).isEmpty();
        assistants.put(CALLER, "staff", staff(Acl.PUBLIC));
        assertThat(assistants.put(CALLER, "staff", slip)).isEqualTo(new Put.NoKnowledgeBase("theirs"));
        assertThat(assistants.find(CALLER, "staff")).get().extracting(Assistant::settings).isEqualTo(staff(Acl.PUBLIC));

        bases.remove(CALLER, "hr");

        assertThat(assistants.open(CALLER, "staff", endUsers.anonymous(CALLER), List.of())).contains(staff(Acl.PUBLIC));
        assertThat(assistants.put(CALLER, "staff", staff(Acl.PUBLIC))).isEqualTo(new Put.NoKnowledgeBase("hr"));
        assertThat(assistants.put(SAME_TENANT, "first", FOR_ALL)).as("default is there, though nobody has read it yet")
                .isInstanceOf(Put.Made.class);
    }

    @Test
    void aKnowledgeBaseTellsWhoAnswersFromIt() {
        assistants.put(CALLER, "staff", staff(Acl.PUBLIC));
        assistants.put(CALLER, "HR", new Settings(List.of("hr"), null, List.of(Acl.PUBLIC)));
        assistants.put(CALLER, "shop", FOR_ALL);

        assertThat(assistants.answeringFrom(CALLER, "hr")).containsExactly("HR", "staff");

        assistants.remove(CALLER, "HR");
        assistants.put(CALLER, "staff", FOR_ALL);
        assertThat(assistants.answeringFrom(CALLER, "hr")).isEmpty();
    }

    @Test
    void theListGoesOnBehindAnId() {
        List.of("it", "IT", "a-1", "a.1").forEach(id -> assistants.put(CALLER, id, FOR_ALL));

        assertThat(ids(assistants.list(CALLER, "", 10))).containsExactly("IT", "a-1", "a.1", "default", "it");
        assertThat(ids(assistants.list(CALLER, "a-1", 2))).containsExactly("a.1", "default");
        assertThat(ids(assistants.list(CALLER, "it", 2))).isEmpty();
    }

    /** default counts as one of them, whether or not it has a row yet. */
    @Test
    void anApplicationHasTwentyAtMost() {
        IntStream.range(1, Assistants.MOST).forEach(n -> assertThat(assistants.put(CALLER, "a-" + n, FOR_ALL)).isInstanceOf(Put.Made.class));

        assertThat(assistants.put(CALLER, "one-more", FOR_ALL)).isEqualTo(new Put.OverLimit());
        assertThat(assistants.find(CALLER, "one-more")).isEmpty();
        assertThat(assistants.put(CALLER, "a-1", staff(Acl.PUBLIC))).isInstanceOf(Put.Changed.class);
        assertThat(assistants.put(CALLER, DEFAULT, FOR_ALL)).isInstanceOf(Put.Changed.class);
        assertThat(assistants.list(CALLER, "", 100)).hasSize(Assistants.MOST);
        assertThat(assistants.put(CALLER, "one-more", FOR_ALL)).isEqualTo(new Put.OverLimit());
        assertThat(assistants.put(SAME_TENANT, "one-more", FOR_ALL)).isInstanceOf(Put.Made.class);
        assistants.remove(CALLER, "a-1");
        assertThat(assistants.put(CALLER, "one-more", FOR_ALL)).isInstanceOf(Put.Made.class);
    }

    @Test
    void aRemovedAssistantIsGoneAtOnce() {
        assistants.put(CALLER, "staff", FOR_ALL);

        assertThat(assistants.remove(CALLER, "staff")).isTrue();

        assertThat(assistants.find(CALLER, "staff")).isEmpty();
        assertThat(assistants.open(CALLER, "staff", endUsers.anonymous(CALLER), List.of())).isEmpty();
        assertThat(assistants.remove(CALLER, "staff")).isFalse();
        assertThatThrownBy(() -> assistants.remove(CALLER, DEFAULT)).isInstanceOf(IllegalArgumentException.class);
    }

    /** The module refuses what the web layer should have, so that no other caller of it can make such a one. */
    @Test
    void whatNoRequestMayAskForIsRefused() {
        for (String id : List.of("a/b", ".", "..", "")) {
            assertThatThrownBy(() -> assistants.put(CALLER, id, FOR_ALL)).isInstanceOf(IllegalArgumentException.class);
        }
        for (List<String> acl : List.of(List.<String>of(), List.of("staff"))) {
            assertThatThrownBy(() -> assistants.put(CALLER, "staff", new Settings(List.of("hr"), null, acl)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void twoRequestsAtOnceMakeOneAssistant() throws Exception {
        for (String id : List.of("a", "b", "c", "d", "e")) {
            assertThat(atOnce(() -> assistants.put(CALLER, id, FOR_ALL), () -> assistants.put(CALLER, id, FOR_ALL)))
                    .extracting(Object::getClass).containsExactlyInAnyOrder(Put.Made.class, Put.Changed.class);
            TestDatabase.asAdmin(DATABASE, "DELETE FROM engine.conversation_assistants WHERE external_id = 'default'");
            assertThat(atOnce(() -> assistants.find(CALLER, DEFAULT).orElseThrow(), () -> assistants.find(CALLER, DEFAULT).orElseThrow())
                    .stream().distinct()).hasSize(1);
        }
        assertThat(assistants.list(CALLER, "", 10)).hasSize(6);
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
