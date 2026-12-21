package aie.http;

import java.util.HashMap;
import java.util.Map;

/**
 * The room for request bodies that the instance has left within its {@link BodyLimits} (point 92). Half of the room is
 * the servers', for bodies sent with server keys, and one tenant's servers hold at most half of that. Half is the
 * visitors', for bodies sent with browsers' tokens, and one tenant's visitors hold at most a sixteenth of the room; the
 * bodies read before any credential hold a visitors' share of their own, as {@link #BEFORE_ANY_CREDENTIAL}. A public
 * site key lets anyone be a visitor: one site key fills no room but its tenant's visitors' share, and the site keys of
 * eight tenants, or of seven and the bodies read before any credential, fill the visitors' half, though never the
 * servers'. As the first 8 KiB of a body take no room ({@link BodyLimitFilter#FREE}), a full share refuses only the
 * bodies past them. A read takes room for all its bytes or none, and gives it back as {@link BodyLimitFilter} says.
 */
final class BodyBudget {

    /** Who sent a body: a tenant's servers, with its server key, or its visitors, with browsers' tokens. */
    enum Side {
        SERVERS,
        VISITORS
    }

    /** The visitors' share that the bodies read before any credential hold, as no tenant's: no tenant ID is empty. */
    static final String BEFORE_ANY_CREDENTIAL = "";

    private final BodyLimits limits;
    private final Map<String, Long> servers = new HashMap<>();
    private final Map<String, Long> visitors = new HashMap<>();
    private long serversHeld;
    private long visitorsHeld;

    BodyBudget(BodyLimits limits) {
        this.limits = limits;
    }

    /** Takes room for so many bytes of a body from the tenant's servers or visitors, if their side and share have it. */
    synchronized boolean take(Side side, String tenant, long bytes) {
        Map<String, Long> tenants = tenants(side);
        long tenantHeld = tenants.getOrDefault(tenant, 0L);
        long share = side == Side.SERVERS ? limits.room() / 4 : limits.room() / 16;
        if (held(side) + bytes > limits.room() / 2 || tenantHeld + bytes > share) {
            return false;
        }
        // The map before the totals: should the heap run out in between, the totals, which all tenants share, stay right.
        tenants.put(tenant, tenantHeld + bytes);
        add(side, bytes);
        return true;
    }

    /** What the bodies from the tenant's servers or visitors hold now. */
    synchronized long held(Side side, String tenant) {
        return tenants(side).getOrDefault(tenant, 0L);
    }

    /** Gives back room that a body from the tenant's servers or visitors took. */
    synchronized void giveBack(Side side, String tenant, long bytes) {
        if (bytes == 0) {
            return;
        }
        Map<String, Long> tenants = tenants(side);
        long tenantHeld = tenants.get(tenant) - bytes;
        if (tenantHeld == 0) {
            tenants.remove(tenant);
        } else {
            tenants.put(tenant, tenantHeld);
        }
        add(side, -bytes);
    }

    private Map<String, Long> tenants(Side side) {
        return side == Side.SERVERS ? servers : visitors;
    }

    private long held(Side side) {
        return side == Side.SERVERS ? serversHeld : visitorsHeld;
    }

    private void add(Side side, long bytes) {
        if (side == Side.SERVERS) {
            serversHeld += bytes;
        } else {
            visitorsHeld += bytes;
        }
    }
}
