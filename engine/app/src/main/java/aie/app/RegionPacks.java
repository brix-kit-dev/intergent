package aie.app;

import static java.nio.charset.StandardCharsets.UTF_8;

import aie.core.gateway.api.Embeddings;
import aie.core.gateway.api.ModelSpec;
import aie.core.gateway.internal.Prompt;
import aie.core.gateway.internal.Route;
import aie.core.tenancy.api.ModelChoices;
import aie.core.trust.api.CheckMode;
import aie.core.trust.api.DataClass;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

/**
 * Reads a region pack from the engine's jar (blueprint 12.2): {@code regions/<region>/models.yaml},
 * {@code routes.yaml} and {@code policy.yaml}, which the build copies from the repository's {@code regions/} directory. A
 * pack loads only when it passes every check (R-4), so a mistake stops the api role before it opens a port rather than
 * failing requests later, and CI checks every pack of the repository the same way:
 * <ul>
 *   <li>every field a model, a route or the policy needs is there, and no other: a misspelt field would otherwise be
 *       dropped;
 *   <li>every model's contract allows the highest data class it takes (blueprint 7.3), and the engine has its adapter,
 *       which takes the model's ID and its options, if it sets any (M3-11-2);
 *   <li>every route names models of the pack, a time limit and its checks (A-15), and may name models that an application
 *       with its own key may choose, which a tenant may pay for (ADR-0002);
 *   <li>every route names one prompt version for each family of its models, and the jar has its text (M3-2);
 *   <li>the task of making vectors names one model that makes them, its time limit and its checks, which are those of the
 *       input (point 148); no other route names such a model;
 *   <li>the policy offers only tasks the engine has, and the routes are those of the tasks it offers, no more and no
 *       fewer (M3-4-4); ai_disclosure is required or not_required; time_zone is a time zone, such as Asia/Tokyo (M3-6-2).
 * </ul>
 * Each refusal names the file, and the model or the task, so that the operator knows what to fix.
 */
final class RegionPacks {

    /**
     * The setting that names the pack, such as jp: DEPLOY_REGION, the name Brix uses too. There is no default, so a
     * deployment that leaves it out stops rather than sending its data to another region's models.
     */
    static final String SETTING = "deploy.region";
    static final String MODELS = "models.yaml";
    static final String ROUTES = "routes.yaml";
    static final String POLICY = "policy.yaml";

    /** A region's name, so that it names a directory of the pack and nothing else, such as ../ would. */
    private static final Pattern REGION = Pattern.compile("[a-z][a-z0-9-]{0,31}");
    /** A task's name, as the modules write it, such as customer_chat. */
    private static final Pattern TASK = Pattern.compile("[a-z][a-z0-9_]*");
    /** How long a provider keeps what it is sent: none, or a number of days such as 30d. */
    private static final Pattern RETENTION = Pattern.compile("none|([1-9][0-9]{0,3})d");
    private static final List<String> MODEL_FIELDS = List.of(
            "id", "adapter", "family", "processing_region", "retention", "training", "max_data_class", "capabilities", "price");
    /** A field a model may leave out: its options, which only some adapters take (M3-11-2). */
    private static final String OPTIONS = "options";
    /**
     * A field a model may leave out: whose keys may call it (ADR-0002), platform, tenant or both. Without it only the
     * platform's key does, as before tenants could bring their own.
     */
    private static final String PAID_BY = "paid_by";
    private static final List<String> ALL_MODEL_FIELDS = Stream.concat(MODEL_FIELDS.stream(), Stream.of(OPTIONS, PAID_BY)).toList();
    private static final List<String> PRICE_FIELDS = List.of("input", "output");
    /**
     * Fields a price may leave out, as then they cost what any input does: input that the provider had in its cache, and
     * input that it put there (point 137).
     */
    private static final String CACHE_READ = "cache_read";
    private static final String CACHE_WRITE = "cache_write";
    /** A field a price may leave out: what a call costs instead whose input is longer than so many tokens (point 121). */
    private static final String ABOVE = "above";
    private static final List<String> ALL_PRICE_FIELDS = Stream.concat(PRICE_FIELDS.stream(),
            Stream.of(CACHE_READ, CACHE_WRITE, ABOVE)).toList();
    /** The shortest silence a route may allow, in seconds: V-4's models took up to 1.7 to their first piece (point 84). */
    private static final int LEAST_SILENCE = 5;
    private static final List<String> ROUTE_FIELDS = List.of("models", "timeout_seconds", "silence_seconds", "checks",
            "prompts");
    /** A field a route may leave out: the models that an application with its own key may choose (ADR-0002, point 53-7-1). */
    private static final String CHOICES = "choices";
    private static final List<String> ALL_ROUTE_FIELDS = Stream.concat(ROUTE_FIELDS.stream(), Stream.of(CHOICES)).toList();
    /** Those of the task of making vectors (point 148): its model writes nothing, so it has no prompt and is never silent. */
    private static final List<String> VECTOR_FIELDS = List.of("models", "timeout_seconds", "checks");
    /** A prompt's fields. Only the version so far; a canary goes next to it when one comes (blueprint 8.7). */
    private static final List<String> PROMPT_FIELDS = List.of("version");
    private static final List<String> POLICY_FIELDS = List.of("tasks", "ai_disclosure", "time_zone");

