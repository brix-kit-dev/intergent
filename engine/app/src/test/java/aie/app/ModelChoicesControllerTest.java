package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ModelKey;
import aie.http.api.model.AvailableModel;
import aie.http.api.model.ModelChoice;
import aie.http.api.model.ModelChoiceList;
import aie.http.api.model.Problem;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * Point 53-7-2 over HTTP, without a database: what an application may choose for each task, and its choice. The tests' pack
 * offers Claude Haiku and Sonnet for customer_chat; {@link TestApi#MODEL_OFFERS} adds two tasks. ModelChoicesTest keeps the
 * choices on the database, and ApiRoleTest has the chosen model answer.
 */
@Timeout(30)
@ExtendWith(QuietOutput.class)
class ModelChoicesControllerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String HAIKU = "anthropic/claude-haiku-5-5";
    private static final String SONNET = "anthropic/claude-sonnet-5-5";
    private static final String CHAT = "/v1/model-choices/customer_chat";
    private static final String MODELS_RULE = "models must be 1 to 3 of the task's available models, each once: " + HAIKU + ", " + SONNET;
    private static final String TASK_RULE = "task must be 1 to 64 lower-case letters, digits and _, starting with a letter";

    private static ConfigurableApplicationContext context;
    private static int port;

    @BeforeAll
    static void start() {
        context = TestApi.start("--server.port=0");
        port = TestApi.port(context);
    }

    @AfterAll
    static void stop() {
        context.close();
        TestApi.MODEL_KEYS.reset();
        TestApi.MODEL_CHOICES.reset();
    }

    @BeforeEach
    void anApplicationWithItsOwnKeyAndNoChoice() {
        TestApi.MODEL_CHOICES.reset();
        TestApi.MODEL_KEYS.reset();
        TestApi.MODEL_KEYS.place(TestApi.OWNER, "anthropic", ModelKey.of(FakeModelKeys.anthropic(5372)), "2026-12-08");
    }

    private static HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", TestApi.AUTHORIZATION).timeout(Duration.ofSeconds(20));
        for (int i = 0; i < headers.length; i += 2) {
            request.setHeader(headers[i], headers[i + 1]);
        }
        if (body == null) {
            request.method(method, BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json").method(method, BodyPublishers.ofString(body));
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> choose(String... models) throws Exception {
        return send("PUT", CHAT, List.of(models).stream().map(model -> '"' + model + '"').collect(Collectors.joining(",", "{\"models\":[", "]}")));
    }

    private static ModelChoice choice(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readValue(response.body(), ModelChoice.class);
    }

    private static ModelChoiceList page(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readValue(response.body(), ModelChoiceList.class);
    }

    private static void assertRefused(HttpResponse<String> response, int status, String code, String detail) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
        Problem problem = JSON.readValue(response.body(), Problem.class);
        assertThat(problem.getCode()).isEqualTo(code);
        assertThat(problem.getDetail()).isEqualTo(detail);
    }

    @Test
    void anApplicationReadsWhatItMayChooseAndWhatItChose() throws Exception {
        ModelChoice before = choice(send("GET", CHAT, null));
        ModelChoice chosen = choice(choose(SONNET, HAIKU));

        assertThat(before.getTask()).isEqualTo("customer_chat");
        assertThat(before.getAvailable()).extracting(AvailableModel::getModel, AvailableModel::getProvider)
                .containsExactly(tuple(HAIKU, "anthropic"), tuple(SONNET, "anthropic"));
        assertThat(before.getChosen()).isEmpty();
        assertThat(chosen.getChosen()).as("in the application's own order").containsExactly(SONNET, HAIKU);
        assertThat(chosen.getAvailable()).isEqualTo(before.getAvailable());
        assertThat(choice(send("GET", CHAT, null))).isEqualTo(chosen);
        assertThat(TestApi.MODEL_CHOICES.calls).containsExactly(TestApi.OWNER.tenantId() + "/" + TestApi.OWNER.applicationId()
                + " chooses [" + SONNET + ", " + HAIKU + "] for customer_chat");

        assertThat(choice(choose(HAIKU)).getChosen()).as("a new choice replaces the one before").containsExactly(HAIKU);
    }

    /** One item for each task with models to choose, in the order of their names, a page at a time as every list goes. */
    @Test
    void theListHasEveryTaskWithSomethingToChooseAPageAtATime() throws Exception {
        choose(SONNET);

        ModelChoiceList all = page(send("GET", "/v1/model-choices", null));
        ModelChoiceList first = page(send("GET", "/v1/model-choices?limit=2", null));
        ModelChoiceList rest = page(send("GET", "/v1/model-choices?limit=2&cursor=" + first.getNextCursor(), null));

        assertThat(all.getData()).extracting(ModelChoice::getTask).containsExactly("a_task", "customer_chat", "summary");
        assertThat(all.getNextCursor()).isNull();
        assertThat(all.getData()).extracting(ModelChoice::getChosen).containsExactly(List.of(), List.of(SONNET), List.of());
        assertThat(first.getData()).extracting(ModelChoice::getTask).containsExactly("a_task", "customer_chat");
        assertThat(first.getNextCursor()).isEqualTo("customer_chat");
        assertThat(rest.getData()).extracting(ModelChoice::getTask).containsExactly("summary");
        assertThat(rest.getNextCursor()).isNull();
        assertRefused(send("GET", "/v1/model-choices?limit=0", null), 400, "invalid_request", "limit must be a whole number from 1 to 100");
        assertRefused(send("GET", "/v1/model-choices?limit=ten", null), 400, "invalid_request", "limit must be a whole number from 1 to 100");
        assertRefused(send("GET", "/v1/model-choices?cursor=Not-A-Task", null), 400, "invalid_request", "cursor must be a next_cursor of this list");
        assertRefused(send("GET", "/v1/model-choices?cursor=", null), 400, "invalid_request", "cursor must be a next_cursor of this list");
    }

    /** A model that is not offered, too many or too few, one twice, or no list: refused, with the models there are to choose. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"models\":[]}", "{}", "{\"models\":null}", "{\"models\":[\"openai/gpt-6-luna\"]}",
        "{\"models\":[\"anthropic/claude-haiku-5-5\",\"anthropic/claude-haiku-5-5\"]}", "{\"models\":[\"anthropic/claude-haiku-5-5\",null]}",
        "{\"models\":[\"anthropic/claude-haiku-5-5\",\"other/model\"]}",
        "{\"models\":[\"anthropic/claude-haiku-5-5\",\"anthropic/claude-sonnet-5-5\",\"a/b\",\"a/c\"]}"})
    void onlyAvailableModelsMayBeChosen(String body) throws Exception {
        assertRefused(send("PUT", CHAT, body), 400, "invalid_request", MODELS_RULE);
        assertThat(TestApi.MODEL_CHOICES.calls).isEmpty();
    }

    @Test
    void aChoiceNeedsTheApplicationsOwnKeyFirst() throws Exception {
        TestApi.MODEL_KEYS.reset();

        assertRefused(choose(HAIKU), 400, "invalid_request", "models may be chosen only once the application has placed its own key for"
                + " their provider, with PUT /v1/model-keys/{provider}: it has none for anthropic");
        assertThat(choice(send("GET", CHAT, null)).getChosen()).isEmpty();
        assertRefused(send("PUT", "/v1/model-choices/summary", "{\"models\":[\"anthropic/claude-haiku-5-5\",\"other/model\"]}"), 400,
                "invalid_request", "models may be chosen only once the application has placed its own key for their provider, with PUT"
                        + " /v1/model-keys/{provider}: it has none for anthropic, other");
    }

    /** A task that this region offers no choice for is not found, whether the engine has it or not. */
    @Test
    void aTaskWithNothingToChooseIsNotFound() throws Exception {
        for (String method : List.of("GET", "PUT")) {
            String body = method.equals("PUT") ? "{\"models\":[\"" + HAIKU + "\"]}" : null;
            assertRefused(send(method, "/v1/model-choices/vision_forensics", body), 404, "not_found", null);
            assertRefused(send(method, "/v1/model-choices/Customer-Chat", body), 400, "invalid_request", TASK_RULE);
        }
    }

    /** With On-Behalf-Of, the choice is the lower tenant's application's, as its keys are. */
    @Test
    void aPlatformChoosesForALowerTenantsApplication() throws Exception {
        Owner lower = new Owner(TestApi.OWNER.keyId(), "ten_lower", "app_lowertest");
        TestApi.MODEL_KEYS.place(lower, "anthropic", ModelKey.of(FakeModelKeys.anthropic(5373)), "2026-12-08");

        HttpResponse<String> chosen = send("PUT", CHAT, "{\"models\":[\"" + SONNET + "\"]}", "On-Behalf-Of", lower.tenantId());

        assertThat(choice(chosen).getChosen()).containsExactly(SONNET);
        assertThat(TestApi.MODEL_CHOICES.calls).singleElement().asString().startsWith(lower.tenantId() + "/" + lower.applicationId() + " ");
        assertThat(choice(send("GET", CHAT, null)).getChosen()).as("the platform's own application chose nothing").isEmpty();
    }
}
