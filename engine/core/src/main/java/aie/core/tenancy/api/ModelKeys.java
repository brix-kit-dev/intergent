package aie.core.tenancy.api;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * The applications' own API keys for model providers (ADR-0002 decision 4), kept encrypted by a master key the engine is
 * given from outside. An application keeps at most one key in use per provider. Replacing or removing a key wipes it
 * there and then; its row stays with its ID, provider, last four characters, who placed it under which attestation, and
 * when.
 */
public interface ModelKeys {

    /**
     * Places the caller's key for a provider, replacing the one in use, which is wiped. The caller's server key and the
     * version of the attestation the tenant gave are kept with it. Two changes to one application's keys happen one after
     * the other, so the last one placed is the one in use.
     *
     * @param provider the adapter of the provider's models in the region pack, such as anthropic
     * @param attestedVersion the version of the attestation's text, a date such as 2026-12-08
     * @throws IllegalArgumentException for a provider or a version that is not well formed, or for a key whose shape
     *     shows it is not an API key ({@link ModelKey#notAnApiKey()})
     * @throws IllegalStateException when the caller's application does not exist
     */
    PlacedKey place(Owner caller, String provider, ModelKey key, String attestedVersion);

    /** Removes the caller's key for a provider and wipes it. Returns false when the application has none in use. */
    boolean remove(Owner caller, String provider);

    /** The caller's keys in use, by provider, without the keys themselves. */
    List<PlacedKey> list(Owner caller);

    /**
     * The application's key in use for a provider, opened, or empty when it has none.
     *
     * @throws IllegalStateException for a key that does not open with the master key; the message never holds the key
     */
    Optional<ModelKey> open(String tenantId, String applicationId, String provider);

    /** A key in use, as it may be shown: never the key itself. */
    record PlacedKey(String modelKeyId, String provider, String last4, Instant createdAt) {
    }
}
