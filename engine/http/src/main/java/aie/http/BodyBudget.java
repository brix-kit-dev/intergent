package aie.http;

import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The room for request bodies that the instance has left within its {@link BodyLimits} (point 92): what the callers'
 * bodies hold now, by tenant, and what the bodies read before any credential hold, in room of their own, an eighth of
 * the callers'. A read takes room for all its bytes or none, and gives it back as {@link BodyLimitFilter} says.
 */
final class BodyBudget {

    private final BodyLimits limits;
    private final Map<String, Long> tenants = new HashMap<>();
    private long held;
    private long anonymous;

    BodyBudget(BodyLimits limits) {
        this.limits = limits;
    }

    /**
     * Takes room for so many bytes of a body of the tenant's, which with its end users holds at most half the callers'
     * room, or, for none, of a body read before any credential.
     */
    synchronized boolean take(@Nullable String tenant, long bytes) {
        if (tenant == null) {
            if (anonymous + bytes > limits.room() / 8) {
                return false;
            }
            anonymous += bytes;
            return true;
        }
        long tenantHeld = tenants.getOrDefault(tenant, 0L);
        if (held + bytes > limits.room() || tenantHeld + bytes > limits.room() / 2) {
            return false;
        }
        held += bytes;
        tenants.put(tenant, tenantHeld + bytes);
        return true;
    }

    /** What the bodies of the tenant's requests hold now, or, for none, the bodies read before any credential. */
    synchronized long held(@Nullable String tenant) {
        return tenant == null ? anonymous : tenants.getOrDefault(tenant, 0L);
    }

    /** Gives back room that a body took, the tenant's or, for none, that of the bodies read before any credential. */
    synchronized void giveBack(@Nullable String tenant, long bytes) {
        if (bytes == 0) {
            return;
        }
        if (tenant == null) {
            anonymous -= bytes;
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
