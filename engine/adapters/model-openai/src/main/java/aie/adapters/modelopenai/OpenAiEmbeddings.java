package aie.adapters.modelopenai;

import aie.adapters.modeltokens.TokenCount;
import aie.ports.EmbeddingPort;
import aie.ports.ModelPort;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ObjectMappers;
import com.openai.core.RequestOptions;
import com.openai.core.http.HttpResponse;
import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.models.embeddings.CreateEmbeddingResponse;
import com.openai.models.embeddings.Embedding;
import com.openai.models.embeddings.EmbeddingCreateParams;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * A model behind an OpenAI-compatible embeddings API (point 148), called through the same library as {@link OpenAiModel}, and
 * as that one calls it: no retries, no redirects, no log, and nothing about this machine. A call ends when its time is up. An
 * interrupt of its thread ends it at once until the answer begins, and from then on once more of the answer comes. One adapter
 * serves one model.
 */
public final class OpenAiEmbeddings implements EmbeddingPort, AutoCloseable {

    /**
     * What this adapter sends with each request, from the model's entry in the registry.
     *
     * @param dimensions how many numbers each vector has, sent as {@code dimensions}
     */
    public record Options(int dimensions) {

        /** @throws IllegalArgumentException for vectors without a number */
        public Options {
            if (dimensions < 1) {
                throw new IllegalArgumentException("dimensions is at least 1, not " + dimensions);
            }
        }
    }

    /** An interrupt of the calling thread stops its call, and nobody else does. */
    private static final StoppableHttpClient.Tracker NOBODY = new StoppableHttpClient.Tracker() {
        @Override
        public void track(CompletableFuture<?> request) {
        }

        @Override
        public void answered(HttpResponse response) {
        }
    };
    /** The statuses that say the texts are at fault. Any other refusal is the model's or its deployment's, whatever texts come. */
    private static final Set<Integer> OF_THE_TEXTS = Set.of(400, 413, 422);

    private static final String SAMPLE = "{\"object\":\"list\",\"model\":\"warm-up\",\"data\":[{\"object\":\"embedding\",\"index\":0,"
            + "\"embedding\":[1.0]}],\"usage\":{\"prompt_tokens\":1,\"total_tokens\":1}}";

    private final String name;
    private final int dimensions;
    private final OpenAIClient client;

    /**
     * @param id the model's ID in the registry, "deployment/model"
     * @param baseUrl the API's address up to the version, such as {@code https://api.openai.com/v1}
     * @param apiKey the platform's key, which the calls take as a bearer token and this adapter never writes anywhere else
     */
    public OpenAiEmbeddings(String id, URI baseUrl, String apiKey, Options options) {
        this.name = OpenAiModel.nameIn(id);
        this.dimensions = options.dimensions();
        this.client = new OpenAIClientImpl(OpenAiModel.options(
                new StoppableHttpClient(OpenAiModel.http("openai-embed-")), OpenAiModel.checked(baseUrl))
                .apiKey(OpenAiModel.keyIn(apiKey)).build());
        warmUp();
    }

    /** As in {@link OpenAiModel}: the library is slow to write its first request and to read its first answer (V-4). */
    private static void warmUp() {
        TokenCount.of(".");
        JsonMapper json = ObjectMappers.jsonMapper();
        try {
            json.writeValueAsString(EmbeddingCreateParams.builder().model("warm-up").input(EmbeddingCreateParams.Input.ofArrayOfStrings(
                    List.of("."))).build()._body());
            json.readValue(SAMPLE, CreateEmbeddingResponse.class).validate();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("OpenAI's library cannot read an answer of its own API", e);
        }
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    /**
     * {@inheritDoc} OpenAI has published another vocabulary for these models, cl100k_base, than the one that {@link TokenCount}
     * has loaded. It came to 1.32 times as many tokens over a shop's Japanese pages and to 1.56 times at the most over 600
     * characters of them, and to as many in English.
     */
    @Override
    public long estimatedInput(List<String> texts) {
        return Math.ceilDiv(texts.stream().mapToLong(TokenCount::of).sum() * 8, 5);
    }

    @Override
    public Result embed(Request request) {
        if (request.timeout() == null || request.timeout().toMillis() < 1) {
            throw new IllegalArgumentException("A request needs a timeout of a millisecond or more, not " + request.timeout());
        }
        EmbeddingCreateParams.Builder params = EmbeddingCreateParams.builder().model(name).dimensions(dimensions)
                .encodingFormat(EmbeddingCreateParams.EncodingFormat.FLOAT).inputOfArrayOfStrings(request.texts());
        if (request.traceparent() != null) {
            params.putAdditionalHeader("traceparent", request.traceparent());
        }
        try {
            CreateEmbeddingResponse answer = StoppableHttpClient.tracked(NOBODY, () -> client.embeddings().create(params.build(),
                    RequestOptions.builder().timeout(request.timeout()).build()));
            long tokens = tokens(answer, request);
            List<float[]> vectors = vectors(answer, request.texts().size());
            return vectors == null
                    ? new Failed(ModelPort.Failed.Kind.MODEL_ERROR, "The service did not send a vector of " + dimensions
                            + " numbers for each of the " + request.texts().size() + " texts", tokens)
                    : new Embedded(vectors, tokens);
        } catch (OpenAIException thrown) {
            if (Thread.currentThread().isInterrupted()) {
                return new Failed(ModelPort.Failed.Kind.INTERRUPTED, "The call was interrupted on this side",
                        estimatedInput(request.texts()));
            }
            OpenAiModel.Failure failure = OpenAiModel.failure(thrown, request.timeout());
            boolean notTheTexts = failure.kind() == ModelPort.Failed.Kind.REJECTED && !OF_THE_TEXTS.contains(failure.status());
            return new Failed(notTheTexts ? ModelPort.Failed.Kind.MODEL_ERROR : failure.kind(), failure.reason(), failure.reached() ? estimatedInput(request.texts()) : 0);
        }
    }

    /** What the service counted, or an estimate when it did not say. */
    private long tokens(CreateEmbeddingResponse answer, Request request) {
        try {
            long counted = answer.usage().promptTokens();
            if (counted >= 0) {
                return counted;
            }
        } catch (OpenAIInvalidDataException none) {
            // The estimate stands in for it.
        }
        return estimatedInput(request.texts());
    }

    /** The vectors in the order of their texts, or null unless there is a whole one for each. */
    private List<float[]> vectors(CreateEmbeddingResponse answer, int texts) {
        float[][] vectors = new float[texts][];
        for (Embedding each : answer.data()) {
            List<Float> numbers = each.embedding();
            if (each.index() < 0 || each.index() >= texts || numbers.size() != dimensions) {
                return null;
            }
            float[] vector = new float[dimensions];
            boolean points = false;
            for (int i = 0; i < dimensions; i++) {
                Float number = numbers.get(i);
                if (number == null || !Float.isFinite(number)) {
                    return null;
                }
                vector[i] = number;
                points |= number != 0;
            }
            // A vector of zeros has no direction, so it is close to nothing.
            if (!points) {
                return null;
            }
            vectors[(int) each.index()] = vector;
        }
        return Arrays.asList(vectors).contains(null) ? null : List.of(vectors);
    }

    /** Ends the adapter's threads and the connections that no call uses. A call after this fails. */
    @Override
    public void close() {
        client.close();
    }
}
