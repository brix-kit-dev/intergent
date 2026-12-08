package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ModelKey;
import aie.http.api.model.ModelKeyList;
import aie.http.api.model.Problem;
import aie.http.api.model.PutModelKeyRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.context.ConfigurableApplicationContext;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The model-keys operations (point 53-2-2, ADR-0002 decisions 2 and 4) on the real web stack, with stand-in keys that
 * keep what is placed in memory, and the tests' pack, which takes a tenant's key for anthropic alone. ModelKeysTest keeps
 * the keys on the database, and ApiRoleTest places them through the real api. The keys here are made up when the tests
 * run, and no failure prints one: a key is compared, never shown.
 */
@Timeout(30)
@ExtendWith(QuietOutput.class)
class ModelKeysControllerTest {

    private static final Path CONTRACT = Path.of("../../contracts/openapi.yaml");
    /** The contract's x-model-key-attestation: the text an application's owner confirms before placing a key. */
    private static final Map<String, Object> ATTESTATION = attestation();
    /** The version of the attestation's text, which the engine takes and no other. */
    static final String ATTESTATION_VERSION = String.valueOf(ATTESTATION.get("version"));
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ANTHROPIC = "anthropic";
    private static final String KEY_RULE = "api_key must be 20 to 512 printable ASCII characters without spaces, as the "
            + "provider issued it";
    private static final String VERSION_RULE = "attestation_version must be the current version of x-model-key-attestation, "
            + ATTESTATION_VERSION;
    private static final String LIMIT_RULE = "limit must be a whole number from 1 to 100";
    private static final String CURSOR_RULE = "cursor must be a next_cursor of this list";
    private static final String ONLY_API_KEYS = ", not an API key. Create an API key in the provider's console and place that";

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
    }

    @BeforeEach
    void forgetEarlierKeys() {
        TestApi.MODEL_KEYS.reset();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> attestation() {
        try {
            Map<String, Object> contract = new Yaml(new SafeConstructor(new LoaderOptions())).load(Files.readString(CONTRACT));
            return (Map<String, Object>) contract.get("x-model-key-attestation");
        } catch (IOException e) {
            throw new IllegalStateException("The contract could not be read", e);
        }
    }

    /** A body that places this key under this version, as JSON writes them. */
    private static String body(String key, String version) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("api_key", key);
        body.put("attestation_version", version);
        return JSON.writeValueAsString(body);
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

    private static HttpResponse<String> put(String provider, String body, String... headers) throws Exception {
        return send("PUT", "/v1/model-keys/" + provider, body, headers);
    }

    private static HttpResponse<String> place(String provider, String key, String... headers) throws Exception {
        return put(provider, body(key, ATTESTATION_VERSION), headers);
    }

    private static HttpResponse<String> list(String query, String... headers) throws Exception {
        return send("GET", "/v1/model-keys" + query, null, headers);
    }

    private static HttpResponse<String> remove(String provider, String... headers) throws Exception {
        return send("DELETE", "/v1/model-keys/" + provider, null, headers);
    }

    /** The answer's problem, after checking its status. A problem never holds a key, so it may be shown. */
    private static Problem problem(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
        return JSON.readValue(response.body(), Problem.class);
    }

    private static ModelKeyList page(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readValue(response.body(), ModelKeyList.class);
    }

    private static List<String> providers(ModelKeyList page) {
        return page.getData().stream().map(aie.http.api.model.ModelKey::getProvider).toList();
    }

    /** The stand-in's key in use for the provider, compared here so that no failure prints it. */
    private static boolean inUse(Owner owner, String provider, String key) {
        return TestApi.MODEL_KEYS.open(owner.tenantId(), owner.applicationId(), provider).map(ModelKey::reveal)
                .map(key::equals).orElse(false);
    }

    /**
     * A key placed comes back as the contract writes a ModelKey: its provider, its last four characters, its status and
     * when it was placed, in UTC, and never the key. The keys keep it with the caller's server key and the attestation's
     * version.
     */
    @Test
    void aPlacedKeyComesBackWithoutItself() throws Exception {
        String key = FakeModelKeys.anthropic(1);
        Instant before = Instant.now();

        HttpResponse<String> placed = place(ANTHROPIC, key);

        assertThat(placed.statusCode()).as(placed.body()).isEqualTo(200);
        assertThat(placed.body().contains(key)).as("the answer holds the key").isFalse();
        assertThat(placed.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/json"));
        Map<String, Object> fields = JSON.readValue(placed.body(), new TypeReference<LinkedHashMap<String, Object>>() {
        });
        assertThat(fields.keySet()).containsExactlyInAnyOrder("provider", "last4", "status", "created_at");
        assertThat(fields).containsEntry("provider", ANTHROPIC).containsEntry("last4", key.substring(key.length() - 4))
                .containsEntry("status", "active");
        OffsetDateTime createdAt = OffsetDateTime.parse((String) fields.get("created_at"));
        assertThat(createdAt.getOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(createdAt.toInstant()).isBetween(before.minusSeconds(1), Instant.now());
        assertThat(inUse(TestApi.OWNER, ANTHROPIC, key)).as("the key placed is in use").isTrue();
        TestApi.StandInModelKeys.Placed kept = TestApi.MODEL_KEYS.placed("ten_test", "app_test", ANTHROPIC).orElseThrow();
        assertThat(kept.attestedVersion()).isEqualTo(ATTESTATION_VERSION);
        assertThat(kept.placedBy()).isEqualTo(TestApi.OWNER.keyId());
    }

    /** Another key for the provider replaces the one in use, which the keys wipe: one key per provider. */
    @Test
    void anotherKeyReplacesTheOneInUse() throws Exception {
        String first = FakeModelKeys.anthropic(2);
        String second = FakeModelKeys.anthropic(3);

        assertThat(place(ANTHROPIC, first).statusCode()).isEqualTo(200);
        assertThat(place(ANTHROPIC, second).statusCode()).isEqualTo(200);

        ModelKeyList listed = page(list(""));
        assertThat(providers(listed)).containsExactly(ANTHROPIC);
        assertThat(listed.getData().getFirst().getLast4()).isEqualTo(second.substring(second.length() - 4));
        assertThat(inUse(TestApi.OWNER, ANTHROPIC, second)).as("the second key is in use").isTrue();
    }

    /**
     * The keys come in the order of their providers' names as Java compares them, whatever order the keys give them in,
     * a page at a time: - comes before the digits and the letters, as no collation of a database need agree. The cursor
     * is the provider of a page's last key, and the last page has none.
     */
    @Test
    void theKeysComeInTheOrderOfTheirProvidersAPageAtATime() throws Exception {
        for (String provider : List.of("openai", "bone", ANTHROPIC, "b-two")) {
            TestApi.MODEL_KEYS.place(TestApi.OWNER, provider, ModelKey.of(FakeModelKeys.anthropic(provider.length())), "2026-12-08");
        }

        ModelKeyList all = page(list(""));
        assertThat(providers(all)).containsExactly(ANTHROPIC, "b-two", "bone", "openai");
        assertThat(all.getNextCursor()).isNull();
        assertThat(list("").body()).contains("\"next_cursor\":null");

        ModelKeyList first = page(list("?limit=2"));
        assertThat(providers(first)).containsExactly(ANTHROPIC, "b-two");
        assertThat(first.getNextCursor()).isEqualTo("b-two");
        ModelKeyList second = page(list("?limit=2&cursor=b-two"));
        assertThat(providers(second)).containsExactly("bone", "openai");
        assertThat(second.getNextCursor()).isNull();

        assertThat(page(list("?limit=4")).getNextCursor()).isNull();
        assertThat(page(list("?limit=3")).getNextCursor()).isEqualTo("bone");
        assertThat(providers(page(list("?limit=3&cursor=bone")))).containsExactly("openai");
    }

    /** A key removed between two pages moves no other: the next page starts after the cursor's provider all the same. */
    @Test
    void aKeyRemovedBetweenPagesMovesNoOther() throws Exception {
        for (String provider : List.of(ANTHROPIC, "b-two", "bone")) {
            TestApi.MODEL_KEYS.place(TestApi.OWNER, provider, ModelKey.of(FakeModelKeys.anthropic(provider.length())), "2026-12-08");
        }
        ModelKeyList first = page(list("?limit=2"));

        assertThat(remove(first.getNextCursor()).statusCode()).isEqualTo(204);

        assertThat(providers(page(list("?limit=2&cursor=" + first.getNextCursor())))).containsExactly("bone");
        assertThat(providers(page(list("?cursor=zzz")))).isEmpty();
    }

    /** Removing a key leaves the provider without one: it is not listed, and a second removal finds nothing. */
    @Test
    void aRemovedKeyIsGone() throws Exception {
        assertThat(place(ANTHROPIC, FakeModelKeys.anthropic(4)).statusCode()).isEqualTo(200);

        HttpResponse<String> removed = remove(ANTHROPIC);

        assertThat(removed.statusCode()).isEqualTo(204);
        assertThat(removed.body()).isEmpty();
        assertThat(page(list("")).getData()).isEmpty();
        assertThat(TestApi.MODEL_KEYS.open("ten_test", "app_test", ANTHROPIC)).isEmpty();
        assertThat(problem(remove(ANTHROPIC), 404).getCode()).isEqualTo("not_found");
    }

    /**
     * ADR-0002 decisions 1 and 8: a provider the cell's pack does not take a tenant's key for is not found, the pack's
     * other providers too, and nothing is placed. It is found before the key is looked at.
     */
    @Test
    void aProviderThePackDoesNotTakeIsNotFound() throws Exception {
        for (String provider : List.of("openai", "fake", "nowhere")) {
            assertThat(problem(place(provider, FakeModelKeys.anthropic(5)), 404).getCode()).as(provider).isEqualTo("not_found");
        }
        assertThat(problem(place("openai", FakeModelKeys.anthropic("oat01", 6)), 404).getCode()).isEqualTo("not_found");
        assertThat(TestApi.MODEL_KEYS.calls).isEmpty();
    }

    /** A key placed for a provider the pack no longer takes can still be removed. */
    @Test
    void aKeyOfAProviderNoLongerTakenCanBeRemoved() throws Exception {
        TestApi.MODEL_KEYS.place(TestApi.OWNER, "retired", ModelKey.of(FakeModelKeys.anthropic(7)), "2026-12-08");

        assertThat(remove("retired").statusCode()).isEqualTo(204);
        assertThat(page(list("")).getData()).isEmpty();
    }

    /** Blueprint 6.5: with On-Behalf-Of, the keys are those of the lower tenant's application the key acts as. */
    @Test
    void onBehalfOfALowerTenantItsApplicationsKeysAreMeant() throws Exception {
        String key = FakeModelKeys.anthropic(8);
        Owner lower = new Owner(TestApi.OWNER.keyId(), "ten_lower", "app_lowertest");

        assertThat(place(ANTHROPIC, key, "On-Behalf-Of", "ten_lower").statusCode()).isEqualTo(200);

        assertThat(inUse(lower, ANTHROPIC, key)).as("the lower tenant's key is in use").isTrue();
        assertThat(page(list("")).getData()).isEmpty();
        assertThat(providers(page(list("", "On-Behalf-Of", "ten_lower")))).containsExactly(ANTHROPIC);
        assertThat(remove(ANTHROPIC).statusCode()).isEqualTo(404);
        assertThat(remove(ANTHROPIC, "On-Behalf-Of", "ten_lower").statusCode()).isEqualTo(204);
    }

    static Stream<Arguments> notApiKeys() {
        return Stream.of(
                arguments(named("Anthropic's OAuth token", FakeModelKeys.anthropic("oat01", 9)), "an OAuth token"),
                arguments(named("Anthropic's OAuth refresh token", FakeModelKeys.anthropic("ort01", 10)), "an OAuth token"),
                arguments(named("Anthropic's admin key", FakeModelKeys.anthropic("admin01", 11)), "an admin key"),
                arguments(named("a JWT", FakeModelKeys.jwt(12)), "a JWT"));
    }

    /**
     * ADR-0002 decision 2: a key whose shape shows it is not an API key, such as the token of a sign-in to a Claude
     * subscription, is model_key_rejected. The detail names its kind and what to place instead, never the key, and the
     * key in use stays.
     */
    @ParameterizedTest
    @MethodSource("notApiKeys")
    void aKeyThatIsNoApiKeyIsRejected(String key, String kind) throws Exception {
        String inUse = FakeModelKeys.anthropic(13);
        assertThat(place(ANTHROPIC, inUse).statusCode()).isEqualTo(200);
        TestApi.MODEL_KEYS.calls.clear();

        HttpResponse<String> rejected = place(ANTHROPIC, key);

        assertThat(rejected.body().contains(key)).as("the answer holds the key").isFalse();
        Problem problem = problem(rejected, 422);
        assertThat(problem.getCode()).isEqualTo("model_key_rejected");
        assertThat(problem.getDetail()).isEqualTo("The key looks like " + kind + ONLY_API_KEYS);
        assertThat(TestApi.MODEL_KEYS.calls).isEmpty();
        assertThat(inUse(TestApi.OWNER, ANTHROPIC, inUse)).as("the key in use stays").isTrue();
    }

    static Stream<Named<String>> notKeys() {
        String key = FakeModelKeys.anthropic(14);
        return Stream.of(
                named("no api_key", "{\"attestation_version\":\"" + ATTESTATION_VERSION + "\"}"),
                named("a null api_key", body(null, ATTESTATION_VERSION)),
                named("an empty one", body("", ATTESTATION_VERSION)),
                named("19 characters", body("x".repeat(19), ATTESTATION_VERSION)),
                named("513 characters", body(key + "x".repeat(513 - key.length()), ATTESTATION_VERSION)),
                named("a space after the key", body(key + " ", ATTESTATION_VERSION)),
                named("a line break after the key", body(key + "\n", ATTESTATION_VERSION)),
                named("a letter beyond ASCII in the key", body(key.substring(0, 30) + "é" + key.substring(30), ATTESTATION_VERSION)));
    }

    /** The body is checked before the provider and the key's kind, and the detail never repeats the key. */
    @ParameterizedTest
    @MethodSource("notKeys")
    void aKeyThatIsNotWellFormedIsRefusedWithoutBeingRepeated(String body) throws Exception {
        for (String provider : List.of(ANTHROPIC, "openai")) {
            HttpResponse<String> refused = put(provider, body);

            assertThat(refused.body().contains(FakeModelKeys.anthropic(14))).as("the answer holds the key").isFalse();
            Problem problem = problem(refused, 400);
            assertThat(problem.getCode()).isEqualTo("invalid_request");
            assertThat(problem.getDetail()).isEqualTo(KEY_RULE);
        }
        assertThat(TestApi.MODEL_KEYS.calls).isEmpty();
    }

    /** A body that is not JSON is refused, and the detail holds nothing of it. */
    @Test
    void aBodyThatIsNotJsonIsRefusedWithoutBeingRepeated() throws Exception {
        String key = FakeModelKeys.anthropic(15);
        for (String body : List.of("{\"api_key\":\"" + key, "{\"api_key\":" + key + "}", "{\"api_key\" \"" + key + "\"}", "")) {
            HttpResponse<String> refused = put(ANTHROPIC, body);

            assertThat(refused.body().contains(key.substring(13))).as("the answer holds the key").isFalse();
            assertThat(problem(refused, 400).getCode()).isEqualTo("invalid_request");
        }
        assertThat(TestApi.MODEL_KEYS.calls).isEmpty();
    }

    /**
     * Only the current text's version of the attestation is taken, so no key is kept without the consent of the text in
     * the contract. The detail names the current version.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "2026-12-07", "2026-12-8", "20261208", "2026-12-08 ", "latest"})
    void onlyTheCurrentAttestationIsTaken(String version) throws Exception {
        Problem problem = problem(put(ANTHROPIC, body(FakeModelKeys.anthropic(16), version)), 400);

        assertThat(problem.getCode()).isEqualTo("invalid_request");
        assertThat(problem.getDetail()).isEqualTo(VERSION_RULE);
        assertThat(TestApi.MODEL_KEYS.calls).isEmpty();
    }

    @Test
    void anAttestationIsNeeded() throws Exception {
        String key = FakeModelKeys.anthropic(17);

        assertThat(problem(put(ANTHROPIC, "{\"api_key\":\"" + key + "\"}"), 400).getDetail()).isEqualTo(VERSION_RULE);
        assertThat(problem(put(ANTHROPIC, body(key, null)), 400).getDetail()).isEqualTo(VERSION_RULE);
        assertThat(TestApi.MODEL_KEYS.calls).isEmpty();
    }

    /** The contract's attestation has a dated version, an opening and the three things the owner confirms (ADR-0002). */
    @Test
    void theContractHoldsTheAttestationsText() {
        assertThat(ATTESTATION_VERSION).matches("[0-9]{4}-[0-9]{2}-[0-9]{2}");
        assertThat(ATTESTATION.get("intro")).isInstanceOf(String.class);
        assertThat(ATTESTATION.get("statements")).asInstanceOf(InstanceOfAssertFactories.list(String.class)).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "101", "-1", "2147483648", "abc", "1.5", "20x"})
    void aLimitOutOfItsRangeIsRefused(String limit) throws Exception {
        Problem problem = problem(list("?limit=" + limit), 400);

        assertThat(problem.getDetail()).isEqualTo(LIMIT_RULE);
        assertThat(TestApi.MODEL_KEYS.calls).isEmpty();
    }

    /** An empty limit is no number, so the page holds 20, as without one; 1 and 100 are taken. */
    @Test
    void anEmptyLimitIsTheDefault() throws Exception {
        for (int i = 0; i < 21; i++) {
            TestApi.MODEL_KEYS.place(TestApi.OWNER, "p" + (100 + i), ModelKey.of(FakeModelKeys.anthropic(i)), "2026-12-08");
        }

        assertThat(page(list("?limit=")).getData()).hasSize(20);
        assertThat(page(list("?limit=1")).getData()).hasSize(1);
        assertThat(page(list("?limit=100")).getData()).hasSize(21);
    }

    /** A cursor is written as a provider is; an empty one is refused, so a null next_cursor sent as empty is not taken. */
    @ParameterizedTest
    @ValueSource(strings = {"", "A", "1a", "a_b", "a%0A", "a%20"})
    void aCursorThatIsNoProviderIsRefused(String cursor) throws Exception {
        Problem problem = problem(list("?cursor=" + cursor), 400);

        assertThat(problem.getDetail()).isEqualTo(CURSOR_RULE);
        assertThat(TestApi.MODEL_KEYS.calls).isEmpty();
    }

    @Test
    void aCursorLongerThanAProviderIsRefused() throws Exception {
        assertThat(problem(list("?cursor=" + "a".repeat(33)), 400).getDetail()).isEqualTo(CURSOR_RULE);
        assertThat(page(list("?cursor=" + "a".repeat(32))).getData()).isEmpty();
    }

    /** The body the generated code reads prints its key as *, so a body logged by mistake holds none (S-6). */
    @Test
    void theBodyPrintsItsKeyMasked() {
        String key = FakeModelKeys.anthropic(18);

        String printed = new PutModelKeyRequest(key, ATTESTATION_VERSION).toString();

        assertThat(printed.contains(key)).as("the body prints the key").isFalse();
        assertThat(printed).contains("apiKey: *", "attestationVersion: " + ATTESTATION_VERSION);
    }

    /** Whatever happened to the keys above, the api printed none of them (S-6). */
    @Test
    void noKeyReachesTheOutput(CapturedOutput output) throws Exception {
        String placed = FakeModelKeys.anthropic(19);
        String replacing = FakeModelKeys.anthropic(20);
        String refused = FakeModelKeys.anthropic("oat01", 21);
        String broken = FakeModelKeys.anthropic(22);

        place(ANTHROPIC, placed);
        place(ANTHROPIC, replacing);
        place(ANTHROPIC, refused);
        place("openai", placed);
        put(ANTHROPIC, "{\"api_key\":\"" + broken);
        put(ANTHROPIC, body(broken + " ", ATTESTATION_VERSION));
        list("");
        remove(ANTHROPIC);

        for (String key : List.of(placed, replacing, refused, broken)) {
            assertThat(output.getAll().contains(key)).as("the output holds a key").isFalse();
        }
        assertThat(QuietOutput.MODEL_KEY.matcher(output.getAll()).find()).as("the output holds a model key's shape").isFalse();
    }
}
