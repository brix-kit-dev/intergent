package aie.core.tenancy.internal;

import aie.core.DatabaseBusy;
import aie.core.Ids;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ModelKey;
import aie.core.tenancy.api.ModelKeys;
import aie.ports.DatabasePort;
import aie.ports.Row;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link ModelKeys} on the database (ADR-0002 decision 4). Each key is sealed with AES-256-GCM by the master key, which
 * the engine is given from outside, so the database never holds a key it could use by itself. The sealing is bound to
 * the key's tenant, application, provider and row, so a sealed key moved to another row does not open. It works in the
 * caller's tenant transaction, so row-level security hides other tenants' keys, and the statements name the caller's
 * application, which hides the tenant's other applications.
 *
 * <p>The master key can change (point 53-3). While it does, the one before it is given too: it opens the keys it sealed
 * and seals none, until {@link #rewrap()} has sealed each of them again with the master key.
 *
 * <p>A key that its provider refused keeps when, and with which status (point 53-5-4-2). It stays sealed, but {@link
 * #read} does not open it.
 */
public final class DatabaseModelKeys implements ModelKeys {

    private static final Logger LOG = LoggerFactory.getLogger(DatabaseModelKeys.class);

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
    /** The tasks the application chose models for, while it has no key in use, so that its choices count no more. */
    private static final String IDLE_CHOICES = """
            SELECT task FROM tenancy_model_choices c WHERE c.application_id = ?
                AND NOT EXISTS (SELECT 1 FROM tenancy_model_keys k WHERE k.application_id = c.application_id AND k.ended_at IS NULL)
            ORDER BY task
            """;
    private static final String ADD = """
            INSERT INTO tenancy_model_keys (model_key_id, tenant_id, application_id, provider, last4, master_key_id, sealed,
                attested_version, attested_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            RETURNING created_at
            """;
    private static final String LIST = """
            SELECT model_key_id, provider, last4, created_at, refused_at, refused_status FROM tenancy_model_keys
            WHERE application_id = ? AND ended_at IS NULL
            ORDER BY provider
            """;
    private static final String PROVIDERS = """
            SELECT provider FROM tenancy_model_keys WHERE application_id = ? AND ended_at IS NULL
            """;
    private static final String FIND = """
            SELECT model_key_id, master_key_id, sealed, refused_at, refused_status FROM tenancy_model_keys
            WHERE application_id = ? AND provider = ? AND ended_at IS NULL
            """;
    /**
     * Notes a key's first refusal while it is in use (point 53-5-4-2). Of two at once, the second UPDATE waits for the
     * first, and then finds the key refused already.
     */
    private static final String MARK_REFUSED = """
            UPDATE tenancy_model_keys SET refused_at = now(), refused_status = ?
            WHERE model_key_id = ? AND application_id = ? AND ended_at IS NULL AND refused_at IS NULL
            """;
    /**
     * The tenants with a key in use that another master key sealed, from the system function of tenancy's V17. Rewrapping
     * goes tenant by tenant, each in a transaction of its own (blueprint 7.6).
     */
    private static final String TENANTS_TO_REWRAP = "SELECT tenant_id FROM tenancy_find_tenants_to_rewrap(?)";
    /** The tenant's keys in use that another master key sealed. */
    private static final String SEALED_BY_ANOTHER = """
            SELECT model_key_id, application_id, provider, master_key_id, sealed FROM tenancy_model_keys
            WHERE ended_at IS NULL AND master_key_id <> ?
            ORDER BY model_key_id
            """;
    /**
     * Seals a key again, unless it was replaced or removed since it was read: the UPDATE waits for a placement that holds
     * the row, and then finds the row ended.
     */
    private static final String RESEAL = """
            UPDATE tenancy_model_keys SET master_key_id = ?, sealed = ?
            WHERE model_key_id = ? AND master_key_id = ? AND ended_at IS NULL
            """;

    private final DatabasePort database;
    private final SecretKeySpec master;
    private final String masterKeyId;
    /** The master key before this one, and its ID, or null without one. */
    private final SecretKeySpec previous;
    private final String previousKeyId;

    /** @throws IllegalArgumentException for a master key that is not 32 bytes */
    public DatabaseModelKeys(DatabasePort database, byte[] masterKey) {
        this(database, masterKey, null);
    }

    /**
     * With the master key before this one, which opens the keys it sealed until {@link #rewrap()} seals them again. Every
     * key placed is sealed by the master key.
     *
     * @param previousMasterKey the master key before this one, or null without one
     * @throws IllegalArgumentException for a master key that is not 32 bytes, or a previous one that is not or is the same
     */
    public DatabaseModelKeys(DatabasePort database, byte[] masterKey, byte[] previousMasterKey) {
        if (masterKey == null || masterKey.length != MASTER_KEY_BYTES) {
            throw new IllegalArgumentException("The model keys' master key holds " + MASTER_KEY_BYTES + " bytes");
        }
        if (previousMasterKey != null && previousMasterKey.length != MASTER_KEY_BYTES) {
            throw new IllegalArgumentException("The model keys' previous master key holds " + MASTER_KEY_BYTES + " bytes");
        }
        if (previousMasterKey != null && MessageDigest.isEqual(previousMasterKey, masterKey)) {
            throw new IllegalArgumentException("The model keys' previous master key is the master key itself");
        }
        this.database = database;
        this.master = new SecretKeySpec(masterKey.clone(), "AES");
        this.masterKeyId = idOf(masterKey);
        this.previous = previousMasterKey == null ? null : new SecretKeySpec(previousMasterKey.clone(), "AES");
        this.previousKeyId = previousMasterKey == null ? null : idOf(previousMasterKey);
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

    /**
     * The removal is kept in a transaction of its own. Then the log tells of an application left with no key in use while
     * it chose models for a task, as its choices count no more then (point 53-7-2), as {@link #tellOfIdleChoices} reads.
     */
    @Override
    public boolean remove(Owner caller, String provider) {
        boolean removed = database.inTenantTx(caller.tenantId(), tx -> {
            tx.query(HOLD_APPLICATION, row -> row.string("application_id"), caller.applicationId());
            return tx.update(END, caller.applicationId(), provider) == 1;
        });
        if (removed) {
            tellOfIdleChoices(caller, provider);
        }
        return removed;
    }

    /**
     * Logs the tasks that the application chose models for, when it has no key in use, once a removal is kept: in a
     * transaction after the removal's, so that the removal never fails of it, as it would of a table that a migration
     * holds. One that fails leaves a WARN in place of the line, and the key stays removed: one line with no stack trace when
     * the database is busy, as that is no fault of the engine's (point 82).
     */
    private void tellOfIdleChoices(Owner caller, String provider) {
        List<String> tasks;
        try {
            tasks = database.inTenantTx(caller.tenantId(), tx -> tx.query(IDLE_CHOICES, row -> row.string("task"),
                    caller.applicationId()));
        } catch (RuntimeException e) {
            String line = "The application {} removed its key for {}, but whether it chose models that answer none of its"
                    + " questions now could not be read, so the log does not tell";
            if (DatabaseBusy.causes(e)) {
                LOG.warn(line + ": {}", caller.applicationId(), provider, e.toString());
            } else {
                LOG.warn(line, caller.applicationId(), provider, e);
            }
            return;
        }
        if (!tasks.isEmpty()) {
            LOG.info("The application {} removed its key for {} and has no key of its own in use now, so the models it chose for"
                    + " {} answer none of its questions: the route's models do, with the platform's keys, until it places a key"
                    + " again", caller.applicationId(), provider, tasks);
        }
    }

    @Override
    public List<PlacedKey> list(Owner caller) {
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(LIST, row -> new PlacedKey(row.string("model_key_id"),
                row.string("provider"), row.string("last4"), row.time("created_at"), refusal(row)),
                caller.applicationId()));
    }

    /** The gateway asks it for a request that comes, which a busy database turns away, so it does not go on trying. */
    @Override
    public Set<String> providersInUse(String tenantId, String applicationId) {
        return Set.copyOf(database.inTenantTx(tenantId, tx -> tx.query(PROVIDERS, row -> row.string("provider"), applicationId)));
    }

    /** The gateway reads it for an answer it has taken on, so it goes on trying a busy database (point 82). */
    @Override
    public Optional<InUse> read(String tenantId, String applicationId, String provider) {
        return read(tenantId, applicationId, provider, DatabasePort.UNDER_WAY);
    }

    @Override
    public Optional<InUse> read(String tenantId, String applicationId, String provider, Duration trying) {
        return database.inTenantTx(tenantId, trying, tx -> tx.query(FIND,
                row -> inUse(tenantId, applicationId, provider, row), applicationId, provider)).stream().findFirst();
    }

    @Override
    public boolean markRefused(String tenantId, String applicationId, String modelKeyId, int status) {
        Refusal.checkStatus(status);
        return database.inTenantTx(tenantId, DatabasePort.UNDER_WAY,
                tx -> tx.update(MARK_REFUSED, status, modelKeyId, applicationId) == 1);
    }

    /** A key in use as its row keeps it: refused, which is not opened, or opened. */
    private InUse inUse(String tenantId, String applicationId, String provider, Row row) {
        String modelKeyId = row.string("model_key_id");
        Refusal refusal = refusal(row);
        if (refusal != null) {
            return new Refused(modelKeyId, refusal);
        }
        return new Opened(modelKeyId, unseal(tenantId, applicationId, provider, modelKeyId, row.string("master_key_id"),
                row.string("sealed")));
    }

    /** How the provider first refused the row's key, or null while it has not; the table keeps both or neither. */
    private static Refusal refusal(Row row) {
        Instant at = row.time("refused_at");
        return at == null ? null : new Refusal(at, Math.toIntExact(row.number("refused_status")));
    }

    /**
     * Seals every key in use that the previous master key sealed again with the master key, tenant by tenant, so that the
     * previous one can go (point 53-3). A key that another master key sealed is left as it is, and counted. Run again, it
     * finds nothing more to do. A key that its application replaces or removes meanwhile is not sealed again.
     *
     * @throws IllegalStateException for a key that does not open with the previous master key, whose ID it carries
     */
    public Rewrapped rewrap() {
        List<String> tenants = database.inSystemTx("tenants to rewrap",
                tx -> tx.query(TENANTS_TO_REWRAP, row -> row.string("tenant_id"), masterKeyId));
        int keys = 0;
        int tenantsRewrapped = 0;
        Map<String, Integer> left = new TreeMap<>();
        for (String tenantId : tenants) {
            TenantRewrap rewrapped = database.inTenantTx(tenantId, tx -> {
                int sealedAgain = 0;
                Map<String, Integer> notOpened = new TreeMap<>();
                for (Sealed key : tx.query(SEALED_BY_ANOTHER, row -> new Sealed(row.string("model_key_id"),
                        row.string("application_id"), row.string("provider"), row.string("master_key_id"), row.string("sealed")),
                        masterKeyId)) {
                    if (!key.sealedBy().equals(previousKeyId)) {
                        notOpened.merge(key.sealedBy(), 1, Integer::sum);
                        continue;
                    }
                    ModelKey opened = unseal(tenantId, key.applicationId(), key.provider(), key.modelKeyId(), key.sealedBy(),
                            key.sealed());
                    sealedAgain += tx.update(RESEAL, masterKeyId, seal(tenantId, key.applicationId(), key.provider(),
                            key.modelKeyId(), opened), key.modelKeyId(), key.sealedBy());
                }
                return new TenantRewrap(sealedAgain, notOpened);
            });
            keys += rewrapped.keys();
            tenantsRewrapped += rewrapped.keys() > 0 ? 1 : 0;
            rewrapped.left().forEach((sealedBy, count) -> left.merge(sealedBy, count, Integer::sum));
        }
        return new Rewrapped(masterKeyId, previousKeyId, keys, tenantsRewrapped, left);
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
        SecretKeySpec opener = sealer(applicationId, modelKeyId, sealedBy);
        byte[] bytes = Base64.getDecoder().decode(sealed);
        byte[] plain = null;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, opener, new GCMParameterSpec(TAG_BITS, bytes, 0, NONCE_BYTES));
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

    /** The master key that sealed a key, by the ID its row keeps: this one, or the one before it. */
    private SecretKeySpec sealer(String applicationId, String modelKeyId, String sealedBy) {
        if (masterKeyId.equals(sealedBy)) {
            return master;
        }
        if (previousKeyId != null && previousKeyId.equals(sealedBy)) {
            return previous;
        }
        throw new IllegalStateException("The model key " + modelKeyId + " of application " + applicationId
                + " was sealed by the master key " + sealedBy + ", not by this one, " + masterKeyId
                + (previousKeyId == null ? "" : ", nor by the previous one, " + previousKeyId));
    }

    /** What a sealed key is bound to: its purpose, tenant, application, provider and row. */
    private static byte[] boundTo(String tenantId, String applicationId, String provider, String modelKeyId) {
        return String.join("\0", "model-key", tenantId, applicationId, provider, modelKeyId).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * What {@link #rewrap()} did: how many keys it sealed again with the master key, of how many tenants, and how many it
     * left sealed by each master key it was not given, by that key's ID.
     *
     * @param previousMasterKeyId the ID of the master key before this one, or null without one
     */
    public record Rewrapped(String masterKeyId, String previousMasterKeyId, int keys, int tenants, Map<String, Integer> left) {

        public Rewrapped {
            left = Collections.unmodifiableMap(new TreeMap<>(left));
        }

        /** How many keys are left sealed by a master key that was not given. */
        public int leftKeys() {
            return left.values().stream().mapToInt(Integer::intValue).sum();
        }
    }

    /** One tenant's part of a rewrap. */
    private record TenantRewrap(int keys, Map<String, Integer> left) {
    }

    /** A key in use as its row keeps it, sealed. */
    private record Sealed(String modelKeyId, String applicationId, String provider, String sealedBy, String sealed) {
    }
}
