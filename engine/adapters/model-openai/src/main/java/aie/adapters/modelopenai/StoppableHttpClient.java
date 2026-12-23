package aie.adapters.modelopenai;

import com.openai.core.RequestOptions;
import com.openai.core.http.HttpClient;
import com.openai.core.http.HttpRequest;
import com.openai.core.http.HttpResponse;
import com.openai.errors.OpenAIIoException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/**
 * The HTTP client under OpenAI's library that lets another thread stop a call before its answer has begun (V-4).
 *
 * <p>A model that thinks first sends nothing, not even its headers, until it answers. The library's own client stops
 * such a request only when the future of {@code executeAsync} is cancelled, and its synchronous calls never hand that
 * future out. So a synchronous call here goes through {@code executeAsync} too, waits for the future, and gives it to
 * the {@link Tracker} of the call on this thread first. Once the answer has begun, the future is done, and closing the
 * answer's stream stops the call instead.
 */
final class StoppableHttpClient implements HttpClient {

    /** Gets what there is to stop from another thread: the request as soon as it is under way, then its answer. */
    interface Tracker {

        void track(CompletableFuture<?> request);

        /**
         * The service has answered, and its request's future is done. The library reads the rest on the calling thread: of
         * an error that is all of its body, before the library says anything (point 84).
         */
        void answered(HttpResponse response);
    }

    /** The tracker of the call on this thread. The library calls this client on the calling thread for a synchronous call. */
    private static final ThreadLocal<Tracker> CURRENT = new ThreadLocal<>();

    private final HttpClient delegate;

    StoppableHttpClient(HttpClient delegate) {
        this.delegate = delegate;
    }

    /** Makes a call on this thread with its tracker, which gets the future of every request the call sends. */
    static <T> T tracked(Tracker tracker, Supplier<T> call) {
        CURRENT.set(tracker);
        try {
            return call.get();
        } finally {
            CURRENT.remove();
        }
    }

    @Override
    public HttpResponse execute(HttpRequest request, RequestOptions options) {
        Tracker tracker = CURRENT.get();
        if (tracker == null) {
            throw new IllegalStateException("A call that nobody can stop: make it through tracked(...)");
        }
        CompletableFuture<HttpResponse> sent = delegate.executeAsync(request, options);
        tracker.track(sent);
        try {
            HttpResponse response = sent.get();
            tracker.answered(response);
            return response;
        } catch (CancellationException stopped) {
            throw new OpenAIIoException("The request was stopped before its answer began", stopped);
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new OpenAIIoException("The request failed", cause);
        } catch (InterruptedException interrupted) {
            sent.cancel(true);
            Thread.currentThread().interrupt();
            throw new OpenAIIoException("The request was interrupted", interrupted);
        }
    }

    @Override
    public CompletableFuture<HttpResponse> executeAsync(HttpRequest request, RequestOptions options) {
        return delegate.executeAsync(request, options);
    }

    @Override
    public void close() {
        delegate.close();
    }
}
