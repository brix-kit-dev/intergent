package aie.core.tenancy.api;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import java.time.Instant;
import java.util.List;

/**
 * What an application does with its own keys through the public API (blueprint 6.3). The first key comes from admin
 * instead, through {@link Provisioning}.
 */
public interface ApiKeyManagement {

    /**
     * Creates another key for the caller's application, with the application's environment and the tenant's cell.
     * Old and new keys work side by side, which is how a key is rotated. The name may be null, and so may the expiry,
     * for a key that works until it is revoked.
     *
     * @throws IllegalArgumentException for a name that holds a NUL, which the database cannot store
     * @throws KeyStoppedException when the caller's own key was revoked, or expired, after its request was let in: a body may
     *     take its time to come, and a leaked key that was stopped must leave no other behind
     */
    CreatedKey create(Owner caller, String name, Instant expiresAt);

    /** The caller's own key works no more, though it did when its request came in. */
    final class KeyStoppedException extends RuntimeException {

        public KeyStoppedException(String keyId) {
            super("The key " + keyId + " no longer works, so it creates no other");
        }
    }

    /**
     * Revokes a key of the caller's application from this moment on, the caller's own key included, and the last one
     * too: a leaked key must always be stoppable. Returns false when the application has no such key in use, so a key of
     * another application or tenant reads as missing, and so does one already revoked or expired.
     */
    boolean revoke(Owner caller, String keyId);

    /**
     * The keys of the caller's application that work, newest first, so none that is revoked or expired: at most
     * {@code limit} of them, from the newest, or from the one after the key ID {@code after} when it is not null.
     */
    List<WorkingKey> list(Owner caller, int limit, String after);

    /**
     * A key that works, without the key itself. {@code createdBy} is the ID of the key that created it, of the caller's
     * tenant or of the one above it, or null for a key from admin. The name and the expiry may be null.
     */
    record WorkingKey(String keyId, String name, String createdBy, Instant createdAt, Instant expiresAt) {
    }

    /**
     * The key itself comes back this once and is stored nowhere; the ID names the key from then on. The name and the
     * expiry may be null.
     */
    record CreatedKey(String keyId, String key, String name, Instant createdAt, Instant expiresAt) {
    }
}
