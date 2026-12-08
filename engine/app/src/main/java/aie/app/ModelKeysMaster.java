package aie.app;

import aie.adapters.secretsenv.EnvironmentSecrets;
import aie.core.tenancy.internal.DatabaseModelKeys;
import aie.ports.SecretPort;
import java.security.MessageDigest;

/**
 * The master key of the applications' own model keys (point 53-2-1, ADR-0002 decision 4): ENGINE_MODEL_KEYS_MASTER_KEY,
 * 32 random bytes in base64, the way {@code openssl rand -base64 32} writes them, read through {@link SecretPort}. It
 * seals every key a tenant places, so the api refuses to start without it. It must differ from the audit's master key,
 * so that one key that leaks does not open what the other keeps. A refusal names the variable and never shows its value,
 * because the message goes to the log.
 */
final class ModelKeysMaster {

    /** The master key's setting, which an operator sets as ENGINE_MODEL_KEYS_MASTER_KEY. */
    static final String MASTER_KEY = "engine.model.keys.master.key";

    private ModelKeysMaster() {
    }

    /** @throws IllegalArgumentException when the key is missing, not base64, not 32 bytes, or the audit's master key */
    static byte[] masterKey(SecretPort secrets, byte[] auditMasterKey) {
        String variable = EnvironmentSecrets.variable(MASTER_KEY);
        byte[] key = secrets.secret(MASTER_KEY).orElseThrow(() -> new IllegalArgumentException(variable + " is required. "
                + SessionKeys.HOW_TO_MAKE_ONE));
        if (key.length != DatabaseModelKeys.MASTER_KEY_BYTES) {
            throw new IllegalArgumentException(variable + " must hold " + DatabaseModelKeys.MASTER_KEY_BYTES
                    + " bytes, and this one holds " + key.length + ". " + SessionKeys.HOW_TO_MAKE_ONE);
        }
        if (MessageDigest.isEqual(key, auditMasterKey)) {
            throw new IllegalArgumentException(variable + " must differ from " + EnvironmentSecrets.variable(AuditKeys.MASTER_KEY)
                    + ", so that one key that leaks does not open what the other keeps. " + SessionKeys.HOW_TO_MAKE_ONE);
        }
        return key;
    }
}
