package aie.core.metering.internal;

import aie.core.metering.api.Budgets;
import aie.ports.DatabasePort;
import aie.ports.Row;
import aie.ports.Tx;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * {@link Budgets} on the database: a tenant's limit is its row of {@code metering_budgets}, an application's for its own
 * keys its row of {@code metering_own_key_budgets}. What was spent is the sum of the rows of {@code metering_usage} that
 * the platform, or the application, pays for, from the first of this month at midnight in the region's time zone on, and
 * before the first of the next. A limit and what was spent are read in one short tenant transaction.
 */
public final class DatabaseBudgets implements Budgets {

    private static final String LIMIT = "SELECT monthly_limit_usd::text AS monthly_limit FROM metering_budgets WHERE tenant_id = ?";
    private static final String SPENT = """
            SELECT coalesce(sum(cost_usd), 0)::text AS spent FROM metering_usage
            WHERE tenant_id = ? AND created_at >= ? AND created_at < ? AND paid_by = 'platform'
            """;
    private static final String OWN_KEY_LIMIT = """
            SELECT monthly_limit_usd::text AS monthly_limit FROM metering_own_key_budgets
            WHERE tenant_id = ? AND application_id = ?
            """;
    private static final String SPENT_WITH_OWN_KEYS = """
            SELECT coalesce(sum(cost_usd), 0)::text AS spent FROM metering_usage
            WHERE tenant_id = ? AND created_at >= ? AND created_at < ? AND paid_by = 'tenant' AND application_id = ?
            """;
    /** Every application that has a limit for its own keys, or spent anything with them, each with both. */
    private static final String OWN_KEYS_BY_APPLICATION = """
            SELECT application_id, b.monthly_limit_usd IS NOT NULL AS own, coalesce(b.monthly_limit_usd, 0)::text AS monthly_limit,
                coalesce(u.spent, 0)::text AS spent
            FROM (SELECT application_id, monthly_limit_usd FROM metering_own_key_budgets WHERE tenant_id = ?) b
            FULL JOIN (
                SELECT application_id, sum(cost_usd) AS spent FROM metering_usage
                WHERE tenant_id = ? AND created_at >= ? AND created_at < ? AND paid_by = 'tenant'
                GROUP BY application_id
            ) u USING (application_id)
            """;
    private static final String SET = """
            INSERT INTO metering_budgets (tenant_id, monthly_limit_usd) VALUES (?, ?)
            ON CONFLICT (tenant_id) DO UPDATE SET monthly_limit_usd = EXCLUDED.monthly_limit_usd, updated_at = now()
            """;
    private static final String SET_OWN_KEYS = """
            INSERT INTO metering_own_key_budgets (tenant_id, application_id, monthly_limit_usd) VALUES (?, ?, ?)
            ON CONFLICT (tenant_id, application_id)
            DO UPDATE SET monthly_limit_usd = EXCLUDED.monthly_limit_usd, updated_at = now()
            """;

    private final DatabasePort database;
    private final ZoneId zone;
    private final BigDecimal defaultLimit;
    private final Clock clock;

    /**
     * @param zone the region's time zone, in which a month starts and ends (M3-6 decision 2)
     * @param defaultLimit the cell's monthly limit for a tenant without its own (M3-6 decision 4), and for an application
     *     without one for its own keys (ADR-0002 decision 7)
     * @param clock tells which month it is
     * @throws IllegalArgumentException for a default limit below 0
     */
    public DatabaseBudgets(DatabasePort database, ZoneId zone, BigDecimal defaultLimit, Clock clock) {
        this.database = Objects.requireNonNull(database, "Budgets are kept in the database");
        this.zone = Objects.requireNonNull(zone, "A budget's month is a month of one time zone");
        this.clock = Objects.requireNonNull(clock, "Budgets need a clock to know the month");
        if (defaultLimit == null || defaultLimit.signum() < 0) {
            throw new IllegalArgumentException("The cell's default monthly budget is 0 dollars or more, not " + defaultLimit);
        }
        this.defaultLimit = defaultLimit;
    }

    @Override
    public Standing standing(String tenantId) {
        checkTenant(tenantId);
        return database.inTenantTx(tenantId, tenantsStanding(tenantId, month()));
    }

