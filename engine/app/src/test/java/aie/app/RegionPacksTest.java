package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import aie.core.gateway.api.ModelSpec;
import aie.core.gateway.internal.Prompt;
import aie.core.gateway.internal.Route;
import aie.core.tenancy.api.ModelOffers;
import aie.core.trust.api.CheckMode;
import aie.core.trust.api.DataClass;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * M3-1: the region packs, read from the engine's jar and checked before the api role starts (blueprint 12.2, R-4); with
 * their policies since M3-4-4.
 */
class RegionPacksTest {

    /** The repository's packs, which the build copies into the jar. */
    private static final Path REGIONS = Path.of("../../regions");
    /** The repository's prompts, which the build copies into the jar too (M3-2). */
    private static final Path PROMPTS = Path.of("../../prompts");
    private static final String MODELS = """
            models:
              - id: fake
                adapter: fake
                family: fake
                processing_region: jp
                retention: none
                training: no
                max_data_class: sensitive
                capabilities: [text]
                price: { input: 0, output: 0 }
            """;
    private static final String ROUTES = """
            routes:
              customer_chat:
                models: [fake]
                timeout_seconds: 120
                silence_seconds: 10
                checks: sentence
                prompts:
                  fake: { version: customer_chat/fake/v1 }
            """;
    private static final String POLICY = """
            policy:
              tasks: [customer_chat]
              ai_disclosure: required
              time_zone: Asia/Tokyo
            """;
    /** A model behind an OpenAI-compatible API (M3-11-2), with both of its options. */
    private static final String OPENAI = """
            models:
              - id: openai/test-model
                adapter: openai
                family: gpt
                processing_region: global
                retention: 30d
                training: no
                max_data_class: internal
                capabilities: [text]
                price: { input: 0.10, output: 0.50 }
                options: { reasoning_effort: none, max_completion_tokens: 1024 }
            """;
    private static final String OPENAI_ROUTES = ROUTES.replace("[fake]", "[openai/test-model]")
            .replace("fake: { version: customer_chat/fake/v1 }", "gpt: { version: customer_chat/gpt/v1 }");
    /** A model behind Anthropic's API (M3-9-3), with both of its options. */
    private static final String ANTHROPIC = """
            models:
              - id: anthropic/claude-test
                adapter: anthropic
                family: claude
                processing_region: global
                retention: 30d
                training: no
                max_data_class: internal
                capabilities: [text]
                price: { input: 0.10, output: 0.50 }
                options: { max_tokens: 1024, thinking: disabled }
            """;
    private static final String ANTHROPIC_ROUTES = ROUTES.replace("[fake]", "[anthropic/claude-test]")
            .replace("fake: { version: customer_chat/fake/v1 }", "claude: { version: customer_chat/claude/v1 }");
    private static final String GPT = "openai/gpt-6-luna";
    /** jp's first fallback for customer chat (M3-9-3). */
    private static final String CLAUDE = "anthropic/claude-haiku-5-5";
    /** The model that an application may choose in jp only with its own key (point 53-7-1). */
    private static final String SONNET = "anthropic/claude-sonnet-5-5";
    /** jp's second fallback for customer chat (M3-12-1). */
    private static final String GPT_FALLBACK = "openai/gpt-5.6-luna";
    /** jp's model for vectors (point 148). */
    private static final String VECTORS = "openai/text-embedding-3-large";
    private static final ModelSpec FAKE_VECTORS = new ModelSpec("fake/embedding", "fake", "fake", "jp", 0, false,
            DataClass.PERSONAL, Set.of(ModelSpec.Capability.EMBEDDING), new ModelSpec.Price(BigDecimal.ZERO, BigDecimal.ZERO));
    /** A pack's files with a model that makes vectors, and its task. */
    private static final String VECTOR_MODELS = MODELS + """
              - id: openai/vectors
                adapter: openai
                family: vectors
                processing_region: global
                retention: 30d
                training: no
                max_data_class: internal
                capabilities: [embedding]
                price: { input: 0.13, output: 0 }
                options: { dimensions: 1024 }
            """;
    private static final String VECTOR_ROUTES = ROUTES + """
              text_embedding:
                models: [openai/vectors]
                timeout_seconds: 30
                checks: input
            """;
    private static final String VECTOR_POLICY = POLICY.replace("[customer_chat]", "[customer_chat, text_embedding]");
    private static final ModelSpec FAKE = new ModelSpec("fake", "fake", "fake", "jp", 0, false, DataClass.SENSITIVE,
            Set.of(ModelSpec.Capability.TEXT), new ModelSpec.Price(BigDecimal.ZERO, BigDecimal.ZERO));
    /** The stand-in's fallback in the dev pack (M3-12-1). */
    private static final ModelSpec FAKE_BACKUP = new ModelSpec("fake/backup", "fake", "fake", "jp", 0, false, DataClass.SENSITIVE,
            Set.of(ModelSpec.Capability.TEXT), new ModelSpec.Price(BigDecimal.ZERO, BigDecimal.ZERO));

