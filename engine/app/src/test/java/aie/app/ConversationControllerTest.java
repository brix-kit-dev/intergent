package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.core.tenancy.api.SessionTokens.IdentityLevel;
import aie.core.tenancy.api.SessionTokens;
import aie.http.api.ConversationsApi;
import aie.http.api.model.Conversation;
import aie.http.api.model.Problem;
import aie.modules.conversation.api.Assistants;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.lang.reflect.Parameter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * POST /v1/conversations and GET /v1/conversations/{id} on the real web stack, with stand-ins for the tenancy and
 * conversation modules.
 */
class ConversationControllerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TestApi.StandInEndUsers END_USERS = new TestApi.StandInEndUsers();
    private static final TestApi.StandInConversations CONVERSATIONS = new TestApi.StandInConversations();
    private static final String NO_USER = "external_user_id is required with a server key";
    private static final String TOKEN_NAMES_USER = "A session token names its own end user, so leave external_user_id out";
    private static final String USER_RULE = "external_user_id must have 1 to 255 characters";
    private static final String LOCALE_RULE = "locale must be a BCP 47 language tag of at most 35 characters, such as ja-JP";
    private static final String ID_RULE = "conversation_id must be conv_ followed by 1 to 59 letters or digits";
    /** The longest ID the contract allows: 64 characters in all. */
    private static final String LONGEST_ID = "conv_" + "x".repeat(59);

    private static ConfigurableApplicationContext context;
    private static int port;

    @BeforeAll
    static void start() {
        context = TestApi.start(TestApi.LOOKUP, new TestApi.StandInKeys(), END_USERS, CONVERSATIONS, "--server.port=0");
        port = TestApi.port(context);
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    @BeforeEach
    void forgetCalls() {
        END_USERS.calls.clear();
        CONVERSATIONS.calls.clear();
        TestApi.ASSISTANTS.reset();
        TestApi.SESSION_GROUPS.kept.clear();
    }

    /** Sets an assistant of {@link TestApi#OWNER}'s application, for those of this acl. */
    private static void assistant(String id, String... acl) {
        TestApi.ASSISTANTS.put(TestApi.OWNER, id, new Assistants.Settings(List.of("default"), null, List.of(acl)));
        TestApi.ASSISTANTS.calls.clear();
    }

    private static HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> start(String body, String... headers) throws Exception {
        HttpRequest.Builder request = request("/v1/conversations").header("Authorization", TestApi.AUTHORIZATION)
                .header("Content-Type", "application/json").POST(BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return send(request);
    }

    /** POST /v1/conversations with a browser's session token instead of the key. */
    private static HttpResponse<String> startWithToken(String token, String body) throws Exception {
        return send(request("/v1/conversations").header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").POST(BodyPublishers.ofString(body)));
    }

    /** GET /v1/conversations/{id} with a browser's session token instead of the key. */
    private static HttpResponse<String> readWithToken(String token, String id) throws Exception {
        return send(request("/v1/conversations/" + id).header("Authorization", "Bearer " + token));
    }

    /** GET /v1/conversations/{id}, with the ID put into the path as it is given, so a test can send escapes. */
    private static HttpResponse<String> read(String id, String... headers) throws Exception {
        HttpRequest.Builder request = request("/v1/conversations/" + id).header("Authorization", TestApi.AUTHORIZATION);
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return send(request);
    }

    /** A body written by Jackson, so that every string is escaped properly. */
    private static String body(Map<String, Object> fields) {
        return JSON.writeValueAsString(fields);
    }

    private static Conversation started(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(201);
        return JSON.readValue(response.body(), Conversation.class);
    }

    private static void assertRefused(HttpResponse<String> response, String detail) {
        assertProblem(response, 400, "invalid_request");
        assertThat(JSON.readValue(response.body(), Problem.class).getDetail()).isEqualTo(detail);
        assertNothingMade();
    }

    private static void assertNothingMade() {
        assertThat(END_USERS.calls).as("a refused request makes no end user").isEmpty();
        assertThat(CONVERSATIONS.calls).as("a refused request starts no conversation").isEmpty();
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
        assertThat(JSON.readValue(response.body(), Problem.class).getCode()).isEqualTo(code);
    }

    @Test
    void aConversationStartsForTheHostsUser() throws Exception {
        HttpResponse<String> response = start("{\"external_user_id\":\"host-user-1\",\"locale\":\"ja-JP\"}");

        Conversation conversation = started(response);
        assertThat(response.headers().firstValue("Request-Id")).isPresent();
        assertThat(conversation.getId()).startsWith("conv_stand");
        assertThat(conversation.getEndUserId()).startsWith("eu_stand");
        assertThat(conversation.getLocale()).isEqualTo("ja-JP");
        assertThat(response.body()).contains("\"created_at\":\"2026-11-13T00:00:00Z\"");
        assertThat(END_USERS.calls).containsExactly("ten_test/app_test resolves host-user-1");
        assertThat(CONVERSATIONS.calls).containsExactly("ten_test/app_test starts for " + conversation.getEndUserId() + " in ja-JP");
    }

    @Test
    void theLocaleIsKeptInItsStandardForm() throws Exception {
        Conversation conversation = started(start("{\"external_user_id\":\"host-user-1\",\"locale\":\"ja-jp\"}"));

        assertThat(conversation.getLocale()).isEqualTo("ja-JP");
        assertThat(CONVERSATIONS.calls).singleElement().asString().endsWith(" in ja-JP");
    }

    @Test
    void aConversationNeedsNoLocale() throws Exception {
        HttpResponse<String> response = start("{\"external_user_id\":\"host-user-1\"}");

        assertThat(started(response).getLocale()).isNull();
        assertThat(response.body()).doesNotContain("locale");
        assertThat(CONVERSATIONS.calls).singleElement().asString().endsWith(" in null");
    }

    @Test
    void theSameHostIdIsTheSameEndUserInEachConversation() throws Exception {
        Conversation first = started(start("{\"external_user_id\":\"host-user-1\"}"));
        Conversation second = started(start("{\"external_user_id\":\"host-user-1\"}"));

        assertThat(second.getId()).isNotEqualTo(first.getId());
        assertThat(second.getEndUserId()).isEqualTo(first.getEndUserId());
    }

    /** Point 164, ADR-0007 rule 9: who answers is chosen at the start, and default when the host names none. */
    @Test
    void aConversationIsWithTheAssistantThatTheHostNames() throws Exception {
        assistant("staff", "group:営業");

        HttpResponse<String> named = start("{\"external_user_id\":\"u1\",\"assistant\":\"staff\",\"groups\":[\"hr\",\"営業\",\"hr\"]}");
        HttpResponse<String> none = start("{\"external_user_id\":\"u1\",\"assistant\":null,\"groups\":null}");

        assertThat(started(named).getAssistant()).isEqualTo("staff");
        assertThat(read(started(named).getId()).body()).contains("\"assistant\":\"staff\"");
        assertThat(started(none).getAssistant()).isEqualTo("default");
        String user = started(named).getEndUserId();
        assertThat(CONVERSATIONS.calls).contains("ten_test/app_test starts for " + user + " in null with staff",
                "ten_test/app_test starts for " + user + " in null");
        assertThat(TestApi.ASSISTANTS.calls).containsExactly("open ten_test/app_test staff for " + user + " in [hr, 営業]",
                "open ten_test/app_test default for " + user);
    }

    /** Both read alike, so that no one learns of an assistant that is not for them. */
    @Test
    void anAssistantThatIsNotForTheUserReadsAsOneThatIsNotThere() throws Exception {
        assistant("staff", "group:hr");
        String detail = "There is no assistant %s, or it is not for this user";
        for (String id : List.of("staff", "stuff")) {
            HttpResponse<String> response = start("{\"external_user_id\":\"u1\",\"assistant\":\"" + id + "\",\"groups\":[\"sales\"]}");

            assertProblem(response, 404, "not_found");
            assertThat(JSON.readValue(response.body(), Problem.class).getDetail()).isEqualTo(detail.formatted(id));
        }
        assistant("default", "group:hr");
        assertProblem(start("{\"external_user_id\":\"u1\"}"), 404, "not_found");
        assertThat(CONVERSATIONS.calls).as("nothing is started").isEmpty();
    }

    /** A browser may name the assistant, but what it says of its groups counts for nothing. */
    @Test
    void aTokensGroupsAreThoseThatTheHostGaveIt() throws Exception {
        assistant("staff", "group:hr");
        SessionTokens.Session session = new SessionTokens.Session(TestApi.OWNER.tenantId(), TestApi.OWNER.applicationId(), "eu_browser1",
                IdentityLevel.VERIFIED, List.of(), Map.of(), null, "ses_hr");
        String token = TestApi.SESSION_TOKENS.issue(session).token();
        for (String groups : List.of("[\"hr\"]", "[]")) {
            assertRefused(startWithToken(token, "{\"assistant\":\"staff\",\"groups\":" + groups + "}"),
                    "A session token has the groups that the host gave it, so leave groups out");
        }
        assertProblem(startWithToken(token, "{\"assistant\":\"staff\"}"), 404, "not_found");
        assertProblem(startWithToken(TestApi.sessionToken("eu_browser1"), "{\"assistant\":\"staff\"}"), 404, "not_found");

        TestApi.SESSION_GROUPS.keep(TestApi.OWNER, "ses_hr", List.of("hr"), Instant.now().plusSeconds(60));

        assertThat(started(startWithToken(token, "{\"assistant\":\"staff\"}")).getAssistant()).isEqualTo("staff");
    }

    @Test
    void anAssistantsIdAndTheGroupsFollowTheirRules() throws Exception {
        for (String id : List.of("", "a/b", "..", "x".repeat(201))) {
            assertRefused(start(body(Map.of("external_user_id", "u1", "assistant", id))),
                    "assistant must be 1 to 200 letters, digits or . _ : -, and neither . nor ..");
        }
        assertRefused(start("{\"external_user_id\":\"u1\",\"groups\":[\"\"]}"), "each group must have 1 to 255 characters");
    }

    /** A server key names no user. The contract leaves the field optional, because a browser token names its own. */
    @Test
    void aServerKeyNeedsTheHostsUserId() throws Exception {
        assertRefused(start("{}"), NO_USER);
        assertRefused(start("{\"locale\":\"ja-JP\"}"), NO_USER);
        assertRefused(start("{\"external_user_id\":null}"), NO_USER);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 256})
    void theHostsUserIdHasOneTo255Characters(int length) throws Exception {
        assertRefused(start(body(Map.of("external_user_id", "u".repeat(length)))), USER_RULE);
    }

    /** The contract counts characters: 255 symbols outside the basic plane are 510 UTF-16 units, and they pass. */
    @Test
    void theHostsUserIdIsCountedInCharacters() throws Exception {
        String wide = "😀".repeat(255);

        started(start(body(Map.of("external_user_id", wide))));

        assertThat(END_USERS.calls).containsExactly("ten_test/app_test resolves " + wide);
    }

    /** Point 37: the database cannot store a NUL, so a host's ID with one is refused before anything is made. */
    @ParameterizedTest
    @ValueSource(strings = {"\0", "host-user-1\0", "\0host-user-1", "host\0user"})
    void theHostsUserIdHoldsNoNul(String id) throws Exception {
        assertRefused(start(body(Map.of("external_user_id", id))), "external_user_id cannot hold a NUL character");
    }

    @Test
    void anIllFormedLocaleIsRefused() throws Exception {
        assertRefused(start("{\"external_user_id\":\"host-user-1\",\"locale\":\"not a tag\"}"), LOCALE_RULE);
        assertRefused(start(body(Map.of("external_user_id", "host-user-1", "locale", "x".repeat(36)))), LOCALE_RULE);
    }

    @Test
    void aBodyThatIsNotJsonIsRefused() throws Exception {
        assertRefused(start("{"), "The body is not valid JSON");
    }

    @Test
    void withoutAKeyNoConversationStarts() throws Exception {
        assertProblem(send(request("/v1/conversations").header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString("{\"external_user_id\":\"host-user-1\"}"))), 401, "unauthorized");
        assertNothingMade();
    }

    /**
     * A browser's token names its tenant, application and end user (M2-12-2), so the conversation is that end user's in
     * that application, and no end user is looked up.
     */
    @Test
    void aTokenStartsAConversationForItsOwnEndUser() throws Exception {
        String token = TestApi.SESSION_TOKENS.issue(new SessionTokens.Session(
                "ten_other", "app_other", "eu_browser1", IdentityLevel.ANONYMOUS, List.of(), Map.of(), null)).token();

        Conversation conversation = started(startWithToken(token, "{}"));

        assertThat(conversation.getEndUserId()).isEqualTo("eu_browser1");
        assertThat(END_USERS.calls).isEmpty();
        assertThat(CONVERSATIONS.calls).containsExactly("ten_other/app_other starts for eu_browser1 in null");
    }

    /** The token already names the end user, so a host ID beside it is refused before anything is made. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"external_user_id\":\"host-user-1\"}", "{\"external_user_id\":\"\"}"})
    void aTokenWithAnExternalUserIdIsRefused(String body) throws Exception {
        assertRefused(startWithToken(TestApi.sessionToken("eu_browser1"), body), TOKEN_NAMES_USER);
    }

    /** The host may give the end user's language with the token, and a language in the body comes first (M2-12-2). */
    @Test
    void aTokensLanguageIsTheConversationsUnlessTheBodyGivesOne() throws Exception {
        String token = TestApi.sessionToken("eu_browser1", "ja-JP");

        assertThat(started(startWithToken(token, "{}")).getLocale()).isEqualTo("ja-JP");
        assertThat(started(startWithToken(token, "{\"locale\":\"en-us\"}")).getLocale()).isEqualTo("en-US");
        assertThat(started(startWithToken(TestApi.sessionToken("eu_browser1"), "{}")).getLocale()).isNull();
    }

    @Test
    void aTokensRequestWithABadLocaleIsRefused() throws Exception {
        assertRefused(startWithToken(TestApi.sessionToken("eu_browser1", "ja-JP"), "{\"locale\":\"ja_JP\"}"), LOCALE_RULE);
    }

    /** On-Behalf-Of: the end user and the conversation belong to the lower tenant's application. */
    @Test
    void aPlatformStartsAConversationForItsLowerTenant() throws Exception {
        Conversation conversation = started(start("{\"external_user_id\":\"host-user-1\"}", "On-Behalf-Of", "ten_lower"));

        assertThat(END_USERS.calls).containsExactly("ten_lower/app_lowertest resolves host-user-1");
        assertThat(CONVERSATIONS.calls).containsExactly("ten_lower/app_lowertest starts for " + conversation.getEndUserId() + " in null");
    }

    @Test
    void aStartedConversationIsReadBack() throws Exception {
        HttpResponse<String> started = start("{\"external_user_id\":\"host-user-1\",\"locale\":\"ja-JP\"}");
        String id = started(started).getId();

        HttpResponse<String> read = read(id);

        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type).startsWith("application/json"));
        assertThat(read.headers().firstValue("Request-Id")).isPresent();
        assertThat(read.body()).isEqualTo(started.body());
        assertThat(CONVERSATIONS.calls).last().isEqualTo("ten_test/app_test finds " + id);
    }

    @Test
    void aConversationWithoutALocaleIsReadWithoutOne() throws Exception {
        String id = started(start("{\"external_user_id\":\"host-user-1\"}")).getId();

        HttpResponse<String> read = read(id);

        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.body()).doesNotContain("locale");
    }

    @Test
    void anUnknownConversationIsNotFound() throws Exception {
        assertProblem(read("conv_nothing"), 404, "not_found");
        assertThat(CONVERSATIONS.calls).containsExactly("ten_test/app_test finds conv_nothing");
    }

    /** The contract's ConversationId allows 64 characters in all, so the longest ID is looked up like any other. */
    @Test
    void theLongestIdIsLookedUp() throws Exception {
        assertThat(LONGEST_ID).hasSize(64);

        assertProblem(read(LONGEST_ID), 404, "not_found");
        assertThat(CONVERSATIONS.calls).containsExactly("ten_test/app_test finds " + LONGEST_ID);
    }

    static Stream<String> malformedIds() {
        return Stream.of("conv_", "conv", "msg_1", "CONV_1", "conv-1", "conv_a-b", "conv_a_b", "conv_a.b",
                "conv_%C3%A9", "conv_%EF%BC%91", "conv_1%0A", "%0Aconv_1", "conv_1%20", "%20conv_1", LONGEST_ID + "x");
    }

    /**
     * Anything but conv_ and then 1 to 59 ASCII letters or digits is refused before any lookup: wrong prefixes, other
     * characters, a full-width digit, a line break or a space at either end, and 65 characters.
     */
    @ParameterizedTest
    @MethodSource("malformedIds")
    void aMalformedIdIsRefused(String id) throws Exception {
        HttpResponse<String> response = read(id);

        assertProblem(response, 400, "invalid_request");
        assertThat(JSON.readValue(response.body(), Problem.class).getDetail()).isEqualTo(ID_RULE);
        assertThat(CONVERSATIONS.calls).as("a malformed ID is not looked up").isEmpty();
    }

    /** Tomcat refuses a NUL in the path by itself, so the request never reaches the engine. It is still a 400. */
    @Test
    void aNulInTheIdIsRefusedBeforeTheEngine() throws Exception {
        assertProblem(read("conv_1%00"), 400, "invalid_request");
        assertThat(CONVERSATIONS.calls).isEmpty();
    }

    /**
     * The controller copies the rule from the contract's ConversationId, which the generated interface carries. If the
     * contract changes the rule, this fails, so the controller's rule and its tests change with it.
     */
    @Test
    void theIdRuleIsTheContracts() throws Exception {
        Parameter id = ConversationsApi.class
                .getMethod("getConversation", String.class, String.class, String.class, String.class).getParameters()[0];

        assertThat(id.getAnnotation(Pattern.class).regexp()).isEqualTo("^conv_[0-9A-Za-z]+$");
        assertThat(id.getAnnotation(Size.class).max()).isEqualTo(64);
    }

    /** One of another application reads exactly like one that does not exist, so a 404 tells nothing more. */
    @Test
    void anotherApplicationsConversationIsNotFound() throws Exception {
        String lowers = started(start("{\"external_user_id\":\"host-user-1\"}", "On-Behalf-Of", "ten_lower")).getId();
        CONVERSATIONS.calls.clear();

        HttpResponse<String> other = read(lowers);
        HttpResponse<String> unknown = read("conv_nothing");

        assertProblem(other, 404, "not_found");
        assertThat(other.body()).isEqualTo(unknown.body());
        assertThat(CONVERSATIONS.calls).containsExactly("ten_test/app_test finds " + lowers, "ten_test/app_test finds conv_nothing");
    }

    /** On-Behalf-Of reads in the lower tenant's application, so the platform's own conversations are not there. */
    @Test
    void aPlatformReadsItsLowerTenantsConversation() throws Exception {
        HttpResponse<String> started = start("{\"external_user_id\":\"host-user-1\"}", "On-Behalf-Of", "ten_lower");
        String lowers = started(started).getId();
        String own = started(start("{\"external_user_id\":\"host-user-1\"}")).getId();
        CONVERSATIONS.calls.clear();

        HttpResponse<String> read = read(lowers, "On-Behalf-Of", "ten_lower");

        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.body()).isEqualTo(started.body());
        assertProblem(read(own, "On-Behalf-Of", "ten_lower"), 404, "not_found");
        assertThat(CONVERSATIONS.calls).containsExactly(
                "ten_lower/app_lowertest finds " + lowers, "ten_lower/app_lowertest finds " + own);
    }

    @Test
    void withoutAKeyNothingIsRead() throws Exception {
        assertProblem(send(request("/v1/conversations/conv_nothing")), 401, "unauthorized");
        assertThat(CONVERSATIONS.calls).isEmpty();
    }

    @Test
    void aTokenReadsItsOwnConversation() throws Exception {
        String token = TestApi.sessionToken("eu_browser1");
        HttpResponse<String> started = startWithToken(token, "{}");

        HttpResponse<String> read = readWithToken(token, started(started).getId());

        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.body()).isEqualTo(started.body());
    }

    /** Blueprint 6.3: another end user's conversation of the same application reads as missing, as an unknown one does. */
    @Test
    void aTokenDoesNotReadAnotherEndUsersConversation() throws Exception {
        String id = started(startWithToken(TestApi.sessionToken("eu_browser1"), "{}")).getId();
        String otherToken = TestApi.sessionToken("eu_browser2");

        HttpResponse<String> other = readWithToken(otherToken, id);
        HttpResponse<String> unknown = readWithToken(otherToken, "conv_nothing");

        assertProblem(other, 404, "not_found");
        assertThat(other.body()).isEqualTo(unknown.body());
    }

    /** A token of another application reaches none of this one's conversations, whoever its end user is. */
    @Test
    void aTokenDoesNotReadAnotherApplicationsConversation() throws Exception {
        String id = started(startWithToken(TestApi.sessionToken("eu_browser1"), "{}")).getId();
        String otherApplication = TestApi.SESSION_TOKENS.issue(new SessionTokens.Session(
                "ten_test", "app_other", "eu_browser1", IdentityLevel.VERIFIED, List.of(), Map.of(), null)).token();

        assertProblem(readWithToken(otherApplication, id), 404, "not_found");
        assertThat(CONVERSATIONS.calls).last().isEqualTo("ten_test/app_other finds " + id);
    }

    /** The same host ID is the same end user, so the host's server may start a conversation that its user's token reads. */
    @Test
    void aTokenReadsTheConversationItsHostStartedForItsEndUser() throws Exception {
        Conversation conversation = started(start("{\"external_user_id\":\"host-user-1\"}"));

        HttpResponse<String> read = readWithToken(TestApi.sessionToken(conversation.getEndUserId()), conversation.getId());

        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(JSON.readValue(read.body(), Conversation.class)).isEqualTo(conversation);
    }

    /** A server key reaches every conversation of its application, a browser's too. */
    @Test
    void aServerKeyReadsABrowsersConversation() throws Exception {
        HttpResponse<String> started = startWithToken(TestApi.sessionToken("eu_browser1"), "{}");

        HttpResponse<String> read = read(started(started).getId());

        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.body()).isEqualTo(started.body());
    }

    /**
     * Reading messages and cancelling come in later points of M2, so their paths still answer 404, and nothing is looked
     * up. Sending a message works, see MessageControllerTest.
     */
    @Test
    void theOtherMessageOperationsAreNotHereYet() throws Exception {
        assertProblem(send(request("/v1/conversations/conv_1/messages").header("Authorization", TestApi.AUTHORIZATION)), 404, "not_found");
        assertProblem(send(request("/v1/conversations/conv_1/messages/msg_1").header("Authorization", TestApi.AUTHORIZATION)), 404, "not_found");
        assertProblem(send(request("/v1/conversations/conv_1/messages/msg_1/cancel").header("Authorization", TestApi.AUTHORIZATION)
                .POST(BodyPublishers.noBody())), 404, "not_found");
        assertNothingMade();
    }
}
