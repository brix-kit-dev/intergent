package aie.core.tenancy.api;

import java.util.List;

/** Which answers a retry may still ask for by its idempotency key, for whoever would remove them (point 156). */
@FunctionalInterface
public interface NamedAnswers {

    /** Whether a key that still counts names one of these messages of the tenant as its answer. */
    boolean any(String tenantId, List<String> messageIds);
}