    /**
     * M3-11-2, M3-12-1 and M3-9-3: the jp pack routes customer chat to OpenAI's gpt-6-luna, then to Claude behind
     * Anthropic's API as its first fallback, then to gpt-5.6-luna, all three with the contract as decided: processed
     * anywhere, kept 30 days, never trained on, internal data at most; with no thinking and answers of 1024 tokens at
     * most; with the gpt prompt, and Claude with the claude prompt. Claude costs what gpt-6-luna does, 0.10 and 0.50 US
     * dollars, and gpt-5.6-luna 0.20 and 1.20; each costs more for a long input (point 121), and OpenAI's have prices of
     * their own for the input it caches unasked (point 137). An application with its own
     * Anthropic key may choose Haiku, or Sonnet, which only such a key calls and which costs 2 and 10 (point 53-7-1): with
     * the same contract and the claude prompt, and no thinking before it answers.
     */
    @Test
    void theJpPackRoutesCustomerChatToOpenAisModelThenToClaudeThenToOpenAisFallback() throws IOException {
        RegionPack jp = RegionPacks.read("jp");
        Prompt gpt = new Prompt("customer_chat/gpt/v1", Files.readString(PROMPTS.resolve("customer_chat/gpt/v1.txt")));
        Prompt claude = new Prompt("customer_chat/claude/v1", Files.readString(PROMPTS.resolve("customer_chat/claude/v1.txt")));
        Map<String, Object> options = Map.of("reasoning_effort", "none", "max_completion_tokens", 1024);

        assertThat(jp.region()).isEqualTo("jp");
        assertThat(jp.models()).isEqualTo(Map.of(
                GPT, new ModelSpec(GPT, "openai", "gpt", "global", 30, false, DataClass.INTERNAL, Set.of(ModelSpec.Capability.TEXT),
                        price("0.1", "0.5", "0.01", "0.125", above(272_000, price("0.2", "0.75", "0.02", "0.25", null)))),
                CLAUDE, new ModelSpec(CLAUDE, "anthropic", "claude", "global", 30, false, DataClass.INTERNAL,
                        Set.of(ModelSpec.Capability.TEXT), price("0.1", "0.5", "0.1", "0.1",
                                above(100_000, price("0.5", "2.5", "0.5", "0.5", null))),
                        Set.of(ModelSpec.Payer.PLATFORM, ModelSpec.Payer.TENANT)),
                GPT_FALLBACK, new ModelSpec(GPT_FALLBACK, "openai", "gpt", "global", 30, false, DataClass.INTERNAL,
                        Set.of(ModelSpec.Capability.TEXT), price("0.2", "1.2", "0.02", "0.25",
                                above(272_000, price("0.4", "1.8", "0.04", "0.5", null)))),
                SONNET, new ModelSpec(SONNET, "anthropic", "claude", "global", 30, false, DataClass.INTERNAL,
                        Set.of(ModelSpec.Capability.TEXT), new ModelSpec.Price(new BigDecimal("2"), new BigDecimal("10")),
                        Set.of(ModelSpec.Payer.TENANT)),
                VECTORS, new ModelSpec(VECTORS, "openai", "text-embedding", "global", 30, false, DataClass.INTERNAL,
                        Set.of(ModelSpec.Capability.EMBEDDING), new ModelSpec.Price(new BigDecimal("0.13"), BigDecimal.ZERO))));
        assertThat(jp.options()).isEqualTo(Map.of(GPT, options, CLAUDE, Map.of("max_tokens", 1024, "thinking", "disabled"),
                GPT_FALLBACK, options, SONNET, Map.of("max_tokens", 1024, "thinking", "between_tools"),
                VECTORS, Map.of("dimensions", 1024)));
        assertThat(jp.vectors()).contains(new RegionPack.Vectors(VECTORS, Duration.ofSeconds(15)));
        assertThat(jp.routes()).isEqualTo(Map.of("customer_chat", new Route(List.of(GPT, CLAUDE, GPT_FALLBACK),
                List.of(CLAUDE, SONNET), Duration.ofSeconds(120), Duration.ofSeconds(10), CheckMode.SENTENCE,
                Map.of(GPT, gpt, CLAUDE, claude, GPT_FALLBACK, gpt, SONNET, claude))));
        assertThat(jp.policy()).isEqualTo(new RegionPack.Policy(Set.of("customer_chat", "text_embedding"),
                RegionPack.AiDisclosure.REQUIRED, ZoneId.of("Asia/Tokyo")));
    }

    private static ModelSpec.Price price(String input, String output, String cacheRead, String cacheWrite,
            ModelSpec.Price.Above above) {
        return new ModelSpec.Price(new BigDecimal(input), new BigDecimal(output), new BigDecimal(cacheRead),
                new BigDecimal(cacheWrite), above);
    }

    private static ModelSpec.Price.Above above(long inputTokens, ModelSpec.Price price) {
        return new ModelSpec.Price.Above(inputTokens, price);
    }

    /**
     * M3-11-2: the dev pack, which tests and the dev server run, is jp's with the stand-in models added and every route on
     * them, so that what the tests see of the models' contracts, the routes' time limits and checks, and the policy is
     * jp's. Each route goes to fake first, and to fake/backup as its fallback (M3-12-1). An application may choose what it
     * may in jp, since only a tenant's key calls those models (point 53-7-1).
     */
    @Test
    void theDevPackIsJpsWithItsRoutesOnTheStandInModels() throws IOException {
        RegionPack jp = RegionPacks.read("jp");
        RegionPack dev = RegionPacks.read("dev");
        Map<String, ModelSpec> jpAndFake = new HashMap<>(jp.models());
        jpAndFake.put("fake", FAKE);
        jpAndFake.put("fake/backup", FAKE_BACKUP);
        jpAndFake.put("fake/embedding", FAKE_VECTORS);

        assertThat(dev.models()).isEqualTo(jpAndFake);
        assertThat(dev.options()).isEqualTo(jp.options());
        assertThat(dev.policy()).isEqualTo(jp.policy());
        assertThat(dev.vectors()).contains(new RegionPack.Vectors("fake/embedding", jp.vectors().orElseThrow().timeout()));
        assertThat(dev.routes()).containsOnlyKeys(jp.routes().keySet());
        for (Map.Entry<String, Route> route : jp.routes().entrySet()) {
            String task = route.getKey();
            Prompt fake = new Prompt(task + "/fake/v1", Files.readString(PROMPTS.resolve(task + "/fake/v1.txt")));
            Map<String, Prompt> prompts = new HashMap<>(Map.of("fake", fake, "fake/backup", fake));
            route.getValue().choices().forEach(choice -> prompts.put(choice, route.getValue().prompts().get(choice)));
            assertThat(dev.routes().get(task)).isEqualTo(new Route(List.of("fake", "fake/backup"), route.getValue().choices(),
                    route.getValue().timeout(), route.getValue().silence(), route.getValue().checks(), prompts));
        }
    }

    /**
     * M3-11-2: a model's options are its adapter's, kept by model; one may set none, and the stand-in takes none. Claude's
     * adapter takes max_tokens and thinking, and may leave thinking to the model (M3-9-3).
     */
    @Test
    void aModelsOptionsAreKeptForItsAdapter() {
        RegionPack pack = RegionPacks.parse("test", OPENAI, OPENAI_ROUTES, POLICY);
        RegionPack claude = RegionPacks.parse("test", ANTHROPIC, ANTHROPIC_ROUTES, POLICY);

        assertThat(claude.options()).isEqualTo(Map.of("anthropic/claude-test", Map.of("max_tokens", 1024, "thinking", "disabled")));
        assertThat(RegionPacks.parse("test", ANTHROPIC.replace(", thinking: disabled", ""), ANTHROPIC_ROUTES, POLICY).options())
                .isEqualTo(Map.of("anthropic/claude-test", Map.of("max_tokens", 1024)));
        for (String thinking : List.of("adaptive", "between_tools")) {
            assertThat(RegionPacks.parse("test", ANTHROPIC.replace("disabled", thinking), ANTHROPIC_ROUTES, POLICY).options())
                    .isEqualTo(Map.of("anthropic/claude-test", Map.of("max_tokens", 1024, "thinking", thinking)));
        }

        assertThat(pack.options()).isEqualTo(Map.of("openai/test-model", Map.of("reasoning_effort", "none", "max_completion_tokens", 1024)));
        assertThat(RegionPacks.parse("test", OPENAI.replace("    options: { reasoning_effort: none, max_completion_tokens: 1024 }\n", ""),
                OPENAI_ROUTES, POLICY).options()).isEmpty();
        assertThat(RegionPacks.parse("test", OPENAI.replace("{ reasoning_effort: none, max_completion_tokens: 1024 }", "{}"),
                OPENAI_ROUTES, POLICY).options()).isEmpty();
        assertThat(RegionPacks.parse("test", OPENAI.replace(", max_completion_tokens: 1024", ""), OPENAI_ROUTES, POLICY).options())
                .isEqualTo(Map.of("openai/test-model", Map.of("reasoning_effort", "none")));
        assertThat(RegionPacks.parse("test", MODELS, ROUTES, POLICY).options()).isEmpty();
    }

