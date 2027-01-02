package aie.core.metering.internal;

import aie.core.Ids;
import aie.core.metering.api.Metering;
import aie.ports.DatabasePort;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * {@link Metering} on the database: each model call is a row of {@code metering_usage}, and until its end is recorded one of
 * {@code metering_open_calls} (point 120). Either way it has the moment the call began, so it is always in the same hour and
 * month. The engine may read and add uses, never change or delete them, and each keeps its cost as the exact decimal it was
 * given, and who pays by its name, platform or tenant (point 53-5-3-1). The database adds each to the sum of its hour in the
 * same transaction, so budgets need not read them all (point 55-1).
 */
public final class DatabaseMetering implements Metering {

    private static final String BEGIN = """
            INSERT INTO metering_open_calls (use_id, tenant_id, request_id, application_id, message_id, task, model, input_tokens,
                output_tokens, cost_usd, paid_by, ingestion)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
    /** Puts the use in the open call's place. Should somebody have deleted the open call, the use begins now. */
    private static final String END = """
            WITH begun AS (DELETE FROM metering_open_calls WHERE tenant_id = ? AND use_id = ? RETURNING opened_at)
            INSERT INTO metering_usage (use_id, tenant_id, request_id, application_id, message_id, task, model, input_tokens,
                output_tokens, cost_usd, paid_by, ingestion, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, coalesce((SELECT opened_at FROM begun), now()))
            """;

    private final DatabasePort database;

    public DatabaseMetering(DatabasePort database) {
        this.database = Objects.requireNonNull(database, "Metering is kept in the database");
    }

    @Override
    public Open begin(Use estimate) {
        String useId = Ids.next("use");
        String tenantId = estimate.tenantId();
        database.inTenantTx(tenantId, DatabasePort.UNDER_WAY, tx -> tx.update(BEGIN, columns(useId, estimate).toArray()));
        return use -> database.inTenantTx(tenantId, DatabasePort.UNDER_WAY,
                tx -> tx.update(END, Stream.concat(Stream.of(tenantId, useId), columns(useId, use)).toArray()));
    }

    private static Stream<Object> columns(String useId, Use use) {
        return Stream.of(useId, use.tenantId(), use.requestId(), use.applicationId(), use.messageId(), use.task(), use.model(),
                use.inputTokens(), use.outputTokens(), use.cost(), use.paidBy().wireName(), use.ingestion());
    }
}
