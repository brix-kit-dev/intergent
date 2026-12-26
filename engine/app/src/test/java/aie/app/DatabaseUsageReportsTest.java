package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.TestDatabase;
import aie.core.metering.api.UsageReports;
import aie.core.metering.internal.DatabaseUsageReports;
import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * M3-6-4: usage reports on the real scripts, as engine_app through a pool. A report is the exact sum of one application's
 * uses in its window, by model and in all, and a window left open is this month of the time zone the reports were given.
 * That a tenant reads only its own uses, TenantIsolationTest shows for every tenant table.
 */
@Testcontainers
class DatabaseUsageReportsTest {

    private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgPool pool;

    @BeforeAll
    static void createRolesMigrateAndOpenAPool() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        pool = PgRuntime.pool(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD, 2);
    }

    @AfterAll
    static void closeThePool() {
        pool.close();
    }

    @BeforeEach
    void startEmpty() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.metering_usage, engine.metering_usage_hours, engine.metering_open_calls");
    }

    /** Reports of this time zone, at this moment. */
    private static UsageReports reports(ZoneId zone, String now) {
        return new DatabaseUsageReports(pool, zone, Clock.fixed(Instant.parse(now), ZoneOffset.UTC));
    }

    private static int uses;

    /** Adds a use of the tenant's application at this time, as the superuser, so its time is the test's. */
    private static void used(String tenant, String application, String model, String time, long in, long out, String cost)
            throws SQLException {
        used(tenant, application, model, time, in, out, cost, "platform");
    }

    /** The same, paid for by this payer: platform, or tenant for a call with an application's own key. */
    private static void used(String tenant, String application, String model, String time, long in, long out, String cost,
            String paidBy) throws SQLException {
        TestDatabase.asAdmin(DATABASE, use(tenant, application, model, time, in, out, cost, paidBy));
    }

    private static String use(String tenant, String application, String model, String time, long in, long out, String cost,
            String paidBy) {
        return """
                INSERT INTO engine.metering_usage (use_id, tenant_id, application_id, message_id, task, model, input_tokens,
                    output_tokens, cost_usd, created_at, paid_by)
                VALUES ('use_%d', '%s', '%s', 'msg_a', 'customer_chat', '%s', %d, %d, %s, '%s', '%s')
                """.formatted(++uses, tenant, application, model, in, out, cost, time, paidBy);
    }

    /** Adds a call that began at this time and whose end was never recorded, with the estimate of its input (point 120). */
    private static void began(String tenant, String application, String model, String time, long in, String cost, String paidBy)
            throws SQLException {
        TestDatabase.asAdmin(DATABASE, use(tenant, application, model, time, in, 0, cost, paidBy)
                .replace("metering_usage", "metering_open_calls").replace("created_at", "opened_at"));
    }

    private static String line(UsageReports.Report report) {
        StringBuilder line = new StringBuilder(report.from() + " " + report.to() + " " + report.inputTokens() + " "
                + report.outputTokens() + " " + report.cost().toPlainString());
        report.byModel().forEach(use -> line.append(" | ").append(use.model()).append(' ').append(use.inputTokens()).append(' ')
                .append(use.outputTokens()).append(' ').append(use.cost().toPlainString()));
        report.byPayer().forEach(use -> line.append(" | by ").append(use.paidBy()).append(' ').append(use.inputTokens()).append(' ')
                .append(use.outputTokens()).append(' ').append(use.cost().toPlainString()));
        return line.toString();
    }

    /**
     * A report sums the application's uses of its window by model, in the order of the models' IDs, and in all, every
     * token and every place of every cost. The window holds its first moment and leaves out its last. Another application
     * of the same tenant, and another tenant, are not in it. A use that the tenant paid for with the application's own key
     * is in it as well, and each who paid has a sum of its own, the platform first (point 53-6-2).
     */
    @Test
    void aReportIsTheExactSumOfTheApplicationsUsesInItsWindow() throws SQLException {
        used("ten_a", "app_a", "dear", "2026-11-10T00:00:00Z", 1234, 567, "0.012207");
        used("ten_a", "app_a", "cheap", "2026-11-10T00:00:00Z", 2, 5, "0.000000375", "tenant");
        used("ten_a", "app_a", "dear", "2026-11-11T00:00:00Z", 1, 1, "0.000018");
        used("ten_a", "app_a", "cheap", "2026-11-12T00:00:00Z", 3, 7, "0.000000001");
        used("ten_a", "app_a", "dear", "2026-11-09T23:59:59.999999Z", 100, 100, "1");
        used("ten_a", "app_a", "dear", "2026-11-13T00:00:00Z", 100, 100, "1");
        used("ten_a", "app_b", "dear", "2026-11-10T00:00:00Z", 100, 100, "1");
        used("ten_b", "app_a", "dear", "2026-11-10T00:00:00Z", 100, 100, "1");

        UsageReports.Report report = reports(TOKYO, "2026-11-20T00:00:00Z").report("ten_a", "app_a",
                Instant.parse("2026-11-10T00:00:00Z"), Instant.parse("2026-11-13T00:00:00Z"));

        assertThat(line(report)).isEqualTo("2026-11-10T00:00:00Z 2026-11-13T00:00:00Z 1240 580 0.012225376"
                + " | cheap 5 12 0.000000376 | dear 1235 568 0.012225"
                + " | by PLATFORM 1238 575 0.012225001 | by TENANT 2 5 0.000000375");
    }

    /**
     * Point 120: a call whose end was never recorded is in the windows in which it began, with its estimate, by its model and
     * by who pays for it, whether a window is the part of an hour, whole hours or more. Another application's is not.
     */
    @Test
    void aReportHoldsTheCallsWhoseEndWasNeverRecorded() throws SQLException {
        used("ten_a", "app_a", "dear", "2026-11-10T00:10:00Z", 1234, 567, "0.012207");
        began("ten_a", "app_a", "dear", "2026-11-10T00:20:00Z", 100, "0.0003", "platform");
        began("ten_a", "app_a", "cheap", "2026-11-10T01:00:00Z", 7, "0.0000007", "tenant");
        began("ten_a", "app_b", "dear", "2026-11-10T00:20:00Z", 1000, "1", "platform");
        began("ten_b", "app_a", "dear", "2026-11-10T00:20:00Z", 1000, "1", "platform");
        UsageReports reports = reports(TOKYO, "2026-11-20T00:00:00Z");
        Instant midnight = Instant.parse("2026-11-10T00:00:00Z");

        assertThat(line(reports.report("ten_a", "app_a", Instant.parse("2026-11-10T00:20:00Z"), Instant.parse("2026-11-10T00:30:00Z"))))
                .endsWith(" 100 0 0.0003 | dear 100 0 0.0003 | by PLATFORM 100 0 0.0003");
        assertThat(line(reports.report("ten_a", "app_a", midnight, Instant.parse("2026-11-10T01:00:00Z"))))
                .endsWith(" 1334 567 0.012507 | dear 1334 567 0.012507 | by PLATFORM 1334 567 0.012507");
        assertThat(line(reports.report("ten_a", "app_a", null, null)))
                .endsWith(" 1341 567 0.0125077 | cheap 7 0 0.0000007 | dear 1334 567 0.012507"
                        + " | by PLATFORM 1334 567 0.012507 | by TENANT 7 0 0.0000007");
    }

    /**
     * M3-6 decision 6 and decision 2: a window left open is this month in the time zone: in Tokyo from 2026-10-31T15:00Z
     * on and before 2026-11-30T15:00Z, which UTC would end and start 9 hours later. Either end may be given alone.
     */
    @Test
    void aWindowLeftOpenIsThisMonthInTheTimeZone() throws SQLException {
        used("ten_a", "app_a", "m", "2026-10-31T14:59:59.999999Z", 1, 0, "1");
        used("ten_a", "app_a", "m", "2026-10-31T15:00:00Z", 2, 0, "2");
        used("ten_a", "app_a", "m", "2026-11-30T14:59:59.999999Z", 4, 0, "4");
        used("ten_a", "app_a", "m", "2026-11-30T15:00:00Z", 8, 0, "8");
        UsageReports tokyo = reports(TOKYO, "2026-11-30T14:59:59Z");

        assertThat(line(tokyo.report("ten_a", "app_a", null, null)))
                .isEqualTo("2026-10-31T15:00:00Z 2026-11-30T15:00:00Z 6 0 6 | m 6 0 6 | by PLATFORM 6 0 6");
        assertThat(line(reports(ZoneOffset.UTC, "2026-11-30T14:59:59Z").report("ten_a", "app_a", null, null)))
                .isEqualTo("2026-11-01T00:00:00Z 2026-12-01T00:00:00Z 12 0 12 | m 12 0 12 | by PLATFORM 12 0 12");
        assertThat(line(reports(TOKYO, "2026-11-30T15:00:00Z").report("ten_a", "app_a", null, null)))
                .isEqualTo("2026-11-30T15:00:00Z 2026-12-31T15:00:00Z 8 0 8 | m 8 0 8 | by PLATFORM 8 0 8");
        assertThat(line(tokyo.report("ten_a", "app_a", Instant.parse("2026-10-01T00:00:00Z"), null)))
                .isEqualTo("2026-10-01T00:00:00Z 2026-11-30T15:00:00Z 7 0 7 | m 7 0 7 | by PLATFORM 7 0 7");
        assertThat(line(tokyo.report("ten_a", "app_a", null, Instant.parse("2026-11-30T14:59:59.999999Z"))))
                .isEqualTo("2026-10-31T15:00:00Z 2026-11-30T14:59:59.999999Z 2 0 2 | m 2 0 2 | by PLATFORM 2 0 2");
    }

    /**
     * Point 55-2: whole hours are read by their sums, so a report costs no more for the calls that its application made: this
     * month, which starts on the hour in Tokyo, and any window whose ends are on the hour, are read without a use.
     */
    @Test
    void aWindowOfWholeHoursIsReadWithoutItsUses() throws SQLException {
        used("ten_a", "app_a", "m", "2026-11-10T00:10:00Z", 1, 2, "1");
        used("ten_a", "app_a", "m", "2026-11-10T01:20:00Z", 10, 20, "10", "tenant");
        AtomicLong read = new AtomicLong();
        UsageReports reports = new DatabaseUsageReports(UsageHours.countingTheUsesRead(pool, read), TOKYO,
                Clock.fixed(Instant.parse("2026-11-20T00:00:00Z"), ZoneOffset.UTC));

        assertThat(reports.report("ten_a", "app_a", null, null).cost()).isEqualByComparingTo("11");
        assertThat(reports.report("ten_a", "app_a", Instant.parse("2026-11-10T00:00:00Z"), Instant.parse("2026-11-10T01:00:00Z"))
                .cost()).isEqualByComparingTo("1");
        assertThat(read).as("uses read for windows of whole hours").hasValue(0);

        assertThat(reports.report("ten_a", "app_a", Instant.parse("2026-11-10T00:10:00Z"), Instant.parse("2026-11-10T01:00:00Z"))
                .cost()).isEqualByComparingTo("1");
        assertThat(read).as("uses read for the part of an hour").hasPositiveValue();
    }

    /**
     * Point 55-2: a report is the same as when it summed the uses themselves, wherever its window starts and ends: on the hour,
     * within one, both within the same, or right at a use, which is in the window that it starts and not in the one it ends.
     * So are the calls that began at these moments and whose end was never recorded, here of 256 tokens for each of a use
     * (point 120). The tenant's other application has a use at each of these moments too, and no report holds those.
     */
    @Test
    void everyWindowHoldsExactlyItsUses() throws SQLException {
        List<String> moments = List.of("2026-11-10T00:00:00Z", "2026-11-10T00:00:00.000001Z", "2026-11-10T00:20:00Z",
                "2026-11-10T00:59:59.999999Z", "2026-11-10T01:00:00Z", "2026-11-10T01:40:00Z", "2026-11-10T03:00:00Z",
                "2026-11-10T03:30:00Z");
        for (int i = 0; i < moments.size(); i++) {
            used("ten_a", "app_a", "m", moments.get(i), 1L << i, 0, "0.000001");
            used("ten_a", "app_a", "m", moments.get(i), 0, 1L << i, "0.0000001", "tenant");
            began("ten_a", "app_a", "m", moments.get(i), 256L << i, "0.01", "platform");
            used("ten_a", "app_b", "m", moments.get(i), 1000, 1000, "1");
        }
        UsageReports tokyo = reports(TOKYO, "2026-11-20T00:00:00Z");

        for (int from = 0; from < moments.size(); from++) {
            for (int to = from + 1; to < moments.size(); to++) {
                UsageReports.Report report = tokyo.report("ten_a", "app_a", Instant.parse(moments.get(from)),
                        Instant.parse(moments.get(to)));
                long uses = (1L << to) - (1L << from);
                assertThat(line(report)).isEqualTo("%s %s %d %d %s | m %3$d %4$d %5$s | by PLATFORM %3$d 0 %s | by TENANT 0 %4$d %s"
                        .formatted(moments.get(from), moments.get(to), 257 * uses, uses,
                                new BigDecimal("0.0100011").multiply(BigDecimal.valueOf(to - from)).toPlainString(),
                                new BigDecimal("0.010001").multiply(BigDecimal.valueOf(to - from)).toPlainString(),
                                new BigDecimal("0.0000001").multiply(BigDecimal.valueOf(to - from)).toPlainString()));
            }
        }
    }

    /**
     * Point 55-2: uses that were added at the same moment are in more than one row of their hour (point 55-1), and a report
     * holds them all. Here the second use is added while the first one's transaction is still open.
     */
    @Test
    void aReportHoldsEveryRowOfAnHour() throws SQLException {
        try (Connection first = TestDatabase.admin(DATABASE); Statement statement = first.createStatement()) {
            first.setAutoCommit(false);
            statement.execute(use("ten_a", "app_a", "m", "2026-11-10T00:10:00Z", 1, 2, "1", "platform"));
            used("ten_a", "app_a", "m", "2026-11-10T00:20:00Z", 10, 20, "10");
            first.commit();
        }
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.metering_usage_hours")).containsExactly("2");

        assertThat(line(reports(TOKYO, "2026-11-20T00:00:00Z").report("ten_a", "app_a", null, null)))
                .isEqualTo("2026-10-31T15:00:00Z 2026-11-30T15:00:00Z 11 22 11 | m 11 22 11 | by PLATFORM 11 22 11");
    }

    /** A window without uses reports nothing used, at no cost, and no model. */
    @Test
    void aWindowWithoutUsesReportsNothing() {
        UsageReports.Report report = reports(TOKYO, "2026-11-20T00:00:00Z").report("ten_a", "app_a", null, null);

        assertThat(report.inputTokens()).isZero();
        assertThat(report.outputTokens()).isZero();
        assertThat(report.cost()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(report.byModel()).isEmpty();
        assertThat(report.byPayer()).isEmpty();
    }

    /** A window ends after it starts, however its ends were given, and a report is of a tenant's application. */
    @Test
    void aWindowEndsAfterItStartsAndAReportIsOfAnApplication() {
        UsageReports tokyo = reports(TOKYO, "2026-11-20T00:00:00Z");
        String rule = "from must come before to; without from the window starts with this month, and without to it ends with this"
                + " month";

        assertThatThrownBy(() -> tokyo.report("ten_a", "app_a", Instant.parse("2026-11-10T00:00:00Z"), Instant.parse("2026-11-10T00:00:00Z")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage(rule);
        assertThatThrownBy(() -> tokyo.report("ten_a", "app_a", Instant.parse("2026-11-30T15:00:00Z"), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage(rule);
        assertThatThrownBy(() -> tokyo.report("ten_a", "app_a", null, Instant.parse("2026-10-31T15:00:00Z")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage(rule);
        assertThatThrownBy(() -> tokyo.report(null, "app_a", null, null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A report is of a tenant's application");
        assertThatThrownBy(() -> tokyo.report("ten_a", null, null, null)).isInstanceOf(IllegalArgumentException.class);
    }
}
