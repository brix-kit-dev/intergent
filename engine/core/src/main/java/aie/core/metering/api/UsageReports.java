package aie.core.metering.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * What an application's model calls used and cost in a window of time (M3-6-4), as metering recorded them: every call that
 * began in it, however it ended, and with its estimate until its end is recorded (point 120). The interface layer reads it
 * for {@code GET /v1/usage}; the tenant's budget is not part of it, since a budget belongs to the whole tenant and a key to
 * one application (M3-6 decision 6).
 */
public interface UsageReports {

    /**
     * The calls of the application that began from {@code from} on and before {@code to}, in a short transaction. Without
     * {@code from}, the window starts with this month in the region's time zone; without {@code to}, it ends with this
     * month.
     *
     * @throws IllegalArgumentException for a tenant or an application that is missing, or a window that does not end
     *     after it starts
     */
    Report report(String tenantId, String applicationId, Instant from, Instant to);

    /**
     * The usage of a window, in all, for each model called in it, in the order of the models' IDs, and for each who paid
     * for calls in it, the platform first (point 53-6-2). The costs are US dollars, exact: the sums of what the calls cost.
     *
     * @param from where the window starts, included
     * @param to where the window ends, left out
     */
    record Report(Instant from, Instant to, long inputTokens, long outputTokens, BigDecimal cost, List<ModelUse> byModel,
            List<PayerUse> byPayer) {

        /** @throws IllegalArgumentException for a field that is missing */
        public Report {
            if (from == null || to == null || cost == null || byModel == null || byPayer == null) {
                throw new IllegalArgumentException("A report has its window, its cost, its models and its payers");
            }
            byModel = List.copyOf(byModel);
            byPayer = List.copyOf(byPayer);
        }
    }

    /**
     * What the calls that the platform, or the tenant with the application's own keys, paid for used and cost in the
     * window. The tenant's are at the region pack's prices, while its provider charges it by its own contract.
     */
    record PayerUse(Metering.Payer paidBy, long inputTokens, long outputTokens, BigDecimal cost) {

        /** @throws IllegalArgumentException for a field that is missing */
        public PayerUse {
            if (paidBy == null || cost == null) {
                throw new IllegalArgumentException("A payer's use names the payer and its cost");
            }
        }
    }

    /** What the calls of one model used and cost in the window. */
    record ModelUse(String model, long inputTokens, long outputTokens, BigDecimal cost) {

        /** @throws IllegalArgumentException for a field that is missing */
        public ModelUse {
            if (model == null || cost == null) {
                throw new IllegalArgumentException("A model's use names the model and its cost");
            }
        }
    }
}
