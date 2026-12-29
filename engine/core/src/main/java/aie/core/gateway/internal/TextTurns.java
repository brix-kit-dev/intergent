package aie.core.gateway.internal;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The turns that a tenant's texts take to be read (point 100). The checks read few at once, as each takes a processor for as
 * long as it takes; so whatever a tenant's visitors send, and however long that takes to read, the tenant keeps one of those
 * processors busy at most, and what the other tenants' visitors say is read meanwhile.
 */
final class TextTurns {

    /** A tenant of whom nothing is read is not kept. */
    private final ConcurrentHashMap<String, Turn> turns = new ConcurrentHashMap<>();

    /** Reads a text of a tenant, to check it or to mask it, once nothing else of the tenant's is being read here. */
    <T> T inTurn(String tenantId, Supplier<T> text) {
        Turn tenants = turns.compute(tenantId, (tenant, now) -> {
            Turn joined = now == null ? new Turn() : now;
            joined.texts++;
            return joined;
        });
        try {
            tenants.lock.lock();
            try {
                return text.get();
            } finally {
                tenants.lock.unlock();
            }
        } finally {
            turns.computeIfPresent(tenantId, (tenant, now) -> --now.texts == 0 ? null : now);
        }
    }

    /** For how many tenants anything is read here, or waits to be. */
    int tenants() {
        return turns.size();
    }

    /** One tenant's turn, and how many texts hold it or wait for it, which the map changes one by one. */
    private static final class Turn {

        /** Fair, so that each text is read in the order they came. */
        private final ReentrantLock lock = new ReentrantLock(true);
        private int texts;
    }
}
