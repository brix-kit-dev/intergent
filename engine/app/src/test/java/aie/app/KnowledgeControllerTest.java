package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import aie.core.jobs.api.Jobs;
import aie.core.trust.api.DataClass;
import aie.http.api.model.Document;
import aie.http.api.model.Job;
import aie.http.api.model.Problem;
import aie.modules.knowledge.api.Documents.Content;
import aie.modules.knowledge.api.Retrieval.Passage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

/** Point 144 over HTTP, without a database: pushing and reading a document, and reading a job. DocumentsTest has the rest. */
@Timeout(30)
@ExtendWith(QuietOutput.class)
class KnowledgeControllerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String FAQ = "/v1/knowledge/documents/faq:1";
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
        TestApi.DOCUMENTS.reset();
        TestApi.JOBS.reset();
        TestApi.RETRIEVAL.reset();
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

    private static void refused(String body, String detail) throws Exception {
        HttpResponse<String> response = send("PUT", FAQ, body);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
        assertThat(JSON.readValue(response.body(), Problem.class)).returns("invalid_request", Problem::getCode).returns(detail, Problem::getDetail);
        assertThat(TestApi.DOCUMENTS.calls).isEmpty();
    }

    /** Point 150: what is kept, searched and quoted is what a page says, and not how it is written. */
    @Test
    void ofAPageItsTextIsKept() throws Exception {
        HttpResponse<String> response = send("PUT", FAQ, """
                {"title":"営業時間","format":"html","content":"<nav>メニュー</nav><main><h1>営業時間</h1><p>10時から<b>19時</b>です。</p><script>a()</script></main>"}
                """);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(TestApi.DOCUMENTS.pushed.text()).isEqualTo("# 営業時間\n\n10時から19時です。");
    }

    /** Neither is taken for a page: a manual may well tell of tags. */
    @ParameterizedTest
    @ValueSource(strings = {"", ",\"format\":\"text\"", ",\"format\":\"markdown\"", ",\"format\":null"})
    void textAndMarkdownAreKeptAsTheyCame(String format) throws Exception {
        HttpResponse<String> response = send("PUT", FAQ, """
                {"title":"Tags","content":"## Bold\\n<b>x</b> &amp; <!-- so -->"%s}""".formatted(format));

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
                "ja-JP", DataClass.PUBLIC, List.of("public")));
        Document document = JSON.readValue(response.body(), Document.class);
        assertThat(document).returns("faq:1", Document::getExternalId).returns("営業時間", Document::getTitle)
                .returns(URI.create("https://shop.example/hours?a=1#top"), Document::getUrl).returns("ja-JP", Document::getLocale)
                .returns("public", Document::getDataClass).returns(List.of("public"), Document::getAcl)
                .returns(1, Document::getVersion).returns(null, Document::getSearchableVersion).returns("job_1", Document::getJobId);
        assertThat(response.body()).contains("\"searchable_version\":null").doesNotContain("19時");
        HttpResponse<String> read = send("GET", FAQ, null);
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.body()).isEqualTo(response.body());
        assertThat(TestApi.DOCUMENTS.calls).containsExactly("push ten_test/app_test faq:1", "find ten_test/app_test faq:1");
    }

    /** What a host may leave out: without an acl it is public, and the application's default class is for the module to find. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"title\":\"t\",\"content\":\"c\"}",
            "{\"title\":\"t\",\"content\":\"c\",\"url\":null,\"locale\":null,\"data_class\":null,\"acl\":null}"})
    void aTitleAndAContentAreEnough(String body) throws Exception {
        HttpResponse<String> response = send("PUT", FAQ, body);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(TestApi.DOCUMENTS.pushed).isEqualTo(new Content("t", "c", null, null, null, List.of("public")));
        assertThat(response.body()).doesNotContain("\"url\"", "\"locale\"");
    }

    @Test
    void aLowerTenantsDocumentsAreItsOwn() throws Exception {
        send("PUT", FAQ, "{\"title\":\"t\",\"content\":\"c\"}", "On-Behalf-Of", "ten_lower");

        assertThat(TestApi.DOCUMENTS.calls).containsExactly("push ten_lower/app_lowertest faq:1");
        assertThat(send("GET", FAQ, null).statusCode()).isEqualTo(404);
    }

    @Test
    void aDocumentIsRemovedOnce() throws Exception {
        send("PUT", FAQ, "{\"title\":\"t\",\"content\":\"c\"}");

        HttpResponse<String> removed = send("DELETE", FAQ, null);

        assertThat(removed.statusCode()).isEqualTo(204);
        assertThat(removed.body()).isEmpty();
        assertThat(send("GET", FAQ, null).statusCode()).isEqualTo(404);
        HttpResponse<String> again = send("DELETE", FAQ, null);
        assertThat(again.statusCode()).isEqualTo(404);
        assertThat(JSON.readValue(again.body(), Problem.class).getCode()).isEqualTo("not_found");
        assertThat(TestApi.DOCUMENTS.calls).contains("remove ten_test/app_test faq:1");
    }

    @Test
    void aClassAboveTheModelsIsRefused() throws Exception {
        TestApi.DOCUMENTS.ceiling = DataClass.INTERNAL;

        HttpResponse<String> response = send("PUT", FAQ, "{\"title\":\"t\",\"content\":\"c\",\"data_class\":\"personal\"}");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(JSON.readValue(response.body(), Problem.class)).returns("no_eligible_model", Problem::getCode)
                .returns("The document is personal, but the models that answer take data up to internal, so nothing was kept", Problem::getDetail);
    }

    @Test
    void aDocumentTooMuchForTheApplicationIsRefused() throws Exception {
        TestApi.DOCUMENTS.full = true;

        HttpResponse<String> response = send("PUT", FAQ, "{\"title\":\"t\",\"content\":\"c\"}");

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
        refused("{\"title\":\"t\"}", CONTENT_RULE);
        refused("{\"title\":\"t\",\"content\":\" \\n\\u3000\"}", CONTENT_RULE);
        refused("{\"title\":\"t\\u0000\",\"content\":\"c\"}", "title cannot hold a NUL character");
        refused("{\"title\":\"t\",\"content\":\"c\\u0000\"}", "content cannot hold a NUL character");
        refused("{\"title\":\"t\",\"content\":\"c\",\"locale\":\"nihongo!\"}",
                "locale must be a BCP 47 language tag of at most 35 characters, such as ja-JP");
        refused("{\"title\":\"t\",\"content\":\"c\",\"acl\":[\"user:1\"]}", "acl[0] must be one of: public");
        refused("{\"title\":\"t\",\"content\":\"c\",\"acl\":[]}", "acl must be [\"public\"]");
        refused("{\"title\":\"t\",\"content\":\"c\",\"acl\":[\"public\",\"public\"]}", "acl must be [\"public\"]");
        refused("{\"title\":\"t\",\"content\":\"c\",\"acl\":[null]}", "acl must be [\"public\"]");
        refused("{\"title\":\"t\",\"content\":\"c\",\"data_class\":\"secret\"}",
                "data_class must be one of: public, internal, personal, sensitive");
        refused("{\"title\":\"t\",\"content\":\"c\",\"version\":2}", "version is not a field of this request");
    }

    /** A citation shows the address as a link in a visitor's browser, so nothing but a web page's may come in. */
    @ParameterizedTest
    @ValueSource(strings = {"javascript:alert(1)", "data:text/html,x", "//shop.example/a", "/a", "ftp://shop.example/a", "https:/a",
            "https:a", "", "https://shop.example/a b", "https://shop.example/a\\u0000"})
    void anAddressThatIsNoWebPageIsRefused(String url) throws Exception {
        refused("{\"title\":\"t\",\"content\":\"c\",\"url\":\"" + url + "\"}", URL_RULE);
    }

    @Test
    void anAddressHasALongestLengthAndMayBeJapanese() throws Exception {
        refused("{\"title\":\"t\",\"content\":\"c\",\"url\":\"https://shop.example/" + "a".repeat(2_028) + "\"}", URL_RULE);
        assertThat(send("PUT", FAQ, "{\"title\":\"t\",\"content\":\"c\",\"url\":\"https://shop.example/" + "a".repeat(2_027) + "\"}")
                .statusCode()).isEqualTo(202);
        assertThat(send("PUT", FAQ, "{\"title\":\"t\",\"content\":\"c\",\"url\":\"https://みなと.example/営業時間\"}").statusCode())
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
        String body = "{\"title\":\"t\",\"content\":\"" + "a".repeat(1_000_000) + "\"}";
        try (ExecutorService hosts = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResponse<String>>> held = new ArrayList<>();
            for (int host = 0; host < 4; host++) {
                held.add(hosts.submit(() -> send("PUT", FAQ, body)));
            }
            await().atMost(Duration.ofSeconds(20)).until(() -> TestApi.DOCUMENTS.calls.size() == 4);

            HttpResponse<String> refused = send("PUT", FAQ, body);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(429);
            assertThat(refused.headers().firstValue("Retry-After")).contains("1");
            assertThat(send("PUT", FAQ, "{\"title\":\"t\",\"content\":\"short\"}").statusCode()).isEqualTo(202);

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
        TestApi.RETRIEVAL.passages = List.of(new Passage("faq:1", "Hours", "https://shop.example/hours", "en", 3, "From 10 to 19.", DataClass.PUBLIC),
                new Passage("faq:2", "Parking", null, null, 1, "Free.", DataClass.PUBLIC));

        HttpResponse<String> found = send("POST", "/v1/retrieve", "{\"query\":\"When do you open?\"}");

        assertThat(found.statusCode()).as(found.body()).isEqualTo(200);
        assertThat(JSON.readTree(found.body())).isEqualTo(JSON.readTree("""
                {"passages": [
                    {"external_id": "faq:1", "title": "Hours", "url": "https://shop.example/hours", "locale": "en", "version": 3,
                        "content": "From 10 to 19."},
                    {"external_id": "faq:2", "title": "Parking", "version": 1, "content": "Free."}]}
                """));
        send("POST", "/v1/retrieve", "{\"query\":\"q\",\"limit\":50}");
        assertThat(TestApi.RETRIEVAL.calls).containsExactly("ten_test/app_test 10 When do you open?", "ten_test/app_test 50 q");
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
        assertThat(send("PUT", "/v1/knowledge/documents/" + id, "{\"title\":\"t\",\"content\":\"c\"}").statusCode()).isBetween(400, 405);
        assertThat(TestApi.DOCUMENTS.calls).isEmpty();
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
