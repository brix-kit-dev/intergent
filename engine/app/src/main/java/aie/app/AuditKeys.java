package aie.app;

import aie.adapters.secretsenv.EnvironmentSecrets;
import aie.ports.SecretPort;
import java.security.MessageDigest;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The audit's master key (M3-5-3), which wraps each tenant's audit key: ENGINE_AUDIT_MASTER_KEY, 32 random bytes in
 * base64, the way {@code openssl rand -base64 32} writes them, read through {@link SecretPort}. The api refuses to
 * start without it, since it keeps the HMACs of every sensitive call. A refusal names the variable and never shows its
 * value, because the message goes to the log.
 *
 * <p>While the master key changes (point 73), ENGINE_AUDIT_PREVIOUS_MASTER_KEY holds the one before it, which then opens the
 * keys it wrapped and wraps none, until {@code admin rewrap-audit-keys} has wrapped them again with the new one.
 */
final class AuditKeys {

    /** The master key's setting, which an operator sets as ENGINE_AUDIT_MASTER_KEY. */
    static final String MASTER_KEY = "engine.audit.master.key";
    /** The master key before it, which an operator sets as ENGINE_AUDIT_PREVIOUS_MASTER_KEY only while it changes. */
    static final String PREVIOUS_MASTER_KEY = "engine.audit.previous.master.key";
    /** AES-256: the master key wraps the tenants' keys with it. */
    static final int MASTER_KEY_BYTES = 32;

    private AuditKeys() {
    }

    /** @throws IllegalArgumentException when the key is missing, not base64, or not 32 bytes */
    static byte[] masterKey(SecretPort secrets) {
        byte[] key = secrets.secret(MASTER_KEY).orElseThrow(() -> new IllegalArgumentException(
                EnvironmentSecrets.variable(MASTER_KEY) + " is required. " + SessionKeys.HOW_TO_MAKE_ONE));
        holds32Bytes(MASTER_KEY, key);
        return key;
    }

    /**
     * The master key before the master key, or null without one. It differs from the master key, and from the model keys'
     * master key, so that one key that leaks does not open what the other keeps.
     *
     * @param modelKeysMasterKey null for {@code admin rewrap-audit-keys}, which is not given it
     * @throws IllegalArgumentException when the key is not base64, not 32 bytes, the master key, or the model keys' master key
     */
    static byte @Nullable [] previousMasterKey(SecretPort secrets, byte[] masterKey, byte @Nullable [] modelKeysMasterKey) {
        Optional<byte[]> given = secrets.secret(PREVIOUS_MASTER_KEY);
        if (given.isEmpty()) {
            return null;
        }
        byte[] key = given.get();
        holds32Bytes(PREVIOUS_MASTER_KEY, key);
        if (MessageDigest.isEqual(key, masterKey)) {
            throw new IllegalArgumentException(EnvironmentSecrets.variable(PREVIOUS_MASTER_KEY) + " is the same as "
                    + EnvironmentSecrets.variable(MASTER_KEY) + ". It holds the master key before that one, and only while "
                    + "admin rewrap-audit-keys wraps the keys it wrapped again.");
        }
        if (modelKeysMasterKey != null && MessageDigest.isEqual(key, modelKeysMasterKey)) {
            throw new IllegalArgumentException(EnvironmentSecrets.variable(PREVIOUS_MASTER_KEY) + " must differ from "
                    + EnvironmentSecrets.variable(ModelKeysMaster.MASTER_KEY) + ", so that one key that leaks does not open what the "
                    + "other keeps. " + SessionKeys.HOW_TO_MAKE_ONE);
        }
        return key;
    }

    private static void holds32Bytes(String name, byte[] key) {
        if (key.length != MASTER_KEY_BYTES) {
            throw new IllegalArgumentException(EnvironmentSecrets.variable(name) + " must hold " + MASTER_KEY_BYTES
                    + " bytes, and this one holds " + key.length + ". " + SessionKeys.HOW_TO_MAKE_ONE);
        }
    }
}
