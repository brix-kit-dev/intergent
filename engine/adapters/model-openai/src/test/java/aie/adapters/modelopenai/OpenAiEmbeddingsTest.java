package aie.adapters.modelopenai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.modelopenai.FakeOpenAi.Exchange;
import aie.adapters.modelopenai.FakeOpenAi.Script;
import aie.ports.EmbeddingPort.Embedded;
import aie.ports.EmbeddingPort.Failed;
import aie.ports.EmbeddingPort.Request;
import aie.ports.EmbeddingPort.Result;
import aie.ports.ModelPort.Failed.Kind;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Point 148: one call of an embeddings API gives one vector for each text, or says why there is none. */
@Timeout(60)
class OpenAiEmbeddingsTest {

    private static final String KEY = "sk-" + "test-key-of-the-platform";
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final List<String> TEXTS = List.of("Open from nine", "Closed on Mondays");

    private FakeOpenAi api;
    private OpenAiEmbeddings model;

    @BeforeEach
    void start() throws IOException {
        api = new FakeOpenAi();
        model = new OpenAiEmbeddings("openai/test-vectors", api.baseUrl(), KEY, new OpenAiEmbeddings.Options(3));
    }

    @AfterEach
    void stop() throws IOException {
        model.close();
        api.close();
    }

    private static String answer(String data, String usage) {
        return "{\"object\":\"list\",\"model\":\"test-vectors\",\"data\":[" + data + "]" + usage + "}";
    }

    private static String vector(int index, String numbers) {
        return "{\"object\":\"embedding\",\"index\":" + index + ",\"embedding\":[" + numbers + "]}";
    }

    private Result embed() {
        return model.embed(new Request(TEXTS, WAIT, TRACEPARENT));
    }

    @Test
    void eachTextGetsItsVectorWhateverTheOrderTheyComeIn() throws Exception {
        api.then(Script.json(200, answer(vector(1, "0.5,-0.25,1") + "," + vector(0, "1,0,0.125"),
                ",\"usage\":{\"prompt_tokens\":7,\"total_tokens\":7}")));

        assertThat(embed()).isInstanceOfSatisfying(Embedded.class, made -> {
            assertThat(made.vectors()).containsExactly(new float[] {1, 0, 0.125f}, new float[] {0.5f, -0.25f, 1});
            assertThat(made.inputTokens()).isEqualTo(7);
        });

        Exchange seen = api.exchange(0, WAIT);
        assertThat(seen.method).isEqualTo("POST");
        assertThat(seen.path).isEqualTo("/v1/embeddings");
        assertThat(seen.headers.get("authorization")).containsExactly("Bearer " + KEY);
        assertThat(seen.header("traceparent")).isEqualTo(TRACEPARENT);
        assertThat(seen.headers.keySet()).noneMatch(name -> name.startsWith("x-stainless-"));
        assertThat(seen.body).contains("\"model\":\"test-vectors\"", "\"dimensions\":3", "\"encoding_format\":\"float\"",
                "\"input\":[\"Open from nine\",\"Closed on Mondays\"]");
        assertThat(api.exchanges()).hasSize(1);
    }

