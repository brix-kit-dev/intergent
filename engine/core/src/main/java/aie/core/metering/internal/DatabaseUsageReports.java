package aie.core.metering.internal;

import aie.core.metering.api.Metering;
import aie.core.metering.api.UsageReports;
import aie.ports.DatabasePort;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link UsageReports} on the database: the application's uses in the window, read by its hours as {@link UsageWindow} says
 * (point 55-2), summed by model and by who paid in one query of the tenant's transaction, and the rest summed from those,
 * exactly. A month starts at midnight on its first day in the region's time zone, as a budget's does (M3-6-2).
 */
public final class DatabaseUsageReports implements UsageReports {

    /** The window's {@link UsageWindow#rows} go in at %s. */
    private static final String BY_MODEL_AND_PAYER = """
            SELECT model, paid_by, sum(input_tokens)::text AS input_tokens, sum(output_tokens)::text AS output_tokens,
                sum(cost_usd)::text AS cost
            FROM %s
            WHERE application_id = ?
            GROUP BY model, paid_by ORDER BY model
            """;

    /** What the calls of one model that one payer paid for used and cost. */
    private record Use(String model, String paidBy, Sum sum) {
    }

    /** What calls used and cost together. */
    private record Sum(long inputTokens, long outputTokens, BigDecimal cost) {

        static final Sum NONE = new Sum(0, 0, BigDecimal.ZERO);

        Sum plus(Sum other) {
            return new Sum(Math.addExact(inputTokens, other.inputTokens), Math.addExact(outputTokens, other.outputTokens),
                    cost.add(other.cost));
        }
    }

    private final DatabasePort database;
    private final ZoneId zone;
    private final Clock clock;

    /**
     * @param zone the region's time zone, in which a month starts and ends (M3-6 decision 2)
     * @param clock tells which month it is
     */
    public DatabaseUsageReports(DatabasePort database, ZoneId zone, Clock clock) {
        this.database = Objects.requireNonNull(database, "Usage is kept in the database");
        this.zone = Objects.requireNonNull(zone, "A report's month is a month of one time zone");
        this.clock = Objects.requireNonNull(clock, "Reports need a clock to know the month");
    }

    @Override
    public Report report(String tenantId, String applicationId, Instant from, Instant to) {
        if (tenantId == null || applicationId == null) {
            throw new IllegalArgumentException("A report is of a tenant's application");
        }
        YearMonth month = YearMonth.now(clock.withZone(zone));
        Instant start = from != null ? from : month.atDay(1).atStartOfDay(zone).toInstant();
        Instant end = to != null ? to : month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant();
        if (!start.isBefore(end)) {
            throw new IllegalArgumentException("from must come before to; without from the window starts with this month, and"
                    + " without to it ends with this month");
        }
        UsageWindow window = new UsageWindow(start, end);
        List<Use> uses = database.inTenantTx(tenantId, tx -> tx.query(BY_MODEL_AND_PAYER.formatted(window.rows()),
                row -> new Use(row.string("model"), row.string("paid_by"), new Sum(Long.parseLong(row.string("input_tokens")),
                        Long.parseLong(row.string("output_tokens")), new BigDecimal(row.string("cost")))),
                window.arguments(tenantId, applicationId)));
        Map<String, Sum> byModel = new LinkedHashMap<>();
        uses.forEach(use -> byModel.merge(use.model(), use.sum(), Sum::plus));
        List<PayerUse> byPayer = new ArrayList<>();
        for (Metering.Payer payer : Metering.Payer.values()) {
            uses.stream().filter(use -> use.paidBy().equals(payer.wireName())).map(Use::sum).reduce(Sum::plus)
                    .ifPresent(sum -> byPayer.add(new PayerUse(payer, sum.inputTokens(), sum.outputTokens(), sum.cost())));
        }
        Sum all = uses.stream().map(Use::sum).reduce(Sum.NONE, Sum::plus);
        return new Report(start, end, all.inputTokens(), all.outputTokens(), all.cost(), byModel.entrySet().stream()
                .map(use -> new ModelUse(use.getKey(), use.getValue().inputTokens(), use.getValue().outputTokens(),
                        use.getValue().cost())).toList(), byPayer);
    }
}
