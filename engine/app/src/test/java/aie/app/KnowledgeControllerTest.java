package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import aie.core.jobs.api.Jobs;
import aie.core.trust.api.DataClass;
import aie.http.api.model.Document;
import aie.http.api.model.DocumentList;
import aie.http.api.model.Job;
import aie.http.api.model.KnowledgeBase;
import aie.http.api.model.KnowledgeBaseList;
import aie.http.api.model.Problem;
import aie.modules.knowledge.api.Documents.Change;
import aie.modules.knowledge.api.Documents.Content;
import aie.modules.knowledge.api.Filter;
import aie.modules.knowledge.api.Retrieval.Passage;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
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
 * Points 144 and 158 over HTTP, without a database: knowledge bases, pushing and reading a document, and reading a job.
 * DocumentsTest and KnowledgeBasesTest have the rest.
 */
@Timeout(30)
@ExtendWith(QuietOutput.class)
class KnowledgeControllerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String FAQ = "/v1/knowledge-bases/default/documents/faq:1";
    private static final String STAFF = "/v1/knowledge-bases/staff";
    private static final String TITLE_RULE = "title must have 1 to 300 characters, and not spaces alone";
    private static final String CONTENT_RULE = "content must have at least 1 character, and not spaces alone";
    private static final String URL_RULE = "url must be an http or https address of at most 2048 characters";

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
        TestApi.DOCUMENTS.reset();
        TestApi.JOBS.reset();
    }

    @BeforeEach
    void startWithoutDocumentsAndJobs() {
        TestApi.ASSISTANTS.reset();
        TestApi.KNOWLEDGE_BASES.reset();
        TestApi.DOCUMENTS.reset();
        TestApi.JOBS.reset();
        TestApi.RETRIEVAL.reset();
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

    private static void refused(String body, String detail, String... headers) throws Exception {
        HttpResponse<String> response = send("PUT", FAQ, body, headers);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
        assertThat(JSON.readValue(response.body(), Problem.class)).returns("invalid_request", Problem::getCode).returns(detail, Problem::getDetail);
        assertThat(TestApi.DOCUMENTS.calls).isEmpty();
    }

    /** Point 150: what is kept, searched and quoted is what a page says, and not how it is written. */
    @Test
    void ofAPageItsTextIsKept() throws Exception {
        HttpResponse<String> response = send("PUT", FAQ, """
                {"title":"営業時間","acl":["public"],"format":"html","content":"<nav>メニュー</nav><main><h1>営業時間</h1><p>10時から<b>19時</b>です。</p><script>a()</script></main>"}
                """);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(TestApi.DOCUMENTS.pushed.text()).isEqualTo("# 営業時間\n\n10時から19時です。");
    }

    /** Neither is taken for a page: a manual may well tell of tags. */
    @ParameterizedTest
    @ValueSource(strings = {"", ",\"format\":\"text\"", ",\"format\":\"markdown\"", ",\"format\":null"})
    void textAndMarkdownAreKeptAsTheyCame(String format) throws Exception {
        HttpResponse<String> response = send("PUT", FAQ, """
                {"title":"Tags","acl":["public"],"content":"## Bold\\n<b>x</b> &amp; <!-- so -->"%s}""".formatted(format));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(TestApi.DOCUMENTS.pushed.text()).isEqualTo("## Bold\n<b>x</b> &amp; <!-- so -->");
    }

    @Test
    void aPageWithoutTextAndAnotherFormatAreRefused() throws Exception {
        refused("""
                {"title":"Shop","format":"html","content":"<div id=app></div><script src=app.js></script>"}""",
                "content is a page without text, as one that a script fills in the browser. Push what it shows");
        refused("""
                {"title":"Shop","format":"pdf","content":"%PDF-1.7"}""", "format must be one of: text, markdown, html");
        refused("""
                {"title":"Shop","format":"html","content":" "}""", CONTENT_RULE);
    }

    @Test
    void aPushedDocumentIsKeptAsItCameAndCanBeRead() throws Exception {
        HttpResponse<String> response = send("PUT", FAQ, """
                {"title":"営業時間","content":"10時から\\n19時です。","url":"https://shop.example/hours?a=1#top","locale":"ja-jp",
                 "data_class":"public","acl":["public"]}
                """);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(TestApi.DOCUMENTS.pushed).isEqualTo(new Content("営業時間", "10時から\n19時です。", "https://shop.example/hours?a=1#top",
                "ja-JP", DataClass.PUBLIC, List.of("public"), Map.of()));
        Document document = JSON.readValue(response.body(), Document.class);
        assertThat(document).returns("default", Document::getKnowledgeBase).returns("faq:1", Document::getExternalId)
                .returns("営業時間", Document::getTitle)
                .returns(URI.create("https://shop.example/hours?a=1#top"), Document::getUrl).returns("ja-JP", Document::getLocale)
                .returns("public", Document::getDataClass).returns(List.of("public"), Document::getAcl)
                .returns(1, Document::getVersion).returns(null, Document::getSearchableVersion).returns("job_1", Document::getJobId);
        assertThat(response.body()).contains("\"searchable_version\":null").doesNotContain("19時");
        HttpResponse<String> read = send("GET", FAQ, null);
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.body()).isEqualTo(response.body());
        assertThat(TestApi.DOCUMENTS.calls).containsExactly("push ten_test/app_test default faq:1", "find ten_test/app_test default faq:1");
    }

    /** ADR-0007: a document says why a step that costs money waits, and nothing when none does. */
    @Test
    void aDocumentThatWaitsForTheBudgetSaysSo() throws Exception {
        String body = "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\"}";
        assertThat(send("PUT", FAQ, body).body()).doesNotContain("waiting_for");
        TestApi.DOCUMENTS.waitsForBudget = true;

        assertThat(send("PUT", FAQ, body).body()).contains("\"waiting_for\":\"budget\"");
    }

    /** What a host may leave out. The application's default class is for the module to find. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\"}",
            "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\",\"url\":null,\"locale\":null,\"data_class\":null}"})
    void aTitleAContentAndWhoMaySeeItAreEnough(String body) throws Exception {
        HttpResponse<String> response = send("PUT", FAQ, body);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(TestApi.DOCUMENTS.pushed).isEqualTo(new Content("t", "c", null, null, null, List.of("public"), Map.of()));
        assertThat(response.body()).doesNotContain("\"url\"", "\"locale\"");
    }

    @Test
    void aLowerTenantsDocumentsAreItsOwn() throws Exception {
        send("PUT", FAQ, "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\"}", "On-Behalf-Of", "ten_lower");

        assertThat(TestApi.DOCUMENTS.calls).containsExactly("push ten_lower/app_lowertest default faq:1");
        assertThat(send("GET", FAQ, null).statusCode()).isEqualTo(404);
    }

    @Test
    void aDocumentIsRemovedOnce() throws Exception {
        send("PUT", FAQ, "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\"}");

        HttpResponse<String> removed = send("DELETE", FAQ, null);

        assertThat(removed.statusCode()).isEqualTo(204);
        assertThat(removed.body()).isEmpty();
        assertThat(send("GET", FAQ, null).statusCode()).isEqualTo(404);
        HttpResponse<String> again = send("DELETE", FAQ, null);
        assertThat(again.statusCode()).isEqualTo(404);
        assertThat(JSON.readValue(again.body(), Problem.class).getCode()).isEqualTo("not_found");
        assertThat(TestApi.DOCUMENTS.calls).contains("remove ten_test/app_test default faq:1");
    }

    @Test
    void aClassAboveTheModelsIsRefused() throws Exception {
        TestApi.DOCUMENTS.ceiling = DataClass.INTERNAL;

        HttpResponse<String> response = send("PUT", FAQ, "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\",\"data_class\":\"personal\"}");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(JSON.readValue(response.body(), Problem.class)).returns("no_eligible_model", Problem::getCode)
                .returns("The document is personal, but the models that answer take data up to internal, so nothing was kept", Problem::getDetail);
    }

    @Test
    void aDocumentTooMuchForTheApplicationIsRefused() throws Exception {
        TestApi.DOCUMENTS.full = true;

        HttpResponse<String> response = send("PUT", FAQ, "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\"}");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(JSON.readValue(response.body(), Problem.class)).returns("knowledge_limit_exceeded", Problem::getCode)
                .returns("With this document the application would have about 10001 pieces of text, and it may have 10000, so nothing"
                        + " was kept. Remove others first", Problem::getDetail);
    }

    @Test
    void aBadFieldIsRefusedWithItsRule() throws Exception {
        refused("{\"content\":\"c\"}", TITLE_RULE);
        refused("{\"title\":\" \",\"content\":\"c\"}", TITLE_RULE);
        refused("{\"title\":\"" + "😀".repeat(301) + "\",\"content\":\"c\"}", TITLE_RULE);
        refused("{\"title\":\"t\"}", "the body must have exactly one of content and file_id");
        refused("{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\" \\n\\u3000\"}", CONTENT_RULE);
        refused("{\"title\":\"t\\u0000\",\"content\":\"c\"}", "title cannot hold a NUL character");
        refused("{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\\u0000\"}", "content cannot hold a NUL character");
        refused("{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\",\"locale\":\"nihongo!\"}",
                "locale must be a BCP 47 language tag of at most 35 characters, such as ja-JP");
        refused("{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\",\"data_class\":\"secret\"}",
                "data_class must be one of: public, internal, personal, sensitive");
        refused("{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\",\"version\":2}", "version is not a field of this request");
    }

    /** Point 159, ADR-0007 rules 1 and 2: nothing is public because somebody forgot to say who may see it. */
    @Test
    void aDocumentSaysWhoMaySeeIt() throws Exception {
        String rule = "acl must say who may see the document, in a list of 1 to 100 entries, such as [\"public\"]";
        String body = "{\"title\":\"t\",\"content\":\"c\"%s}";
        refused(body.formatted(""), rule);
        refused(body.formatted(",\"acl\":null"), rule);
        refused(body.formatted(",\"acl\":[]"), rule);
        refused(body.formatted(",\"acl\":[" + "\"public\",".repeat(100) + "\"public\"]"), rule);
        for (String entry : List.of("null", "\"\"", "\"Public\"", "\"staff\"", "\"user:\"", "\"group:\"", "\"role:1\"", "\" public\"",
                "\"public\\n\"", "\"user:" + "😀".repeat(256) + "\"")) {
            refused(body.formatted(",\"acl\":[\"public\"," + entry + "]"),
                    "each entry of acl must be public, or user: or group: followed by an ID of 1 to 255 characters");
        }

        HttpResponse<String> response = send("PUT", FAQ, body.formatted(
                ",\"acl\":[\"user:Jane Doe\",\"group:営業\",\"user:" + "😀".repeat(255) + "\",\"group:営業\"]"));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(JSON.readValue(response.body(), Document.class).getAcl())
                .containsExactly("group:営業", "user:Jane Doe", "user:" + "😀".repeat(255));
    }

    /** Point 161: what the body leaves out stays, and null is as if left out. The text is not sent again. */
    @Test
    void whatIsSaidOfADocumentIsChangedWithoutItsText() throws Exception {
        send("PUT", FAQ, "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\",\"url\":\"https://a.example/\",\"locale\":\"ja\"}");

        HttpResponse<String> response = send("PATCH", FAQ,
                "{\"acl\":[\"user:Jane Doe\",\"group:営業\",\"user:Jane Doe\"],\"data_class\":\"personal\",\"url\":null}");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(TestApi.DOCUMENTS.changed).isEqualTo(new Change(null, null, DataClass.PERSONAL, List.of("group:営業", "user:Jane Doe"), null));
        assertThat(JSON.readValue(response.body(), Document.class)).returns("t", Document::getTitle)
                .returns(URI.create("https://a.example/"), Document::getUrl).returns("ja", Document::getLocale)
                .returns("personal", Document::getDataClass).returns(List.of("group:営業", "user:Jane Doe"), Document::getAcl)
                .returns(1, Document::getVersion).returns("job_1", Document::getJobId);
        assertThat(send("PATCH", FAQ, "{\"url\":\"https://b.example/\",\"locale\":\"en-us\"}").statusCode()).isEqualTo(200);
        assertThat(TestApi.DOCUMENTS.changed).isEqualTo(new Change("https://b.example/", "en-US", null, null, null));
        assertThat(TestApi.DOCUMENTS.calls).containsExactly("push ten_test/app_test default faq:1", "change ten_test/app_test default faq:1",
                "change ten_test/app_test default faq:1");
    }

    /** A host that means to take everybody's sight of a document sends an empty acl, and is told that it has to say who. */
    @Test
    void aChangeThatSaysNothingOrIsWrongIsRefused() throws Exception {
        String nothing = "the body must have at least one of acl, attributes, data_class, url and locale";
        for (Map.Entry<String, String> wrong : Map.of("{}", nothing, "{\"acl\":null,\"url\":null}", nothing,
                "{\"acl\":[]}", "acl must say who may see the document, in a list of 1 to 100 entries, such as [\"public\"]",
                "{\"acl\":[\"staff\"]}", "each entry of acl must be public, or user: or group: followed by an ID of 1 to 255 characters",
                "{\"data_class\":\"secret\"}", "data_class must be one of: public, internal, personal, sensitive",
                "{\"url\":\"javascript:alert(1)\"}", URL_RULE,
                "{\"acl\":[\"public\"],\"title\":\"t\"}", "title is not a field of this request").entrySet()) {
            HttpResponse<String> response = send("PATCH", FAQ, wrong.getKey());

            assertThat(response.statusCode()).as(wrong.getKey()).isEqualTo(400);
            assertThat(JSON.readValue(response.body(), Problem.class).getDetail()).isEqualTo(wrong.getValue());
        }
        assertThat(TestApi.DOCUMENTS.calls).isEmpty();
    }

    @Test
    void aDocumentThatIsNotThereIsNotChanged() throws Exception {
        send("PUT", FAQ, "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\"}", "On-Behalf-Of", "ten_lower");

        HttpResponse<String> response = send("PATCH", FAQ, "{\"acl\":[\"public\"]}");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(JSON.readValue(response.body(), Problem.class).getCode()).isEqualTo("not_found");
        HttpResponse<String> slip = send("PATCH", "/v1/knowledge-bases/no-such/documents/faq:1", "{\"acl\":[\"public\"]}");
        assertThat(slip.statusCode()).isEqualTo(404);
        assertThat(JSON.readValue(slip.body(), Problem.class).getDetail()).contains("no-such");
    }

    /** Point 162, ADR-0007 rule 6: each value is a string, a number, or true or false, and comes back as one. */
    @Test
    void aDocumentHasTheAttributesThatItIsPushedWith() throws Exception {
        String sent = "{\"地域\":\"日本\",\"year\":2026,\"price\":19.90,\"big\":12345678901234567890,\"many\":1e3,\"open\":false,\"\":\"\"}";
        refused(pushed(sent), "each name in attributes must have 1 to 64 characters");

        HttpResponse<String> response = send("PUT", FAQ, pushed(sent.replace(",\"\":\"\"", ",\"empty\":\"\"")));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(TestApi.DOCUMENTS.pushed.attributes()).containsExactlyInAnyOrderEntriesOf(Map.of("地域", "日本", "year", new BigDecimal("2026"),
                "price", new BigDecimal("19.9"), "big", new BigDecimal("12345678901234567890"), "many", new BigDecimal("1000"), "open", false,
                "empty", ""));
        assertThat(response.body()).contains("\"attributes\":{\"big\":12345678901234567890,\"empty\":\"\",\"many\":1000,\"open\":false,"
                + "\"price\":19.9,\"year\":2026,\"地域\":\"日本\"}");
        for (String none : List.of("{}", "null")) {
            assertThat(send("PUT", FAQ, pushed(none)).body()).contains("\"attributes\":{}");
        }
    }

    @Test
    void attributesThatTheContractDoesNotAllowAreRefused() throws Exception {
        String wrong = "each value in attributes must be a string of at most 512 characters, a number, or true or false";
        String many = IntStream.range(0, 16).mapToObj(i -> "\"a" + i + "\":1").collect(Collectors.joining(","));
        for (String value : List.of("null", "[\"a\"]", "{}", "\"" + "a".repeat(513) + "\"")) {
            refused(pushed("{\"a\":" + value + "}"), wrong);
        }
        refused(pushed("{\"a\":1e400}"), "each value in attributes is out of range");
        refused(pushed("{\"" + "a".repeat(65) + "\":1}"), "each name in attributes must have 1 to 64 characters");
        refused(pushed("{\"a\\u0000\":1}"), "each name in attributes cannot hold a NUL character");
        refused(pushed("{\"a\\ud83d\":1}"), "The body is not valid JSON");
        refused(pushed("{" + many + ",\"b\":1}"), "attributes may have at most 16 entries");
        refused(pushed("[]"), "attributes must be an object");

        assertThat(send("PUT", FAQ, pushed("{" + many + "}")).statusCode()).isEqualTo(202);
        assertThat(send("PUT", FAQ, pushed("{\"" + "💡".repeat(64) + "\":\"" + "💡".repeat(512) + "\"}")).statusCode()).isEqualTo(202);
    }

    private static String pushed(String attributes) {
        return "{\"title\":\"t\",\"content\":\"c\",\"acl\":[\"public\"],\"attributes\":" + attributes + "}";
    }

    /** All of them are in the body, so that an empty object takes them all away, and a body without them leaves them. */
    @Test
    void attributesChangeTogether() throws Exception {
        send("PUT", FAQ, pushed("{\"year\":2026,\"region\":\"jp\"}"));

        assertThat(send("PATCH", FAQ, "{\"locale\":\"ja\"}").body()).contains("\"attributes\":{\"region\":\"jp\",\"year\":2026}");
        assertThat(send("PATCH", FAQ, "{\"attributes\":{\"year\":2027}}").body()).contains("\"attributes\":{\"year\":2027}");
        assertThat(TestApi.DOCUMENTS.changed).isEqualTo(new Change(null, null, null, null, Map.of("year", new BigDecimal("2027"))));
        assertThat(send("PATCH", FAQ, "{\"attributes\":{}}").body()).contains("\"attributes\":{}");
    }

    /** Point 162: a filter goes to the search as it is written, whatever it joins. */
    @Test
    void aSearchIsNarrowedByAttributes() throws Exception {
        Filter year = new Filter.Compared(Filter.Comparison.GTE, "year", List.of(new BigDecimal("2026.0")));
        Filter regions = new Filter.Compared(Filter.Comparison.IN, "地域", List.of("日本", ""));
        String yearSent = "{\"type\":\"gte\",\"key\":\"year\",\"value\":2026.0}";
        String regionsSent = "{\"type\":\"in\",\"key\":\"地域\",\"value\":[\"日本\",\"\"]}";
        Map<String, Filter> filters = Map.of(yearSent, year, regionsSent, regions,
                "{\"type\":\"ne\",\"key\":\"open\",\"value\":false}", new Filter.Compared(Filter.Comparison.NE, "open", List.of(false)),
                "{\"type\":\"nin\",\"key\":\"n\",\"value\":[1,2.5],\"filters\":null}",
                new Filter.Compared(Filter.Comparison.NIN, "n", List.of(new BigDecimal("1"), new BigDecimal("2.5"))),
                "{\"type\":\"and\",\"filters\":[" + yearSent + ",{\"type\":\"or\",\"filters\":[" + regionsSent + "," + yearSent + "]}]}",
                new Filter.All(List.of(year, new Filter.Any(List.of(regions, year)))));

        for (Map.Entry<String, Filter> each : filters.entrySet()) {
            assertThat(send("POST", "/v1/retrieve", "{\"query\":\"q\",\"filter\":" + each.getKey() + "}").statusCode()).isEqualTo(200);
            assertThat(TestApi.RETRIEVAL.filter).isEqualTo(each.getValue());
        }
        assertThat(send("POST", "/v1/retrieve", "{\"query\":\"q\",\"filter\":null}").statusCode()).isEqualTo(200);
        assertThat(TestApi.RETRIEVAL.filter).isNull();
    }

    @Test
    void aFilterThatTheContractDoesNotAllowIsRefused() throws Exception {
        String text = "a string of at most 512 characters";
        String hundred = IntStream.range(0, 100).mapToObj(String::valueOf).collect(Collectors.joining(","));
        Map<String, String> wrong = new LinkedHashMap<>();
        wrong.put("{}", "filter.type must be one of: eq, ne, gt, gte, lt, lte, in, nin, and, or");
        wrong.put("{\"type\":\"not\",\"filters\":[]}", "filter.type must be one of: eq, ne, gt, gte, lt, lte, in, nin, and, or");
        wrong.put("{\"type\":\"and\"}", "filter.filters must have at least 1 entry");
        wrong.put("{\"type\":\"or\",\"filters\":[]}", "filter.filters must have at least 1 entry");
        wrong.put("{\"type\":\"or\",\"filters\":[null]}", "filter.filters[0] must be an object");
        wrong.put("{\"type\":\"and\",\"key\":\"a\",\"filters\":[]}", "filter of the type and takes no key and no value");
        wrong.put("{\"type\":\"eq\",\"key\":\"a\",\"value\":1,\"filters\":[]}", "filter of the type eq takes no filters");
        wrong.put("{\"type\":\"eq\",\"value\":1}", "filter.key must have 1 to 64 characters");
        wrong.put("{\"type\":\"eq\",\"key\":\"\",\"value\":1}", "filter.key must have 1 to 64 characters");
        wrong.put("{\"type\":\"eq\",\"key\":\"a\"}", "filter.value must be " + text + ", a number, or true or false");
        wrong.put("{\"type\":\"ne\",\"key\":\"a\",\"value\":[1]}", "filter.value must be " + text + ", a number, or true or false");
        wrong.put("{\"type\":\"gt\",\"key\":\"a\",\"value\":true}", "filter.value must be " + text + " or a number");
        wrong.put("{\"type\":\"lte\",\"key\":\"a\",\"value\":1e999}", "filter.value is out of range");
        wrong.put("{\"type\":\"in\",\"key\":\"a\",\"value\":1}", "filter.value must be a list with at least 1 entry");
        wrong.put("{\"type\":\"in\",\"key\":\"a\",\"value\":[]}", "filter.value must be a list with at least 1 entry");
        wrong.put("{\"type\":\"nin\",\"key\":\"a\",\"value\":[1,true]}", "filter.value[1] must be " + text + " or a number");
        wrong.put("{\"type\":\"nin\",\"key\":\"a\",\"value\":[1,\"1\"]}", "filter.value must be a list of strings alone or of numbers alone");
        wrong.put("{\"type\":\"or\",\"filters\":[{\"type\":\"eq\",\"key\":\"a\",\"value\":1},{\"type\":\"and\",\"filters\":["
                + "{\"type\":\"lt\",\"key\":\"a\",\"value\":\"" + "a".repeat(513) + "\"}]}]}",
                "filter.filters[1].filters[0].value must be " + text + " or a number");
        wrong.put("{\"type\":\"or\",\"filters\":[{\"type\":\"eq\",\"key\":\"a\",\"value\":1},{\"type\":\"in\",\"key\":\"a\",\"value\":["
                + hundred + "]}]}", "filter may compare with at most 100 values in all");
        // It is read no further than to the first value, or the first part, that is too many.
        wrong.put("{\"type\":\"in\",\"key\":\"a\",\"value\":[" + hundred + ",true]}", "filter may compare with at most 100 values in all");
        wrong.put(nested(101), "filter may have at most 100 parts of the types and, or in all");
        wrong.put("{\"type\":\"or\",\"filters\":[" + String.join(",", Collections.nCopies(100, nested(1))) + ",{}]}",
                "filter may have at most 100 parts of the types and, or in all");
        for (Map.Entry<String, String> each : wrong.entrySet()) {
            HttpResponse<String> response = send("POST", "/v1/retrieve", "{\"query\":\"q\",\"filter\":" + each.getKey() + "}");

            assertThat(response.statusCode()).as(each.getKey()).isEqualTo(400);
            assertThat(JSON.readValue(response.body(), Problem.class).getDetail()).as(each.getKey()).isEqualTo(each.getValue());
        }
        assertThat(send("POST", "/v1/retrieve", "{\"query\":\"q\",\"filter\":" + nested(300) + "}").statusCode())
                .as("deeper than any JSON may be").isEqualTo(400);
        assertThat(TestApi.RETRIEVAL.calls).isEmpty();
        assertThat(send("POST", "/v1/retrieve", "{\"query\":\"q\",\"filter\":{\"type\":\"in\",\"key\":\"a\",\"value\":[" + hundred + "]}}")
                .statusCode()).isEqualTo(200);
        assertThat(send("POST", "/v1/retrieve", "{\"query\":\"q\",\"filter\":" + nested(100) + "}").statusCode()).isEqualTo(200);
    }

    /** A filter that compares with one value, this deep in others. */
    private static String nested(int levels) {
        return "{\"type\":\"and\",\"filters\":[".repeat(levels) + "{\"type\":\"eq\",\"key\":\"a\",\"value\":1}" + "]}".repeat(levels);
    }

    /** Point 159: the host's server says for whom it searches, and is believed. */
    @Test
    void aSearchNamesTheUserItIsFor() throws Exception {
        assertThat(send("POST", "/v1/retrieve", "{\"query\":\"q\",\"external_user_id\":\"Jane Doe\"}").statusCode()).isEqualTo(200);
        assertThat(send("POST", "/v1/retrieve", "{\"query\":\"q\",\"external_user_id\":null}").statusCode()).isEqualTo(200);
        assertThat(TestApi.RETRIEVAL.calls).containsExactly("ten_test/app_test [default] for Jane Doe 10 q", "ten_test/app_test [default] 10 q");

        for (String id : List.of("", "a".repeat(256))) {
            HttpResponse<String> refused = send("POST", "/v1/retrieve", "{\"query\":\"q\",\"external_user_id\":\"" + id + "\"}");
            assertThat(refused.statusCode()).isEqualTo(400);
            assertThat(JSON.readValue(refused.body(), Problem.class).getDetail()).isEqualTo("external_user_id must have 1 to 255 characters");
        }
        assertThat(TestApi.RETRIEVAL.calls).hasSize(2);
    }

    /** Point 160: and in which groups that user is now. Nobody is in any without being somebody. */
    @Test
    void aSearchNamesTheGroupsOfItsUser() throws Exception {
        String user = "{\"query\":\"q\",\"external_user_id\":\"jane\",\"groups\":";
        assertThat(send("POST", "/v1/retrieve", user + "[\"staff\",\"客服 2 组\",\"staff\"]}").statusCode()).isEqualTo(200);
        assertThat(send("POST", "/v1/retrieve", "{\"query\":\"q\",\"groups\":[]}").statusCode()).isEqualTo(200);
        assertThat(TestApi.RETRIEVAL.calls).containsExactly("ten_test/app_test [default] for jane in [staff, 客服 2 组] 10 q",
                "ten_test/app_test [default] 10 q");

        for (Map.Entry<String, String> wrong : Map.of("{\"query\":\"q\",\"groups\":[\"staff\"]}",
                "groups needs external_user_id, the user who is in them", user + "[\"\"]}", "each group must have 1 to 255 characters").entrySet()) {
            HttpResponse<String> refused = send("POST", "/v1/retrieve", wrong.getKey());
            assertThat(refused.statusCode()).isEqualTo(400);
            assertThat(JSON.readValue(refused.body(), Problem.class).getDetail()).isEqualTo(wrong.getValue());
        }
        assertThat(TestApi.RETRIEVAL.calls).hasSize(2);
    }

    /** A citation shows the address as a link in a visitor's browser, so nothing but a web page's may come in. */
    @ParameterizedTest
    @ValueSource(strings = {"javascript:alert(1)", "data:text/html,x", "//shop.example/a", "/a", "ftp://shop.example/a", "https:/a",
            "https:a", "", "https://shop.example/a b", "https://shop.example/a\\u0000"})
    void anAddressThatIsNoWebPageIsRefused(String url) throws Exception {
        refused("{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\",\"url\":\"" + url + "\"}", URL_RULE);
    }

    @Test
    void anAddressHasALongestLengthAndMayBeJapanese() throws Exception {
        refused("{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\",\"url\":\"https://shop.example/" + "a".repeat(2_028) + "\"}", URL_RULE);
        assertThat(send("PUT", FAQ, "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\",\"url\":\"https://shop.example/" + "a".repeat(2_027) + "\"}")
                .statusCode()).isEqualTo(202);
        assertThat(send("PUT", FAQ, "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\",\"url\":\"https://みなと.example/営業時間\"}").statusCode())
                .isEqualTo(202);
    }

    /**
     * The text of a push stays in memory until the database has it, which may take a while, so a tenant's many pushes at
     * once find no more room than the instance has for them, and the next is told to come again.
     */
    @Test
    void manyLongDocumentsAtOnceFindNoRoom() throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        TestApi.DOCUMENTS.wait = written;
        String body = "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"" + "a".repeat(1_000_000) + "\"}";
        try (ExecutorService hosts = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResponse<String>>> held = new ArrayList<>();
            for (int host = 0; host < 4; host++) {
                held.add(hosts.submit(() -> send("PUT", FAQ, body)));
            }
            await().atMost(Duration.ofSeconds(20)).until(() -> TestApi.DOCUMENTS.calls.size() == 4);

            HttpResponse<String> refused = send("PUT", FAQ, body);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(429);
            assertThat(refused.headers().firstValue("Retry-After")).contains("1");
            assertThat(send("PUT", FAQ, "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"short\"}").statusCode()).isEqualTo(202);

            written.countDown();
            for (Future<HttpResponse<String>> each : held) {
                assertThat(each.get().statusCode()).isEqualTo(202);
            }
        } finally {
            written.countDown();
        }
        assertThat(send("PUT", FAQ, body).statusCode()).as("once they are written there is room again").isEqualTo(202);
    }

    @Test
    void aSearchReturnsPassagesWithTheirSources() throws Exception {
        TestApi.RETRIEVAL.passages = List.of(
                new Passage("default", "faq:1", "Hours", "https://shop.example/hours", "en",
                        Map.of("region", "jp", "since", new BigDecimal("2026"), "open", true), 3, "From 10 to 19.", DataClass.PUBLIC),
                new Passage("staff", "faq:2", "Parking", null, null, Map.of(), 1, "Free.", DataClass.PUBLIC));

        HttpResponse<String> found = send("POST", "/v1/retrieve", "{\"query\":\"When do you open?\"}");

        assertThat(found.statusCode()).as(found.body()).isEqualTo(200);
        assertThat(JSON.readTree(found.body())).isEqualTo(JSON.readTree("""
                {"passages": [
                    {"knowledge_base": "default", "external_id": "faq:1", "title": "Hours", "url": "https://shop.example/hours",
                        "locale": "en", "attributes": {"open": true, "region": "jp", "since": 2026}, "version": 3,
                        "content": "From 10 to 19."},
                    {"knowledge_base": "staff", "external_id": "faq:2", "title": "Parking", "attributes": {}, "version": 1,
                        "content": "Free."}]}
                """));
        send("POST", "/v1/retrieve", "{\"query\":\"q\",\"limit\":50,\"knowledge_bases\":null}");
        assertThat(TestApi.RETRIEVAL.calls).containsExactly("ten_test/app_test [default] 10 When do you open?",
                "ten_test/app_test [default] 50 q");
    }

    @Test
    void aSearchNamesItsKnowledgeBases() throws Exception {
        String ten = "\"a\",\"b\",\"c\",\"d\",\"e\",\"f\",\"g\",\"h\",\"i\",\"a\"";
        assertThat(send("POST", "/v1/retrieve", "{\"query\":\"q\",\"knowledge_bases\":[" + ten + "]}").statusCode()).isEqualTo(200);
        assertThat(TestApi.RETRIEVAL.calls).as("each once").containsExactly("ten_test/app_test [a, b, c, d, e, f, g, h, i] 10 q");

        HttpResponse<String> missing = send("POST", "/v1/retrieve", "{\"query\":\"q\",\"knowledge_bases\":[\"staff\",\"nobody\"]}");

        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(JSON.readValue(missing.body(), Problem.class)).returns("not_found", Problem::getCode)
                .returns("There is no knowledge base nobody", Problem::getDetail);
        for (String named : List.of("[]", "[" + ten + ",\"j\"]", "[\"a/b\"]", "[\"..\"]", "[\"\"]", "[null]", "[\"" + "a".repeat(201) + "\"]")) {
            HttpResponse<String> refused = send("POST", "/v1/retrieve", "{\"query\":\"q\",\"knowledge_bases\":" + named + "}");
            assertThat(refused.statusCode()).as(named).isEqualTo(400);
            assertThat(JSON.readValue(refused.body(), Problem.class).getDetail()).as(named)
                    .isEqualTo("knowledge_bases must be a list of 1 to 10 IDs of knowledge bases");
        }
        assertThat(TestApi.RETRIEVAL.calls).hasSize(2);
    }

    /**
     * ADR-0007, rule 5: a knowledge base is made first, so a slip in its name keeps nothing. Who reads or removes a document is
     * told of the slip too, as not_found alone would say that the document is gone.
     */
    @Test
    void aSlipInTheNameOfAKnowledgeBaseIsTold() throws Exception {
        String slip = "/v1/knowledge-bases/nobody/documents/faq:1";

        HttpResponse<String> pushed = send("PUT", slip, "{\"title\":\"t\",\"content\":\"c\",\"acl\":[\"public\"]}");

        assertThat(pushed.statusCode()).isEqualTo(404);
        assertThat(JSON.readValue(pushed.body(), Problem.class)).returns("not_found", Problem::getCode)
                .returns("There is no knowledge base nobody. Make it first", Problem::getDetail);
        for (String method : List.of("GET", "DELETE")) {
            HttpResponse<String> missing = send(method, slip, null);
            assertThat(missing.statusCode()).isEqualTo(404);
            assertThat(JSON.readValue(missing.body(), Problem.class)).as(method).returns("not_found", Problem::getCode)
                    .returns("There is no knowledge base nobody", Problem::getDetail);
            assertThat(JSON.readValue(send(method, FAQ, null).body(), Problem.class).getDetail()).as(method + " where there is one").isNull();
        }
    }

    @Test
    void aKnowledgeBaseIsMadeNamedAndRead() throws Exception {
        HttpResponse<String> made = send("PUT", STAFF, "{\"name\":\"For staff\"}");
        HttpResponse<String> named = send("PUT", STAFF, "{\"name\":\"社員用\"}");

        assertThat(made.statusCode()).as(made.body()).isEqualTo(201);
        assertThat(JSON.readTree(made.body())).isEqualTo(JSON.readTree("""
                {"knowledge_base_id": "staff", "name": "For staff", "created_at": "2027-01-01T00:00:00Z"}
                """));
        assertThat(named.statusCode()).isEqualTo(200);
        assertThat(named.body()).contains("\"name\":\"社員用\"");
        assertThat(send("GET", STAFF, null).body()).isEqualTo(named.body());
        assertThat(send("GET", "/v1/knowledge-bases/it", null).statusCode()).isEqualTo(404);
        assertThat(send("GET", STAFF, null, "On-Behalf-Of", "ten_lower").statusCode()).isEqualTo(404);
        assertThat(TestApi.KNOWLEDGE_BASES.calls).containsExactly("put ten_test/app_test staff For staff", "put ten_test/app_test staff 社員用",
                "find ten_test/app_test staff", "find ten_test/app_test it", "find ten_lower/app_lowertest staff");
    }

    @Test
    void aKnowledgeBaseIsRemovedButDefaultIsNot() throws Exception {
        send("PUT", STAFF, "{\"name\":\"For staff\"}");

        HttpResponse<String> removed = send("DELETE", STAFF, null);

        assertThat(removed.statusCode()).isEqualTo(204);
        assertThat(removed.body()).isEmpty();
        assertThat(send("GET", STAFF, null).statusCode()).isEqualTo(404);
        assertThat(send("DELETE", STAFF, null).statusCode()).isEqualTo(404);
        HttpResponse<String> kept = send("DELETE", "/v1/knowledge-bases/default", null);
        assertThat(kept.statusCode()).isEqualTo(400);
        assertThat(JSON.readValue(kept.body(), Problem.class)).returns("invalid_request", Problem::getCode)
                .returns("default cannot be removed, as every application keeps it, but each of its documents can", Problem::getDetail);
        assertThat(TestApi.KNOWLEDGE_BASES.calls).containsExactly("put ten_test/app_test staff For staff", "remove ten_test/app_test staff",
                "find ten_test/app_test staff", "remove ten_test/app_test staff");
    }

    /** Point 164: the host is told which assistants would lose it. One that is not there is not in use, whatever names it. */
    @Test
    void aKnowledgeBaseThatAssistantsAnswerFromStays() throws Exception {
        String from = "{\"knowledge_bases\":[\"staff\",\"%s\"],\"acl\":[\"public\"]}";
        send("PUT", "/v1/assistants/office", from.formatted("default"));
        send("PUT", "/v1/assistants/it", from.formatted("default"));
        assertThat(send("DELETE", STAFF, null).statusCode()).isEqualTo(404);
        send("PUT", STAFF, "{\"name\":\"For staff\"}");

        HttpResponse<String> kept = send("DELETE", STAFF, null);

        assertThat(kept.statusCode()).isEqualTo(409);
        assertThat(JSON.readValue(kept.body(), Problem.class)).returns("knowledge_base_in_use", Problem::getCode)
                .returns("It was not removed, as these assistants answer from it: it, office", Problem::getDetail);
        assertThat(send("GET", STAFF, null).statusCode()).isEqualTo(200);
        send("DELETE", "/v1/assistants/it", null);
        send("DELETE", "/v1/assistants/office", null);
        assertThat(send("DELETE", STAFF, null).statusCode()).isEqualTo(204);
    }

    @Test
    void knowledgeBasesAreListedPageByPage() throws Exception {
        for (String id : List.of("c", "a", "b")) {
            send("PUT", "/v1/knowledge-bases/" + id, "{\"name\":\"" + id + "\"}");
        }

        KnowledgeBaseList first = JSON.readValue(send("GET", "/v1/knowledge-bases?limit=2", null).body(), KnowledgeBaseList.class);
        HttpResponse<String> last = send("GET", "/v1/knowledge-bases?limit=2&cursor=" + first.getNextCursor(), null);

        assertThat(first.getData()).extracting(KnowledgeBase::getKnowledgeBaseId).containsExactly("a", "b");
        assertThat(first.getNextCursor()).isEqualTo("b");
        assertThat(last.body()).contains("\"knowledge_base_id\":\"c\"", "\"next_cursor\":null").doesNotContain("\"a\"", "\"b\"");
        send("GET", "/v1/knowledge-bases", null);
        assertThat(TestApi.KNOWLEDGE_BASES.calls).endsWith("list ten_test/app_test  3", "list ten_test/app_test b 3",
                "list ten_test/app_test  21");
        for (String bad : List.of("limit=0", "limit=101", "limit=a")) {
            HttpResponse<String> refused = send("GET", "/v1/knowledge-bases?" + bad, null);
            assertThat(refused.statusCode()).as(bad).isEqualTo(400);
            assertThat(JSON.readValue(refused.body(), Problem.class).getDetail()).isEqualTo("limit must be a whole number from 1 to 100");
        }
        HttpResponse<String> refused = send("GET", "/v1/knowledge-bases?cursor=a%2Fb", null);
        assertThat(refused.statusCode()).isEqualTo(400);
        assertThat(JSON.readValue(refused.body(), Problem.class).getDetail()).isEqualTo("cursor must be a next_cursor of this list");
    }

    /** Point 163: what a host has pushed comes back page by page, without the texts. */
    @Test
    void documentsAreListed() throws Exception {
        String body = "{\"title\":\"t\",\"content\":\"c\",\"acl\":[\"group:staff\"]}";
        for (String id : List.of("b", "a", "c")) {
            send("PUT", STAFF + "/documents/" + id, body);
        }
        send("PUT", FAQ, body);

        DocumentList first = JSON.readValue(send("GET", STAFF + "/documents?limit=2", null).body(), DocumentList.class);
        HttpResponse<String> last = send("GET", STAFF + "/documents?limit=2&cursor=" + first.getNextCursor(), null);

        assertThat(first.getData()).extracting(Document::getExternalId).containsExactly("a", "b");
        assertThat(first.getData().getFirst()).isEqualTo(JSON.readValue(send("GET", STAFF + "/documents/a", null).body(),
                Document.class));
        assertThat(first.getNextCursor()).isEqualTo("b");
        assertThat(last.body()).contains("\"external_id\":\"c\"", "\"pieces\":3", "\"next_cursor\":null").doesNotContain("\"a\"", "\"b\"");
        send("GET", STAFF + "/documents", null);
        assertThat(TestApi.DOCUMENTS.calls).contains("list ten_test/app_test staff  3", "list ten_test/app_test staff b 3")
                .endsWith("list ten_test/app_test staff  21");
        Map.of("staff/documents?limit=0", "limit must be a whole number from 1 to 100", "staff/documents?limit=101",
                "limit must be a whole number from 1 to 100", "staff/documents?limit=a", "limit must be a whole number from 1 to 100",
                "staff/documents?cursor=a%2Fb", "cursor must be a next_cursor of this list", "none/documents",
                "There is no knowledge base none").forEach((path, detail) -> {
                    HttpResponse<String> refused = assertDoesNotThrow(() -> send("GET", "/v1/knowledge-bases/" + path, null));
                    assertThat(refused.statusCode()).as(path).isEqualTo(path.startsWith("none") ? 404 : 400);
                    assertThat(JSON.readValue(refused.body(), Problem.class).getDetail()).as(path).isEqualTo(detail);
                });
    }

    /** Point 163. */
    @Test
    void theRoomForDocumentsIsShown() throws Exception {
        assertThat(send("GET", "/v1/knowledge-usage", null).body()).isEqualTo("{\"files\":{\"limit\":10737418240,\"used\":0},\"pieces\":{\"limit\":10000,\"used\":0}}");
        send("PUT", FAQ, "{\"title\":\"t\",\"content\":\"c\",\"acl\":[\"public\"]}");
        assertThat(send("GET", "/v1/knowledge-usage", null).body()).isEqualTo("{\"files\":{\"limit\":10737418240,\"used\":0},\"pieces\":{\"limit\":10000,\"used\":3}}");
        assertThat(TestApi.DOCUMENTS.calls).contains("pieces ten_test/app_test");
    }

    @Test
    void aKnowledgeBaseNeedsANameAndRoom() throws Exception {
        assertThat(send("PUT", STAFF, "{\"name\":\"" + "😀".repeat(100) + "\"}").statusCode()).isEqualTo(201);
        TestApi.KNOWLEDGE_BASES.reset();
        for (String body : List.of("{}", "{\"name\":null}", "{\"name\":\"\"}", "{\"name\":\" \\n\"}", "{\"name\":\"a\\u0000\"}",
                "{\"name\":\"" + "😀".repeat(101) + "\"}")) {
            HttpResponse<String> refused = send("PUT", STAFF, body);
            assertThat(refused.statusCode()).as(body).isEqualTo(400);
            assertThat(JSON.readValue(refused.body(), Problem.class).getDetail())
                    .isEqualTo("name must have 1 to 100 characters, and not spaces alone, nor a NUL character");
        }
        assertThat(TestApi.KNOWLEDGE_BASES.calls).isEmpty();
        TestApi.KNOWLEDGE_BASES.full = true;

        HttpResponse<String> full = send("PUT", STAFF, "{\"name\":\"For staff\"}");

        assertThat(full.statusCode()).isEqualTo(422);
        assertThat(JSON.readValue(full.body(), Problem.class)).returns("knowledge_limit_exceeded", Problem::getCode)
                .returns("The application has 100 knowledge bases, as many as it may, so none was made", Problem::getDetail);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"query\":null}", "{\"query\":\"\"}", "{\"query\":\" \\n\"}", "{\"query\":\"a\\u0000\"}",
            "{\"query\":\"q\",\"limit\":0}", "{\"query\":\"q\",\"limit\":51}", "{\"query\":\"q\",\"limit\":-1}",
            "{\"query\":\"q\",\"limit\":\"5\"}", "{\"query\":\"q\",\"limit\":1.5}"})
    void aSearchOutsideTheRulesIsRefused(String body) throws Exception {
        assertThat(send("POST", "/v1/retrieve", body).statusCode()).isEqualTo(400);
        assertThat(TestApi.RETRIEVAL.calls).isEmpty();
    }

    @Test
    void aQuestionMayHaveTwoThousandCharacters() throws Exception {
        assertThat(send("POST", "/v1/retrieve", "{\"query\":\"" + "😀".repeat(2_000) + "\"}").statusCode()).isEqualTo(200);
        assertThat(send("POST", "/v1/retrieve", "{\"query\":\"" + "a".repeat(2_001) + "\"}").statusCode()).isEqualTo(400);
    }

    /** A slash cannot get into the ID by its code either, and dots alone name another path. */
    @ParameterizedTest
    @ValueSource(strings = {"a%2Fb", "a/b", "..", ".", "%2E%2E"})
    void anIdThatIsAnotherPathReachesNothing(String id) throws Exception {
        String body = "{\"title\":\"t\",\"acl\":[\"public\"],\"content\":\"c\"}";
        assertThat(send("PUT", "/v1/knowledge-bases/default/documents/" + id, body).statusCode()).isBetween(400, 405);
        assertThat(send("PUT", "/v1/knowledge-bases/" + id + "/documents/faq:1", body).statusCode()).isBetween(400, 405);
        assertThat(send("PUT", "/v1/knowledge-bases/" + id, "{\"name\":\"n\"}").statusCode()).isBetween(400, 405);
        assertThat(TestApi.DOCUMENTS.calls).isEmpty();
        assertThat(TestApi.KNOWLEDGE_BASES.calls).isEmpty();
    }

    /** A job under way has no end, one that ended has, and one that failed says why. */
    @Test
    void aJobTellsHowItStands() throws Exception {
        Instant started = Instant.parse("2026-12-29T01:02:03Z");
        Instant ended = started.plusSeconds(5);
        TestApi.JOBS.jobs.put("job_run", new Jobs.Job("job_run", "document_ingestion", Jobs.Status.RUNNING, started, null, null));
        TestApi.JOBS.jobs.put("job_bad", new Jobs.Job("job_bad", "document_ingestion", Jobs.Status.FAILED, started, ended, "internal_error"));

        HttpResponse<String> running = send("GET", "/v1/jobs/job_run", null);
        Job failed = JSON.readValue(send("GET", "/v1/jobs/job_bad", null).body(), Job.class);

        assertThat(running.statusCode()).isEqualTo(200);
        assertThat(running.body()).isEqualTo("{\"created_at\":\"2026-12-29T01:02:03Z\",\"job_id\":\"job_run\",\"status\":\"running\","
                + "\"type\":\"document_ingestion\"}");
        assertThat(failed).returns("failed", Job::getStatus).returns("internal_error", Job::getErrorCode)
                .returns(ended.atOffset(ZoneOffset.UTC), Job::getFinishedAt);
        assertThat(send("GET", "/v1/jobs/job_none", null).statusCode()).isEqualTo(404);
        assertThat(TestApi.JOBS.calls).containsExactly("find ten_test/app_test job_run", "find ten_test/app_test job_bad",
                "find ten_test/app_test job_none");
    }
}
