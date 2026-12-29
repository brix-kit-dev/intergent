package aie.core.gateway.internal;

import java.util.concurrent.ConcurrentHashMap;

/**
 * How many calls of models each tenant has under way on this instance, of as many as it may have at once (M3-6-3, T-4), so
 * that no tenant keeps the others waiting.
 */
final class Places {

    private final int most;
    /** A tenant that holds none is not kept. */
    private final ConcurrentHashMap<String, Integer> held = new ConcurrentHashMap<>();

    /** @param most how many each tenant may have, 1 or more */
    Places(int most) {
        if (most < 1) {
            throw new IllegalArgumentException("A tenant may have 1 model call or more under way at once, not " + most
                    + " (M3-6-3, T-4)");
        }
        this.most = most;
    }

    int most() {
        return most;
    }

    /**
     * Takes one of the tenant's places, if it has one free. The map changes one tenant at a time, so two calls at once never
     * take more places than the tenant has.
     */
    boolean take(String tenantId) {
        boolean[] taken = new boolean[1];
        held.compute(tenantId, (tenant, places) -> {
            int now = places == null ? 0 : places;
            if (now >= most) {
                return places;
            }
            taken[0] = true;
            return now + 1;
        });
        return taken[0];
    }

    /** Gives one of the tenant's places back. */
    void giveBack(String tenantId) {
        held.computeIfPresent(tenantId, (tenant, places) -> places <= 1 ? null : places - 1);
    }
}
