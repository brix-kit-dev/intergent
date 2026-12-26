package aie.core.tenancy.api;

import java.util.List;
import java.util.function.Consumer;

/** Opens tenants and applications. Only the admin role does this, never the public API (blueprint 6.3). */
public interface Provisioning {

    /**
     * Creates a tenant in this cell and returns its ID. The parent may live in another database or cell, so it is not
     * checked; pass null for a tenant without one.
     */
    String createTenant(String cellCode, String parentTenantId);

    /** Creates an application of the tenant, locked to the current API version, and returns its ID. */
    String createApplication(String tenantId, String environment, String defaultDataClass);

    /** Issues a key for an application of the tenant. The key itself comes back this once and is stored nowhere. */
    IssuedKey createKey(String tenantId, String applicationId);

    /**
     * Revokes every key of the application that works. This stops whoever has a leaked key and makes others with it faster than
     * they can be revoked one by one: none of its keys works after, not even one that was being made meanwhile.
     * {@link #createKey} then issues the next first one. A key of the tenant above can go on making keys for the application,
     * so when that one has leaked, its own application comes first.
     *
     * @param revoked gets the ID of each once it works no more, so they are known although a later step fails. Another call
     *     then goes on with the rest
     */
    void revokeKeys(String tenantId, String applicationId, Consumer<String> revoked);

    /**
     * Issues a site key for an application of the tenant, for browsers on these origins only. Like an API key, it comes
     * back this once and only its hash is stored.
     *
     * @throws IllegalArgumentException when an origin is not one a site key may list, see {@link SiteKeys#origins}
     */
    IssuedKey createSiteKey(String tenantId, String applicationId, List<String> origins);

    /** Revokes a site key of the tenant. False when the tenant has no such key, or it was revoked before. */
    boolean revokeSiteKey(String tenantId, String siteKeyId);

    /** Whether the tenant lives in this database, so that a mistyped ID is caught before anything is set for it. */
    boolean hasTenant(String tenantId);

    /** Whether the tenant has this application, so that a mistyped ID, or another tenant's, is caught too. */
    boolean hasApplication(String tenantId, String applicationId);

    /** The ID names the key from then on. The key is what the host keeps. */
    record IssuedKey(String keyId, String key) {
    }
}
