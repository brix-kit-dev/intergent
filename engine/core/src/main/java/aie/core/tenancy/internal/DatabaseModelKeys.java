package aie.core.tenancy.internal;

import aie.core.Ids;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ModelKey;
import aie.core.tenancy.api.ModelKeys;
import aie.ports.DatabasePort;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * {@link ModelKeys} on the database (ADR-0002 decision 4). Each key is sealed with AES-256-GCM by the master key, which
 * the engine is given from outside, so the database never holds a key it could use by itself. The sealing is bound to
 * the key's tenant, application, provider and row, so a sealed key moved to another row does not open. It works in the
 * caller's tenant transaction, so row-level security hides other tenants' keys, and the statements name the caller's
 * application, which hides the tenant's other applications.
 */
public final class DatabaseModelKeys implements ModelKeys {

    /** The master key's length: AES-256. */
    public static final int MASTER_KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();
    /** An adapter's name in a region pack, as the table takes it. */
    private static final Pattern PROVIDER = Pattern.compile("[a-z][a-z0-9-]{0,31}");
    private static final Pattern VERSION = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

    /**
     * Holds the application's row until the transaction ends, so two changes to its keys happen one after the other: the
     * second then sees the key the first placed, and ends it. Row-level security hides the applications of other
     * tenants, so one of them gives no row.
     */
    private static final String HOLD_APPLICATION = """
            SELECT application_id FROM tenancy_applications WHERE application_id = ? FOR NO KEY UPDATE
            """;
    /** Wipes the key in use and ends its row, which stays with what it may show. */
    private static final String END = """
            UPDATE tenancy_model_keys SET master_key_id = NULL, sealed = NULL, ended_at = now()
            WHERE application_id = ? AND provider = ? AND ended_at IS NULL
            """;
    private static final String ADD = """
            INSERT INTO tenancy_model_keys (model_key_id, tenant_id, application_id, provider, last4, master_key_id, sealed,
                attested_version, attested_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            RETURNING created_at
            """;
    private static final String LIST = """
            SELECT model_key_id, provider, last4, created_at FROM tenancy_model_keys
            WHERE application_id = ? AND ended_at IS NULL
            ORDER BY provider
            """;
    private static final String FIND = """
            SELECT model_key_id, master_key_id, sealed FROM tenancy_model_keys
            WHERE application_id = ? AND provider = ? AND ended_at IS NULL
            """;

    private final DatabasePort database;
    private final SecretKeySpec master;
    private final String masterKeyId;

    /** @throws IllegalArgumentException for a master key that is not 32 bytes */
    public DatabaseModelKeys(DatabasePort database, byte[] masterKey) {
        if (masterKey == null || masterKey.length != MASTER_KEY_BYTES) {
            throw new IllegalArgumentException("The model keys' master key holds " + MASTER_KEY_BYTES + " bytes");
        }
        this.database = database;
        this.master = new SecretKeySpec(masterKey.clone(), "AES");
        this.masterKeyId = idOf(masterKey);
    }

