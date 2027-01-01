package aie.app;

import aie.ports.DatabasePort;
import aie.ports.Row;
import aie.ports.Tx;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Runs everything on the real database, and remembers each statement, so a test can ask for the plan of the very one that ran. */
final class RecordingDatabase implements DatabasePort {

    record Statement(String sql, List<Object> arguments) {
    }

    final List<Statement> statements = new CopyOnWriteArrayList<>();
    private final DatabasePort database;

    RecordingDatabase(DatabasePort database) {
        this.database = database;
    }

    /** The plan the database makes for the last statement that holds this, with the same arguments, as engine_app in the tenant. */
    JsonNode plan(String tenantId, String holds) {
        Statement ran = statements.stream().filter(statement -> statement.sql().contains(holds)).reduce((one, next) -> next).orElseThrow();
        String json = database.inTenantTx(tenantId, tx -> tx.query(
                "EXPLAIN (FORMAT JSON) " + ran.sql(), row -> row.string("QUERY PLAN"), ran.arguments().toArray())).getFirst();
        return JsonMapper.builder().build().readTree(json).get(0).get("Plan");
    }

    @Override
    public <T> T inTenantTx(String tenantId, Function<Tx, T> work) {
        return database.inTenantTx(tenantId, tx -> work.apply(recorded(tx)));
    }

    @Override
    public <T> T inTenantTx(String tenantId, Duration trying, Function<Tx, T> work) {
        return database.inTenantTx(tenantId, trying, tx -> work.apply(recorded(tx)));
    }

    @Override
    public <T> T inSystemTx(String what, Function<Tx, T> work) {
        return database.inSystemTx(what, tx -> work.apply(recorded(tx)));
    }

    @Override
    public boolean insideTx() {
        return database.insideTx();
    }

    @Override
    public <T> T inTenantTxEvenWhenStopped(String tenantId, Duration trying, Function<Tx, T> work) {
        return database.inTenantTxEvenWhenStopped(tenantId, trying, tx -> work.apply(recorded(tx)));
    }

    @Override
    public void stopWaiting() {
        database.stopWaiting();
    }

    private Tx recorded(Tx tx) {
        return new Tx() {

            @Override
            public int update(String sql, Object... arguments) {
                statements.add(new Statement(sql, Arrays.asList(arguments)));
                return tx.update(sql, arguments);
            }

            @Override
            public <R> List<R> query(String sql, Function<Row, R> mapper, Object... arguments) {
                statements.add(new Statement(sql, Arrays.asList(arguments)));
                return tx.query(sql, mapper, arguments);
            }
        };
    }
}
