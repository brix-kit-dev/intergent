package aie.core.metering.api;

import java.math.BigDecimal;
import java.util.Locale;

/**
 * Metering (blueprint 7.4, M3-6): what each model call used and cost, one record a call, added and never changed. The
 * gateway begins the record before each call and ends it with the call, so no module goes around it (blueprint 9.1);
 * budgets are counted from the records (M3-6-2). A call counts with an estimate until its end is recorded, and for good
 * when none ever is, as when its process is killed (point 120). Costs are in US dollars, as the providers price their
 * models (M3-6 decision 1), and exact: a sum of records is the sum of what the calls cost. Each record says who pays the
 * model's provider for its call: the platform, or the tenant whose application's key the call went with (ADR-0002
 * decision 7, point 53-5-3-1). A record keeps no text of what anyone said.
 */
@FunctionalInterface
public interface Metering {

    /**
     * Records that a model call is about to be made, in a short transaction of its own, outside any other. From then on it
     * counts with this estimate.
     *
     * @throws RuntimeException when it cannot be recorded, such as {@link aie.ports.DatabaseException}: the call is not to
     *     be made then
     */
    Open begin(Use estimate);

    /** A call that counts with its estimate, until this ends it. */
    @FunctionalInterface
    interface Open {

        /**
         * Records what the call used in place of its estimate, in a short transaction of its own, outside any other.
         *
         * @throws RuntimeException when it cannot be recorded: the call goes on counting with its estimate then
         */
        void end(Use use);
    }

    /**
     * What one model call used and cost.
     *
     * @param requestId the request it belongs to, as its log lines carry it, or null for a call that no request made
     * @param tenantId the tenant the call was for
     * @param applicationId the application that made it
     * @param messageId the message its answer was written to, or null for a call that wrote none, as of vectors (point 148)
     * @param task the task, such as {@code customer_chat}
     * @param model the model's ID in the registry
     * @param inputTokens the tokens the model was sent, as it counts them
     * @param outputTokens the tokens it wrote
     * @param cost what that cost, in US dollars, by the registry's price
     * @param paidBy who pays the model's provider for the call
     * @param ingestion whether it was to take documents in, which may take up a part of the tenant's budget alone ({@link
     *     Budgets#ingestion})
     */
    record Use(String requestId, String tenantId, String applicationId, String messageId, String task, String model,
            long inputTokens, long outputTokens, BigDecimal cost, Payer paidBy, boolean ingestion) {

        /** @throws IllegalArgumentException for a field that is missing, a count below 0 or a cost below 0 */
        public Use {
            if (tenantId == null || applicationId == null || task == null || model == null || cost == null || paidBy == null) {
                throw new IllegalArgumentException("A use names its tenant, application, task and model, its cost and who pays");
            }
            if (inputTokens < 0 || outputTokens < 0 || cost.signum() < 0) {
                throw new IllegalArgumentException("A use counts 0 tokens or more and costs 0 or more, not " + inputTokens
                        + " and " + outputTokens + " tokens for " + cost);
            }
        }

        /** A use that took no document in. */
        public Use(String requestId, String tenantId, String applicationId, String messageId, String task, String model,
                long inputTokens, long outputTokens, BigDecimal cost, Payer paidBy) {
            this(requestId, tenantId, applicationId, messageId, task, model, inputTokens, outputTokens, cost, paidBy, false);
        }
    }

    /**
     * Who pays the model's provider for a call (ADR-0002 decision 7): the platform, whose own key the call went with, or
     * the tenant, whose application's key it went with, under the tenant's own contract with the provider.
     */
    enum Payer {
        PLATFORM,
        TENANT;

        /** The name the database keeps, such as {@code platform}. */
        public String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