    private RegionPacks() {
    }

    /**
     * The pack DEPLOY_REGION names.
     *
     * @throws IllegalArgumentException for a name that is no region or a region the engine has no pack for, neither of which
     *     it repeats (point 116), or for a pack that does not pass its checks
     */
    static RegionPack read(String region) {
        String pack = "regions/" + region + "/";
        if (region == null || !REGION.matcher(region).matches()
                || RegionPacks.class.getClassLoader().getResource(pack + MODELS) == null) {
            throw new IllegalArgumentException("DEPLOY_REGION must name a region that the engine has a pack for, such as jp,"
                    + " with no space or line end around it");
        }
        return parse(region, resource(pack + MODELS), resource(pack + ROUTES), resource(pack + POLICY));
    }

    /** A file of the engine's jar. */
    private static String resource(String path) {
        try (InputStream in = RegionPacks.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalArgumentException("the engine has no " + path);
            }
            return new String(in.readAllBytes(), UTF_8);
        } catch (IOException e) {
            throw new IllegalArgumentException("the engine cannot read " + path + ": " + e.getMessage(), e);
        }
    }

    /**
     * Parses the three files of a pack and checks them. The routes are those of the tasks the policy offers: a route of a
     * task it does not offer would never be asked for, and a task it offers without a route could not be answered. A pack
     * may offer nothing; its requests are then all refused by the gate.
     *
     * @throws IllegalArgumentException naming the file and what is wrong
     */
    static RegionPack parse(String region, String modelsYaml, String routesYaml, String policyYaml) {
        Map<String, Map<String, Object>> options = new HashMap<>();
        Map<String, ModelSpec> models = models(region, top(region, MODELS, modelsYaml, "models"), options);
        Map<String, Object> tasks = new LinkedHashMap<>(map(top(region, ROUTES, routesYaml, "routes"), file(region, ROUTES) + ": routes"));
        Optional<RegionPack.Vectors> vectors = tasks.containsKey(Embeddings.TASK)
                ? Optional.of(vectors(region, tasks.remove(Embeddings.TASK), models)) : Optional.empty();
        Map<String, Route> routes = routes(region, tasks, models);
        RegionPack.Policy policy = policy(region, top(region, POLICY, policyYaml, "policy"));
        Set<String> routed = new LinkedHashSet<>(routes.keySet());
        vectors.ifPresent(any -> routed.add(Embeddings.TASK));
        for (String task : routed) {
            if (!policy.tasks().contains(task)) {
                throw new IllegalArgumentException(
                        file(region, ROUTES) + " has a route for " + task + ", which " + POLICY + " does not offer");
            }
        }
        for (String task : policy.tasks()) {
            if (!routed.contains(task)) {
                throw new IllegalArgumentException(file(region, ROUTES) + " has no route for " + task + ", which " + POLICY + " offers");
            }
        }
        return new RegionPack(region, models, options, routes, vectors, policy);
    }

    /**
     * The region's policy (M3-4-4): the tasks it offers, each one the engine has, and whether an answer must say that an AI
     * wrote it. An empty list of tasks offers nothing.
     */
    private static RegionPack.Policy policy(String region, Object node) {
        String where = file(region, POLICY);
        Map<String, Object> policy = map(node, where + ": policy");
        fields(policy, POLICY_FIELDS, POLICY_FIELDS, where + ": policy");
        if (!(policy.get("tasks") instanceof List<?> listed)) {
            throw new IllegalArgumentException(where + ": tasks must be a list of the tasks the region offers, not " + policy.get("tasks"));
        }
        Set<String> tasks = new LinkedHashSet<>();
        for (Object item : listed) {
            String task = text(item, where + ": each task");
            if (!TASK.matcher(task).matches()) {
                throw new IllegalArgumentException(where + ": a task is lower-case letters, digits and _, not " + task);
            }
            if (!Models.TASKS.contains(task)) {
                throw new IllegalArgumentException(where + " offers " + task + ", which the engine does not have");
            }
            if (!tasks.add(task)) {
                throw new IllegalArgumentException(where + " offers " + task + " twice");
            }
        }
        Object disclosure = policy.get("ai_disclosure");
        RegionPack.AiDisclosure aiDisclosure = Arrays.stream(RegionPack.AiDisclosure.values())
                .filter(value -> value.wireName().equals(disclosure)).findFirst().orElseThrow(() -> new IllegalArgumentException(
                        where + ": ai_disclosure must be required or not_required, not " + disclosure));
        return new RegionPack.Policy(tasks, aiDisclosure, timeZone(policy.get("time_zone"), where));
    }

    /** A time zone by its name in the tz database, such as Asia/Tokyo, or by its offset, such as UTC or +09:00. */
    private static ZoneId timeZone(Object node, String where) {
        String name = text(node, where + ": time_zone");
        try {
            return ZoneId.of(name);
        } catch (DateTimeException notAZone) {
            throw new IllegalArgumentException(where + ": time_zone must be a time zone, such as Asia/Tokyo, not " + name);
        }
    }

    /** The one top-level field of a file. Duplicate keys are refused, since YAML would keep the last one silently. */
    private static Object top(String region, String name, String yaml, String field) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Object document;
        try {
            document = new Yaml(new SafeConstructor(options)).load(yaml);
        } catch (YAMLException e) {
            throw new IllegalArgumentException(file(region, name) + " is not valid YAML: " + e.getMessage(), e);
        }
        Map<String, Object> top = map(document, file(region, name));
        fields(top, List.of(field), List.of(field), file(region, name));
        return top.get(field);
    }

    /** The registry, and each model's options for its adapter into the given map, for the models that set any. */
    private static Map<String, ModelSpec> models(String region, Object node, Map<String, Map<String, Object>> options) {
        String where = file(region, MODELS);
        List<Object> list = list(node, where + ": models");
        Map<String, ModelSpec> models = new LinkedHashMap<>();
        for (Object item : list) {
            Map<String, Object> model = map(item, where + ": each model");
            String id = text(model.get("id"), where + ": a model's id");
            String what = where + ": the model " + id;
            fields(model, ALL_MODEL_FIELDS, MODEL_FIELDS, what);
            String adapter = text(model.get("adapter"), what + ": adapter");
            Set<ModelSpec.Capability> capabilities = capabilities(model.get("capabilities"), what);
            boolean makesVectors = capabilities.contains(ModelSpec.Capability.EMBEDDING);
            if (makesVectors && capabilities.size() > 1) {
                throw new IllegalArgumentException(what + ": a model that makes vectors does nothing else, so embedding is its only"
                        + " capability");
            }
            if (!(makesVectors ? Models.VECTOR_ADAPTERS : Models.ADAPTERS).containsKey(adapter)) {
                throw new IllegalArgumentException(what + " needs the adapter " + adapter + (makesVectors ? " for vectors" : "")
                        + ", which this engine does not have");
            }
            ModelSpec spec;
            try {
                spec = new ModelSpec(id, adapter, text(model.get("family"), what + ": family"),
                        text(model.get("processing_region"), what + ": processing_region"),
                        retentionDays(model.get("retention"), what), bool(model.get("training"), what + ": training"),
                        DataClass.fromWireName(text(model.get("max_data_class"), what + ": max_data_class")).orElseThrow(
                                () -> new IllegalArgumentException(what + ": max_data_class must be public, internal, personal or sensitive")),
                        capabilities, price(model.get("price"), what), paidBy(model, what));
            } catch (IllegalArgumentException e) {
                throw e.getMessage().startsWith(where) ? e : new IllegalArgumentException(where + ": " + e.getMessage(), e);
            }
            if (makesVectors && spec.maxDataClass() == DataClass.SENSITIVE) {
                throw new IllegalArgumentException(what + ": a model that makes vectors takes personal data at the most, as the"
                        + " audit keeps no HMAC of the texts it is shown, not sensitive");
            }
            Map<String, Object> set = model.containsKey(OPTIONS) ? map(model.get(OPTIONS), what + ": " + OPTIONS) : Map.of();
            try {
                if (makesVectors) {
                    Models.VECTOR_ADAPTERS.get(adapter).check(id, set);
                } else {
                    Models.ADAPTERS.get(adapter).check(id, set);
                }
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(what + ": " + e.getMessage(), e);
            }
            if (models.putIfAbsent(id, spec) != null) {
                throw new IllegalArgumentException(where + " has the model " + id + " twice");
            }
            if (!set.isEmpty()) {
                options.put(id, set);
            }
        }
        // A tenant's key for a provider is checked at the address of the deployment whose models take it (point 53-4-2-1),
        // so they are all of one deployment.
        Map<String, Set<String>> deployments = new TreeMap<>();
        models.values().stream().filter(spec -> spec.paidBy().contains(ModelSpec.Payer.TENANT)).forEach(spec -> deployments
                .computeIfAbsent(spec.adapter(), adapter -> new TreeSet<>()).add(RegionPack.deployment(spec.id())));
        deployments.forEach((adapter, named) -> {
            if (named.size() > 1) {
                throw new IllegalArgumentException(where + ": the models of the adapter " + adapter + " that a tenant may pay"
                        + " for are in the deployments " + String.join(" and ", named) + ", though a tenant's key for them is"
                        + " checked at one deployment's address, so they must all be in one");
            }
        });
        return models;
    }

    /** What the pack says of the task of making vectors (point 148). */
    private static RegionPack.Vectors vectors(String region, Object node, Map<String, ModelSpec> models) {
        String what = file(region, ROUTES) + ": the route of " + Embeddings.TASK;
        Map<String, Object> route = map(node, what);
        fields(route, VECTOR_FIELDS, VECTOR_FIELDS, what);
        List<Object> names = list(route.get("models"), what + ": models");
        if (names.size() != 1) {
            throw new IllegalArgumentException(what + " names one model, as the vectors of another cannot stand in for its own, not "
                    + names);
        }
        String name = text(names.getFirst(), what + ": the model");
        ModelSpec model = models.get(name);
        if (model == null) {
            throw new IllegalArgumentException(what + " names the model " + name + ", which " + MODELS + " does not have");
        }
        if (!model.capabilities().contains(ModelSpec.Capability.EMBEDDING)) {
            throw new IllegalArgumentException(what + " names the model " + name + ", which makes no vectors");
        }
        if (!model.paidBy().equals(Set.of(ModelSpec.Payer.PLATFORM))) {
            throw new IllegalArgumentException(what + " names the model " + name + ", whose " + PAID_BY + " must be the platform alone,"
                    + " as the platform pays for all vectors (ADR-0006)");
        }
        if (!CheckMode.INPUT.wireName().equals(route.get("checks"))) {
            throw new IllegalArgumentException(what + ": checks must be input, as its model writes nothing, not " + route.get("checks"));
        }
        return new RegionPack.Vectors(name, timeout(route.get("timeout_seconds"), what));
    }

    private static Duration timeout(Object seconds, String what) {
        if (!(seconds instanceof Integer number) || number <= 0) {
            throw new IllegalArgumentException(what + ": timeout_seconds must be a whole number above zero, not " + seconds);
        }
        return Duration.ofSeconds(number);
    }

    private static Map<String, Route> routes(String region, Map<String, Object> tasks, Map<String, ModelSpec> models) {
        String where = file(region, ROUTES);
        Map<String, Route> routes = new LinkedHashMap<>();
        tasks.forEach((task, value) -> {
            if (!TASK.matcher(task).matches()) {
                throw new IllegalArgumentException(where + ": a task is lower-case letters, digits and _, not " + task);
            }
            String what = where + ": the route of " + task;
            Map<String, Object> route = map(value, what);
            fields(route, ALL_ROUTE_FIELDS, ROUTE_FIELDS, what);
            List<String> names = new ArrayList<>();
            for (Object model : list(route.get("models"), what + ": models")) {
                String name = text(model, what + ": each model");
                if (!models.containsKey(name)) {
                    throw new IllegalArgumentException(what + " names the model " + name + ", which " + MODELS + " does not have");
                }
                if (models.get(name).capabilities().contains(ModelSpec.Capability.EMBEDDING)) {
                    throw new IllegalArgumentException(what + " names the model " + name + ", which makes vectors and answers nothing");
                }
                if (!models.get(name).paidBy().contains(ModelSpec.Payer.PLATFORM)) {
                    throw new IllegalArgumentException(what + " names the model " + name + ", whose " + PAID_BY
                            + " leaves the platform out, so the platform's own key may not call it");
                }
                if (names.contains(name)) {
                    throw new IllegalArgumentException(what + " names the model " + name + " twice, though the models after the"
                            + " first are its fallbacks, each tried once");
                }
                names.add(name);
            }
            List<String> choices = route.containsKey(CHOICES) ? choices(what, route.get(CHOICES), models) : List.of();
            Duration timeout = timeout(route.get("timeout_seconds"), what);
            Object silence = route.get("silence_seconds");
            if (!(silence instanceof Integer most) || most < LEAST_SILENCE) {
                throw new IllegalArgumentException(what + ": silence_seconds must be a whole number of at least " + LEAST_SILENCE
                        + ", as a sound model takes a few seconds, not " + silence);
            }
            // An answer goes along the route's models, or along those that an application chose (point 53-7-2): up to
            // ModelChoices.MOST, and no more than the route offers. The longer of the two takes the time.
            int mayChoose = Math.min(choices.size(), ModelChoices.MOST);
            int chain = Math.max(names.size(), mayChoose);
            int longest = Math.toIntExact(timeout.toSeconds()) / (chain - 1 + Route.LAST_ONE_WAITS);
            if (most > longest) {
                throw new IllegalArgumentException(what + ": silence_seconds can be " + longest + " at most, as timeout_seconds must"
                        + " leave each model its turn after the silent ones before it" + (choices.isEmpty() ? ""
                        : ", of the route's or of up to " + mayChoose + " that an application chose")
                        + ", and the last one three times as long, not " + most);
            }
            CheckMode checks = CheckMode.fromWireName(text(route.get("checks"), what + ": checks")).orElseThrow(
                    () -> new IllegalArgumentException(what + ": checks must be sentence, full or input, not " + route.get("checks")));
            Set<String> all = new LinkedHashSet<>(names);
            all.addAll(choices);
            routes.put(task, new Route(names, choices, timeout, Duration.ofSeconds(most), checks,
                    prompts(task, what, route.get("prompts"), all, models)));
        });
        return routes;
    }

    /**
     * The models that an application may choose to be answered by with its own key (ADR-0002, point 53-7-1): models of the
     * pack that a tenant may pay for, each once. The platform's route may use them as well, or not.
     */
    private static List<String> choices(String what, Object node, Map<String, ModelSpec> models) {
        List<String> choices = new ArrayList<>();
        for (Object item : list(node, what + ": " + CHOICES)) {
            String name = text(item, what + ": each model of " + CHOICES);
            String chooses = what + " lets an application choose the model " + name;
            if (!models.containsKey(name)) {
                throw new IllegalArgumentException(chooses + ", which " + MODELS + " does not have");
            }
            if (models.get(name).capabilities().contains(ModelSpec.Capability.EMBEDDING)) {
                throw new IllegalArgumentException(chooses + ", which makes vectors and answers nothing");
            }
            if (!models.get(name).paidBy().contains(ModelSpec.Payer.TENANT)) {
                throw new IllegalArgumentException(chooses + ", whose " + PAID_BY + " leaves the tenant out, so an application's"
                        + " own key may not call it");
            }
            if (choices.contains(name)) {
                throw new IllegalArgumentException(chooses + " twice");
            }
            choices.add(name);
        }
        return choices;
    }

    /**
     * Each model's prompt, those of the models to choose from too. The route names one version for each family of its
     * models, as {@code family: {version: task/family/vN}}, and no other family; the version is for the route's own task
     * and that family, and its text is in the jar, from the repository's prompts/ (blueprint 8.7).
     */
    private static Map<String, Prompt> prompts(String task, String what, Object node, Set<String> names,
            Map<String, ModelSpec> models) {
        Map<String, Object> named = map(node, what + ": prompts");
        Set<String> families = new TreeSet<>();
        names.forEach(name -> families.add(models.get(name).family()));
        for (String family : named.keySet()) {
            if (!families.contains(family)) {
                throw new IllegalArgumentException(what + ": prompts names the family " + family + ", which none of its models is");
            }
        }
        Map<String, Prompt> byFamily = new HashMap<>();
        for (String family : families) {
            String where = what + ": the prompt of " + family;
            if (!named.containsKey(family)) {
                throw new IllegalArgumentException(what + " needs a prompt for the family " + family);
            }
            Map<String, Object> prompt = map(named.get(family), where);
            fields(prompt, PROMPT_FIELDS, PROMPT_FIELDS, where);
            String version = text(prompt.get("version"), where + ": version");
            if (!version.matches(Pattern.quote(task + "/" + family + "/") + "v[1-9][0-9]{0,3}")) {
                throw new IllegalArgumentException(where + ": version must be " + task + "/" + family + "/v and a number, not " + version);
            }
            try {
                byFamily.put(family, new Prompt(version, resource("prompts/" + version + ".txt")));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(where + ": " + e.getMessage(), e);
            }
        }
        Map<String, Prompt> byModel = new LinkedHashMap<>();
        names.forEach(name -> byModel.put(name, byFamily.get(models.get(name).family())));
        return byModel;
    }

    private static int retentionDays(Object value, String what) {
        Matcher retention = RETENTION.matcher(text(value, what + ": retention"));
        if (!retention.matches()) {
            throw new IllegalArgumentException(what + ": retention must be none or a number of days such as 30d, not " + value);
        }
        return retention.group(1) == null ? 0 : Integer.parseInt(retention.group(1));
    }

    /** Whose keys may call the model: the pack's paid_by, each payer once, or the platform alone without one. */
    private static Set<ModelSpec.Payer> paidBy(Map<String, Object> model, String what) {
        if (!model.containsKey(PAID_BY)) {
            return Set.of(ModelSpec.Payer.PLATFORM);
        }
        Set<ModelSpec.Payer> payers = EnumSet.noneOf(ModelSpec.Payer.class);
        for (Object item : list(model.get(PAID_BY), what + ": " + PAID_BY)) {
            String name = text(item, what + ": each payer of " + PAID_BY);
            ModelSpec.Payer payer = ModelSpec.Payer.fromWireName(name).orElseThrow(() -> new IllegalArgumentException(
                    what + ": " + PAID_BY + " lists platform, tenant or both, not " + name));
            if (!payers.add(payer)) {
                throw new IllegalArgumentException(what + ": " + PAID_BY + " lists " + name + " twice");
            }
        }
        return payers;
    }

    private static Set<ModelSpec.Capability> capabilities(Object value, String what) {
        Set<ModelSpec.Capability> capabilities = EnumSet.noneOf(ModelSpec.Capability.class);
        for (Object item : list(value, what + ": capabilities")) {
            String name = text(item, what + ": each capability");
            capabilities.add(ModelSpec.Capability.fromWireName(name).orElseThrow(() -> new IllegalArgumentException(
                    what + " has the unknown capability " + name)));
        }
        return capabilities;
    }

    private static ModelSpec.Price price(Object value, String what) {
        Map<String, Object> price = map(value, what + ": price");
        fields(price, ALL_PRICE_FIELDS, PRICE_FIELDS, what + ": price");
        return price(price, what + ": price", price.containsKey(ABOVE) ? above(price, what) : null);
    }

    /** What a long input costs, which names each price that the usual one names, so that none is left out unseen. */
    private static ModelSpec.Price.Above above(Map<String, Object> price, String what) {
        String where = what + ": price above";
        Map<String, Object> above = map(price.get(ABOVE), where);
        List<String> needed = Stream.concat(Stream.of("input_tokens"), price.keySet().stream().filter(key -> !key.equals(ABOVE)))
                .toList();
        fields(above, needed, needed, where);
        if (!(above.get("input_tokens") instanceof Integer inputTokens) || inputTokens < 1) {
            throw new IllegalArgumentException(where + ": input_tokens must be a whole number above zero, not " + above.get("input_tokens"));
        }
        return new ModelSpec.Price.Above(inputTokens, price(above, where, null));
    }

    private static ModelSpec.Price price(Map<String, Object> price, String what, ModelSpec.Price.Above above) {
        BigDecimal input = number(price.get("input"), what + " input");
        return new ModelSpec.Price(input, number(price.get("output"), what + " output"),
                price.containsKey(CACHE_READ) ? number(price.get(CACHE_READ), what + " " + CACHE_READ) : input,
                price.containsKey(CACHE_WRITE) ? number(price.get(CACHE_WRITE), what + " " + CACHE_WRITE) : input, above);
    }

    /** Refuses a field that is not allowed, and one that is required but missing. */
    private static void fields(Map<String, Object> node, List<String> allowed, List<String> required, String what) {
        for (String key : node.keySet()) {
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException(what + " has the unknown field " + key);
            }
        }
        for (String key : required) {
            if (!node.containsKey(key)) {
                throw new IllegalArgumentException(what + " needs the field " + key);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object node, String what) {
        if (!(node instanceof Map<?, ?> map) || map.keySet().stream().anyMatch(key -> !(key instanceof String))) {
            throw new IllegalArgumentException(what + " must be a map of names to values");
        }
        return (Map<String, Object>) map;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object node, String what) {
        if (!(node instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalArgumentException(what + " must be a list of at least one item");
        }
        return (List<Object>) list;
    }

    private static String text(Object node, String what) {
        if (!(node instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException(what + " must be text, not " + node);
        }
        return text;
    }

    private static boolean bool(Object node, String what) {
        if (!(node instanceof Boolean value)) {
            throw new IllegalArgumentException(what + " must be yes or no, not " + node);
        }
        return value;
    }

    private static BigDecimal number(Object node, String what) {
        if (!(node instanceof Integer || node instanceof Long || node instanceof Double)) {
            throw new IllegalArgumentException(what + " must be a number, not " + node);
        }
        return new BigDecimal(node.toString());
    }

    private static String file(String region, String name) {
        return "regions/" + region + "/" + name;
    }
}
