package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.TestDatabase;
import aie.core.metering.api.Budgets;
import aie.core.metering.internal.DatabaseBudgets;
import aie.ports.DatabaseBusyException;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import java.io.IOException;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.SortedMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * M3-6-2: budgets on the real scripts, as engine_app through a pool. A tenant's limit is its own or the cell's default,
 * and what it spent is the exact sum of its uses of this month, a month of the time zone the budgets were given. That
 * each tenant reads and changes only its own limit, and deletes none, TenantIsolationTest shows for every tenant table.
 */
@Testcontainers
class DatabaseBudgetsTest {

    private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");
    private static final BigDecimal DEFAULT = new BigDecimal("50");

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
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.metering_usage, engine.metering_usage_hours, engine.metering_open_calls,"
                + " engine.metering_budgets, engine.metering_own_key_budgets");
    }

    /** Budgets of this time zone, at this moment. */
    private static Budgets budgets(ZoneId zone, String now) {
        return new DatabaseBudgets(pool, zone, DEFAULT, Clock.fixed(Instant.parse(now), ZoneOffset.UTC));
    }

    /** Adds a use of the tenant at this time, as the superuser, so its time is the test's. */
    private static void usedAt(String tenant, String time, String cost) throws SQLException {
        usedAt(tenant, time, cost, "platform");
    }

    /** The same, paid for by this payer: platform, or tenant for a call with an application's own key. */
    private static void usedAt(String tenant, String time, String cost, String paidBy) throws SQLException {
        usedAt(tenant, "app_a", time, cost, paidBy);
    }

    private static void usedAt(String tenant, String application, String time, String cost, String paidBy) throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.metering_usage (use_id, tenant_id, application_id, message_id, task, model, input_tokens,
                    output_tokens, cost_usd, created_at, paid_by)
                VALUES ('use_%s_%s_%s_%s', '%s', '%s', 'msg_a', 'customer_chat', 'fake', 1, 1, %s, '%s', '%s')
                """.formatted(tenant, application, paidBy, time.replaceAll("[^0-9]", ""), tenant, application, cost, time, paidBy));
    }

    /** Says that the uses and the open calls so far were to take documents in (ADR-0007). */
    private static void wereForDocuments() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.metering_usage SET ingestion = true; UPDATE engine.metering_open_calls SET ingestion = true");
    }

    /** Adds a call of the tenant's application that began at this time and whose end was never recorded (point 120). */
    private static void beganAt(String tenant, String application, String time, String cost, String paidBy) throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.metering_open_calls (use_id, tenant_id, application_id, message_id, task, model, input_tokens,
                    output_tokens, cost_usd, opened_at, paid_by)
                VALUES ('use_%s', '%s', '%s', 'msg_a', 'customer_chat', 'fake', 1, 0, %s, '%s', '%s')
                """.formatted(time.replaceAll("[^0-9]", ""), tenant, application, cost, time, paidBy));
    }

    /** M3-6 decision 4: a tenant without a limit of its own has the cell's default, and a tenant without uses spent 0. */
    @Test
    void aTenantWithoutALimitOfItsOwnHasTheDefault() {
        Budgets.Standing standing = budgets(TOKYO, "2026-11-20T00:00:00Z").standing("ten_a");

        assertThat(standing.month()).isEqualTo(YearMonth.of(2026, 11));
        assertThat(standing.limit()).isEqualTo(DEFAULT);
        assertThat(standing.own()).isFalse();
        assertThat(standing.spent()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(standing.allowsACall()).isTrue();
    }

    /**
     * Point 120: a call whose end was never recorded counts with its estimate, in the month in which it began: against its
     * tenant's budget when the platform pays for it, and against its application's own limit when that does.
     */
    @Test
    void aCallWhoseEndWasNeverRecordedCountsWithItsEstimate() throws SQLException {
        usedAt("ten_a", "2026-11-15T00:00:00Z", "0.012207");
        beganAt("ten_a", "app_a", "2026-10-31T14:59:59.999999Z", "1", "platform");
        beganAt("ten_a", "app_a", "2026-10-31T15:00:00Z", "0.000002", "platform");
        beganAt("ten_a", "app_a", "2026-11-30T14:59:59.999999Z", "0.0004", "platform");
        beganAt("ten_a", "app_a", "2026-11-30T15:00:00Z", "10", "platform");
        beganAt("ten_a", "app_b", "2026-11-20T00:00:00Z", "0.3", "tenant");
        beganAt("ten_b", "app_a", "2026-11-15T00:00:00Z", "7", "platform");
        Budgets november = budgets(TOKYO, "2026-11-20T00:00:00Z");

        assertThat(november.standing("ten_a").spent().toPlainString()).isEqualTo("0.012609");
        assertThat(november.ownKeys("ten_a", "app_a").spent()).isEqualByComparingTo("0");
        assertThat(november.ownKeys("ten_a", "app_b").spent()).isEqualByComparingTo("0.3");
        assertThat(november.ownKeysByApplication("ten_a")).containsOnlyKeys("app_b");
    }

    /**
     * M3-6 decision 2: what a tenant spent is the exact sum of its uses from the first of this month at midnight in the time
     * zone on, and before the first of the next. In Tokyo, 2026-10-31T15:00Z is the first moment of November and
     * 2026-11-30T15:00Z the first of December, so the month changes then too; in UTC it changes 9 hours later. Another
     * tenant's uses are not its own. Nor does a use count that the tenant paid for with an application's own key, which has
     * a limit of its own (point 53-6-1).
     */
    @Test
    void whatATenantSpentIsTheExactSumOfItsUsesOfThisMonthInTheTimeZone() throws SQLException {
        usedAt("ten_a", "2026-10-31T14:59:59.999999Z", "1");
        usedAt("ten_a", "2026-10-31T15:00:00Z", "0.000002", "tenant");
        usedAt("ten_a", "2026-11-15T00:00:00Z", "0.012207");
        usedAt("ten_a", "2026-11-30T14:59:59.999999Z", "0.000000375");
        usedAt("ten_a", "2026-11-30T15:00:00Z", "10");
        usedAt("ten_b", "2026-11-15T00:00:00Z", "7");

        Budgets.Standing november = budgets(TOKYO, "2026-11-30T14:59:59.999999Z").standing("ten_a");
        Budgets.Standing december = budgets(TOKYO, "2026-11-30T15:00:00Z").standing("ten_a");
        Budgets.Standing utc = budgets(ZoneOffset.UTC, "2026-11-30T15:00:00Z").standing("ten_a");

        assertThat(november.month()).isEqualTo(YearMonth.of(2026, 11));
        assertThat(november.spent().toPlainString()).isEqualTo("0.012207375");
        assertThat(december.month()).isEqualTo(YearMonth.of(2026, 12));
        assertThat(december.spent()).isEqualByComparingTo("10");
        assertThat(utc.month()).isEqualTo(YearMonth.of(2026, 11));
        assertThat(utc.spent().toPlainString()).isEqualTo("10.012207375");
        assertThat(budgets(TOKYO, "2026-11-20T00:00:00Z").standing("ten_b").spent()).isEqualByComparingTo("7");
    }

    /**
     * Point 55-1: a month is read by its hours, so a question costs no more for the calls its tenant made before it. No use is
     * read here, where every use of the month was: not for the tenant's budget nor for an application's own limit, whether a
     * question asks or an answer under way, nor for the applications that admin budget lists.
     */
    @Test
    void aMonthThatStartsOnTheHourIsReadWithoutItsUses() throws SQLException {
        usedAt("ten_a", "app_a", "2026-10-31T15:00:00Z", "1", "platform");
        usedAt("ten_a", "app_a", "2026-11-15T03:20:00Z", "2", "tenant");
        usedAt("ten_a", "app_a", "2026-11-15T03:40:00Z", "4", "tenant");
        usedAt("ten_a", "app_b", "2026-11-30T14:59:59.999999Z", "8", "platform");
        AtomicLong read = new AtomicLong();
        Budgets budgets = new DatabaseBudgets(UsageHours.countingTheUsesRead(pool, read), TOKYO, DEFAULT,
                Clock.fixed(Instant.parse("2026-11-20T00:00:00Z"), ZoneOffset.UTC));

        assertThat(budgets.standing("ten_a").spent()).isEqualByComparingTo("9");
        assertThat(budgets.standing("ten_a", DatabasePort.UNDER_WAY).spent()).isEqualByComparingTo("9");
        assertThat(budgets.ownKeys("ten_a", "app_a").spent()).isEqualByComparingTo("6");
        assertThat(budgets.ownKeys("ten_a", "app_a", DatabasePort.UNDER_WAY).spent()).isEqualByComparingTo("6");
        assertThat(budgets.ownKeysByApplication("ten_a").get("app_a").spent()).isEqualByComparingTo("6");

        assertThat(read).as("uses read").hasValue(0);
    }

    /**
     * Point 55-1: in a time zone half an hour off, a month starts within an hour, in Kolkata at 18:30 UTC, and yet it holds
     * exactly its uses. Those of the half hour before it and of the one after it are in the same two hours, and in no sum of
     * the month. The amounts are powers of two and of ten, so that every use missing or taken in too often shows; two hours
     * have the same uses, and both count.
     */
    @Test
    void aMonthThatStartsWithinAnHourHoldsExactlyItsUses() throws SQLException {
        ZoneId kolkata = ZoneId.of("Asia/Kolkata");
        for (String paidBy : List.of("platform", "tenant")) {
            usedAt("ten_a", "2026-10-31T18:00:00Z", "100", paidBy);
            usedAt("ten_a", "2026-10-31T18:29:59.999999Z", "1000", paidBy);
            usedAt("ten_a", "2026-10-31T18:30:00Z", "1", paidBy);
            usedAt("ten_a", "2026-10-31T18:59:59.999999Z", "2", paidBy);
            usedAt("ten_a", "2026-10-31T19:00:00Z", "4", paidBy);
            usedAt("ten_a", "2026-11-10T05:00:00Z", "64", paidBy);
            usedAt("ten_a", "2026-11-20T05:00:00Z", "64", paidBy);
            usedAt("ten_a", "2026-11-30T17:59:59.999999Z", "8", paidBy);
            usedAt("ten_a", "2026-11-30T18:00:00Z", "16", paidBy);
            usedAt("ten_a", "2026-11-30T18:29:59.999999Z", "32", paidBy);
            usedAt("ten_a", "2026-11-30T18:30:00Z", "10000", paidBy);
            usedAt("ten_a", "2026-11-30T19:00:00Z", "100000", paidBy);
        }
        Budgets november = budgets(kolkata, "2026-11-30T18:29:59.999999Z");
        Budgets december = budgets(kolkata, "2026-11-30T18:30:00Z");

        assertThat(november.standing("ten_a").spent()).isEqualByComparingTo("191");
        assertThat(november.ownKeys("ten_a", "app_a").spent()).isEqualByComparingTo("191");
        assertThat(november.ownKeysByApplication("ten_a").get("app_a").spent()).isEqualByComparingTo("191");
        assertThat(december.standing("ten_a").spent()).isEqualByComparingTo("110000");
        assertThat(december.ownKeys("ten_a", "app_a").spent()).isEqualByComparingTo("110000");
        assertThat(december.ownKeysByApplication("ten_a").get("app_a").spent()).isEqualByComparingTo("110000");
    }

    /**
     * Decision 6 of M3: a tenant's own limit holds for it in place of the default, exactly as it was set, and setting it
     * again changes it. Every other tenant keeps the default. A limit of 0 allows no call.
     */
    @Test
    void aTenantsOwnLimitHoldsInPlaceOfTheDefaultAndChanges() throws SQLException {
        Budgets budgets = budgets(TOKYO, "2026-11-20T00:00:00Z");
        usedAt("ten_a", "2026-11-15T00:00:00Z", "12.5");

        budgets.set("ten_a", new BigDecimal("12.50"));
        Budgets.Standing spent = budgets.standing("ten_a");
        budgets.set("ten_a", new BigDecimal("30.000001"));
        Budgets.Standing raised = budgets.standing("ten_a");
        budgets.set("ten_c", BigDecimal.ZERO);

        assertThat(spent.limit().toPlainString()).isEqualTo("12.50");
        assertThat(spent.own()).isTrue();
        assertThat(spent.allowsACall()).isFalse();
        assertThat(raised.limit().toPlainString()).isEqualTo("30.000001");
        assertThat(raised.allowsACall()).isTrue();
        assertThat(budgets.standing("ten_b").limit()).isEqualTo(DEFAULT);
        assertThat(budgets.standing("ten_b").own()).isFalse();
        assertThat(budgets.standing("ten_c").allowsACall()).isFalse();
        assertThat(TestDatabase.firstColumn(DATABASE,
                "SELECT tenant_id || ' ' || monthly_limit_usd FROM engine.metering_budgets ORDER BY tenant_id"))
                .containsExactly("ten_a 30.000001", "ten_c 0");
    }

    /**
     * Point 53-6-1: what an application spent with its own keys is the exact sum of those uses of its own this month, and
     * counts against its own limit, or else the cell's default. The platform's calls, another application's and another
     * tenant's do not count, nor do its uses count against its tenant's budget.
     */
    @Test
    void anApplicationsCallsWithItsOwnKeysCountAgainstItsOwnLimit() throws SQLException {
        Budgets budgets = budgets(TOKYO, "2026-11-30T14:59:59.999999Z");
        usedAt("ten_a", "app_a", "2026-10-31T14:59:59.999999Z", "1", "tenant");
        usedAt("ten_a", "app_a", "2026-10-31T15:00:00Z", "0.000002", "tenant");
        usedAt("ten_a", "app_a", "2026-11-30T14:59:59.999999Z", "0.5", "tenant");
        usedAt("ten_a", "app_a", "2026-11-15T00:00:00Z", "20", "platform");
        usedAt("ten_a", "app_b", "2026-11-15T00:00:00Z", "30", "tenant");
        usedAt("ten_b", "app_a", "2026-11-15T00:00:00Z", "40", "tenant");

        Budgets.Standing byDefault = budgets.ownKeys("ten_a", "app_a");
        budgets.setOwnKeys("ten_a", "app_a", new BigDecimal("0.500003"));
        Budgets.Standing below = budgets.ownKeys("ten_a", "app_a");
        budgets.setOwnKeys("ten_a", "app_a", new BigDecimal("0.500002"));
        Budgets.Standing reached = budgets.ownKeys("ten_a", "app_a");

        assertThat(byDefault).isEqualTo(new Budgets.Standing(YearMonth.of(2026, 11), DEFAULT, false, new BigDecimal("0.500002")));
        assertThat(below.own()).isTrue();
        assertThat(below.allowsACall()).isTrue();
        assertThat(reached.limit().toPlainString()).isEqualTo("0.500002");
        assertThat(reached.allowsACall()).isFalse();
        assertThat(budgets.standing("ten_a").spent()).isEqualByComparingTo("20");
        assertThat(budgets.standing("ten_a").own()).isFalse();
        assertThat(budgets.ownKeys("ten_b", "app_a").limit()).isEqualTo(DEFAULT);
        assertThat(budgets.ownKeys("ten_c", "app_a").spent()).isEqualByComparingTo("0");
    }

    /**
     * Point 53-6-1: an answer under way reads the limits as a question that comes does, the tenant's and an application's
     * own, but waits for the database where a question is turned away: here while both connections of the pool are taken
     * for 6 seconds, longer than a question waits twice, so that both reads of the answer, under way at once, wait for them.
     */
    @Test
    void anAnswerUnderWayWaitsForTheDatabaseWhereAQuestionIsTurnedAway() throws Exception {
        Budgets budgets = budgets(TOKYO, "2026-11-15T00:00:00Z");
        usedAt("ten_a", "app_a", "2026-11-14T00:00:00Z", "0.5", "tenant");
        usedAt("ten_a", "app_a", "2026-11-14T00:00:00Z", "2", "platform");
        budgets.setOwnKeys("ten_a", "app_a", new BigDecimal("3"));
        Budgets.Standing tenants = budgets.standing("ten_a");
        Budgets.Standing applications = budgets.ownKeys("ten_a", "app_a");
        assertThat(applications).isEqualTo(new Budgets.Standing(YearMonth.of(2026, 11), new BigDecimal("3"), true, new BigDecimal("0.5")));

        CountDownLatch taken = new CountDownLatch(2);
        ExecutorService threads = Executors.newFixedThreadPool(3);
        try {
            List<Future<Object>> holding = List.of(threads.submit(() -> holdAConnection(taken)), threads.submit(() -> holdAConnection(taken)));
            assertThat(taken.await(10, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> budgets.standing("ten_a")).isInstanceOf(DatabaseBusyException.class);
            Future<Budgets.Standing> applicationsUnderWay = threads.submit(() -> budgets.ownKeys("ten_a", "app_a", DatabasePort.UNDER_WAY));
            assertThat(budgets.standing("ten_a", DatabasePort.UNDER_WAY)).isEqualTo(tenants);
            assertThat(applicationsUnderWay.get(30, TimeUnit.SECONDS)).isEqualTo(applications);
            for (Future<Object> held : holding) {
                held.get(10, TimeUnit.SECONDS);
            }
        } finally {
            threads.shutdownNow();
        }
    }

    /** Takes one of the pool's connections for 6 seconds, once the latch is told. */
    private static Object holdAConnection(CountDownLatch taken) {
        return pool.inTenantTx("ten_z", tx -> {
            taken.countDown();
            try {
                Thread.sleep(Duration.ofSeconds(6));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "held";
        });
    }

    /**
     * Point 53-6-1: the applications of a tenant that have a limit for their own keys, or used them this month, each with
     * where it stands: one with a limit and no use, one with uses and the default, and one with both. Another tenant's are
     * not among them, nor is one that only the platform pays for, or whose uses are of another month.
     */
    @Test
    void theApplicationsWithALimitOrUsesOfTheirOwnKeysAreListed() throws SQLException {
        Budgets budgets = budgets(TOKYO, "2026-11-20T00:00:00Z");
        usedAt("ten_a", "app_used", "2026-11-15T00:00:00Z", "2.5", "tenant");
        usedAt("ten_a", "app_used", "2026-11-16T00:00:00Z", "0.25", "tenant");
        usedAt("ten_a", "app_both", "2026-11-15T00:00:00Z", "3", "tenant");
        usedAt("ten_a", "app_platform", "2026-11-15T00:00:00Z", "4", "platform");
        usedAt("ten_a", "app_before", "2026-10-15T00:00:00Z", "5", "tenant");
        usedAt("ten_b", "app_other", "2026-11-15T00:00:00Z", "6", "tenant");
        budgets.setOwnKeys("ten_a", "app_both", new BigDecimal("3"));
        budgets.setOwnKeys("ten_a", "app_limit", BigDecimal.ZERO);
        budgets.setOwnKeys("ten_b", "app_used", BigDecimal.TEN);

        SortedMap<String, Budgets.Standing> standings = budgets.ownKeysByApplication("ten_a");

        assertThat(standings).containsOnlyKeys("app_both", "app_limit", "app_used");
        standings.forEach((application, standing) -> assertThat(standing).as(application)
                .isEqualTo(budgets.ownKeys("ten_a", application)));
        assertThat(standings.get("app_used").spent().toPlainString()).isEqualTo("2.75");
        assertThat(budgets.ownKeysByApplication("ten_c")).isEmpty();
    }

    /** A limit, the tenant's own or the default, is 0 dollars or more, and a budget belongs to a tenant. */
    @Test
    void aLimitIsZeroDollarsOrMoreAndABudgetBelongsToATenant() {
        Budgets budgets = budgets(TOKYO, "2026-11-20T00:00:00Z");

        assertThatThrownBy(() -> budgets.set("ten_a", new BigDecimal("-0.01"))).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A tenant's monthly budget is 0 dollars or more, not -0.01");
        assertThatThrownBy(() -> budgets.set("ten_a", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> budgets.set(null, BigDecimal.ONE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> budgets.standing(null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A budget belongs to a tenant");
        assertThatThrownBy(() -> budgets.setOwnKeys("ten_a", "app_a", new BigDecimal("-0.01")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("An application's monthly limit for its own keys is 0 dollars or more, not -0.01");
        assertThatThrownBy(() -> budgets.setOwnKeys("ten_a", null, BigDecimal.ONE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> budgets.ownKeys("ten_a", null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A limit for own keys belongs to an application of a tenant");
        assertThatThrownBy(() -> budgets.ownKeysByApplication(null)).isInstanceOf(IllegalArgumentException.class);
        Clock clock = Clock.systemUTC();
        assertThatThrownBy(() -> new DatabaseBudgets(pool, TOKYO, new BigDecimal("-1"), clock)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The cell's default monthly budget is 0 dollars or more, not -1");
        assertThatThrownBy(() -> new DatabaseBudgets(pool, TOKYO, null, clock)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DatabaseBudgets(pool, null, DEFAULT, clock)).isInstanceOf(NullPointerException.class);
        assertThat(new DatabaseBudgets(pool, TOKYO, BigDecimal.ZERO, clock).standing("ten_a").allowsACall()).isFalse();
    }

    /** The table refuses a limit below 0 by its own check, whoever writes it, and keeps nothing of it. */
    @Test
    void theTableRefusesALimitBelowZero() throws SQLException {
        assertThatThrownBy(() -> pool.inTenantTx("ten_a", tx -> tx.update(
                        "INSERT INTO metering_budgets (tenant_id, monthly_limit_usd) VALUES (?, ?)", "ten_a", new BigDecimal("-1"))))
                .isInstanceOf(DatabaseException.class)
                .rootCause().hasMessageContaining("metering_budgets_monthly_limit_usd_check");
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT tenant_id FROM engine.metering_budgets")).isEmpty();
        assertThatThrownBy(() -> pool.inTenantTx("ten_a", tx -> tx.update("INSERT INTO metering_own_key_budgets (tenant_id,"
                        + " application_id, monthly_limit_usd) VALUES (?, ?, ?)", "ten_a", "app_a", new BigDecimal("-1"))))
                .isInstanceOf(DatabaseException.class)
                .rootCause().hasMessageContaining("metering_own_key_budgets_monthly_limit_usd_check");
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT tenant_id FROM engine.metering_own_key_budgets")).isEmpty();
    }

    /**
     * ADR-0007: what a tenant's documents cost takes up half of its budget at the most, so that a pile of files leaves it the
     * money for answers. The other half is not kept for them either: once the budget is spent, they wait as well.
     */
    @Test
    void theDocumentsOfATenantTakeUpHalfOfItsBudgetAtTheMost() throws SQLException {
        Budgets november = budgets(TOKYO, "2026-11-20T00:00:00Z");
        assertThat(november.ingestion("ten_a", DatabasePort.UNDER_WAY).limit()).isEqualByComparingTo("25");

        usedAt("ten_a", "2026-10-31T14:59:59.999999Z", "100", "platform");
        usedAt("ten_a", "2026-10-31T15:00:00Z", "24", "platform");
        beganAt("ten_a", "app_a", "2026-11-15T00:00:00Z", "0.9", "platform");
        usedAt("ten_b", "2026-11-15T00:00:00Z", "40", "platform");
        wereForDocuments();
        usedAt("ten_a", "2026-11-16T00:00:00Z", "20", "platform");
        usedAt("ten_a", "2026-11-17T00:00:00Z", "70", "tenant");
        assertThat(november.ingestion("ten_a", DatabasePort.UNDER_WAY).spent()).isEqualByComparingTo("24.9");
        assertThat(november.ingestion("ten_a", DatabasePort.UNDER_WAY).allowsACall()).isTrue();

        november.set("ten_a", new BigDecimal("49.8"));
        assertThat(november.ingestion("ten_a", DatabasePort.UNDER_WAY).allowsACall()).as("half is spent").isFalse();
        assertThat(november.standing("ten_a").allowsACall()).as("answers go on").isTrue();

        november.set("ten_a", new BigDecimal("60"));
        assertThat(november.ingestion("ten_a", DatabasePort.UNDER_WAY).allowsACall()).isTrue();
        usedAt("ten_a", "2026-11-18T00:00:00Z", "15.1", "platform");
        assertThat(november.ingestion("ten_a", DatabasePort.UNDER_WAY).allowsACall()).as("all of it is spent").isFalse();
        assertThatThrownBy(() -> november.ingestion(null, DatabasePort.UNDER_WAY)).isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Every ask sums its tenant's hours of the month (point 55-1), and the uses at a window's ends where it starts or ends
     * within an hour, so both are kept by tenant and time.
     */
    @Test
    void theUsesAndTheirHoursAreKeptByTenantAndTime() throws SQLException {
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT indexdef FROM pg_indexes WHERE indexname IN ('metering_usage_by_time',"
                + " 'metering_usage_hours_pkey', 'metering_usage_of_ingestion') ORDER BY indexname"))
                .containsExactly("CREATE INDEX metering_usage_by_time ON engine.metering_usage USING btree (tenant_id, created_at)",
                        "CREATE UNIQUE INDEX metering_usage_hours_pkey ON engine.metering_usage_hours USING btree (tenant_id, hour,"
                                + " application_id, paid_by, model, part)",
                        "CREATE INDEX metering_usage_of_ingestion ON engine.metering_usage USING btree (tenant_id, created_at)"
                                + " INCLUDE (cost_usd) WHERE ingestion");
    }
}