    /** An answer under way asks it, so it goes on trying a busy database for as long as it says (point 53-6-1). */
    @Override
    public Standing standing(String tenantId, Duration trying) {
        checkTenant(tenantId);
        return database.inTenantTx(tenantId, trying, tenantsStanding(tenantId, month()));
    }

    @Override
    public Standing ownKeys(String tenantId, String applicationId) {
        checkApplication(tenantId, applicationId);
        return database.inTenantTx(tenantId, applicationsStanding(tenantId, applicationId, month()));
    }

    /** An answer under way asks it, so it goes on trying a busy database for as long as it says (point 53-6-1). */
    @Override
    public Standing ownKeys(String tenantId, String applicationId, Duration trying) {
        checkApplication(tenantId, applicationId);
        return database.inTenantTx(tenantId, trying, applicationsStanding(tenantId, applicationId, month()));
    }

    /** The tenant's limit and what the platform paid for its calls this month, read in one transaction. */
    private Function<Tx, Standing> tenantsStanding(String tenantId, Month month) {
        return tx -> standing(month, tx.query(LIMIT, DatabaseBudgets::limit, tenantId),
                tx.query(SPENT, DatabaseBudgets::spent, tenantId, month.from(), month.to()));
    }

    /** The application's limit for its own keys and what its calls with them cost this month, read in one transaction. */
    private Function<Tx, Standing> applicationsStanding(String tenantId, String applicationId, Month month) {
        return tx -> standing(month, tx.query(OWN_KEY_LIMIT, DatabaseBudgets::limit, tenantId, applicationId),
                tx.query(SPENT_WITH_OWN_KEYS, DatabaseBudgets::spent, tenantId, month.from(), month.to(), applicationId));
    }

    private static void checkTenant(String tenantId) {
        if (tenantId == null) {
            throw new IllegalArgumentException("A budget belongs to a tenant");
        }
    }

    private static void checkApplication(String tenantId, String applicationId) {
        if (tenantId == null || applicationId == null) {
            throw new IllegalArgumentException("A limit for own keys belongs to an application of a tenant");
        }
    }

    @Override
    public SortedMap<String, Standing> ownKeysByApplication(String tenantId) {
        if (tenantId == null) {
            throw new IllegalArgumentException("A budget belongs to a tenant");
        }
        Month month = month();
        SortedMap<String, Standing> standings = new TreeMap<>();
        database.inTenantTx(tenantId, tx -> tx.query(OWN_KEYS_BY_APPLICATION, row -> standings.put(row.string("application_id"),
                new Standing(month.of(), row.flag("own") ? limit(row) : defaultLimit, row.flag("own"), spent(row))),
                tenantId, tenantId, month.from(), month.to()));
        return standings;
    }

    /** This month and the instants it starts at and ends before, in the region's time zone. */
    private record Month(YearMonth of, Instant from, Instant to) {
    }

    private Month month() {
        YearMonth month = YearMonth.now(clock.withZone(zone));
        return new Month(month, month.atDay(1).atStartOfDay(zone).toInstant(),
                month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant());
    }

    /** @param own the limit that was set, or none */
    private Standing standing(Month month, List<BigDecimal> own, List<BigDecimal> spent) {
        return new Standing(month.of(), own.isEmpty() ? defaultLimit : own.getFirst(), !own.isEmpty(), spent.getFirst());
    }

    private static BigDecimal limit(Row row) {
        return new BigDecimal(row.string("monthly_limit"));
    }

    private static BigDecimal spent(Row row) {
        return new BigDecimal(row.string("spent"));
    }

    @Override
    public void set(String tenantId, BigDecimal monthlyLimit) {
        if (tenantId == null || monthlyLimit == null || monthlyLimit.signum() < 0) {
            throw new IllegalArgumentException("A tenant's monthly budget is 0 dollars or more, not " + monthlyLimit);
        }
        database.inTenantTx(tenantId, tx -> tx.update(SET, tenantId, monthlyLimit));
    }

    @Override
    public void setOwnKeys(String tenantId, String applicationId, BigDecimal monthlyLimit) {
        if (tenantId == null || applicationId == null || monthlyLimit == null || monthlyLimit.signum() < 0) {
            throw new IllegalArgumentException("An application's monthly limit for its own keys is 0 dollars or more, not "
                    + monthlyLimit);
        }
        database.inTenantTx(tenantId, tx -> tx.update(SET_OWN_KEYS, tenantId, applicationId, monthlyLimit));
    }
}
