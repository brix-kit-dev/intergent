package aie.adapters.parsertika;

import aie.ports.ParserException;
import aie.ports.ParserPort;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.BodySubscribers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Files read by Apache Tika in the container of {@code deploy/parser}, which has no secrets, no way out of its network, and a
 * new environment for each file. This side trusts nothing that comes back: it takes so much of it and no more, within a time.
 */
public final class TikaParser implements ParserPort, AutoCloseable {

    private static final Duration CONNECT = Duration.ofSeconds(5);
    /** A file waits up to 30 seconds for the one before it, and is stopped after 5 minutes. */
    private static final Duration WHOLE_CALL = Duration.ofMinutes(7);
    /** As much as the container answers. */
    private static final int MOST = 32 * 1024 * 1024;

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(CONNECT).build();
    private final URI address;
    private final Duration wholeCall;

    /** @param address the container's, such as {@code http://parser:9998} */
    public TikaParser(URI address) {
        this(address, WHOLE_CALL);
    }

    TikaParser(URI address, Duration wholeCall) {
        this.address = address;
        this.wholeCall = wholeCall;
    }

    @Override
    public Parsed parse(String format, InputStream file, long size) {
        HttpRequest request = HttpRequest.newBuilder(address.resolve("/" + format))
                .PUT(BodyPublishers.fromPublisher(BodyPublishers.ofInputStream(() -> file), size))
                .build();
        CompletableFuture<HttpResponse<byte[]>> call = client.sendAsync(request, TikaParser::take);
        try {
            HttpResponse<byte[]> answer = call.get(wholeCall.toMillis(), TimeUnit.MILLISECONDS);
            String said = new String(answer.body(), StandardCharsets.UTF_8);
            return switch (answer.statusCode()) {
                case 200 -> new Parsed.Page(said);
                case 422 -> new Parsed.Refused(reason(said));
                case 503 -> new Parsed.Busy();
                default -> throw new ParserException("The parser of files answered " + answer.statusCode(), null);
            };
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ConnectException || e.getCause() instanceof HttpConnectTimeoutException) {
                return new Parsed.Absent();
            }
            throw new ParserException("The parser of files broke off", e.getCause());
        } catch (TimeoutException e) {
            throw new ParserException("The parser of files did not answer in " + wholeCall, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ParserException("The parser of files was left, as the engine stops", e);
        } finally {
            call.cancel(true);
        }
    }

    /** The container says how long each answer is, and no more than that is read. */
    private static BodySubscriber<byte[]> take(HttpResponse.ResponseInfo answer) {
        long length = answer.headers().firstValueAsLong("content-length").orElse(Long.MAX_VALUE);
        if (length > MOST) {
            throw new IllegalStateException("The answer is longer than any may be");
        }
        return BodySubscribers.ofByteArray();
    }

    private static Reason reason(String said) {
        return switch (said) {
            case "encrypted" -> Reason.ENCRYPTED;
            case "too_large" -> Reason.TOO_LARGE;
            default -> Reason.UNREADABLE;
        };
    }

    /** Ends what is under way. */
    @Override
    public void close() {
        client.shutdownNow();
    }
}
