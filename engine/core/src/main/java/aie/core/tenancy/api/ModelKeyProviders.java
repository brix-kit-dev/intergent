package aie.core.tenancy.api;

/**
 * The providers for which an application may place its own key (ADR-0002 decisions 1 and 8): those whose models the
 * cell's region pack lets a tenant pay for, by their paid_by. The pack is fixed when the engine is built, so nothing a
 * tenant sets adds a provider (R-2). A key placed for a provider that is no longer one of them can still be removed.
 */
@FunctionalInterface
public interface ModelKeyProviders {

    /** Whether an application may place its own key for this provider, named after the adapter of its models. */
    boolean takes(String provider);
}
