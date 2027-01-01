package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.TestDatabase;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.Provisioning;
import aie.core.tenancy.internal.DatabaseEveryTenant;
import aie.core.tenancy.internal.DatabaseProvisioning;
import aie.core.tenancy.internal.DatabaseSessionGroups;
import aie.ports.DatabaseException;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The groups of sessions on the real scripts, as engine_app (point 160, ADR-0007 rule 3). */
@Testcontainers
class SessionGroupsTest {

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase database;
    private static DatabaseSessionGroups sessionGroups;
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
        sessionGroups = new DatabaseSessionGroups(database);
        provisioning = new DatabaseProvisioning(database);
    }

    @BeforeEach
    void emptyTheTables() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.tenancy_tenants CASCADE");
    }

    /** A caller of a new tenant's application; the key ID plays no part here. */
    private static Owner newApplication() {
        String tenant = provisioning.createTenant("jp1", null);
        return new Owner("key_unused", tenant, provisioning.createApplication(tenant, "test", "internal"));
    }

    private static Instant in(Duration time) {
        return Instant.now().plus(time);
    }

    private static List<String> sessions() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT session_id FROM engine.tenancy_session_groups ORDER BY 1");
    }

    /** Groups come back as the host wrote them, whatever signs they hold, and only to the application whose session it is. */
    @Test
    void aSessionHasTheGroupsItWasGiven() {
        Owner caller = newApplication();
        Owner sameTenant = new Owner("key_unused", caller.tenantId(), provisioning.createApplication(caller.tenantId(), "test", "internal"));
        List<String> groups = List.of("staff", "Staff", "客服 2 组", "a,b", "{a}", "\"", "\\", "NULL", " ", "😀");

        sessionGroups.keep(caller, "ses_A", groups, in(Duration.ofHours(1)));
        sessionGroups.keep(caller, "ses_B", List.of("other"), in(Duration.ofHours(1)));

        assertThat(sessionGroups.of(caller, "ses_A")).isEqualTo(groups);
        assertThat(sessionGroups.of(caller, "ses_C")).as("one without groups").isEmpty();
        assertThat(sessionGroups.of(sameTenant, "ses_A")).as("another application's").isEmpty();
        assertThat(sessionGroups.of(newApplication(), "ses_A")).as("another tenant's").isEmpty();
    }

    @Test
    void aSessionHasAtMost200GroupsAndTheyNeverChange() {
        Owner caller = newApplication();
        List<String> most = IntStream.range(0, 200).mapToObj(number -> "😀".repeat(250) + (10_000 + number)).toList();
        List<String> tooMany = IntStream.range(0, 201).mapToObj(Integer::toString).toList();

        sessionGroups.keep(caller, "ses_A", most, in(Duration.ofHours(1)));

        assertThat(sessionGroups.of(caller, "ses_A")).isEqualTo(most);
        for (List<String> wrong : List.of(tooMany, List.<String>of(), List.of("staff", ""), Arrays.asList("staff", null))) {
            assertThatThrownBy(() -> sessionGroups.keep(caller, "ses_B", wrong, in(Duration.ofHours(1)))).isInstanceOf(DatabaseException.class);
        }
        assertThatThrownBy(() -> sessionGroups.keep(caller, "ses_A", List.of("admin"), in(Duration.ofHours(1))))
                .isInstanceOf(DatabaseException.class);
        assertThat(sessionGroups.of(caller, "ses_A")).isEqualTo(most);
    }

    /** In every tenant, and however many there are. */
    @Test
    void theGroupsOfEndedSessionsGo() throws SQLException {
        Owner caller = newApplication();
        Owner other = newApplication();
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_session_groups (session_id, tenant_id, application_id, groups, expires_at)
                SELECT 'ses_' || n, '%s', '%s', '{staff}', now() - n * interval '1 second' FROM generate_series(1, 2001) n
                """.formatted(caller.tenantId(), caller.applicationId()));
        sessionGroups.keep(other, "ses_gone", List.of("staff"), Instant.now().minusSeconds(1));
        sessionGroups.keep(caller, "ses_A", List.of("staff"), in(Duration.ofMinutes(1)));
        sessionGroups.keep(other, "ses_B", List.of("staff"), in(Duration.ofMinutes(1)));

        assertThat(new DatabaseEveryTenant(database).sum("groups of ended sessions", sessionGroups::removeEnded)).isEqualTo(2_002);

        assertThat(sessions()).containsExactly("ses_A", "ses_B");
    }
}