    /** A master key's ID: the first 8 bytes of its SHA-256, in hex, as the audit's master key's is made. */
    private static String idOf(byte[] masterKey) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(masterKey), 0, 8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("This Java has no SHA-256", e);
        }
    }

    @Override
    public PlacedKey place(Owner caller, String provider, ModelKey key, String attestedVersion) {
        // Neither value is echoed, in case a caller sent a key in its place.
        if (provider == null || !PROVIDER.matcher(provider).matches()) {
            throw new IllegalArgumentException("A provider is named after the adapter of its models, such as anthropic: 1 to 32 "
                    + "lower-case letters, digits and -, starting with a letter");
        }
        if (!isDate(attestedVersion)) {
            throw new IllegalArgumentException("An attestation's version is a date such as 2026-12-08");
        }
        key.notAnApiKey().ifPresent(kind -> {
            throw new IllegalArgumentException("Only an API key is placed, not " + kind.description());
        });
        String modelKeyId = Ids.next("mkey");
        String sealed = seal(caller.tenantId(), caller.applicationId(), provider, modelKeyId, key);
        Instant createdAt = database.inTenantTx(caller.tenantId(), tx -> {
            if (tx.query(HOLD_APPLICATION, row -> row.string("application_id"), caller.applicationId()).isEmpty()) {
                return Optional.<Instant>empty();
            }
            tx.update(END, caller.applicationId(), provider);
            return Optional.of(tx.query(ADD, row -> row.time("created_at"), modelKeyId, caller.tenantId(),
                    caller.applicationId(), provider, key.last4(), masterKeyId, sealed, attestedVersion, caller.keyId()).getFirst());
        }).orElseThrow(() -> new IllegalStateException(
                "Application " + caller.applicationId() + " does not exist in tenant " + caller.tenantId()));
        return new PlacedKey(modelKeyId, provider, key.last4(), createdAt);
    }

    @Override
    public boolean remove(Owner caller, String provider) {
        return database.inTenantTx(caller.tenantId(), tx -> {
            tx.query(HOLD_APPLICATION, row -> row.string("application_id"), caller.applicationId());
            return tx.update(END, caller.applicationId(), provider) == 1;
        });
    }

    @Override
    public List<PlacedKey> list(Owner caller) {
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(LIST, row -> new PlacedKey(row.string("model_key_id"),
                row.string("provider"), row.string("last4"), row.time("created_at")), caller.applicationId()));
    }

    @Override
    public Optional<ModelKey> open(String tenantId, String applicationId, String provider) {
        return database.inTenantTx(tenantId, tx -> tx.query(FIND, row -> unseal(tenantId, applicationId, provider,
                row.string("model_key_id"), row.string("master_key_id"), row.string("sealed")), applicationId, provider))
                .stream().findFirst();
    }

    private static boolean isDate(String version) {
        if (version == null || !VERSION.matcher(version).matches()) {
            return false;
        }
        try {
            LocalDate.parse(version);
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /** The nonce, then the key encrypted, then the tag, in base64. */
    private String seal(String tenantId, String applicationId, String provider, String modelKeyId, ModelKey key) {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        byte[] plain = key.reveal().getBytes(StandardCharsets.US_ASCII);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, master, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(boundTo(tenantId, applicationId, provider, modelKeyId));
            byte[] sealed = cipher.doFinal(plain);
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + sealed.length).put(nonce).put(sealed).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("The model key " + modelKeyId + " could not be sealed", e);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private ModelKey unseal(String tenantId, String applicationId, String provider, String modelKeyId, String sealedBy,
            String sealed) {
        if (!masterKeyId.equals(sealedBy)) {
            throw new IllegalStateException("The model key " + modelKeyId + " of application " + applicationId
                    + " was sealed by the master key " + sealedBy + ", not by this one, " + masterKeyId);
        }
        byte[] bytes = Base64.getDecoder().decode(sealed);
        byte[] plain = null;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, master, new GCMParameterSpec(TAG_BITS, bytes, 0, NONCE_BYTES));
            cipher.updateAAD(boundTo(tenantId, applicationId, provider, modelKeyId));
            plain = cipher.doFinal(bytes, NONCE_BYTES, bytes.length - NONCE_BYTES);
            return ModelKey.of(new String(plain, StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("The model key " + modelKeyId + " of application " + applicationId
                    + " does not open with the master key", e);
        } finally {
            if (plain != null) {
                Arrays.fill(plain, (byte) 0);
            }
        }
    }

    /** What a sealed key is bound to: its purpose, tenant, application, provider and row. */
    private static byte[] boundTo(String tenantId, String applicationId, String provider, String modelKeyId) {
        return String.join("\0", "model-key", tenantId, applicationId, provider, modelKeyId).getBytes(StandardCharsets.UTF_8);
    }
}
