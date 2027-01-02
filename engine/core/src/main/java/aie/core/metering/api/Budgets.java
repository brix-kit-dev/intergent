package aie.core.metering.api;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.YearMonth;
import java.util.SortedMap;

/**
 * Budgets (blueprint 7.4, M3-6-2, point 53-6-1): how much may be spent on model calls each month, in US dollars, so that
 * nothing is without a limit (T-4). There are two kinds, and a call counts against one of them, by who pays for it
 * (ADR-0002 decision 7). What the platform pays for counts against its tenant's budget. What an application pays for,
 * with its own keys, counts against that application's own limit, at the region pack's prices. Each limit is the one that
 * was set, or else the cell's default. What was spent is the sum of the uses of this month, in the region's time zone. A
 * call may start only while less than the limit was spent; a call under way when the limit is reached finishes (M3-6
 * decision 3).
 */
public interface Budgets {

    /**
     * Where the tenant stands this month with the calls that the platform pays for, in a short transaction of its own,
     * outside any other, as a question that comes asks it: a busy database turns it away (point 82).
     *
     * @throws IllegalArgumentException for a tenant that is missing
     */
    Standing standing(String tenantId);

    /**
     * Where the tenant stands, as {@link #standing(String)} tells, for an answer under way (point 53-6-1): it waits for the
     * database for as long as {@code trying}, such as {@link aie.ports.DatabasePort#UNDER_WAY}, and tries again while it
     * is busy, as an answer that was taken on goes on (ADR-0003). A stand-in without a database may answer as {@link
     * #standing(String)} does.
     *
     * @throws IllegalArgumentException for a tenant that is missing
     */
    default Standing standing(String tenantId, Duration trying) {
        return standing(tenantId);
    }

    /**
     * Where the tenant stands with what it costs to take its documents in, which the platform pays for, and which may take up
     * half of the tenant's limit at the most (ADR-0007), so that a pile of files leaves the money for answers: with that half
     * and what was spent of it, or with the whole limit once that is spent. It waits for the database as {@link
     * #standing(String, Duration)} does. A stand-in without a database may answer as that does.
     *
     * @throws IllegalArgumentException for a tenant that is missing
     */
    default Standing ingestion(String tenantId, Duration trying) {
        return standing(tenantId, trying);
    }

    /**
     * Where the application stands this month with the calls that went with its own keys, in a short transaction of its
     * own, outside any other, as a question that comes asks it. An application that has no limit set, or that does not
     * exist, has the cell's default and spent nothing.
     *
     * @throws IllegalArgumentException for a tenant or an application ID that is null
     */
    Standing ownKeys(String tenantId, String applicationId);

    /**
     * Where the application stands, as {@link #ownKeys(String, String)} tells, for an answer under way, which goes on
     * trying a busy database as {@link #standing(String, Duration)} does (point 53-6-1).
     *
     * @throws IllegalArgumentException for a tenant or an application ID that is null
     */
    default Standing ownKeys(String tenantId, String applicationId, Duration trying) {
        return ownKeys(tenantId, applicationId);
    }

    /**
     * Where each of the tenant's applications stands so that has a limit set for it, or made a call with its own keys this
     * month, by the application's ID.
     *
     * @throws IllegalArgumentException for a tenant that is missing
     */
    SortedMap<String, Standing> ownKeysByApplication(String tenantId);

    /**
     * Sets the tenant's monthly limit for the calls that the platform pays for, which holds for it in place of the cell's
     * default from then on.
     *
     * @throws IllegalArgumentException for a tenant or a limit that is missing, or a limit below 0
     */
    void set(String tenantId, BigDecimal monthlyLimit);

    /**
     * Sets the application's monthly limit for the calls that go with its own keys, which holds for it in place of the
     * cell's default from then on.
     *
     * @throws IllegalArgumentException for a tenant, an application or a limit that is missing, or a limit below 0
     */
    void setOwnKeys(String tenantId, String applicationId, BigDecimal monthlyLimit);

    /**
     * Where a tenant, or an application, stands.
     *
     * @param month this month, in the region's time zone
     * @param limit the limit that holds this month
     * @param own whether the limit was set for the tenant or the application, or else is the cell's default
     * @param spent what the calls that count against it cost this month so far
     */
    record Standing(YearMonth month, BigDecimal limit, boolean own, BigDecimal spent) {

        /** @throws IllegalArgumentException for a field that is missing */
        public Standing {
            if (month == null || limit == null || spent == null) {
                throw new IllegalArgumentException("A standing has its month, its limit and what was spent");
            }
        }

        /** Whether a model call may start: only while less than the limit was spent. */
        public boolean allowsACall() {
            return spent.compareTo(limit) < 0;
        }
    }
}
