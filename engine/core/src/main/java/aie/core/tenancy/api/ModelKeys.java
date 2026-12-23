package aie.core.tenancy.api;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The applications' own API keys for model providers (ADR-0002 decision 4), kept encrypted by a master key the engine is
 * given from outside. An application keeps at most one key in use per provider. Replacing or removing a key wipes it
 * there and then; its row stays with its ID, provider, last four characters, who placed it under which attestation, and
 * when. A key that its provider refused when a model was called with it is used no more until its application places a
 * key again (point 53-5-4), which is a key of its own; the key keeps how its provider first refused it.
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

    /**
     * Removes the caller's key for a provider and wipes it. Returns false when the application has none in use. With no
     * key left in use, the models it chose count no more (point 53-7-2), and the log tells so when it chose any, as a read
     * after the removal is kept finds: the removal stands whether that read works or not.
     */
    boolean remove(Owner caller, String provider);

    /** The caller's keys in use, by provider, without the keys themselves, each with its refusal when it has one. */
    List<PlacedKey> list(Owner caller);

    /**
     * The application's key in use for a provider, as an answer may go with it, or empty when it has none: opened,
     * with its ID; or, once its provider refused it (point 53-5-4), only its ID and how it was refused, as the key is
     * used no more until the application places one again, so it is not opened. The gateway reads an application's
     * keys so before each of its answers: it sends the calls with an opened key, and records its ID with them (point
     * 53-5-3-3), and a refused key fails the answer at once (point 53-5-4-3-2).
     *
     * @throws IllegalStateException for a key that does not open with the master key; the message never holds the key
     */
    Optional<InUse> read(String tenantId, String applicationId, String provider);

    /**
     * As {@link #read(String, String, String)}, going on trying a busy database for as long as {@code trying}; with nothing
     * left, it tries once, if a connection is free at once. The gateway's reads before an answer's first call share one such
     * time (point 53-7-2). A store that does not wait reads as the other does.
     */
    default Optional<InUse> read(String tenantId, String applicationId, String provider, Duration trying) {
        return read(tenantId, applicationId, provider);
    }

    /**
     * The providers that the application has a key in use for, refused ones included, without opening any: whether its calls
     * go with its own keys, and so against its own limit and not the platform's budget (point 53-6-1).
     */
    Set<String> providersInUse(String tenantId, String applicationId);

    /**
     * Notes that the provider refused the application's key when a model was called with it (point 53-5-4): now, and
     * the status the provider answered with. Only the key's first refusal is noted, and only while the key is in use:
     * one replaced or removed meanwhile is left as it was.
     *
     * @param status the status the provider answered with, a 4xx such as 401
     * @return whether the refusal was noted, being the key's first while it is in use
     * @throws IllegalArgumentException for a status that is no 4xx
     */
    boolean markRefused(String tenantId, String applicationId, String modelKeyId, int status);

    /**
     * A key in use, as it may be shown: never the key itself.
     *
     * @param refusal how its provider first refused it (point 53-5-4), or null while it has not
     */
    record PlacedKey(String modelKeyId, String provider, String last4, Instant createdAt, Refusal refusal) {

        /** A key that its provider has not refused. */
        public PlacedKey(String modelKeyId, String provider, String last4, Instant createdAt) {
            this(modelKeyId, provider, last4, createdAt, null);
        }
    }

    /** A key in use as {@link #read} gives it: opened, or refused by its provider. Either way, with its ID. */
    sealed interface InUse permits Opened, Refused {

        /** The key's ID, which may be shown and recorded. */
        String modelKeyId();
    }

    /**
     * A key in use, opened: its ID, which may be shown and recorded, and the key, which prints as {@code <masked>}, so the
     * pair does too.
     */
    record Opened(String modelKeyId, ModelKey key) implements InUse {

        /** @throws IllegalArgumentException for an ID or a key that is missing */
        public Opened {
            if (modelKeyId == null || key == null) {
                throw new IllegalArgumentException("An opened key has its ID and the key");
            }
        }
    }

    /**
     * A key in use that its provider refused (point 53-5-4), which is used no more, so it is not opened: its ID and how
     * its provider first refused it.
     */
    record Refused(String modelKeyId, Refusal refusal) implements InUse {

        /** @throws IllegalArgumentException for an ID or a refusal that is missing */
        public Refused {
            if (modelKeyId == null || refusal == null) {
                throw new IllegalArgumentException("A refused key has its ID and its refusal");
            }
        }
    }

    /**
     * How a provider first refused a key when a model was called with it (point 53-5-4): when, and the status it
     * answered with, never what it said, which may quote the key.
     */
    record Refusal(Instant at, int status) {

        /** @throws IllegalArgumentException for a time that is missing, or a status that is no 4xx */
        public Refusal {
            if (at == null) {
                throw new IllegalArgumentException("A refusal has its time");
            }
            checkStatus(status);
        }

        /** @throws IllegalArgumentException for a status that is no 4xx, as a provider refuses a key with none other */
        public static void checkStatus(int status) {
            if (status < 400 || status > 499) {
                throw new IllegalArgumentException("A provider refuses a key with a 4xx, not " + status);
            }
        }
    }
}
