package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.TestDatabase;
import aie.core.tenancy.api.Provisioning;
import aie.core.tenancy.internal.DatabaseProvisioning;
import aie.http.api.model.Conversation;
import aie.http.api.model.Message;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The spot checks of S-6 (M3-7-1) on the real api and the real database: personal data that reaches a log on the way
 * reaches it only masked, a write the database refuses is logged by what refused it, never by the values, and a model
 * that fails is logged by its reason, never by the rest of what it was told. A sensitive call's lines hold nothing of
 * what was said at all (M3-7-2-2). The data they plant is {@link PlantedData}'s, which verify.sh looks for in the whole
 * build's log as well.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class LogSpotCheckTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Spring MVC writes each body it reads or writes here, a summary at DEBUG and all of it at TRACE; M3-7-2-3 drops them. */
    private static final String BODY_LOGGER = "org.springframework.web.servlet.mvc.method.annotation";
    /** Spring JDBC writes each value it binds to a statement here, at TRACE, such as a message's text. */
    private static final String VALUES_LOGGER = "org.springframework.jdbc.core.StatementCreatorUtils";

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static ConfigurableApplicationContext api;
    private static int port;
    private static String key;
    /** Anthropic, which checks each key placed (point 53-4-2-2) and quotes the key in each of its refusals. */
    private static StandInAnthropic claude;

    @BeforeAll
    static void startTheApi() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        claude = new StandInAnthropic();
        api = ApiRole.start("--server.port=0", "--engine.database.url=" + DATABASE.getJdbcUrl(),
                "--engine.app.password=" + TestDatabase.APP_PASSWORD, TestApi.SESSION_KEY_SETTING, TestApi.REGION_SETTING,
                "--engine.model.anthropic.base.url=" + claude.baseUrl(), TestApi.AUDIT_KEY_SETTING, TestApi.MODEL_KEYS_KEY_SETTING,
                TestApi.BUDGET_SETTING);
        port = ((ServletWebServerApplicationContext) api).getWebServer().getPort();
        Provisioning provisioning = new DatabaseProvisioning(PgRuntime.connect(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD));
        String tenant = provisioning.createTenant("jp1", null);
        key = provisioning.createKey(tenant, provisioning.createApplication(tenant, "test", "internal")).key();
    }

    @AfterAll
    static void stopTheApi() {
        try {
            api.close();
        } finally {
            claude.close();
        }
    }

    private static HttpResponse<String> post(String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30)).POST(BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A request to the model keys with the test's server key, and a body, or none. */
    private static HttpResponse<String> modelKeys(String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + key).timeout(Duration.ofSeconds(30));
        if (body == null) {
            request.method(method, BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json").method(method, BodyPublishers.ofString(body));
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String placing(String modelKey) {
        return "{\"api_key\":\"" + modelKey + "\",\"attestation_version\":\"" + ModelKeysControllerTest.ATTESTATION_VERSION + "\"}";
    }

    /** A conversation of the host's user with this ID. */
    private static String conversation(String externalUserId) throws Exception {
        HttpResponse<String> started = post("/v1/conversations", "{\"external_user_id\":\"" + externalUserId + "\"}");
        assertThat(started.statusCode()).as(started.body()).isEqualTo(201);
        return JSON.readValue(started.body(), Conversation.class).getId();
    }

    /**
     * With Spring JDBC writing every value it binds, as an operator might turn on for a while, a conversation for a host's
     * user whose ID is a telephone number, and a message with a card number, a telephone number and an email address,
     * reach the log masked, and none of them as it was. Spring MVC's lines with the bodies, at TRACE as well, are not
     * written at all (M3-7-2-3). No session is asked for here: its answer, which Spring would write, holds a token.
     */
    @Test
    void personalDataInRequestsReachesTheLogOnlyMasked(CapturedOutput output) throws Exception {
        LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        int from = output.getOut().length();
        logging.setLogLevel(BODY_LOGGER, LogLevel.TRACE);
        logging.setLogLevel(VALUES_LOGGER, LogLevel.TRACE);
        try {
            String id = conversation(PlantedData.PHONE);
            HttpResponse<String> answered = post("/v1/conversations/" + id + "/messages", "{\"text\":\"Card " + PlantedData.CARD
                    + ", call " + PlantedData.PHONE + " or write to " + PlantedData.EMAIL + " [fake pieces=1 delay=1ms]\"}");

            assertThat(answered.statusCode()).as(answered.body()).isEqualTo(200);
        } finally {
            logging.setLogLevel(BODY_LOGGER, null);
            logging.setLogLevel(VALUES_LOGGER, null);
        }

        String logged = output.getOut().substring(from);
        assertThat(logged).contains("parameter value [[phone]]", "parameter value [Card [card], call [phone] or write to [email]")
                .doesNotContain(PlantedData.PHONE, PlantedData.EMAIL, PlantedData.CARD, "Read \"application/json", "Writing [");
    }

    /**
     * M3-7-2-3: with every logger of Spring and Tomcat at TRACE, the most an operator could turn on, a call its caller
     * declares sensitive leaves nothing of what was said in any line, neither as it was nor masked, and no key: Spring's
     * lines with bodies and arguments and Tomcat's line with the request as it came are not written, which come before
     * the call's class is known, and every line of other libraries after that is withheld (M3-7-2-2). It found Tomcat's
     * line, with the key in Authorization and the body; should a later Spring or Tomcat write such a line in a new way,
     * it finds that too.
     */
    @Test
    void aSensitiveCallsWordsReachNoLineWithSpringAndTomcatAtTrace(CapturedOutput output) throws Exception {
        String id = conversation("spot-check-trace");
        LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        int from = output.getOut().length();
        logging.setLogLevel("org.springframework", LogLevel.TRACE);
        logging.setLogLevel("org.apache", LogLevel.TRACE);
        HttpResponse<String> answered;
        try {
            answered = post("/v1/conversations/" + id + "/messages", "{\"text\":\"" + PlantedData.ROW + ": card " + PlantedData.CARD
                    + ", call " + PlantedData.PHONE + " or write to " + PlantedData.EMAIL + " [fake pieces=1 delay=1ms]\","
                    + "\"data_class\":\"sensitive\"}");
        } finally {
            logging.setLogLevel("org.springframework", null);
            logging.setLogLevel("org.apache", null);
        }

        assertThat(answered.statusCode()).as(answered.body()).isEqualTo(200);
        String logged = output.getOut().substring(from);
        assertThat(logged).contains(" TRACE ", "[sensitive] o.s.", MetadataOnly.WITHHELD);
        // The message as the rules mask it, whole: a single placeholder is no proof, since Tomcat's TRACE lines hold
        // numbers that pass for a card. A failure names what it found, never the value, so a key cannot reach the build's log.
        Map<String, String> words = Map.of("the marker", PlantedData.ROW, "the phone", PlantedData.PHONE, "the email",
                PlantedData.EMAIL, "the card", PlantedData.CARD, "the masked message", "card [card], call [phone] or write to [email]",
                "the key", key);
        assertThat(words.entrySet().stream().filter(word -> logged.contains(word.getValue())).map(Map.Entry::getKey).sorted())
                .as("what reached the log").isEmpty();
    }

    /**
     * Point 53-2-2, S-6: with every logger of Spring, Tomcat, the engine and Anthropic's library and its HTTP client at
     * TRACE, the most an operator could turn on, an application's own model key reaches no line, neither as it was nor
     * masked: placed, replaced, rejected as no API key, refused in a body that is not JSON, listed and removed; and since
     * point 53-4-2-2, checked by Anthropic, which refuses, fails on or limits some of them with a message that quotes the
     * key. Spring's lines with bodies are not written (M3-7-2-3); were one written, the log would mask its key. A failure
     * names what it found, never the value.
     */
    @Test
    void aModelKeyReachesNoLineWithEverythingAtTrace(CapturedOutput output) throws Exception {
        Map<String, String> keys = Map.of("the first key", FakeModelKeys.anthropic(41), "the second key", FakeModelKeys.anthropic(42),
                "the OAuth token", FakeModelKeys.anthropic("oat01", 43), "the JWT", FakeModelKeys.jwt(44),
                "the key in a broken body", FakeModelKeys.anthropic(45), "the key Anthropic refused",
                FakeModelKeys.anthropic("refused", 46), "the key Anthropic failed on", FakeModelKeys.anthropic("failing", 47),
                "the key Anthropic limited", FakeModelKeys.anthropic("limited", 48));
        LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        List<String> loggers = List.of("org.springframework", "org.apache", "aie", "com.anthropic", "okhttp3");
        List<Integer> statuses = new ArrayList<>();
        int from = output.getOut().length();
        loggers.forEach(logger -> logging.setLogLevel(logger, LogLevel.TRACE));
        try {
            statuses.add(modelKeys("PUT", "/v1/model-keys/anthropic", placing(keys.get("the first key"))).statusCode());
            statuses.add(modelKeys("PUT", "/v1/model-keys/anthropic", placing(keys.get("the second key"))).statusCode());
            statuses.add(modelKeys("PUT", "/v1/model-keys/anthropic", placing(keys.get("the OAuth token"))).statusCode());
            statuses.add(modelKeys("PUT", "/v1/model-keys/anthropic", placing(keys.get("the JWT"))).statusCode());
            statuses.add(modelKeys("PUT", "/v1/model-keys/anthropic", "{\"api_key\":\"" + keys.get("the key in a broken body"))
                    .statusCode());
            statuses.add(modelKeys("PUT", "/v1/model-keys/anthropic", placing(keys.get("the key Anthropic refused"))).statusCode());
            statuses.add(modelKeys("PUT", "/v1/model-keys/anthropic", placing(keys.get("the key Anthropic failed on"))).statusCode());
            statuses.add(modelKeys("PUT", "/v1/model-keys/anthropic", placing(keys.get("the key Anthropic limited"))).statusCode());
            statuses.add(modelKeys("GET", "/v1/model-keys", null).statusCode());
            statuses.add(modelKeys("DELETE", "/v1/model-keys/anthropic", null).statusCode());
        } finally {
            loggers.forEach(logger -> logging.setLogLevel(logger, null));
        }

        assertThat(statuses).containsExactly(200, 200, 422, 422, 400, 422, 503, 503, 200, 204);
        String logged = output.getOut().substring(from);
        assertThat(logged).contains(" TRACE ", "tenancy_model_keys", "The provider anthropic took the key",
                "The provider anthropic refused the key", "The provider anthropic said nothing about the key");
        assertThat(keys.entrySet().stream().filter(each -> logged.contains(each.getValue())).map(Map.Entry::getKey).sorted())
                .as("what reached the log").isEmpty();
        assertThat(logged.contains("-<masked>")).as("a masked key reached the log").isFalse();
    }

    /**
     * A message whose insert a check of the database refuses is 500, and its log line names the check, but holds none
     * of the values the database refused, neither the text nor the row. PostgreSQL leaves a row's values out of its own
     * errors where row-level security applies, as it does to every table of the engine, and the driver leaves out every
     * detail of an error besides, which PgRuntimeTest shows on a table without it. The line carries the call's class as
     * far as it was known (M3-7-2-1).
     */
    @Test
    void aWriteTheDatabaseRefusesIsLoggedWithoutItsValues(CapturedOutput output) throws Exception {
        String id = conversation("spot-check");
        // NOT VALID: the check refuses what is written from now on, and leaves the messages of the other tests as they are.
        TestDatabase.asAdmin(DATABASE, "ALTER TABLE engine.conversation_messages ADD CONSTRAINT spot_check_refuses CHECK (text NOT LIKE '%"
                + PlantedData.ROW + "%') NOT VALID");
        try {
            int from = output.getOut().length();

            HttpResponse<String> refused = post("/v1/conversations/" + id + "/messages", "{\"text\":\"" + PlantedData.ROW + ", call "
                    + PlantedData.PHONE + "\"}");

            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(500);
            assertThat(output.getOut().substring(from)).contains("The request failed", "spot_check_refuses")
                    .doesNotContain(PlantedData.ROW, PlantedData.PHONE, "Failing row");
            // The question was never stored, so its line carries the class the check found: personal (M3-7-2-1).
            assertThat(output.getOut().substring(from).lines().filter(line -> line.contains("The request failed")))
                    .singleElement().asString().containsPattern("\\] \\[[0-9a-f]{32}\\] \\[personal\\] ");
        } finally {
            TestDatabase.asAdmin(DATABASE, "ALTER TABLE engine.conversation_messages DROP CONSTRAINT spot_check_refuses");
        }
    }

    /**
     * A message with a bracket the fake model cannot read fails with model_failed, and the gateway's warning gives the
     * model's reason, which quotes the bracket: the telephone number in it only masked, as the model was shown it
     * (M3-4-2) and as every line is written, either of which keeps it out of the log alone; and nothing else of the
     * message, neither its words nor the personal data beside the bracket.
     */
    @Test
    void aModelThatFailsOnWhatItWasToldIsLoggedWithoutWhatWasSaid(CapturedOutput output) throws Exception {
        String id = conversation("spot-check-model");
        int from = output.getOut().length();

        HttpResponse<String> failed = post("/v1/conversations/" + id + "/messages", "{\"text\":\"" + PlantedData.ROW + ": card "
                + PlantedData.CARD + ", write to " + PlantedData.EMAIL + " [fake pieces=" + PlantedData.PHONE + "]\"}");

        assertThat(failed.statusCode()).as(failed.body()).isEqualTo(200);
        assertThat(JSON.readValue(failed.body(), Message.class).getCode()).as(failed.body()).isEqualTo("model_failed");
        assertThat(output.getOut().substring(from)).contains("The model fake failed the task", "not [phone")
                .doesNotContain(PlantedData.ROW, PlantedData.PHONE, PlantedData.EMAIL, PlantedData.CARD);
    }

    /**
     * M3-7-2-2: the lines of a call its caller declares sensitive keep to metadata. Its model fails on a bracket that
     * quotes a telephone number, and the database refuses its question: the gateway's line gives only the kind of the
     * failure, the request's line only the classes of its exceptions, and nothing of what was said reaches the log,
     * neither as it was nor masked.
     */
    @Test
    void aSensitiveCallsLinesHoldNothingOfWhatWasSaid(CapturedOutput output) throws Exception {
        String failing = conversation("spot-check-sensitive");
        String refusing = conversation("spot-check-sensitive-refused");
        int from = output.getOut().length();

        HttpResponse<String> failed = post("/v1/conversations/" + failing + "/messages", "{\"text\":\"" + PlantedData.ROW + ": card "
                + PlantedData.CARD + ", write to " + PlantedData.EMAIL + " [fake pieces=" + PlantedData.PHONE + "]\","
                + "\"data_class\":\"sensitive\"}");
        // NOT VALID: the check refuses what is written from now on, and leaves the messages of the other tests as they are.
        TestDatabase.asAdmin(DATABASE, "ALTER TABLE engine.conversation_messages ADD CONSTRAINT spot_check_refuses CHECK (text NOT LIKE '%"
                + PlantedData.ROW + "%') NOT VALID");
        HttpResponse<String> refused;
        try {
            refused = post("/v1/conversations/" + refusing + "/messages", "{\"text\":\"" + PlantedData.ROW + ", call "
                    + PlantedData.PHONE + "\",\"data_class\":\"sensitive\"}");
        } finally {
            TestDatabase.asAdmin(DATABASE, "ALTER TABLE engine.conversation_messages DROP CONSTRAINT spot_check_refuses");
        }

        assertThat(failed.statusCode()).as(failed.body()).isEqualTo(200);
        assertThat(JSON.readValue(failed.body(), Message.class).getCode()).as(failed.body()).isEqualTo("model_failed");
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(500);
        assertThat(output.getOut().substring(from))
                .contains("The model fake failed the task", "after 0 piece(s): REJECTED\n", "The request failed",
                        "aie.ports.DatabaseException", "Caused by: org.springframework.dao.DataIntegrityViolationException",
                        "Caused by: org.postgresql.util.PSQLException")
                .doesNotContain(PlantedData.ROW, PlantedData.PHONE, PlantedData.EMAIL, PlantedData.CARD, "[phone", "[email]",
                        "[card]", "The query failed", "spot_check_refuses", ": null");
    }
}
