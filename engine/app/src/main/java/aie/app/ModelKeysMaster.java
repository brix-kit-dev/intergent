package aie.app;

import aie.adapters.secretsenv.EnvironmentSecrets;
import aie.core.tenancy.internal.DatabaseModelKeys;
import aie.ports.SecretPort;
import java.security.MessageDigest;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The master key of the applications' own model keys (point 53-2-1, ADR-0002 decision 4): ENGINE_MODEL_KEYS_MASTER_KEY,
 * 32 random bytes in base64, the way {@code openssl rand -base64 32} writes them, read through {@link SecretPort}. It
 * seals every key a tenant places, so the api refuses to start without it. It must differ from the audit's master key,
 * so that one key that leaks does not open what the other keeps. A refusal names the variable and never shows its value,
 * because the message goes to the log.
 *
 * <p>While the master key changes (point 53-3), ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY holds the one before it, which then
 * opens the keys it sealed and seals none, until {@code admin rewrap-model-keys} has sealed them again with the new one.
 */
final class ModelKeysMaster {

    /** The master key's setting, which an operator sets as ENGINE_MODEL_KEYS_MASTER_KEY. */
    static final String MASTER_KEY = "engine.model.keys.master.key";
    /** The master key before it, which an operator sets as ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY only while it changes. */
    static final String PREVIOUS_MASTER_KEY = "engine.model.keys.previous.master.key";

    private ModelKeysMaster() {
    }

    /** @throws IllegalArgumentException when the key is missing, not base64, not 32 bytes, or the audit's master key */
    static byte[] masterKey(SecretPort secrets, byte[] auditMasterKey) {
        byte[] key = masterKey(secrets);
        apartFromTheAudits(MASTER_KEY, key, auditMasterKey);
        return key;
    }

    /**
     * The master key as {@code admin rewrap-model-keys} reads it: that command is not given the audit's master key, so it
     * cannot hold the two apart. The api, which is, refuses to start with them the same.
     *
     * @throws IllegalArgumentException when the key is missing, not base64 or not 32 bytes
     */
    static byte[] masterKey(SecretPort secrets) {
        String variable = EnvironmentSecrets.variable(MASTER_KEY);
        byte[] key = secrets.secret(MASTER_KEY).orElseThrow(() -> new IllegalArgumentException(variable + " is required. "
                + SessionKeys.HOW_TO_MAKE_ONE));
        holds32Bytes(MASTER_KEY, key);
        return key;
    }

    /**
     * The master key before the master key, or null without one. It holds 32 bytes as the master key does, and differs
     * from it; given the audit's master key, as the api is, it differs from that too.
     *
     * @param auditMasterKey null for {@code admin rewrap-model-keys}, which is not given it
     * @throws IllegalArgumentException when the key is not base64, not 32 bytes, the master key, or the audit's master key
     */
    static byte @Nullable [] previousMasterKey(SecretPort secrets, byte[] masterKey, byte @Nullable [] auditMasterKey) {
        Optional<byte[]> given = secrets.secret(PREVIOUS_MASTER_KEY);
        if (given.isEmpty()) {
            return null;
        }
        byte[] key = given.get();
        holds32Bytes(PREVIOUS_MASTER_KEY, key);
        if (MessageDigest.isEqual(key, masterKey)) {
            throw new IllegalArgumentException(EnvironmentSecrets.variable(PREVIOUS_MASTER_KEY) + " is the same as "
                    + EnvironmentSecrets.variable(MASTER_KEY) + ". It holds the master key before that one, and only while "
                    + "admin rewrap-model-keys seals the keys it sealed again.");
        }
        if (auditMasterKey != null) {
            apartFromTheAudits(PREVIOUS_MASTER_KEY, key, auditMasterKey);
        }
        return key;
    }

    private static void holds32Bytes(String name, byte[] key) {
        if (key.length != DatabaseModelKeys.MASTER_KEY_BYTES) {
            throw new IllegalArgumentException(EnvironmentSecrets.variable(name) + " must hold " + DatabaseModelKeys.MASTER_KEY_BYTES
                    + " bytes, and this one holds " + key.length + ". " + SessionKeys.HOW_TO_MAKE_ONE);
        }
    }

    private static void apartFromTheAudits(String name, byte[] key, byte[] auditMasterKey) {
        if (MessageDigest.isEqual(key, auditMasterKey)) {
            throw new IllegalArgumentException(EnvironmentSecrets.variable(name) + " must differ from "
                    + EnvironmentSecrets.variable(AuditKeys.MASTER_KEY) + ", so that one key that leaks does not open what the "
                    + "other keeps. " + SessionKeys.HOW_TO_MAKE_ONE);
        }
    }
}