    /** Without the service's count the use is estimated, so that it is never counted as nothing. */
    @Test
    void withoutACountTheTokensAreEstimated() {
        api.then(Script.json(200, answer(vector(0, "1,0,0") + "," + vector(1, "0,1,0"), "")));

        assertThat(embed().inputTokens()).isEqualTo(model.estimatedInput(TEXTS)).isPositive();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "{\"index\":0,\"embedding\":[1,0,0]}",
            "{\"index\":0,\"embedding\":[1,0,0]},{\"index\":0,\"embedding\":[1,0,0]}",
            "{\"index\":0,\"embedding\":[1,0,0]},{\"index\":2,\"embedding\":[1,0,0]}",
            "{\"index\":-1,\"embedding\":[1,0,0]},{\"index\":1,\"embedding\":[1,0,0]}",
            "{\"index\":0,\"embedding\":[1,0,0]},{\"index\":1,\"embedding\":[1,0]}",
            "{\"index\":0,\"embedding\":[1,0,0]},{\"index\":1,\"embedding\":[1,0,1e300]}",
            "{\"index\":0,\"embedding\":[1,0,0]},{\"index\":1,\"embedding\":[1,0,null]}",
            "{\"index\":0,\"embedding\":[1,0,0]},{\"index\":1,\"embedding\":[0,0,0]}"})
    void anAnswerWithoutAWholeVectorForEachTextIsAFailureThatCountsItsTokens(String data) {
        api.then(Script.json(200, answer(data, ",\"usage\":{\"prompt_tokens\":7,\"total_tokens\":7}")));

        assertThat(embed()).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR);
            assertThat(failed.inputTokens()).isEqualTo(7);
        });
        assertThat(api.exchanges()).hasSize(1);
    }

    @Test
    void anAnswerThatIsNoAnswerIsAFailure() {
        api.then(Script.json(200, "{\"object\":\"list\"}")).then(Script.json(200, "<html>"));

        for (int i = 0; i < 2; i++) {
            assertThat(embed()).isInstanceOfSatisfying(Failed.class, failed -> assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR));
        }
    }

    @ParameterizedTest
    @CsvSource({"400, null, invalid_request_error, REJECTED", "413, null, invalid_request_error, REJECTED",
            "422, null, invalid_request_error, REJECTED", "404, model_not_found, invalid_request_error, MODEL_ERROR",
            "302, null, invalid_request_error, MODEL_ERROR", "401, invalid_api_key, invalid_request_error, KEY_REFUSED",
            "429, rate_limit_exceeded, requests, RATE_LIMITED", "500, null, server_error, MODEL_ERROR",
            "503, null, server_error, MODEL_ERROR"})
    void aRefusalIsToldByItsStatusAndCodesAloneAndIsNotTriedAgain(int status, String code, String type, Kind kind) {
        api.then(Script.status(status, "null".equals(code) ? null : code, type));

        assertThat(embed()).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(kind);
            assertThat(failed.reason()).contains("answered " + status).doesNotContain("Incorrect API key provided", "sk-");
            assertThat(failed.inputTokens()).isZero();
        });
        assertThat(api.exchanges()).hasSize(1);
    }

    @Test
    void aCallEndsWhenItsTimeIsUp() {
        api.then(Script.json(200, answer(vector(0, "1,0,0") + "," + vector(1, "0,1,0"), "")).delay(Duration.ofSeconds(1)));

        assertThat(model.embed(new Request(TEXTS, Duration.ofMillis(500), null))).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Kind.TIMED_OUT);
            assertThat(failed.inputTokens()).as("the service may have read them").isPositive();
        });
    }

    /** To the library's HTTP client, zero is no limit at all. */
    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT0.0005S", "PT-1S"})
    void aCallWithoutTimeIsAMistake(Duration none) {
        assertThatThrownBy(() -> model.embed(new Request(TEXTS, none, null))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("a timeout of a millisecond or more");

        assertThat(api.exchanges()).isEmpty();
    }

    /** An estimate is rather high than low: this model's vocabulary cuts Japanese finer than the one that is counted by. */
    @Test
    void theEstimateIsNotBelowTheModelsOwnCount() {
        // Both counted by cl100k_base, the vocabulary that OpenAI has published for this model.
        assertThat(model.estimatedInput(List.of("営業時間は午前十時から午後七時までです。返品は商品到着後八日以内にご連絡ください。"))).isBetween(41L, 50L);
        assertThat(model.estimatedInput(List.of("The shop is open from 10 to 7. Please contact us within eight days to return goods.")))
                .isBetween(21L, 40L);
    }

    /** A service that has sent nothing yet, not even its headers, does not hold a thread that is to end. */
    @Test
    void anInterruptEndsACallThatHasNoAnswerYet() throws Exception {
        api.then(Script.json(200, answer(vector(0, "1,0,0") + "," + vector(1, "0,1,0"), "")).think(Duration.ofSeconds(8)));
        Result[] result = new Result[1];
        Thread calling = Thread.ofPlatform().start(() -> result[0] = embed());
        api.exchange(0, WAIT);
        long interrupted = System.nanoTime();

        calling.interrupt();
        calling.join(WAIT.toMillis());

        assertThat(Duration.ofNanos(System.nanoTime() - interrupted)).isLessThan(Duration.ofSeconds(4));
        assertThat(result[0]).isInstanceOfSatisfying(Failed.class, failed -> assertThat(failed.kind()).isEqualTo(Kind.INTERRUPTED));
    }

    @Test
    void anInterruptEndsACall() throws Exception {
        api.then(Script.json(200, answer(vector(0, "1,0,0") + "," + vector(1, "0,1,0"), "")).delay(Duration.ofSeconds(1)));
        Result[] result = new Result[1];
        Thread calling = new Thread(() -> result[0] = embed());
        calling.start();
        api.exchange(0, WAIT);

        calling.interrupt();
        calling.join(WAIT.toMillis());

        assertThat(result[0]).isInstanceOfSatisfying(Failed.class, failed -> assertThat(failed.kind()).isEqualTo(Kind.INTERRUPTED));
    }

    @Test
    void aServiceThatIsNotThereAndOneThatHangsUpAreFailures() throws IOException {
        api.then(Script.hangUp());
        assertThat(embed()).isInstanceOfSatisfying(Failed.class, failed -> assertThat(failed.kind()).isEqualTo(Kind.MODEL_ERROR));

        try (OpenAiEmbeddings nowhere = new OpenAiEmbeddings("openai/test-vectors", URI.create("http://127.0.0.1:1/v1"), KEY,
                new OpenAiEmbeddings.Options(3))) {
            assertThat(nowhere.embed(new Request(TEXTS, WAIT, null))).isInstanceOfSatisfying(Failed.class, failed -> {
                assertThat(failed.reason()).startsWith("The service could not be reached");
                assertThat(failed.inputTokens()).isZero();
            });
        }
    }

    @Test
    void anAdapterNeedsAModelAnAddressAKeyAndALengthThatFit() {
        OpenAiEmbeddings.Options three = new OpenAiEmbeddings.Options(3);
        assertThatThrownBy(() -> new OpenAiEmbeddings.Options(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OpenAiEmbeddings("test-vectors", api.baseUrl(), KEY, three))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("deployment/model");
        assertThatThrownBy(() -> new OpenAiEmbeddings("openai/test-vectors", URI.create("http://user:" + KEY + "@127.0.0.1/v1"), KEY,
                three)).isInstanceOf(IllegalArgumentException.class).message().doesNotContain(KEY);
        assertThatThrownBy(() -> new OpenAiEmbeddings("openai/test-vectors", api.baseUrl(), " ", three))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
