package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.core.tenancy.api.ModelKey;
import aie.core.tenancy.api.SessionTokens;
import aie.http.api.model.Problem;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.json.JsonMapper;

/**
 * Point 37: no string in a request body holds a NUL. PostgreSQL cannot store one, and nothing the contract describes has
 * a use for one, so a NUL in any string of any JSON request body is refused with 400 before anything is made. This reads
 * the operations, their bodies and every string in them from the contract, and calls each operation on the real web
 * stack with stand-ins, once for each string with a NUL at its start, in its middle and at its end, so a field added to
 * the contract later is checked here without a change to this test. Each operation needs a body here that passes every
 * check and holds every value of its schema; without one, this test fails and says what to add.
 *
 * <p>The one exception is the anonymous session's site_key. It is a credential, and a credential that is wrong in any
 * way reads as unknown, 401, as an API key does.
 *
 * <p>Point 115: the same bodies show that each value is taken only as the JSON type its schema names, and a body only as
 * an object. Jackson on its own takes more, and what a caller once gets away with has to work from then on.
 */
class RequestTextTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Path CONTRACT = Path.of("../../contracts/openapi.yaml");
    private static final Set<String> METHODS = Set.of("get", "put", "post", "delete", "patch", "head", "options", "trace");
    private static final Pattern PATH_PARAMETER = Pattern.compile("\\{([^}]+)}");
    /** A well-formed value for each path parameter of the contract. */
    private static final Map<String, String> PATH_VALUES = Map.of("conversation_id", "conv_1", "message_id", "msg_1", "key_id", "key_1",
            "provider", "anthropic", "task", "customer_chat", "knowledge_base", "default", "external_id", "faq-1", "assistant", "staff");
    /** A page the stand-in site key lists, for the operation that takes no credential but a site key. */
    private static final String PAGE = "https://shop.example.com";
    /** A body for each operation that passes every check and holds every value of the operation's schema. */
    private static final Map<String, String> BODIES = Map.ofEntries(
            Map.entry("createSession", "{\"external_user_id\":\"u1\",\"identity_level\":\"verified\",\"groups\":[\"staff\"],"
                    + "\"scopes\":[\"faq\"],\"context\":{\"order_id\":\"A-1001\"},\"locale\":\"ja-JP\"}"),
            Map.entry("createAnonymousSession", "{\"site_key\":\"" + TestApi.SITE_KEY + "\",\"locale\":\"ja-JP\","
                    + "\"previous_token\":\"" + TestApi.SESSION_TOKENS.issue(new SessionTokens.Session("ten_test", "app_test",
                            "eu_1", SessionTokens.IdentityLevel.ANONYMOUS, List.of(), Map.of(), null)).token() + "\"}"),
            Map.entry("createApiKey", "{\"name\":\"ci\",\"expires_at\":\"2099-01-01T00:00:00Z\"}"),
            Map.entry("createConversation", "{\"external_user_id\":\"host-user-1\",\"assistant\":\"default\",\"groups\":[\"staff\"],"
                    + "\"locale\":\"ja-JP\"}"),
            Map.entry("createMessage", "{\"text\":\"Hi\",\"locale\":\"ja-JP\",\"data_class\":\"internal\",\"groups\":[\"staff\"]}"),
            Map.entry("putModelKey", "{\"api_key\":\"" + FakeModelKeys.anthropic(37) + "\",\"attestation_version\":\""
                    + ModelKeysControllerTest.ATTESTATION_VERSION + "\"}"),
            Map.entry("putModelChoice", "{\"models\":[\"anthropic/claude-haiku-5-5\"]}"),
            Map.entry("putKnowledgeBase", "{\"name\":\"Staff\"}"),
            Map.entry("putAssistant", "{\"knowledge_bases\":[\"default\"],\"acl\":[\"public\"],"
                    + "\"filter\":{\"type\":\"and\",\"filters\":[{\"type\":\"eq\",\"key\":\"region\",\"value\":\"jp\"}]}}"),
            Map.entry("putDocument", "{\"title\":\"FAQ\",\"content\":\"Open\",\"url\":\"https://shop.example/faq\",\"locale\":\"ja-JP\","
                    + "\"data_class\":\"internal\",\"format\":\"text\",\"acl\":[\"public\"],\"attributes\":{\"region\":\"jp\"}}"),
            Map.entry("patchDocument", "{\"url\":\"https://shop.example/faq\",\"locale\":\"ja-JP\",\"data_class\":\"internal\","
                    + "\"acl\":[\"public\"],\"attributes\":{\"region\":\"jp\"}}"),
            Map.entry("retrieve", "{\"query\":\"When do you open?\",\"knowledge_bases\":[\"default\"],\"external_user_id\":\"user-1\","
                    + "\"groups\":[\"staff\"],\"limit\":5,"
                    + "\"filter\":{\"type\":\"and\",\"filters\":[{\"type\":\"eq\",\"key\":\"region\",\"value\":\"jp\"}]}}"));
    /** The entries of a list where a single value may be too, which is read as one, so a refusal names the list. */
    private static final Set<List<Object>> READ_WHOLE = Set.of(List.of("filter", "value", 0));
    /** More bodies of an operation, for the values that do not go together with others in one. */
    private static final Map<String, List<String>> OTHER_BODIES = Map.of(
            "putAssistant", filtered("{\"knowledge_bases\":[\"default\"],\"acl\":[\"public\"],\"filter\":%s}"),
            "putDocument", List.of("{\"title\":\"FAQ\",\"file_id\":\"file_1\",\"acl\":[\"public\"]}"),
            "retrieve", filtered("{\"query\":\"When?\",\"filter\":%s}"));
    /** The strings that are credentials, as operation and path. Wrong in any way, a credential reads as unknown. */
    private static final Set<String> CREDENTIALS = Set.of("createAnonymousSession: site_key");
    /** Stands in a path for every value of a map, such as each value of a session's context. */
    private static final String EACH = "*";
    /** JSON values of each type a schema can name, empty ones too, and strings a lenient reader takes for other types. */
    private static final List<Map.Entry<String, Object>> SAMPLES = List.of(Map.entry("string", "words"), Map.entry("string", ""),
            Map.entry("string", "5"), Map.entry("string", "true"),
            Map.entry("integer", 5), Map.entry("number", 1.5), Map.entry("boolean", true), Map.entry("boolean", false),
            Map.entry("array", List.of()), Map.entry("array", List.of("words")), Map.entry("object", Map.of()),
            Map.entry("object", Map.of("text", "words")));

    private static final TestApi.StandInKeys KEYS = new TestApi.StandInKeys();
    private static final TestApi.StandInEndUsers END_USERS = new TestApi.StandInEndUsers();
    private static final TestApi.StandInConversations CONVERSATIONS = new TestApi.StandInConversations();
    private static final TestApi.StandInAnswers ANSWERS = new TestApi.StandInAnswers();
    private static ConfigurableApplicationContext context;
    private static int port;

    /** This body with a filter that compares with one value, and with one that compares with several. */
    private static List<String> filtered(String body) {
        return List.of(body.formatted("{\"type\":\"eq\",\"key\":\"region\",\"value\":\"jp\"}"),
                body.formatted("{\"type\":\"in\",\"key\":\"region\",\"value\":[\"jp\"]}"));
    }

    /** An operation of the contract with a JSON body, whether it takes a credential, and every value of its body. */
    record Operation(String method, String path, String operationId, boolean credential, List<Value> values) {

        List<List<Object>> strings() {
            return values.stream().filter(value -> value.types().contains("string")).map(Value::path).toList();
        }

        @Override
        public String toString() {
            return operationId;
        }
    }

    /** One value of a body, the body itself too: its path, as a Text has it, and the types its schema names. */
    record Value(List<Object> path, Set<String> types) {

        /** A JSON value of each other type. An integer is a number too. */
        List<Object> ofOtherTypes() {
            return SAMPLES.stream().filter(sample -> !types.contains(sample.getKey())
                    && !(types.contains("number") && sample.getKey().equals("integer"))).map(Map.Entry::getValue).toList();
        }
    }

    /** One value of one operation's body. */
    record Typed(Operation operation, Value value) {

        /** How the engine's refusal of another type starts. It looks for a site key before it reads the rest of a body. */
        String refusal() {
            List<Object> path = value.path();
            if (CREDENTIALS.contains(toString()) || path.isEmpty() && !operation.credential()) {
                return "The body must be a JSON object with a site_key string";
            }
            if (path.isEmpty()) {
                return "The body must be a single JSON object";
            }
            // The keys of a map are the caller's own, so the engine names the map.
            return (EACH.equals(path.getLast()) ? "each value in " + field(path.subList(0, path.size() - 1)) : field(path))
                    + " must be ";
        }

        @Override
        public String toString() {
            return operation.operationId() + ": " + (value.path().isEmpty() ? "the body" : field(value.path()));
        }
    }

    /** Where the NUL goes in a string: a check that looks at one place only, or trims the ends, misses the others. */
    enum Where {
        START, MIDDLE, END;

        String put(String value) {
            return switch (this) {
                case START -> "\0" + value;
                case MIDDLE -> value.substring(0, 1) + "\0" + value.substring(1);
                case END -> value + "\0";
            };
        }
    }

    /**
     * One string of one operation's body, by its path in the body: names, item 0 of a list, or each value of a map; and
     * where the NUL goes in it.
     */
    record Text(Operation operation, List<Object> path, Where where) {

        /** The operation and the path, such as createSession: context.* */
        String field() {
            return operation.operationId() + ": " + RequestTextTest.field(path);
        }

        String name() {
            return field() + ", NUL at the " + where.name().toLowerCase(Locale.ROOT);
        }

        @Override
        public String toString() {
            return name();
        }
    }

    /** A path as the engine writes it, such as scopes[0]. */
    private static String field(List<Object> path) {
        return path.stream().map(step -> step instanceof Integer index ? "[" + index + "]" : String.valueOf(step))
                .collect(Collectors.joining(".")).replace(".[", "[");
    }

    @BeforeAll
    static void start() {
        context = TestApi.start(TestApi.LOOKUP, KEYS, END_USERS, CONVERSATIONS, ANSWERS, "--server.port=0");
        port = TestApi.port(context);
    }

    @AfterAll
    static void stop() {
        context.close();
        TestApi.FILES.reset();
    }

    /** Each test sees only the calls it made itself, whatever ran before it. */
    @BeforeEach
    void forgetEarlierCalls() {
        KEYS.calls.clear();
        END_USERS.calls.clear();
        CONVERSATIONS.calls.clear();
        ANSWERS.calls.clear();
        TestApi.MODEL_KEYS.reset();
        TestApi.MODEL_CHOICES.reset();
        TestApi.ASSISTANTS.reset();
        TestApi.KNOWLEDGE_BASES.reset();
        TestApi.DOCUMENTS.reset();
        TestApi.FILES.reset();
        TestApi.FILES.kept.put("file_1", new byte[1]);
        ANSWERS.outcome = TestApi.StandInAnswers.Outcome.COMPLETED;
    }

    /** Every operation of the contract with a JSON request body, with the values its schema holds. */
    static List<Operation> operations() throws IOException {
        Map<String, Object> contract = new Yaml(new SafeConstructor(new LoaderOptions())).load(Files.readString(CONTRACT));
        boolean anyCredential = !list(contract.get("security")).isEmpty();
        List<Operation> operations = new ArrayList<>();
        map(contract.get("paths")).forEach((path, item) -> map(item).forEach((method, value) -> {
            if (METHODS.contains(method)) {
                Map<String, Object> operation = map(value);
                Object schema = map(map(map(operation.get("requestBody")).get("content")).get("application/json")).get("schema");
                if (schema != null) {
                    List<Value> values = new ArrayList<>();
                    collect(contract, schema, List.of(), Set.of(), values);
                    boolean credential = operation.containsKey("security") ? !list(operation.get("security")).isEmpty() : anyCredential;
                    operations.add(new Operation(method.toUpperCase(Locale.ROOT), path, (String) operation.get("operationId"),
                            credential, values));
                }
            }
        }));
        return operations;
    }

    /**
     * The values in this schema. A schema this test does not know how to walk fails here, so that a new kind of body is
     * looked at before it is trusted.
     *
     * @param within the schemas that it is in. What has one of them in itself, such as a filter that joins others, is not gone
     *     into again
     */
    private static void collect(Map<String, Object> contract, Object node, List<Object> path, Set<Object> within, List<Value> found) {
        Map<String, Object> schema = resolved(contract, node);
        if (schema.containsKey("anyOf") || schema.containsKey("not")) {
            throw new IllegalStateException("This test cannot walk " + schema.keySet() + " at " + path + " yet");
        }
        for (Object part : list(schema.get("allOf"))) {
            collect(contract, part, path, within, found);
        }
        Set<String> types = types(contract, schema, path);
        if (types.isEmpty()) {
            return;
        }
        found.add(new Value(path, types));
        if (within.contains(schema)) {
            return;
        }
        Set<Object> inside = Stream.concat(within.stream(), Stream.of(schema)).collect(Collectors.toSet());
        for (Map<String, Object> each : schema.containsKey("oneOf") ? list(schema.get("oneOf")).stream().map(one -> resolved(contract, one))
                .toList() : List.of(schema)) {
            if (each.containsKey("items")) {
                collect(contract, each.get("items"), append(path, 0), inside, found);
            }
            map(each.get("properties")).forEach((field, property) -> collect(contract, property, append(path, field), inside, found));
            if (each.get("additionalProperties") instanceof Map<?, ?> values) {
                collect(contract, values, append(path, EACH), inside, found);
            }
        }
    }

    /** Those that the schema names, and with oneOf those of each of its parts. */
    private static Set<String> types(Map<String, Object> contract, Map<String, Object> schema, List<Object> path) {
        Set<String> types = new LinkedHashSet<>();
        for (Object part : list(schema.get("oneOf"))) {
            types.addAll(types(contract, resolved(contract, part), path));
        }
        Object named = schema.get("type");
        for (Object type : named instanceof List<?> several ? several : named == null ? List.of() : List.of(named)) {
            if (SAMPLES.stream().noneMatch(sample -> sample.getKey().equals(type))) {
                throw new IllegalStateException("This test cannot walk the type " + type + " at " + path + " yet");
            }
            types.add((String) type);
        }
        return types;
    }

    private static List<Object> append(List<Object> path, Object step) {
        List<Object> longer = new ArrayList<>(path);
        longer.add(step);
        return List.copyOf(longer);
    }

    /** The node itself, or the one its $ref names in the contract. */
    private static Map<String, Object> resolved(Map<String, Object> contract, Object node) {
        Map<String, Object> map = map(node);
        if (!(map.get("$ref") instanceof String ref)) {
            return map;
        }
        Object target = contract;
        for (String step : ref.substring("#/".length()).split("/")) {
            target = map(target).get(step);
        }
        return resolved(contract, target);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object node) {
        return node == null ? Map.of() : (Map<String, Object>) node;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object node) {
        return node == null ? List.of() : (List<Object>) node;
    }

    /** Every string of every request body, with the NUL at each place in turn. */
    static Stream<Text> texts() throws IOException {
        return operations().stream().flatMap(operation -> operation.strings().stream()
                .flatMap(path -> Stream.of(Where.values()).map(where -> new Text(operation, path, where))));
    }

    /** Every value of every request body. */
    static Stream<Typed> values() throws IOException {
        return operations().stream().flatMap(operation -> operation.values().stream().map(value -> new Typed(operation, value)));
    }

    /** Every object of every request body whose fields the contract lists. A map takes any key, so it is none of them. */
    static Stream<Typed> objects() throws IOException {
        return values().filter(typed -> typed.value().types().contains("object") && typed.operation().values().stream()
                .noneMatch(value -> value.path().equals(append(typed.value().path(), EACH))));
    }

    /** The operation's bodies here; an operation without one fails the test, which names it. */
    private static List<String> bodies(Operation operation) {
        String body = BODIES.get(operation.operationId());
        if (body == null) {
            throw new IllegalStateException("Give " + operation.operationId()
                    + " a body in RequestTextTest.BODIES that passes every check and holds every value of its schema");
        }
        return Stream.concat(Stream.of(body), OTHER_BODIES.getOrDefault(operation.operationId(), List.of()).stream()).toList();
    }

    /** The first of the operation's bodies that has something at this path, or a string there. */
    private static Object body(Operation operation, List<Object> path, boolean string) {
        return bodies(operation).stream().map(body -> JSON.readValue(body, Object.class))
                .filter(body -> string ? at(body, path) instanceof String : at(body, path) != null).findFirst()
                .orElseThrow(() -> new IllegalStateException("The body for " + operation.operationId() + " leaves out " + field(path)
                        + "; give it a value there, so that this test can change it"));
    }

    /** What the body has at this path, or null. Of a map it is the first value. */
    private static Object at(Object body, List<Object> path) {
        Object node = body;
        for (Object step : path) {
            node = switch (node) {
                case Map<?, ?> values when EACH.equals(step) -> values.isEmpty() ? null : values.values().iterator().next();
                case Map<?, ?> fields -> fields.get(step);
                case List<?> items when step instanceof Integer index && index < items.size() -> items.get(index);
                case null, default -> null;
            };
        }
        return node;
    }

    /** The operation's body with a NUL in the string at this path, or in each value where it says EACH. */
    private static String withNul(Text text) {
        return with(text.operation(), text.path(), true, value -> {
            if (!(value instanceof String string) || string.length() < 2) {
                throw new IllegalStateException("The body for " + text.field() + " needs a string of 2 characters or more there");
            }
            return text.where().put(string);
        });
    }

    /** The operation's body with a change to the value at this path, or to each value where it says EACH. */
    private static String with(Operation operation, List<Object> path, boolean string, UnaryOperator<Object> change) {
        return JSON.writeValueAsString(with(body(operation, path, string), path, 0, change));
    }

    /** {@link #at} has found something at this path. */
    @SuppressWarnings("unchecked")
    private static Object with(Object node, List<Object> path, int at, UnaryOperator<Object> change) {
        if (at == path.size()) {
            return change.apply(node);
        }
        Object step = path.get(at);
        if (EACH.equals(step)) {
            ((Map<String, Object>) node).replaceAll((key, value) -> with(value, path, at + 1, change));
        } else if (step instanceof Integer index) {
            ((List<Object>) node).set(index, with(((List<Object>) node).get(index), path, at + 1, change));
        } else {
            ((Map<String, Object>) node).put((String) step, with(((Map<String, Object>) node).get(step), path, at + 1, change));
        }
        return node;
    }

    /** The operation with this body: a server key, or for an operation without a credential the page's origin. */
    private static HttpResponse<String> send(Operation operation, String body) throws Exception {
        Matcher parameter = PATH_PARAMETER.matcher(operation.path());
        StringBuilder path = new StringBuilder();
        while (parameter.find()) {
            String value = PATH_VALUES.get(parameter.group(1));
            if (value == null) {
                throw new IllegalStateException("This test has no value for the path parameter " + parameter.group(1));
            }
            parameter.appendReplacement(path, value);
        }
        parameter.appendTail(path);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .method(operation.method(), BodyPublishers.ofString(body));
        if (operation.credential()) {
            request.header("Authorization", TestApi.AUTHORIZATION);
        } else {
            request.header("Origin", PAGE);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertNothingMade() {
        assertThat(KEYS.calls).as("no key is made").isEmpty();
        assertThat(END_USERS.calls).as("no end user is made").isEmpty();
        assertThat(CONVERSATIONS.calls).as("no conversation is started").isEmpty();
        assertThat(ANSWERS.calls).as("nothing is asked").isEmpty();
        assertThat(TestApi.MODEL_KEYS.calls).as("no model key is placed").isEmpty();
        assertThat(TestApi.MODEL_CHOICES.calls).as("no model is chosen").isEmpty();
        assertThat(TestApi.KNOWLEDGE_BASES.calls).as("no knowledge base is made").isEmpty();
        assertThat(TestApi.DOCUMENTS.calls).as("no document is kept").isEmpty();
    }

    /** So that a contract this test cannot read fails here, rather than leaving the tests below with nothing to call. */
    @Test
    void theContractNamesTheStringsOfItsBodies() throws IOException {
        assertThat(texts().map(Text::field).distinct()).contains("createSession: external_user_id", "createSession: scopes[0]",
                "createSession: context.*", "createAnonymousSession: site_key", "createApiKey: name", "createApiKey: expires_at",
                "createConversation: external_user_id", "createMessage: text", "createMessage: locale",
                "putModelKey: api_key", "putModelKey: attestation_version", "putDocument: attributes.*", "retrieve: filter.key",
                "retrieve: filter.value", "retrieve: filter.value[0]");
        assertThat(texts().map(Text::field).distinct().filter(CREDENTIALS::contains)).containsExactlyInAnyOrderElementsOf(CREDENTIALS);
    }

    /** The body here passes every check, so a refusal below comes from its NUL alone. */
    @ParameterizedTest
    @MethodSource("operations")
    void eachBodyHereIsTaken(Operation operation) throws Exception {
        if (operation.operationId().equals("putModelChoice")) {
            // A choice is kept once the application has placed its own key for the provider of each model it chose.
            TestApi.MODEL_KEYS.place(TestApi.OWNER, "anthropic", ModelKey.of(FakeModelKeys.anthropic(38)),
                    ModelKeysControllerTest.ATTESTATION_VERSION);
        }
        if (operation.operationId().equals("patchDocument")) {
            // Only a document that is there can be changed.
            Operation push = operations().stream().filter(other -> other.operationId().equals("putDocument")).findFirst().orElseThrow();
            assertThat(send(push, bodies(push).getFirst()).statusCode()).isEqualTo(202);
        }
        for (String body : bodies(operation)) {
            HttpResponse<String> response = send(operation, body);

            assertThat(response.statusCode()).as(response.body()).isBetween(200, 299);
        }
    }

    /** Point 124, ADR-0005: a caller learns of a misspelt field at once, and nothing is done without what it asked for. */
    @ParameterizedTest
    @MethodSource("objects")
    void aFieldTheContractDoesNotHaveIsRefusedByItsName(Typed object) throws Exception {
        List<Object> path = object.value().path();
        HttpResponse<String> response = send(object.operation(), with(object.operation(), path, false, fields -> {
            Map<String, Object> more = new LinkedHashMap<>(map(fields));
            more.put("made_up", "words");
            return more;
        }));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
        Problem problem = JSON.readValue(response.body(), Problem.class);
        assertThat(problem.getCode()).isEqualTo("invalid_request");
        assertThat(problem.getDetail()).isEqualTo(field(append(path, "made_up")) + " is not a field of this request");
        assertNothingMade();
    }

    /**
     * Point 189: of a field that is there twice, parsers take one or the other, so whoever checked the body before, such as the
     * host's own gateway, may have read another than the engine. An acl that was for a group first could be public then.
     */
    @ParameterizedTest
    @MethodSource("values")
    void aFieldThatIsThereTwiceIsRefusedByItsName(Typed typed) throws Exception {
        List<Object> path = typed.value().path();
        if (path.isEmpty() || path.getLast() instanceof Integer) {
            return; // The body itself, or an entry of a list.
        }
        List<Object> around = path.subList(0, path.size() - 1);
        AtomicReference<String> name = new AtomicReference<>();
        String body = with(typed.operation(), around, false, fields -> {
            Map<String, Object> twice = new LinkedHashMap<>(map(fields));
            name.set(EACH.equals(path.getLast()) ? twice.keySet().iterator().next() : (String) path.getLast());
            twice.putIfAbsent(name.get(), "words");
            twice.put("its_twin", twice.get(name.get()));
            return twice;
        });
        // The same name, with its second letter as an escape.
        body = body.replace("its_twin", name.get().charAt(0) + "\\u%04x".formatted((int) name.get().charAt(1)) + name.get().substring(2));

        HttpResponse<String> response = send(typed.operation(), body);

        assertThat(response.statusCode()).as(body + response.body()).isEqualTo(400);
        Problem problem = JSON.readValue(response.body(), Problem.class);
        assertThat(problem.getCode()).isEqualTo("invalid_request");
        assertThat(problem.getDetail()).isEqualTo(around.isEmpty() ? name + " is there twice" : "A name is there twice in " + field(around));
        assertNothingMade();
    }

    /** Point 115: such as a bare string for a message, or a number for an order's ID in a session's context. */
    @ParameterizedTest
    @MethodSource("values")
    void aValueOfAnotherTypeIsRefusedBeforeAnythingIsMade(Typed typed) throws Exception {
        for (Object other : typed.value().ofOtherTypes()) {
            HttpResponse<String> response = send(typed.operation(), with(typed.operation(), typed.value().path(), false, value -> other));

            assertThat(response.statusCode()).as("%s for %s: %s", other, typed, response.body()).isEqualTo(400);
            Problem problem = JSON.readValue(response.body(), Problem.class);
            assertThat(problem.getCode()).isEqualTo("invalid_request");
            assertThat(problem.getDetail()).startsWith(typed.refusal());
            assertNothingMade();
        }
    }

    @ParameterizedTest
    @MethodSource("texts")
    void aNulInAnyStringIsRefusedBeforeAnythingIsMade(Text text) throws Exception {
        assertRefused(text, send(text.operation(), withNul(text)));
    }

    /**
     * Point 141: half of a surrogate pair is what cutting a text by UTF-16 units leaves of an emoji. It stands for no
     * character, and the database would get a question mark in its place, so two of a host's users could become one. A
     * field that takes a few values only, or a time, says so instead.
     */
    @ParameterizedTest
    @MethodSource("texts")
    void halfASurrogatePairInAnyStringIsRefusedBeforeAnythingIsMade(Text text) throws Exception {
        for (String half : List.of("\\ud83d", "\\ude00")) {
            Problem problem = assertRefused(text, send(text.operation(), withNul(text).replace("\\u0000", half)));

            if (!CREDENTIALS.contains(text.field())) {
                List<Object> around = text.path().subList(0, text.path().size() - 1);
                assertThat(problem.getDetail()).startsWith(
                        EACH.equals(text.path().getLast()) ? "each value in " + field(around)
                                : field(READ_WHOLE.contains(text.path()) ? around : text.path()))
                        .containsAnyOf(" cannot hold half of a surrogate pair", " must be one of: ", " must be a date and time ");
            }
        }
    }

    /** Many JSON writers put a character outside the basic plane as two escapes, and both halves are there then. */
    @Test
    void aWholeEmojiIsTakenAsTwoEscapes() throws Exception {
        Operation ask = operations().stream().filter(each -> each.operationId().equals("createMessage")).findFirst().orElseThrow();

        assertThat(send(ask, "{\"text\":\"\\ud83d\\ude00\"}").statusCode()).isBetween(200, 299);

        assertThat(ANSWERS.calls.toString()).contains("😀");
    }

    private static Problem assertRefused(Text text, HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
        Problem problem = JSON.readValue(response.body(), Problem.class);
        if (CREDENTIALS.contains(text.field())) {
            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(problem.getCode()).isEqualTo("unauthorized");
        } else {
            assertThat(response.statusCode()).as(problem.getDetail()).isEqualTo(400);
            assertThat(problem.getCode()).isEqualTo("invalid_request");
        }
        assertNothingMade();
        return problem;
    }
}
