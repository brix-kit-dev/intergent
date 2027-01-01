package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.http.api.model.Assistant;
import aie.http.api.model.AssistantList;
import aie.http.api.model.Problem;
import aie.modules.conversation.api.Assistants;
import aie.modules.conversation.api.Assistants.Settings;
import aie.modules.knowledge.api.Filter;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/** Point 164 over HTTP, without a database: the assistants of an application. AssistantsTest has the rest. */
@Timeout(30)
class AssistantsControllerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String STAFF = "/v1/assistants/staff";
    private static final String FOR_ALL = "{\"knowledge_bases\":[\"default\"],\"acl\":[\"public\"]}";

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
        TestApi.ASSISTANTS.reset();
    }

    @BeforeEach
    void startWithoutAssistants() {
        TestApi.ASSISTANTS.reset();
    }

    private static HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", TestApi.AUTHORIZATION).timeout(Duration.ofSeconds(20));
        if (body == null) {
            request.method(method, BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json").method(method, BodyPublishers.ofString(body));
        }
        for (int i = 0; i < headers.length; i += 2) {
            request.setHeader(headers[i], headers[i + 1]);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void refused(HttpResponse<String> response, int status, String code, String detail) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readValue(response.body(), Problem.class)).returns(code, Problem::getCode).returns(detail, Problem::getDetail);
    }

    /** What the host sends comes back, each thing once, and the filter as it was written. */
    @Test
    void anAssistantIsMadeSetAnewAndRead() throws Exception {
        String filter = "{\"type\":\"and\",\"filters\":[{\"type\":\"nin\",\"key\":\"地域\",\"value\":[\"jp\",\"cn\"]},"
                + "{\"type\":\"or\",\"filters\":[{\"type\":\"gte\",\"key\":\"price\",\"value\":19.9},{\"type\":\"eq\",\"key\":\"open\",\"value\":false}]}]}";
        HttpResponse<String> made = send("PUT", STAFF, "{\"knowledge_bases\":[\"hr\",\"default\",\"hr\"],"
                + "\"acl\":[\"user:Jane Doe\",\"group:営業\",\"user:Jane Doe\"],\"filter\":" + filter + "}");

        assertThat(made.statusCode()).as(made.body()).isEqualTo(201);
        assertThat(JSON.readTree(made.body())).isEqualTo(JSON.readTree("""
                {"assistant_id": "staff", "knowledge_bases": ["hr", "default"], "acl": ["group:営業", "user:Jane Doe"], "filter": %s,
                 "created_at": "2027-01-01T00:00:00Z", "updated_at": "2027-01-01T00:00:00Z"}""".formatted(filter)));
        assertThat(send("GET", STAFF, null).body()).isEqualTo(made.body());
        HttpResponse<String> changed = send("PUT", STAFF, FOR_ALL);
        assertThat(changed.statusCode()).isEqualTo(200);
        assertThat(JSON.readValue(changed.body(), Assistant.class)).returns(List.of("default"), Assistant::getKnowledgeBases)
                .returns(List.of("public"), Assistant::getAcl).returns(null, Assistant::getFilter);
        assertThat(send("GET", "/v1/assistants/stuff", null).statusCode()).isEqualTo(404);
        assertThat(send("GET", STAFF, null, "On-Behalf-Of", "ten_lower").statusCode()).isEqualTo(404);
        Settings first = new Settings(List.of("hr", "default"), new Filter.All(List.of(
                new Filter.Compared(Filter.Comparison.NIN, "地域", List.of("jp", "cn")),
                new Filter.Any(List.of(new Filter.Compared(Filter.Comparison.GTE, "price", List.of(new BigDecimal("19.9"))),
                        new Filter.Compared(Filter.Comparison.EQ, "open", List.of(false)))))), List.of("group:営業", "user:Jane Doe"));
        assertThat(TestApi.ASSISTANTS.calls).containsExactly("put ten_test/app_test staff " + first, "find ten_test/app_test staff",
                "put ten_test/app_test staff " + new Settings(List.of("default"), null, List.of("public")),
                "find ten_test/app_test stuff", "find ten_lower/app_lowertest staff");
    }

    /** A removed one reads as one that never was, and default is changed only. */
    @Test
    void anAssistantIsRemovedButDefaultIsNot() throws Exception {
        send("PUT", STAFF, FOR_ALL);

        HttpResponse<String> removed = send("DELETE", STAFF, null);

        assertThat(removed.statusCode()).isEqualTo(204);
        assertThat(removed.body()).isEmpty();
        assertThat(send("GET", STAFF, null).statusCode()).isEqualTo(404);
        assertThat(send("DELETE", STAFF, null).statusCode()).isEqualTo(404);
        refused(send("DELETE", "/v1/assistants/default", null), 400, "invalid_request",
                "default cannot be removed, as every application keeps it, but you can set whom it is for");
        assertThat(send("PUT", "/v1/assistants/default", FOR_ALL).statusCode()).isEqualTo(200);
        assertThat(TestApi.ASSISTANTS.calls).filteredOn(call -> call.startsWith("remove")).containsOnly("remove ten_test/app_test staff");
    }

    @Test
    void assistantsAreListedPageByPage() throws Exception {
        for (String id : List.of("c", "a", "b")) {
            send("PUT", "/v1/assistants/" + id, FOR_ALL);
        }

        AssistantList first = JSON.readValue(send("GET", "/v1/assistants?limit=2", null).body(), AssistantList.class);
        HttpResponse<String> last = send("GET", "/v1/assistants?limit=2&cursor=" + first.getNextCursor(), null);

        assertThat(first.getData()).extracting(Assistant::getAssistantId).containsExactly("a", "b");
        assertThat(first.getNextCursor()).isEqualTo("b");
        assertThat(JSON.readValue(last.body(), AssistantList.class).getData()).extracting(Assistant::getAssistantId).containsExactly("c");
        assertThat(last.body()).contains("\"next_cursor\":null");
        for (String bad : List.of("limit=0", "limit=101", "limit=x")) {
            refused(send("GET", "/v1/assistants?" + bad, null), 400, "invalid_request", "limit must be a whole number from 1 to 100");
        }
        refused(send("GET", "/v1/assistants?cursor=a%2Fb", null), 400, "invalid_request", "cursor must be a next_cursor of this list");
    }

    /** Neither has a default, so that an assistant is for everyone or answers from everything only where the host says so. */
    @Test
    void anAssistantSaysWhomItIsForAndWhatItAnswersFrom() throws Exception {
        String bases = "knowledge_bases must be a list of 1 to 10 IDs of knowledge bases";
        String whom = "acl must say who may use the assistant, in a list of 1 to 100 entries, such as [\"public\"]";
        for (Map.Entry<String, String> wrong : Map.of(
                "{\"acl\":[\"public\"]}", bases,
                "{\"knowledge_bases\":[],\"acl\":[\"public\"]}", bases,
                "{\"knowledge_bases\":[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\",\"g\",\"h\",\"i\",\"j\",\"k\"],\"acl\":[\"public\"]}", bases,
                "{\"knowledge_bases\":[\"a/b\"],\"acl\":[\"public\"]}", bases,
                "{\"knowledge_bases\":[\"default\"]}", whom,
                "{\"knowledge_bases\":[\"default\"],\"acl\":[]}", whom,
                "{\"knowledge_bases\":[\"default\"],\"acl\":[\"staff\"]}",
                "each entry of acl must be public, or user: or group: followed by an ID of 1 to 255 characters",
                "{\"knowledge_bases\":[\"default\"],\"acl\":[\"public\"],\"filter\":{\"type\":\"eq\",\"key\":\"region\"}}",
                "filter.value must be a string of at most 512 characters, a number, or true or false",
                "{\"knowledge_bases\":[\"default\"],\"acl\":[\"public\"],\"instructions\":\"Be kind\"}",
                "instructions is not a field of this request").entrySet()) {
            refused(send("PUT", STAFF, wrong.getKey()), 400, "invalid_request", wrong.getValue());
        }
        assertThat(TestApi.ASSISTANTS.calls).isEmpty();
    }

    @Test
    void anAssistantNeedsItsKnowledgeBasesAndRoom() throws Exception {
        refused(send("PUT", STAFF, FOR_ALL.replace("default", "no-such")), 404, "not_found",
                "There is no knowledge base no-such. Make it first");

        TestApi.ASSISTANTS.full = true;
        refused(send("PUT", STAFF, FOR_ALL), 422, "knowledge_limit_exceeded",
                "The application has " + Assistants.MOST + " assistants, as many as it may, so none was made");
        assertThat(send("GET", STAFF, null).statusCode()).isEqualTo(404);
    }

    /** A slash cannot get into the ID by its code either, and dots alone name another path. */
    @ParameterizedTest
    @ValueSource(strings = {"a%2Fb", "a/b", "..", ".", "%2E%2E", "staff;v=2"})
    void anIdThatIsAnotherPathReachesNothing(String id) throws Exception {
        assertThat(send("PUT", "/v1/assistants/" + id, FOR_ALL).statusCode()).isBetween(400, 405);
        assertThat(TestApi.ASSISTANTS.calls).isEmpty();
    }
}
