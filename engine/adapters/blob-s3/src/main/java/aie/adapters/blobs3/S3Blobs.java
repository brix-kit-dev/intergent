package aie.adapters.blobs3;

import aie.ports.BlobException;
import aie.ports.BlobPort;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

/**
 * Files in a bucket of any storage that speaks S3 (blueprint 14), through Amazon's own library. A file's key is its tenant's
 * ID and its name, so that a tenant's files stand together. The bucket is there before the engine: whoever sets the storage
 * up makes it, and says there who may read it, that it is encrypted, and how long it keeps what was removed.
 */
public final class S3Blobs implements BlobPort, AutoCloseable {

    /** Both become part of a key, where a slash or a dot would lead somewhere else. */
    private static final Pattern PART = Pattern.compile("[A-Za-z0-9_]{1,100}");
    private static final Duration CONNECT = Duration.ofSeconds(5);
    /** Between two pieces of an answer, and until the storage has kept a whole file. */
    private static final Duration SILENCE = Duration.ofSeconds(30);
    /** With its tries. The largest file, 50 MB, takes 4 seconds at 100 Mbit/s. */
    private static final Duration WHOLE_CALL = Duration.ofMinutes(2);

    private final S3Client client;
    private final String bucket;
    private final BooleanSupplier insideTx;

    /**
     * @param insideTx whether the calling thread is inside a database transaction, where nothing outside is called (A-14)
     * @throws IllegalArgumentException when something is missing that Amazon's library reads from its own variables. It says which
     */
    public S3Blobs(Settings settings, BooleanSupplier insideTx) {
        this.bucket = settings.bucket();
        this.insideTx = insideTx;
        this.client = client(settings);
    }

    private static S3Client client(Settings settings) {
        S3ClientBuilder builder = S3Client.builder()
                .endpointOverride(settings.endpoint())
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(settings.accessKey(), settings.secretKey())))
                // The bucket in the path and not in the host's name, which every storage but Amazon's would need a name server for.
                .forcePathStyle(true)
                // Checksums that only Amazon's own storage is sure to know are left out where S3 does not ask for them.
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClient(UrlConnectionHttpClient.builder().connectionTimeout(CONNECT).socketTimeout(SILENCE).build())
                .overrideConfiguration(all -> all.apiCallTimeout(WHOLE_CALL));
        try {
            return builder.build();
        } catch (SdkClientException e) {
            throw new IllegalArgumentException("the storage of files cannot be used: " + e.getMessage(), e);
        }
    }

    /**
     * Where the files are.
     *
     * @param endpoint the storage's address
     */
    public record Settings(URI endpoint, String bucket, String accessKey, String secretKey) {

        /** Without the keys, as it may come into a log. */
        @Override
        public String toString() {
            return "Settings[endpoint=" + endpoint + ", bucket=" + bucket + "]";
        }
    }

    @Override
    public void put(String tenantId, String name, Path file) {
        String key = key(tenantId, name);
        called("keep", () -> client.putObject(to -> to.bucket(bucket).key(key), RequestBody.fromFile(file)));
    }

    @Override
    public Optional<InputStream> open(String tenantId, String name) {
        String key = key(tenantId, name);
        return called("open", () -> {
            try {
                return Optional.of(client.getObject(from -> from.bucket(bucket).key(key)));
            } catch (NoSuchKeyException e) {
                return Optional.empty();
            }
        });
    }

    @Override
    public void remove(String tenantId, String name) {
        String key = key(tenantId, name);
        called("remove", () -> client.deleteObject(at -> at.bucket(bucket).key(key)));
    }

    @Override
    public void close() {
        client.close();
    }

    private static String key(String tenantId, String name) {
        if (!PART.matcher(tenantId).matches() || !PART.matcher(name).matches()) {
            throw new IllegalArgumentException("A file's tenant and its name have letters, digits and underscores alone");
        }
        return tenantId + "/" + name;
    }

    private <T> T called(String what, Supplier<T> call) {
        if (insideTx.getAsBoolean()) {
            throw new IllegalStateException("A-14: the storage of files was called inside a database transaction");
        }
        try {
            return call.get();
        } catch (SdkException e) {
            throw new BlobException("The storage of files could not " + what + " a file", e);
        }
    }
}
