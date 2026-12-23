package aie.core.tenancy.internal;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ModelChoices;
import aie.ports.DatabasePort;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * {@link ModelChoices} on the database. It works in the caller's tenant transaction, so row-level security hides other
 * tenants' choices, and the statements name the caller's application, which hides the tenant's other applications.
 */
public final class DatabaseModelChoices implements ModelChoices {

    /**
     * Holds the application's row until the transaction ends, as a change to its keys does ({@link DatabaseModelKeys}), so
     * no key goes between the look at the keys and the choice. Another tenant's application gives no row.
     */
    private static final String HOLD_APPLICATION = """
            SELECT application_id FROM tenancy_applications WHERE application_id = ? FOR NO KEY UPDATE
            """;
    private static final String KEYS_IN_USE = """
            SELECT provider FROM tenancy_model_keys WHERE application_id = ? AND ended_at IS NULL
            """;
    /** The models go in as one text, as no ID holds a space, which the table checks too. */
    private static final String CHOOSE = """
            INSERT INTO tenancy_model_choices (tenant_id, application_id, task, models, chosen_by)
            VALUES (?, ?, ?, string_to_array(?, ' '), ?)
            ON CONFLICT (tenant_id, application_id, task)
            DO UPDATE SET models = EXCLUDED.models, chosen_by = EXCLUDED.chosen_by, chosen_at = now()
            """;
    private static final String LIST = """
            SELECT task, array_to_string(models, ' ') AS models FROM tenancy_model_choices WHERE application_id = ? ORDER BY task
            """;
    private static final String CHOSEN = """
            SELECT array_to_string(models, ' ') AS models FROM tenancy_model_choices WHERE application_id = ? AND task = ?
            """;

    private final DatabasePort database;

    public DatabaseModelChoices(DatabasePort database) {
        this.database = database;
    }

    @Override
    public Set<String> choose(Owner caller, String task, List<String> models, Set<String> providers) {
        if (models == null || models.isEmpty() || models.size() > MOST || models.stream().anyMatch(Objects::isNull)
                || new HashSet<>(models).size() < models.size()) {
            throw new IllegalArgumentException("An application chooses 1 to " + MOST + " models for a task, each once");
        }
        return database.inTenantTx(caller.tenantId(), tx -> {
            if (tx.query(HOLD_APPLICATION, row -> row.string("application_id"), caller.applicationId()).isEmpty()) {
                throw new IllegalStateException(
                        "Application " + caller.applicationId() + " does not exist in tenant " + caller.tenantId());
            }
            Set<String> without = new TreeSet<>(providers);
            tx.query(KEYS_IN_USE, row -> row.string("provider"), caller.applicationId()).forEach(without::remove);
            if (without.isEmpty()) {
                tx.update(CHOOSE, caller.tenantId(), caller.applicationId(), task, String.join(" ", models), caller.keyId());
            }
            return without;
        });
    }

    @Override
    public Map<String, List<String>> list(Owner caller) {
        Map<String, List<String>> byTask = new LinkedHashMap<>();
        database.inTenantTx(caller.tenantId(), tx -> tx.query(LIST, row -> Map.entry(row.string("task"), models(row.string("models"))),
                caller.applicationId())).forEach(choice -> byTask.put(choice.getKey(), choice.getValue()));
        return byTask;
    }

    /** The gateway asks it for an answer it has taken on, so it goes on trying a busy database (point 82). */
    @Override
    public List<String> chosen(String tenantId, String applicationId, String task) {
        return chosen(tenantId, applicationId, task, DatabasePort.UNDER_WAY);
    }

    @Override
    public List<String> chosen(String tenantId, String applicationId, String task, Duration trying) {
        return database.inTenantTx(tenantId, trying, tx -> tx.query(CHOSEN, row -> models(row.string("models")),
                applicationId, task)).stream().findFirst().orElse(List.of());
    }

    private static List<String> models(String joined) {
        return List.of(joined.split(" "));
    }
}
