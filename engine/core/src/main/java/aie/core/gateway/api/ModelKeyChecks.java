package aie.core.gateway.api;

import java.time.Duration;

/**
 * The gateway's check of an API key that an application brings for a model provider, before the engine keeps it (point
 * 53-4, ADR-0002): the provider's free call that lists its models, with that key alone, at the address of the region
 * pack's deployment whose models take a tenant's key for that provider. Only the gateway may use the model ports (A-2),
 * so this interface has types of its own and shows none of theirs.
 *
 * <p>A check is no model call: it is not metered, it counts against no budget, and no breaker hears of it. It does hold
 * one of the tenant's places among the calls under way on this instance while it is under way, as every call to a
 * model's service does (M3-6-3), so that one tenant cannot keep many requests waiting on checks at once.
 */
public interface ModelKeyChecks {

    /**
     * Asks the provider whether it takes the key, within 10 seconds (point 53-4 decision 2). Never throws for what the
     * provider did: no answer in that time, or one that says nothing about the key, is {@link KeyUnchecked}.
     *
     * @param tenantId the tenant whose application brings the key, which holds one of its places while the check is under
     *     way
     * @param provider the adapter of the provider's models in the region pack, such as anthropic
     * @param apiKey the key, which goes to the provider alone and never to the log
     * @throws IllegalArgumentException for a tenant that is missing, a provider for which no model of the region pack takes
     *     a tenant's key, or a key that cannot go into a request header
     * @throws IllegalStateException for a check from inside a database transaction (A-14), since it calls a service
     */
    KeyCheck checkKey(String tenantId, String provider, String apiKey);

    /**
     * What a check made of a key, or that the tenant has as many calls under way here as it may (M3-6-3), so its key was
     * not checked now.
     */
    sealed interface KeyCheck permits KeyTaken, KeyRefused, KeyUnchecked, Gateway.TooManyCalls {
    }

    /** The provider took the key: it listed its models for it. */
    record KeyTaken() implements KeyCheck {
    }

    /**
     * The provider refused the key, with a 401 or a 403.
     *
     * @param reason the status and the provider's codes for it, never its message, which may quote the key
     */
    record KeyRefused(String reason) implements KeyCheck {
    }

    /**
     * The check says nothing about the key: another status, a redirect, an answer that is no list of models, no answer in
     * time, or a provider that could not be reached.
     *
     * @param reason what happened, never the provider's message
     * @param retryAfter how long the provider asked to wait, from its Retry-After in seconds; null when it asked nothing
     */
    record KeyUnchecked(String reason, Duration retryAfter) implements KeyCheck {
    }
}
