package aie.http;

import java.util.HashMap;
import java.util.Map;

/**
 * The room for request bodies that the instance has left within its {@link BodyLimits} (point 92): what the bodies hold
 * now, by tenant. A read takes room for all its bytes or none, and gives it back as {@link BodyLimitFilter} says.
 */
final class BodyBudget {

    private final BodyLimits limits;
    private final Map<String, Long> tenants = new HashMap<>();
    private long held;

    BodyBudget(BodyLimits limits) {
        this.limits = limits;
    }

    /** Takes room for so many bytes of a body of the tenant's, which with its end users holds at most half the room. */
    synchronized boolean take(String tenant, long bytes) {
        long tenantHeld = tenants.getOrDefault(tenant, 0L);
        if (held + bytes > limits.room() || tenantHeld + bytes > limits.room() / 2) {
            return false;
        }
        held += bytes;
        tenants.put(tenant, tenantHeld + bytes);
        return true;
    }

    /** What the bodies of the tenant's requests hold now. */
    synchronized long held(String tenant) {
        return tenants.getOrDefault(tenant, 0L);
    }

    /** Gives back room that a body took. */
    synchronized void giveBack(String tenant, long bytes) {
        if (bytes == 0) {
            return;
        }
        held -= bytes;
        long tenantHeld = tenants.get(tenant) - bytes;
        if (tenantHeld == 0) {
            tenants.remove(tenant);
        } else {
            tenants.put(tenant, tenantHeld);
        }
    }
}
