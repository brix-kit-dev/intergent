package aie.http;

import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The room for request bodies that the instance has left within its {@link BodyLimits} (point 92): what the callers'
 * bodies hold now, by tenant, and what those read before any credential hold. A read takes room for all its bytes or
 * none, and its request gives the room back when it ends.
 */
final class BodyBudget {

    private final BodyLimits limits;
    private final Map<String, Long> tenants = new HashMap<>();
    private long callers;
    private long anonymous;

    BodyBudget(BodyLimits limits) {
        this.limits = limits;
    }

    /**
     * Takes room for so many bytes of a body of the tenant's, or of one read before any credential when the tenant is
     * null. A tenant, with its end users, holds at most half the callers' room, so others always find some.
     */
    synchronized boolean take(@Nullable String tenant, long bytes) {
        if (tenant == null) {
            if (anonymous + bytes > limits.anonymous()) {
                return false;
            }
            anonymous += bytes;
            return true;
        }
        long held = tenants.getOrDefault(tenant, 0L);
        if (callers + bytes > limits.callers() || held + bytes > limits.callers() / 2) {
            return false;
        }
        callers += bytes;
        tenants.put(tenant, held + bytes);
        return true;
    }

    /** What the bodies of the tenant's requests hold now, or of those read before any credential when it is null. */
    synchronized long held(@Nullable String tenant) {
        return tenant == null ? anonymous : tenants.getOrDefault(tenant, 0L);
    }

    /** Gives back room that a body took. */
    synchronized void giveBack(@Nullable String tenant, long bytes) {
        if (bytes == 0) {
            return;
        }
        if (tenant == null) {
            anonymous -= bytes;
            return;
        }
        callers -= bytes;
        long held = tenants.get(tenant) - bytes;
        if (held == 0) {
            tenants.remove(tenant);
        } else {
            tenants.put(tenant, held);
        }
    }
}