    /** M3-11-2: a pack keeps its own copy of each model's options, which nothing changes after it is made. */
    @Test
    void aPackKeepsItsOwnCopyOfTheOptions() {
        Map<String, Object> set = new HashMap<>(Map.of("reasoning_effort", "none"));
        Map<String, Map<String, Object>> options = new HashMap<>(Map.of("openai/test-model", set));
        RegionPack pack = new RegionPack("test", Map.of(), options, Map.of(), new RegionPack.Policy(Set.of(),
                RegionPack.AiDisclosure.REQUIRED, ZoneId.of("Asia/Tokyo")));

        set.put("max_completion_tokens", 1);
        options.put("openai/other-model", Map.of());

        assertThat(pack.options()).isEqualTo(Map.of("openai/test-model", Map.of("reasoning_effort", "none")));
        assertThatThrownBy(() -> pack.options().get("openai/test-model").put("max_completion_tokens", 1))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    /**
     * M3-9-5: jp cut down to one model, as the eval run asks each model of customer chat's route: the route goes to that
     * model alone, with its own prompt, the route's time limit and checks, and as long a silence as the model may have in the
     * whole route (point 84); the registry, the options and the policy are jp's, and jp itself stays as it was.
     */
    @Test
    void aPackCutDownToOneModelRoutesToItAloneWithItsOwnPrompt() throws IOException {
        RegionPack jp = RegionPacks.read("jp");
        Prompt gpt = new Prompt("customer_chat/gpt/v1", Files.readString(PROMPTS.resolve("customer_chat/gpt/v1.txt")));
        Prompt claude = new Prompt("customer_chat/claude/v1", Files.readString(PROMPTS.resolve("customer_chat/claude/v1.txt")));

        assertThat(jp.withOnly(CLAUDE)).isEqualTo(new RegionPack("jp", jp.models(), jp.options(), Map.of("customer_chat",
                new Route(List.of(CLAUDE), Duration.ofSeconds(120), Duration.ofSeconds(10).dividedBy(3), CheckMode.SENTENCE,
                        Map.of(CLAUDE, claude))), jp.vectors(), jp.policy()));
        assertThat(jp.withOnly(GPT_FALLBACK).routes()).isEqualTo(Map.of("customer_chat",
                new Route(List.of(GPT_FALLBACK), Duration.ofSeconds(120), Duration.ofSeconds(10), CheckMode.SENTENCE,
                        Map.of(GPT_FALLBACK, gpt))));
        assertThat(jp.withOnly(GPT).routes().get("customer_chat").models()).containsExactly(GPT);
        assertThat(jp.withOnly(SONNET).routes()).as("a model to choose, which the platform does not answer with")
                .isEqualTo(Map.of("customer_chat", new Route(List.of(SONNET), Duration.ofSeconds(120),
                        Duration.ofSeconds(10).dividedBy(3), CheckMode.SENTENCE, Map.of(SONNET, claude))));
        assertThat(jp).isEqualTo(RegionPacks.read("jp"));
    }

    /**
     * M3-9-5: a route that does not name the model stays as it is, and a model that no route names is refused, even one
     * the registry has: a cut pack only leaves models out (R-2).
     */
    @Test
    void onlyTheRoutesThatNameTheModelAreCutAndOnlyARoutedModelCutsAPack() throws IOException {
        RegionPack dev = RegionPacks.read("dev");
        Route chat = dev.routes().get("customer_chat");
        Prompt fake = chat.prompts().get("fake");
        Route summary = new Route(List.of("fake/backup"), Duration.ofSeconds(30), CheckMode.FULL, Map.of("fake/backup", fake));
        RegionPack two = new RegionPack("test", dev.models(), dev.options(), Map.of("customer_chat", chat, "summary", summary),
                new RegionPack.Policy(Set.of("customer_chat", "summary"), dev.policy().aiDisclosure(), dev.policy().timeZone()));

        assertThat(two.withOnly("fake").routes()).isEqualTo(Map.of(
                "customer_chat", chat.withOnly("fake"),
                "summary", summary));
        assertThat(two.withOnly("fake/backup").routes()).isEqualTo(Map.of(
                "customer_chat", chat.withOnly("fake/backup"),
                "summary", summary));
        assertThat(dev.models()).containsKey(GPT);
        assertThatThrownBy(() -> dev.withOnly(GPT)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No route of the region pack dev names the model openai/gpt-6-luna");
        assertThatThrownBy(() -> RegionPacks.read("jp").withOnly("fake")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No route of the region pack jp names the model fake");
    }

    /** R-4 in CI: every pack of the repository passes the checks the api role runs, and the jar carries it unchanged. */
    @Test
    void everyRegionPackOfTheRepositoryPassesItsChecks() throws IOException {
        List<Path> packs;
        try (Stream<Path> children = Files.list(REGIONS)) {
            packs = children.filter(Files::isDirectory).toList();
        }

        assertThat(packs).extracting(pack -> pack.getFileName().toString()).contains("jp", "dev");
        for (Path pack : packs) {
            String region = pack.getFileName().toString();
            RegionPack fromFiles = RegionPacks.parse(region, Files.readString(pack.resolve(RegionPacks.MODELS)),
                    Files.readString(pack.resolve(RegionPacks.ROUTES)), Files.readString(pack.resolve(RegionPacks.POLICY)));
            assertThat(RegionPacks.read(region)).as(region).isEqualTo(fromFiles);
        }
    }

    @Test
    void theRightFilesMakeAPack() {
        RegionPack pack = RegionPacks.parse("test", MODELS, ROUTES, POLICY);

        assertThat(pack.routes()).containsOnlyKeys("customer_chat");
        assertThat(pack.policy()).isEqualTo(new RegionPack.Policy(Set.of("customer_chat"), RegionPack.AiDisclosure.REQUIRED,
                ZoneId.of("Asia/Tokyo")));
        assertThat(RegionPacks.parse("test", MODELS, ROUTES, POLICY.replace("required", "not_required")).policy().aiDisclosure())
                .isEqualTo(RegionPack.AiDisclosure.NOT_REQUIRED);
        assertThat(RegionPacks.parse("test", MODELS, ROUTES, POLICY.replace("Asia/Tokyo", "Europe/Berlin")).policy().timeZone())
                .isEqualTo(ZoneId.of("Europe/Berlin"));
        assertThat(RegionPacks.parse("test", MODELS, ROUTES, POLICY.replace("Asia/Tokyo", "UTC")).policy().timeZone())
                .isEqualTo(ZoneId.of("UTC"));
    }

    /**
     * M3-4-4: a pack may offer nothing, with no route then; the gate refuses every request for a task there, and the api
     * role still starts.
     */
    @Test
    void aPackMayOfferNothing() {
        RegionPack pack = RegionPacks.parse("test", MODELS, "routes: {}\n",
                "policy:\n  tasks: []\n  ai_disclosure: not_required\n  time_zone: Asia/Tokyo\n");

        assertThat(pack.routes()).isEmpty();
        assertThat(pack.vectors()).isEmpty();
        assertThat(pack.policy().tasks()).isEmpty();
    }

    /** Point 148: the task of making vectors names its model and its time, and has no route, as its model writes nothing. */
    @Test
    void aPackNamesTheOneModelThatMakesItsVectors() {
        RegionPack pack = RegionPacks.parse("test", VECTOR_MODELS, VECTOR_ROUTES, VECTOR_POLICY);

        assertThat(pack.vectors()).contains(new RegionPack.Vectors("openai/vectors", Duration.ofSeconds(30)));
        assertThat(pack.routes()).containsOnlyKeys("customer_chat");
        assertThat(pack.options()).containsEntry("openai/vectors", Map.of("dimensions", 1024));
        assertThat(pack.withOnly("fake").vectors()).as("a pack cut down to one model that answers").isEqualTo(pack.vectors());
    }

    /**
     * ADR-0002: the pack says whose keys may call a model, platform, tenant or both, and without a word only the
     * platform's may. A model only tenants' keys call stays out of the models of the routes, which the platform answers
     * with; jp lets tenants bring their own key for Claude alone, so far.
     */
    @Test
    void thePackSaysWhoseKeysMayCallAModel() {
        String fake = MODELS.replace("models:\n", "");
        String models = "models:\n" + fake + "    paid_by: [tenant, platform]\n"
                + fake.replace("id: fake", "id: fake/tenants") + "    paid_by: [tenant]\n";
        RegionPack pack = RegionPacks.parse("test", models, ROUTES, POLICY);

        assertThat(pack.models().get("fake").paidBy()).containsExactlyInAnyOrder(ModelSpec.Payer.PLATFORM, ModelSpec.Payer.TENANT);
        assertThat(pack.models().get("fake/tenants").paidBy()).containsExactly(ModelSpec.Payer.TENANT);
        assertThat(RegionPacks.parse("test", MODELS, ROUTES, POLICY).models().get("fake").paidBy())
                .containsExactly(ModelSpec.Payer.PLATFORM);
        assertThat(RegionPacks.read("jp").models().entrySet().stream()
                .filter(model -> model.getValue().paidBy().contains(ModelSpec.Payer.TENANT)).map(Map.Entry::getKey))
                .containsExactlyInAnyOrder(CLAUDE, SONNET);
    }

    /**
     * Point 53-7-1: a route may name the models that an application with its own key may choose, in the order they are
     * shown to it: models that a tenant may pay for, whether the platform answers with them or not. Each has the prompt of
     * its family, which may be no other model's.
     */
    @Test
    void aRouteNamesTheModelsAnApplicationMayChoose() {
        String claude = ANTHROPIC.replace("models:\n", "");
        String models = MODELS + claude + "    paid_by: [tenant]\n" + claude.replace("claude-test", "claude-b") + "    paid_by: [platform, tenant]\n";
        String routes = ROUTES.replace("    models: [fake]\n", "    models: [fake]\n    choices: [anthropic/claude-test, anthropic/claude-b]\n")
                + "      claude: { version: customer_chat/claude/v1 }\n";

        Route route = RegionPacks.parse("test", models, routes, POLICY).routes().get("customer_chat");

        assertThat(route.models()).containsExactly("fake");
        assertThat(route.choices()).containsExactly("anthropic/claude-test", "anthropic/claude-b");
        assertThat(route.prompts()).containsOnlyKeys("fake", "anthropic/claude-test", "anthropic/claude-b");
        assertThat(route.prompts().get("anthropic/claude-test").id()).isEqualTo("customer_chat/claude/v1");
        assertThat(RegionPacks.parse("test", MODELS, ROUTES, POLICY).routes().get("customer_chat").choices()).isEmpty();
    }

    /**
     * Point 53-7-2: an application may chain up to three models it chose, and no more than its route offers, so the
     * route's time leaves each of those its turn too, as it does the route's models: one model and four to choose need as
     * long as three models, and one model and two to choose as long as two.
     */
    @Test
    void theModelsAnApplicationMayChooseHaveTheirTurnsWithinTheRoutesTime() {
        String claude = ANTHROPIC.replace("models:\n", "");
        String models = MODELS + claude + "    paid_by: [tenant]\n" + claude.replace("claude-test", "claude-b") + "    paid_by: [tenant]\n"
                + claude.replace("claude-test", "claude-c") + "    paid_by: [tenant]\n" + claude.replace("claude-test", "claude-d")
                + "    paid_by: [tenant]\n";
        String four = choosing("anthropic/claude-test, anthropic/claude-b, anthropic/claude-c, anthropic/claude-d");
        String two = choosing("anthropic/claude-test, anthropic/claude-b");

        assertThatThrownBy(() -> RegionPacks.parse("test", models, four, POLICY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageEndingWith(": the route of customer_chat: silence_seconds can be 6 at most, as timeout_seconds must leave"
                        + " each model its turn after the silent ones before it, of the route's or of up to 3 that an application"
                        + " chose, and the last one three times as long, not 10");
        assertThat(RegionPacks.parse("test", models, four.replace("silence_seconds: 10", "silence_seconds: 6"), POLICY).routes()
                .get("customer_chat").silence()).isEqualTo(Duration.ofSeconds(6));
        assertThatThrownBy(() -> RegionPacks.parse("test", models, two, POLICY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageEndingWith(": the route of customer_chat: silence_seconds can be 7 at most, as timeout_seconds must leave"
                        + " each model its turn after the silent ones before it, of the route's or of up to 2 that an application"
                        + " chose, and the last one three times as long, not 10");
        assertThat(RegionPacks.parse("test", models, two.replace("silence_seconds: 10", "silence_seconds: 7"), POLICY).routes()
                .get("customer_chat").silence()).isEqualTo(Duration.ofSeconds(7));
    }

    /** The test routes, with these models to choose for customer_chat and 30 s for an answer. */
    private static String choosing(String choices) {
        return ROUTES.replace("    models: [fake]\n", "    models: [fake]\n    choices: [" + choices + "]\n")
                .replace("timeout_seconds: 120", "timeout_seconds: 30") + "      claude: { version: customer_chat/claude/v1 }\n";
    }

    /** Point 53-7-2: a pack offers for each task what its route lets an application choose, with whose key calls it. */
    @Test
    void aPackOffersTheChoicesOfItsRoutes() {
        assertThat(RegionPacks.read("jp").offers()).containsExactly(Map.entry("customer_chat", List.of(
                new ModelOffers.Offer(CLAUDE, "anthropic"), new ModelOffers.Offer(SONNET, "anthropic"))));
        assertThat(RegionPacks.read("dev").offers()).isEqualTo(RegionPacks.read("jp").offers());
        assertThat(RegionPacks.parse("test", MODELS, ROUTES, POLICY).offers()).as("a task with nothing to choose").isEmpty();
    }

    /**
     * Point 53-4-2-1: the models that a tenant may pay for, by provider, in the order of their IDs, for the engine to check
     * a tenant's key for each provider at the address of their deployment. A provider's may be several models, as long as
     * they are of one deployment; a model of another deployment that only the platform pays for does not count. jp and dev
     * let tenants bring their own key for Claude alone, so far.
     */
    @Test
    void aProvidersModelsThatATenantMayPayForAreOfOneDeployment() {
        String claude = ANTHROPIC.replace("models:\n", "");
        String models = "models:\n" + claude.replace("claude-test", "claude-b") + "    paid_by: [tenant]\n"
                + claude + "    paid_by: [platform, tenant]\n"
                + claude.replace("anthropic/claude-test", "anthropic-eu/claude-test") + "    paid_by: [platform]\n";
        RegionPack pack = RegionPacks.parse("test", models, ANTHROPIC_ROUTES, POLICY);

        assertThat(pack.tenantKeyModels()).containsExactly(
                Map.entry("anthropic", List.of("anthropic/claude-b", "anthropic/claude-test")));
        assertThat(pack.tenantKeyProviders()).containsExactly("anthropic");
        assertThat(RegionPacks.parse("test", MODELS, ROUTES, POLICY).tenantKeyModels()).isEmpty();
        assertThat(RegionPacks.read("jp").tenantKeyModels()).containsExactly(Map.entry("anthropic", List.of(CLAUDE, SONNET)));
        assertThat(RegionPacks.read("dev").tenantKeyModels()).containsExactly(Map.entry("anthropic", List.of(CLAUDE, SONNET)));
    }

    /** Each mistake is refused with the file and the model or the task, so the operator knows what to fix. */
    static Stream<Arguments> mistakes() {
        String models = "regions/test/models.yaml";
        String routes = "regions/test/routes.yaml";
        String policy = "regions/test/policy.yaml";
        String vectors = routes + ": the route of text_embedding";
        String vectorModel = models + ": the model openai/vectors";
        return Stream.of(
                arguments(VECTOR_MODELS, VECTOR_ROUTES, POLICY,
                        routes + " has a route for text_embedding, which policy.yaml does not offer"),
                arguments(VECTOR_MODELS, ROUTES, VECTOR_POLICY,
                        routes + " has no route for text_embedding, which policy.yaml offers"),
                arguments(VECTOR_MODELS, VECTOR_ROUTES.replace("[openai/vectors]", "[openai/vectors, fake]"), VECTOR_POLICY,
                        vectors + " names one model, as the vectors of another cannot stand in for its own"),
                arguments(VECTOR_MODELS, VECTOR_ROUTES.replace("[openai/vectors]", "[openai/others]"), VECTOR_POLICY,
                        vectors + " names the model openai/others, which models.yaml does not have"),
                arguments(VECTOR_MODELS, VECTOR_ROUTES.replace("[openai/vectors]", "[fake]"), VECTOR_POLICY,
                        vectors + " names the model fake, which makes no vectors"),
                arguments(VECTOR_MODELS + "    paid_by: [platform, tenant]\n", VECTOR_ROUTES, VECTOR_POLICY,
                        vectors + " names the model openai/vectors, whose paid_by must be the platform alone"),
                arguments(VECTOR_MODELS, VECTOR_ROUTES.replace("checks: input", "checks: sentence"), VECTOR_POLICY,
                        vectors + ": checks must be input, as its model writes nothing, not sentence"),
                arguments(VECTOR_MODELS, VECTOR_ROUTES.replace("timeout_seconds: 30", "timeout_seconds: 0"), VECTOR_POLICY,
                        vectors + ": timeout_seconds must be a whole number above zero, not 0"),
                arguments(VECTOR_MODELS, VECTOR_ROUTES + "    silence_seconds: 10\n", VECTOR_POLICY,
                        vectors + " has the unknown field silence_seconds"),
                arguments(VECTOR_MODELS, VECTOR_ROUTES.replace("[fake]", "[openai/vectors]"), VECTOR_POLICY,
                        routes + ": the route of customer_chat names the model openai/vectors, which makes vectors and answers nothing"),
                arguments(VECTOR_MODELS, VECTOR_ROUTES.replace("[fake]", "[fake]\n    choices: [openai/vectors]"), VECTOR_POLICY,
                        routes + ": the route of customer_chat lets an application choose the model openai/vectors, which makes"
                                + " vectors and answers nothing"),
                arguments(VECTOR_MODELS.replace("retention: 30d\n    training: no\n    max_data_class: internal\n    capabilities: [embedding]",
                                "retention: none\n    training: no\n    max_data_class: sensitive\n    capabilities: [embedding]"), VECTOR_ROUTES,
                        VECTOR_POLICY, vectorModel + ": a model that makes vectors takes personal data at the most, as the audit keeps"
                                + " no HMAC of the texts it is shown, not sensitive"),
                arguments(VECTOR_MODELS.replace("[embedding]", "[embedding, text]"), VECTOR_ROUTES, VECTOR_POLICY,
                        vectorModel + ": a model that makes vectors does nothing else, so embedding is its only capability"),
                arguments(VECTOR_MODELS.replace("adapter: openai", "adapter: anthropic"), VECTOR_ROUTES, VECTOR_POLICY,
                        vectorModel + " needs the adapter anthropic for vectors, which this engine does not have"),
                arguments(VECTOR_MODELS.replace("    options: { dimensions: 1024 }\n", ""), VECTOR_ROUTES, VECTOR_POLICY,
                        vectorModel + ": the adapter openai takes the option dimensions for a model that makes vectors"),
                arguments(VECTOR_MODELS.replace("dimensions: 1024", "dimensions: 1024, reasoning_effort: none"), VECTOR_ROUTES,
                        VECTOR_POLICY, vectorModel + ": the adapter openai takes the option dimensions for a model that makes vectors"),
                arguments(VECTOR_MODELS.replace("dimensions: 1024", "dimensions: 3073"), VECTOR_ROUTES, VECTOR_POLICY,
                        vectorModel + ": dimensions must be from 1 to 3072, not 3073"),
                arguments(MODELS, ROUTES, POLICY.replace("[customer_chat]", "[]"),
                        routes + " has a route for customer_chat, which policy.yaml does not offer"),
                arguments(MODELS, "routes: {}\n", POLICY, routes + " has no route for customer_chat, which policy.yaml offers"),
                arguments(MODELS, ROUTES, POLICY.replace("[customer_chat]", "[customer_chat, vision_forensics]"),
                        policy + " offers vision_forensics, which the engine does not have"),
                arguments(MODELS, ROUTES, POLICY.replace("[customer_chat]", "[customer_chat, customer_chat]"),
                        policy + " offers customer_chat twice"),
                arguments(MODELS, ROUTES, POLICY.replace("[customer_chat]", "[Customer-Chat]"),
                        policy + ": a task is lower-case letters, digits and _, not Customer-Chat"),
                arguments(MODELS, ROUTES, POLICY.replace("[customer_chat]", "customer_chat"),
                        policy + ": tasks must be a list of the tasks the region offers, not customer_chat"),
                arguments(MODELS, ROUTES, POLICY.replace("[customer_chat]", "[7]"), policy + ": each task must be text, not 7"),
                arguments(MODELS, ROUTES, POLICY.replace("ai_disclosure: required", "ai_disclosure: maybe"),
                        policy + ": ai_disclosure must be required or not_required, not maybe"),
                arguments(MODELS, ROUTES, POLICY.replace("ai_disclosure: required", "ai_disclosure: yes"),
                        policy + ": ai_disclosure must be required or not_required, not true"),
                arguments(MODELS, ROUTES, POLICY.replace("  ai_disclosure: required\n", ""), policy + ": policy needs the field ai_disclosure"),
                arguments(MODELS, ROUTES, POLICY.replace("  tasks: [customer_chat]\n", ""), policy + ": policy needs the field tasks"),
                arguments(MODELS, ROUTES, POLICY.replace("  time_zone: Asia/Tokyo\n", ""), policy + ": policy needs the field time_zone"),
                arguments(MODELS, ROUTES, POLICY.replace("Asia/Tokyo", "Tokyo"),
                        policy + ": time_zone must be a time zone, such as Asia/Tokyo, not Tokyo"),
                arguments(MODELS, ROUTES, POLICY.replace("Asia/Tokyo", "Asia/Tokio"),
                        policy + ": time_zone must be a time zone, such as Asia/Tokyo, not Asia/Tokio"),
                arguments(MODELS, ROUTES, POLICY.replace("Asia/Tokyo", "JST"), policy + ": time_zone must be a time zone, such as Asia/Tokyo, not JST"),
                arguments(MODELS, ROUTES, POLICY.replace("Asia/Tokyo", "9"), policy + ": time_zone must be text, not 9"),
                arguments(MODELS, ROUTES, POLICY.replace("Asia/Tokyo", "\"\""), policy + ": time_zone must be text, not "),
                arguments(MODELS, ROUTES, POLICY + "  ai_content_label: required\n", policy + ": policy has the unknown field ai_content_label"),
                arguments(MODELS, ROUTES, "tasks: [customer_chat]\n", policy + " has the unknown field tasks"),
                arguments(MODELS, ROUTES.replace("[fake]", "[gpt]"), POLICY,
                        routes + ": the route of customer_chat names the model gpt, which models.yaml does not have"),
                arguments(MODELS, ROUTES.replace("[fake]", "[fake, fake]"), POLICY, routes + ": the route of customer_chat names the"
                        + " model fake twice, though the models after the first are its fallbacks, each tried once"),
                arguments(MODELS, ROUTES.replace("    checks: sentence\n", ""), POLICY,
                        routes + ": the route of customer_chat needs the field checks"),
                arguments(MODELS, ROUTES.replace("checks: sentence", "checks: words"), POLICY,
                        routes + ": the route of customer_chat: checks must be sentence, full or input, not words"),
                arguments(MODELS, ROUTES.replace("customer_chat", "other_task"), POLICY,
                        routes + " has a route for other_task, which policy.yaml does not offer"),
                arguments(MODELS, ROUTES.replace("timeout_seconds: 120", "timeout_seconds: 0"), POLICY,
                        routes + ": the route of customer_chat: timeout_seconds must be a whole number above zero, not 0"),
                arguments(MODELS, ROUTES.replace("timeout_seconds: 120", "timeout_seconds: 1.5"), POLICY,
                        routes + ": the route of customer_chat: timeout_seconds must be a whole number above zero, not 1.5"),
                arguments(MODELS, ROUTES.replace("silence_seconds: 10", "silence_seconds: 4"), POLICY, routes
                        + ": the route of customer_chat: silence_seconds must be a whole number of at least 5, as a sound model takes"
                        + " a few seconds, not 4"),
                arguments(MODELS, ROUTES.replace("silence_seconds: 10", "silence_seconds: 7.5"), POLICY, routes
                        + ": the route of customer_chat: silence_seconds must be a whole number of at least 5, as a sound model takes"
                        + " a few seconds, not 7.5"),
                arguments(MODELS, ROUTES.replace("silence_seconds: 10", "silence_seconds: 41"), POLICY, routes
                        + ": the route of customer_chat: silence_seconds can be 40 at most, as timeout_seconds must leave each model its"
                        + " turn after the silent ones before it, and the last one three times as long, not 41"),
                arguments(MODELS, ROUTES.replace("customer_chat:", "Customer-Chat:"), POLICY,
                        routes + ": a task is lower-case letters, digits and _, not Customer-Chat"),
                arguments(MODELS, ROUTES + "extra: 1\n", POLICY, routes + " has the unknown field extra"),
                arguments(MODELS.replace("    retention: none", "    retension: none"), ROUTES, POLICY,
                        models + ": the model fake has the unknown field retension"),
                arguments(MODELS.replace("    price: { input: 0, output: 0 }\n", ""), ROUTES, POLICY,
                        models + ": the model fake needs the field price"),
                arguments(MODELS.replace("retention: none", "retention: 30d"), ROUTES, POLICY,
                        models + ": The model fake takes sensitive data, so its contract must keep nothing (blueprint 7.3)"),
                arguments(MODELS.replace("max_data_class: sensitive", "max_data_class: personal").replace("training: no", "training: yes"),
                        ROUTES, POLICY, models + ": The model fake takes personal data, so its provider may not train on it (blueprint 7.3)"),
                arguments(MODELS.replace("adapter: fake", "adapter: vertex"), ROUTES, POLICY,
                        models + ": the model fake needs the adapter vertex, which this engine does not have"),
                arguments(MODELS + MODELS.replace("models:\n", ""), ROUTES, POLICY, models + " has the model fake twice"),
                arguments(MODELS.replace("capabilities: [text]", "capabilities: [text, telepathy]"), ROUTES, POLICY,
                        models + ": the model fake has the unknown capability telepathy"),
                arguments(MODELS.replace("max_data_class: sensitive", "max_data_class: secret"), ROUTES, POLICY,
                        models + ": the model fake: max_data_class must be public, internal, personal or sensitive"),
                arguments(MODELS.replace("retention: none", "retention: forever"), ROUTES, POLICY,
                        models + ": the model fake: retention must be none or a number of days such as 30d, not forever"),
                arguments(MODELS.replace("training: no", "training: maybe"), ROUTES, POLICY,
                        models + ": the model fake: training must be yes or no, not maybe"),
                arguments(MODELS.replace("input: 0", "input: -1"), ROUTES, POLICY,
                        models + ": A price is a cost per million tokens in and out, zero or more, not -1 and 0"),
                arguments(MODELS.replace("input: 0", "input: free"), ROUTES, POLICY,
                        models + ": the model fake: price input must be a number, not free"),
                arguments(MODELS.replace("output: 0 }", "output: 0, above: { input_tokens: 9, input: 1 } }"), ROUTES, POLICY,
                        models + ": the model fake: price above needs the field output"),
                arguments(MODELS.replace("output: 0 }", "output: 0, above: { input_tokens: 0, input: 1, output: 1 } }"), ROUTES, POLICY,
                        models + ": the model fake: price above: input_tokens must be a whole number above zero, not 0"),
                arguments(MODELS.replace("output: 0 }", "output: 0, cache_read: free }"), ROUTES, POLICY,
                        models + ": the model fake: price cache_read must be a number, not free"),
                arguments(MODELS.replace("output: 0 }", "output: 0, cache_read: 0, above: { input_tokens: 9, input: 1, output: 1 } }"),
                        ROUTES, POLICY, models + ": the model fake: price above needs the field cache_read"),
                arguments(MODELS.replace("output: 0 }", "output: 0, above: { input_tokens: 9, input: 1, output: 1, cache_write: 1 } }"),
                        ROUTES, POLICY, models + ": the model fake: price above has the unknown field cache_write"),
                arguments(MODELS.replace("output: 0 }",
                                "output: 0, cache_write: 0, above: { input_tokens: 9, input: 1, output: 1, cache_write: -1 } }"),
                        ROUTES, POLICY, models + ": A price is a cost per million tokens read from a cache and written to it, zero"
                                + " or more, not 1 and -1"),
                arguments(MODELS.replace("output: 0 }", "output: 0, over: 9 }"), ROUTES, POLICY,
                        models + ": the model fake: price has the unknown field over"),
                arguments(MODELS.replace("id: fake", "id: Fake Model"), ROUTES, POLICY, models + ": A model's id is a deployment and a model"
                        + " such as bedrock-jp/sonnet, in lower-case letters, digits and . _ -, not Fake Model"),
                arguments("models: []\n", ROUTES, POLICY, models + ": models must be a list of at least one item"),
                arguments(MODELS, ROUTES.replace("    prompts:\n      fake: { version: customer_chat/fake/v1 }\n", ""), POLICY,
                        routes + ": the route of customer_chat needs the field prompts"),
                arguments(MODELS, ROUTES.replace("fake: { version", "claude: { version"), POLICY,
                        routes + ": the route of customer_chat: prompts names the family claude, which none of its models is"),
                arguments(MODELS, ROUTES.replace("      fake: { version: customer_chat/fake/v1 }\n", "      {}\n").replace("prompts:\n      {}", "prompts: {}"), POLICY,
                        routes + ": the route of customer_chat needs a prompt for the family fake"),
                arguments(MODELS, ROUTES.replace("version: customer_chat/fake/v1", "version: document_translate/fake/v1"), POLICY, routes
                        + ": the route of customer_chat: the prompt of fake: version must be customer_chat/fake/v and a number, not document_translate/fake/v1"),
                arguments(MODELS, ROUTES.replace("version: customer_chat/fake/v1", "version: customer_chat/fake/v9"), POLICY,
                        routes + ": the route of customer_chat: the prompt of fake: the engine has no prompts/customer_chat/fake/v9.txt"),
                arguments(MODELS, ROUTES.replace("{ version: customer_chat/fake/v1 }", "{ version: customer_chat/fake/v1, canary: customer_chat/fake/v2 }"), POLICY,
                        routes + ": the route of customer_chat: the prompt of fake has the unknown field canary"),
                arguments(MODELS, ROUTES.replace("{ version: customer_chat/fake/v1 }", "customer_chat/fake/v1"), POLICY,
                        routes + ": the route of customer_chat: the prompt of fake must be a map of names to values"),
                arguments(MODELS + "models: []\n", ROUTES, POLICY, models + " is not valid YAML: "),
                arguments(OPENAI.replace("reasoning_effort: none", "temperature: 0"), OPENAI_ROUTES, POLICY, models + ": the model"
                        + " openai/test-model: the adapter openai takes the options max_completion_tokens and reasoning_effort, not temperature"),
                arguments(OPENAI.replace("reasoning_effort: none", "reasoning_effort: nnoe"), OPENAI_ROUTES, POLICY, models + ": the model"
                        + " openai/test-model: reasoning_effort is none, minimal, low, medium, high, xhigh or max, not nnoe"),
                arguments(OPENAI.replace("reasoning_effort: none", "reasoning_effort: 3"), OPENAI_ROUTES, POLICY,
                        models + ": the model openai/test-model: reasoning_effort must be text, not 3"),
                arguments(OPENAI.replace("reasoning_effort: none", "reasoning_effort: ~"), OPENAI_ROUTES, POLICY,
                        models + ": the model openai/test-model: reasoning_effort must be text, not null"),
                arguments(OPENAI.replace("max_completion_tokens: 1024", "max_completion_tokens: 0"), OPENAI_ROUTES, POLICY,
                        models + ": the model openai/test-model: max_completion_tokens is at least 1, not 0"),
                arguments(OPENAI.replace("max_completion_tokens: 1024", "max_completion_tokens: 1.5"), OPENAI_ROUTES, POLICY,
                        models + ": the model openai/test-model: max_completion_tokens must be a whole number, not 1.5"),
                arguments(OPENAI.replace("max_completion_tokens: 1024", "max_completion_tokens: many"), OPENAI_ROUTES, POLICY,
                        models + ": the model openai/test-model: max_completion_tokens must be a whole number, not many"),
                arguments(OPENAI.replace("{ reasoning_effort: none, max_completion_tokens: 1024 }", "[none]"), OPENAI_ROUTES, POLICY,
                        models + ": the model openai/test-model: options must be a map of names to values"),
                arguments(MODELS + "    options: { reasoning_effort: none }\n", ROUTES, POLICY,
                        models + ": the model fake: the adapter fake takes no options, not [reasoning_effort]"),
                arguments(OPENAI.replace("id: openai/test-model", "id: test-model"), OPENAI_ROUTES.replace("openai/test-model", "test-model"),
                        POLICY, models + ": the model test-model: the adapter openai calls a model whose id is a deployment and a model,"
                        + " the deployment in lower-case letters, digits and -, since its settings are named after it, not test-model"),
                arguments(OPENAI.replace("id: openai/test-model", "id: open_ai/test-model"),
                        OPENAI_ROUTES.replace("openai/test-model", "open_ai/test-model"), POLICY, models + ": the model open_ai/test-model:"
                        + " the adapter openai calls a model whose id is a deployment and a model, the deployment in lower-case letters,"
                        + " digits and -, since its settings are named after it, not open_ai/test-model"),
                arguments(OPENAI.replace("id: openai/test-model", "id: open.ai/test-model"),
                        OPENAI_ROUTES.replace("openai/test-model", "open.ai/test-model"), POLICY, models + ": the model open.ai/test-model:"
                        + " the adapter openai calls a model whose id is a deployment and a model, the deployment in lower-case letters,"
                        + " digits and -, since its settings are named after it, not open.ai/test-model"),
                arguments(ANTHROPIC.replace("thinking: disabled", "temperature: 0"), ANTHROPIC_ROUTES, POLICY, models + ": the model"
                        + " anthropic/claude-test: the adapter anthropic takes the options max_tokens and thinking, not temperature"),
                arguments(ANTHROPIC.replace("max_tokens: 1024, ", ""), ANTHROPIC_ROUTES, POLICY, models + ": the model"
                        + " anthropic/claude-test: the adapter anthropic needs the option max_tokens, the longest answer, which every"
                        + " request to the API gives"),
                arguments(ANTHROPIC.replace("    options: { max_tokens: 1024, thinking: disabled }\n", ""), ANTHROPIC_ROUTES, POLICY,
                        models + ": the model anthropic/claude-test: the adapter anthropic needs the option max_tokens, the longest"
                        + " answer, which every request to the API gives"),
                arguments(ANTHROPIC.replace("max_tokens: 1024", "max_tokens: 0"), ANTHROPIC_ROUTES, POLICY,
                        models + ": the model anthropic/claude-test: max_tokens is at least 1, and every request gives it, not 0"),
                arguments(ANTHROPIC.replace("max_tokens: 1024", "max_tokens: 1.5"), ANTHROPIC_ROUTES, POLICY,
                        models + ": the model anthropic/claude-test: max_tokens must be a whole number, not 1.5"),
                arguments(ANTHROPIC.replace("max_tokens: 1024", "max_tokens: many"), ANTHROPIC_ROUTES, POLICY,
                        models + ": the model anthropic/claude-test: max_tokens must be a whole number, not many"),
                arguments(ANTHROPIC.replace("thinking: disabled", "thinking: enabled"), ANTHROPIC_ROUTES, POLICY, models + ": the model"
                        + " anthropic/claude-test: thinking is adaptive, disabled or between_tools, not enabled"),
                arguments(ANTHROPIC.replace("thinking: disabled", "thinking: 3"), ANTHROPIC_ROUTES, POLICY,
                        models + ": the model anthropic/claude-test: thinking must be text, not 3"),
                arguments(ANTHROPIC.replace("thinking: disabled", "thinking: ~"), ANTHROPIC_ROUTES, POLICY,
                        models + ": the model anthropic/claude-test: thinking must be text, not null"),
                arguments(ANTHROPIC.replace("{ max_tokens: 1024, thinking: disabled }", "[1024]"), ANTHROPIC_ROUTES, POLICY,
                        models + ": the model anthropic/claude-test: options must be a map of names to values"),
                arguments(ANTHROPIC.replace("id: anthropic/claude-test", "id: claude-test"),
                        ANTHROPIC_ROUTES.replace("anthropic/claude-test", "claude-test"), POLICY, models + ": the model claude-test:"
                        + " the adapter anthropic calls a model whose id is a deployment and a model, the deployment in lower-case"
                        + " letters, digits and -, since its settings are named after it, not claude-test"),
                arguments(ANTHROPIC.replace("id: anthropic/claude-test", "id: anthropic_jp/claude-test"),
                        ANTHROPIC_ROUTES.replace("anthropic/claude-test", "anthropic_jp/claude-test"), POLICY, models + ": the model"
                        + " anthropic_jp/claude-test: the adapter anthropic calls a model whose id is a deployment and a model, the"
                        + " deployment in lower-case letters, digits and -, since its settings are named after it, not"
                        + " anthropic_jp/claude-test"),
                arguments(MODELS, ROUTES.replace("[fake]\n", "[fake]\n    choices: [ghost]\n"), POLICY, routes + ": the route of"
                        + " customer_chat lets an application choose the model ghost, which models.yaml does not have"),
                arguments(MODELS, ROUTES.replace("[fake]\n", "[fake]\n    choices: [fake]\n"), POLICY, routes + ": the route of"
                        + " customer_chat lets an application choose the model fake, whose paid_by leaves the tenant out, so an"
                        + " application's own key may not call it"),
                arguments(MODELS + "    paid_by: [platform, tenant]\n", ROUTES.replace("[fake]\n", "[fake]\n    choices: [fake, fake]\n"),
                        POLICY, routes + ": the route of customer_chat lets an application choose the model fake twice"),
                arguments(MODELS, ROUTES.replace("[fake]\n", "[fake]\n    choices: []\n"), POLICY,
                        routes + ": the route of customer_chat: choices must be a list of at least one item"),
                arguments(MODELS, ROUTES.replace("[fake]\n", "[fake]\n    choices: fake\n"), POLICY,
                        routes + ": the route of customer_chat: choices must be a list of at least one item"),
                arguments(MODELS + ANTHROPIC.replace("models:\n", "") + "    paid_by: [tenant]\n",
                        ROUTES.replace("[fake]\n", "[fake]\n    choices: [anthropic/claude-test]\n"), POLICY,
                        routes + ": the route of customer_chat needs a prompt for the family claude"),
                arguments(MODELS + "    paid_by: [platform, bank]\n", ROUTES, POLICY,
                        models + ": the model fake: paid_by lists platform, tenant or both, not bank"),
                arguments(MODELS + "    paid_by: [tenant, tenant]\n", ROUTES, POLICY, models + ": the model fake: paid_by lists tenant twice"),
                arguments(MODELS + "    paid_by: []\n", ROUTES, POLICY,
                        models + ": the model fake: paid_by must be a list of at least one item"),
                arguments(MODELS + "    paid_by: tenant\n", ROUTES, POLICY,
                        models + ": the model fake: paid_by must be a list of at least one item"),
                arguments(MODELS + "    paid_by: [7]\n", ROUTES, POLICY, models + ": the model fake: each payer of paid_by must be text, not 7"),
                arguments(MODELS + "    paid_by: [tenant]\n", ROUTES, POLICY, routes + ": the route of customer_chat names the model fake,"
                        + " whose paid_by leaves the platform out, so the platform's own key may not call it"),
                arguments(ANTHROPIC + "    paid_by: [tenant]\n" + ANTHROPIC.replace("models:\n", "")
                        .replace("anthropic/claude-test", "anthropic-eu/claude-test") + "    paid_by: [platform, tenant]\n",
                        ANTHROPIC_ROUTES, POLICY, models + ": the models of the adapter anthropic that a tenant may pay for are in"
                                + " the deployments anthropic and anthropic-eu, though a tenant's key for them is checked at one"
                                + " deployment's address, so they must all be in one"));
    }

    @ParameterizedTest
    @MethodSource("mistakes")
    void aPackWithAMistakeIsRefusedByFileAndName(String models, String routes, String policy, String reason) {
        assertThatThrownBy(() -> RegionPacks.parse("test", models, routes, policy))
                .isInstanceOf(IllegalArgumentException.class)
                .message().startsWith(reason);
    }

    /** DEPLOY_REGION names a directory of the jar's regions and nothing else. */
    @Test
    void aNameThatIsNoRegionOrHasNoPackIsRefused() {
        for (String region : Arrays.asList("cn", "../jp", "jp\r", null)) {
            assertThatThrownBy(() -> RegionPacks.read(region)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("DEPLOY_REGION must name a region that the engine has a pack for, such as jp, with no space or line end around it");
        }
    }
}
