package aie.core.tenancy.api;

import aie.ports.DatabaseException;
import java.util.function.ToIntFunction;

/**
 * Work that is done tenant by tenant, such as a cleanup (blueprint 7.6). Whoever does it learns which tenants there are, and
 * nothing else of them, and then works in the transactions of each.
 */
public interface EveryTenant {

    /**
     * Does the work for each tenant, one after another, and returns how much was done in all. A tenant whose work fails stops
     * no other's. An interrupted thread stops before the next tenant.
     *
     * @param what what is worked on, for the message of a failure, such as {@code unattended answers}
     * @param work what to do for the tenant with this ID, which returns how much it did
     * @throws DatabaseException after all the others are done, if some tenant's work failed in any way; it names the first such tenant,
     *     and its failure is the cause
     */
    int sum(String what, ToIntFunction<String> work);
}
