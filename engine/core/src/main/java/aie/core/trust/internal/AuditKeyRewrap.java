package aie.core.trust.internal;

import aie.core.tenancy.api.EveryTenant;
import aie.ports.DatabasePort;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Wraps the tenants' audit keys again when the audit's master key changes (point 73), each in a transaction of its own, so
 * that the master key before it can go. The keys themselves stay, and so do the audit's entries.
 */
public final class AuditKeyRewrap {

    private final DatabasePort database;
    private final EveryTenant tenants;
    private final TenantKeys keys;

    /**
     * @param previousMasterKey the master key before this one, or null without one
     * @throws IllegalArgumentException for a master key that is not 32 bytes, or a previous one that is not or is the same
     */
    public AuditKeyRewrap(DatabasePort database, EveryTenant tenants, byte[] masterKey, byte[] previousMasterKey) {
        this.database = database;
        this.tenants = tenants;
        this.keys = new TenantKeys(masterKey, previousMasterKey);
    }

    /**
     * Wraps every key that the previous master key wrapped again with the master key. A key that another master key wrapped
     * is left as it is, and counted, and so is one that does not open. Run again, it goes on with what is left.
     *
     * @throws aie.ports.DatabaseException after all the others are done, if the database failed for some tenant
     */
    public Rewrapped run() {
        Map<String, Integer> left = new TreeMap<>();
        List<String> broken = new ArrayList<>();
        int rewrapped = tenants.sum("audit keys", tenantId -> {
            TenantKeys.Rewrap done = database.inTenantTx(tenantId, tx -> keys.rewrap(tx, tenantId));
            if (done.leftBy() != null) {
                left.merge(done.leftBy(), 1, Integer::sum);
            }
            if (done.broken() != null) {
                broken.add(done.broken());
            }
            return done.keys();
        });
        return new Rewrapped(keys.masterKeyId(), keys.previousMasterKeyId(), rewrapped, left, broken);
    }

    /**
     * What a run did: how many keys it wrapped again with the master key, and how many it left wrapped by each master key it
     * was not given, by that key's ID. A tenant has one key.
     *
     * @param previousMasterKeyId the ID of the master key before this one, or null without one
     * @param broken a line for each key that does not open with the master key that wrapped it, naming the key and its tenant
     */
    public record Rewrapped(String masterKeyId, String previousMasterKeyId, int keys, Map<String, Integer> left, List<String> broken) {

        public Rewrapped {
            left = Collections.unmodifiableMap(new TreeMap<>(left));
            broken = List.copyOf(broken);
        }

        /** How many keys are left wrapped by a master key that was not given. */
        public int leftKeys() {
            return left.values().stream().mapToInt(Integer::intValue).sum();
        }
    }
}
