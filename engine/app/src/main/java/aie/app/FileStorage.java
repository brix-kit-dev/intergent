package aie.app;

import aie.adapters.blobs3.S3Blobs;
import aie.ports.SecretPort;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;

/**
 * Where a role keeps the files that hosts upload (point 170), from its settings. Both the api and the worker need it. What
 * Amazon's storage signs with besides, its library reads itself, from AWS's own variable.
 */
final class FileStorage {

    static final String ENDPOINT = "engine.files.endpoint";
    static final String BUCKET = "engine.files.bucket";
    static final String ACCESS_KEY = "engine.files.access.key";
    /** In Base64, as every secret is. */
    static final String SECRET_KEY = "engine.files.secret.key";

    private FileStorage() {
    }

    /** A setting that is missing, or an address that is none, refuses startup by the variable an operator sets. */
    static S3Blobs.Settings settings(RoleSettings settings, SecretPort secrets) {
        return new S3Blobs.Settings(endpoint(settings.required(ENDPOINT)), settings.required(BUCKET).strip(),
                settings.required(ACCESS_KEY).strip(),
                new String(secrets.secret(SECRET_KEY).orElseThrow(() -> new IllegalArgumentException(
                        RoleSettings.variable(SECRET_KEY) + " is required")), StandardCharsets.UTF_8).strip());
    }

    private static URI endpoint(String given) {
        try {
            URI endpoint = new URI(given.strip());
            boolean web = "https".equalsIgnoreCase(endpoint.getScheme()) || "http".equalsIgnoreCase(endpoint.getScheme());
            if (web && endpoint.getHost() != null && endpoint.getRawUserInfo() == null) {
                return endpoint;
            }
        } catch (URISyntaxException notAnAddress) {
            // Refused below, with the rule, and without what was given, which may hold a password.
        }
        throw new IllegalArgumentException(RoleSettings.variable(ENDPOINT) + " must be an http or https address with a host and no password");
    }
}
