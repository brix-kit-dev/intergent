package aie.app;

import aie.adapters.modelanthropic.AnthropicModel;
import aie.adapters.modelfake.FakeEmbeddings;
import aie.adapters.modelfake.FakeModel;
import aie.adapters.modelopenai.OpenAiEmbeddings;
import aie.adapters.modelopenai.OpenAiModel;
import aie.adapters.moderationrules.RuleModeration;
import aie.adapters.redactionrules.RuleRedaction;
import aie.adapters.secretsenv.EnvironmentSecrets;
import aie.core.gateway.api.Embeddings;
import aie.core.gateway.api.Gateway;
import aie.core.gateway.api.ModelSpec;
import aie.core.gateway.internal.RoutedEmbeddings;
import aie.core.gateway.internal.RoutingGateway;
import aie.core.metering.api.Budgets;
import aie.core.metering.api.Metering;
import aie.core.trust.api.Audit;
import aie.core.trust.api.Checks;
import aie.core.trust.internal.TrustChecks;
import aie.modules.conversation.api.Answers;
import aie.ports.EmbeddingPort;
import aie.ports.ModelPort;
import aie.ports.SecretPort;
import aie.ports.TelemetryPort;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The adapters this engine has, the tasks it asks the gateway for, and the gateway built from a region pack (blueprint
 * 8.3 and 8.4) with the trust layer's checks (blueprint 9.1). Which models a region uses and how each task is routed is
 * the region pack's, not this class's (M3-1). Where a model's service is and the key it takes are the role's settings, by
 * the model's deployment, so that the packs in the repository hold neither (M3-11-2). A deployment whose models a tenant
 * may pay for needs its address, where the keys that applications bring are checked, and the platform's key only when a
 * route calls one of its models (point 53-4 decision 4).
 */
final class Models {

    /** The adapters by the name a region pack's models give. */
    static final Map<String, Adapter> ADAPTERS = Map.of("fake", new Fake(), "openai", new OpenAi(), "anthropic",
            new Anthropic());
    /** Those of the models that make vectors, by the same names (point 148). */
    static final Map<String, VectorAdapter> VECTOR_ADAPTERS = Map.of("fake", new FakeVectors(), "openai", new OpenAiVectors());
    /** The tasks the engine asks the gateway for, so a region pack must route each of them. */
    static final Set<String> TASKS = Set.of(Answers.TASK, Embeddings.TASK);

    private Models() {
    }

    /**
     * An adapter this engine has (blueprint 8.5): what a model of a pack that it calls may set besides its contract, and
     * how the adapter of one such model is made.
     */
    interface Adapter {

        /**
         * Checks a model of a pack that this adapter is to call, while the pack is read (R-4).
         *
         * @param id the model's ID
         * @param options what the model's entry sets under options; empty when it sets none
         * @throws IllegalArgumentException for an ID or an option this adapter cannot call the model with, naming it
         */
        void check(String id, Map<String, Object> options);

        /**
         * A new adapter for a model that passed {@link #check}, ready to call it.
         *
         * @param settings the role's setting of a name, or empty when it is missing or blank
         * @param secrets where the model's key comes from
         * @throws IllegalArgumentException for a setting the model needs that is missing or wrong, naming its variable and
         *     never its value
         */
        ModelPort make(String id, Map<String, Object> options, Function<String, Optional<String>> settings,
                SecretPort secrets);

        /**
         * A new adapter without the platform's key for a model that passed {@link #check}, which no route calls (point
         * 53-4-2-1): it checks the keys that applications bring, and calls the model with no key but one that the call
         * goes with (points 53-5-1 and 53-5-2). It needs the model's address and no key.
         *
         * @param options what the model's entry sets under options, which a call with a key of its own sends; empty when
         *     it sets none
         * @param settings the role's setting of a name, or empty when it is missing or blank
         * @throws IllegalArgumentException for an address that is missing or wrong, naming its variable and never its value
         */
        ModelPort.KeyChecker checking(String id, Map<String, Object> options, Function<String, Optional<String>> settings);
    }

    /** An adapter this engine has for models that make vectors (point 148), as {@link Adapter} is for those that answer. */
    interface VectorAdapter {

        /** Checks a model of a pack that this adapter is to call, as {@link Adapter#check} does. */
        void check(String id, Map<String, Object> options);

        /** A new adapter for a model that passed {@link #check}, ready to call it with the platform's key. */
        EmbeddingPort make(String id, Map<String, Object> options, Function<String, Optional<String>> settings, SecretPort secrets);
    }

    /**
     * The adapters of the models that a pack's routes use, by model ID, and the adapter that checks a tenant's key for each
     * provider that takes one (point 53-4-2-1). The role closes them as it stops, since one may hold connections and
     * threads, as one behind OpenAI's or Anthropic's library does from the moment it is made.
     *
     * @param byModel each routed model's adapter
     * @param keyCheckers by the provider, such as anthropic: the adapter of a routed model of its deployment, or one that
     *     only checks keys
     * @param vectors the adapter of the model that makes vectors, or empty for a pack that offers none (point 149)
     */
    record Adapters(Map<String, ModelPort> byModel, Map<String, ModelPort.KeyChecker> keyCheckers, Optional<EmbeddingPort> vectors)
            implements AutoCloseable {

        Adapters {
            byModel = Map.copyOf(byModel);
            keyCheckers = Map.copyOf(keyCheckers);
        }

        /**
         * Closes every adapter that can be closed, each once, though a routed model's may check keys too, and each even when
         * another fails to.
         *
         * @throws IllegalStateException when one or more failed to close, with their failures as suppressed
         */
        @Override
        public void close() {
            IllegalStateException failed = new IllegalStateException("A model adapter did not close");
            Set<Object> adapters = Collections.newSetFromMap(new IdentityHashMap<>());
            adapters.addAll(byModel.values());
            adapters.addAll(keyCheckers.values());
            vectors.ifPresent(adapters::add);
            for (Object adapter : adapters) {
                if (adapter instanceof AutoCloseable closeable) {
                    try {
                        closeable.close();
                    } catch (Exception e) {
                        failed.addSuppressed(e);
                    }
                }
            }
            if (failed.getSuppressed().length > 0) {
                throw failed;
            }
        }

        /**
         * Closes them after a failure, which stays the one to throw: a failure to close is added to it, so that what went
         * wrong first is what the role reports.
         */
        void closeAfter(RuntimeException failure) {
            try {
                close();
            } catch (RuntimeException e) {
                failure.addSuppressed(e);
            }
        }
    }

    /**
     * The trust layer's checks: moderation (M3-4-1) and masking (M3-4-2) by the rules adapters, which look at texts
     * inside the engine. A moderation or masking service would take an adapter's place here.
     */
    static Checks checks() {
        return new TrustChecks(new RuleModeration(), new RuleRedaction());
    }

    /**
     * The adapter of each model that the pack's routes use, each new and made with its deployment's settings (M3-11-2),
     * so that a setting that is missing or wrong stops the role before it serves. One that only an application with its own
     * key may choose is made with the deployment's address alone, so that it holds no key of the platform's (point 53-7-2),
     * and so is any other that the platform's key may not call. Then the adapter that checks a tenant's
     * key for each provider that takes one (point 53-4-2-1): a routed model's of the provider's deployment, or else a new
     * one that only checks keys, made with the deployment's address alone (point 53-4 decision 4). Any other model that no
     * route uses gets none and needs no settings. When one cannot be made, those made before it are closed.
     *
     * @param settings the role's setting of a name, or empty when it is missing or blank
     * @param secrets where the models' keys come from
     * @throws IllegalArgumentException for a route to a model the pack does not have, a model whose adapter this engine
     *     does not have, or naming the variable of a setting that is missing or wrong, never its value
     */
    static Adapters adapters(RegionPack pack, Function<String, Optional<String>> settings, SecretPort secrets) {
        return adapters(pack, settings, secrets, ADAPTERS);
    }

    /**
     * The same, made by these adapters by name, for a test that needs adapters which note that they were closed: that a
     * thread of a model's library ended shows only that nothing reaches the adapter any more, as the JDK ends the thread
     * of a Timer that nothing reaches.
     */
    static Adapters adapters(RegionPack pack, Function<String, Optional<String>> settings, SecretPort secrets,
            Map<String, Adapter> byName) {
        Set<String> platforms = new TreeSet<>();
        Set<String> routed = new TreeSet<>();
        pack.routes().values().forEach(route -> {
            platforms.addAll(route.models());
            routed.addAll(route.models());
            routed.addAll(route.choices());
        });
        Map<String, ModelPort> made = new LinkedHashMap<>();
        Map<String, ModelPort.KeyChecker> checkers = new TreeMap<>();
        try {
            for (String id : routed) {
                ModelSpec spec = pack.models().get(id);
                if (spec == null) {
                    throw new IllegalArgumentException("A route names the model " + id + ", which is not among the models");
                }
                Adapter adapter = byName.get(spec.adapter());
                if (adapter == null) {
                    throw new IllegalArgumentException("The model " + id + " needs the adapter " + spec.adapter()
                            + ", which this engine does not have");
                }
                Map<String, Object> options = pack.options().getOrDefault(id, Map.of());
                // Each adapter of this engine calls its model as well as checking keys, with the key that a call goes with.
                made.put(id, platforms.contains(id) && spec.paidBy().contains(ModelSpec.Payer.PLATFORM)
                        ? adapter.make(id, options, settings, secrets) : (ModelPort) adapter.checking(id, options, settings));
            }
            pack.tenantKeyModels().forEach((provider, ids) -> {
                Optional<String> called = ids.stream().filter(made::containsKey).findFirst();
                if (called.isPresent()) {
                    // Each adapter of this engine checks keys as well (point 53-4-1), and a routed model's has the address.
                    checkers.put(provider, (ModelPort.KeyChecker) made.get(called.get()));
                    return;
                }
                Adapter adapter = byName.get(provider);
                if (adapter == null) {
                    throw new IllegalArgumentException("The model " + ids.getFirst() + " needs the adapter " + provider
                            + ", which this engine does not have");
                }
                checkers.put(provider, adapter.checking(ids.getFirst(), pack.options().getOrDefault(ids.getFirst(), Map.of()),
                        settings));
            });
            return new Adapters(made, checkers, vectorAdapter(pack, settings, secrets));
        } catch (RuntimeException e) {
            new Adapters(made, checkers, Optional.empty()).closeAfter(e);
            throw e;
        }
    }

    /**
     * The gateway of a region pack: each model its routes use called through its adapter, with the highest class of data
     * its contract lets it take, and its routes, behind the trust layer's checks and with its audit. It checks a tenant's
     * key for each provider that takes one with that provider's adapter among those given (point 53-4-2-1). Before an
     * answer, it reads the application's key in use for each of those providers, and an application that placed one has
     * its answer go with it, to the models whose paid_by names a tenant alone (point 53-5-3-3, ADR-0002). A key that
     * its provider refused ends the answer, and fails each answer after it, until the application places a key again
     * (point 53-5-4-3).
     *
     * @param adapters the adapters of the models the pack's routes use, from {@link #adapters}
     * @param keys where an application's key in use for a provider is read, and its refusal noted: the role's {@link
     *     aie.core.tenancy.api.ModelKeys}, by {@link RoutingGateway.Keys#of}
     * @param audit the trust layer's audit, which the gateway adds its entries to (M3-5-1): the role's database
     * @param metering where the gateway records what each call used and cost (M3-6-1): the role's database
     * @param budgets where the gateway asks a tenant's monthly budget before it checks its text (M3-6-2)
     * @param telemetry where the gateway's span of each model call goes (M3-7-3-2): the role's tracing
     * @param tenantCalls how many model calls one tenant may have under way on this instance at once (M3-6-3)
     * @param insideTx whether the calling thread is inside a database transaction, so that the gateway can refuse such a
     *     call (A-14): {@code insideTx} of the role's pool
     * @throws IllegalArgumentException for a route to a model that has no adapter among those given
     */
    static RoutingGateway gateway(RegionPack pack, Adapters adapters, RoutingGateway.Keys keys, Audit audit, Metering metering,
            Budgets budgets, TelemetryPort telemetry, int tenantCalls, BooleanSupplier insideTx) {
        Map<String, RoutingGateway.Model> registry = new LinkedHashMap<>();
        adapters.byModel().forEach((id, adapter) -> {
            ModelSpec spec = pack.models().get(id);
            // A tenant's key calls a model of its provider only when the pack's paid_by lets the tenant pay for it.
            String tenantKeyProvider = spec.paidBy().contains(ModelSpec.Payer.TENANT) ? spec.adapter() : null;
            registry.put(id, new RoutingGateway.Model(adapter, spec.maxDataClass(), spec.price(), tenantKeyProvider));
        });
        return new RoutingGateway(registry, adapters.keyCheckers(), keys, pack.routes(), checks(), audit, metering, budgets,
                telemetry, tenantCalls, insideTx);
    }

    /**
     * The adapter of the model that makes the vectors of a pack that offers them (point 148), made with its deployment's
     * settings, or empty. The worker needs it alone, and closes it as it stops, if it can be closed.
     *
     * @throws IllegalArgumentException naming the variable of a setting that is missing or wrong, never its value
     */
    static Optional<EmbeddingPort> vectorAdapter(RegionPack pack, Function<String, Optional<String>> settings, SecretPort secrets) {
        return pack.vectors().map(vectors -> pack.models().get(vectors.model())).map(spec -> VECTOR_ADAPTERS.get(spec.adapter())
                .make(spec.id(), pack.options().getOrDefault(spec.id(), Map.of()), settings, secrets));
    }

    /**
     * The gateway's vectors of a pack that offers them, behind the same checks, audit, metering and budgets as {@link #gateway}.
     *
     * @param adapter from {@link #vectorAdapter} or {@link Adapters#vectors}
     * @param tenantCalls how many questions one tenant may have under way to it on this instance at once
     */
    static Embeddings embeddings(RegionPack pack, EmbeddingPort adapter, Audit audit, Metering metering, Budgets budgets,
            TelemetryPort telemetry, int tenantCalls, BooleanSupplier insideTx) {
        RegionPack.Vectors vectors = pack.vectors().orElseThrow();
        return new RoutedEmbeddings(pack.models().get(vectors.model()), adapter, vectors.timeout(), checks(), audit, metering, budgets,
                telemetry, tenantCalls, insideTx);
    }

    /** The engine's own stand-in for a model that makes vectors. */
    private static final class FakeVectors implements VectorAdapter {

        @Override
        public void check(String id, Map<String, Object> options) {
            ADAPTERS.get("fake").check(id, options);
        }

        @Override
        public EmbeddingPort make(String id, Map<String, Object> options, Function<String, Optional<String>> settings,
                SecretPort secrets) {
            return new FakeEmbeddings();
        }
    }

    /**
     * The engine's own stand-in, which answers inside the process: it takes no option and needs no setting. Each model of
     * it answers as its own ID, such as fake and its fallback fake/backup (M3-12-1).
     */
    private static final class Fake implements Adapter {

        @Override
        public void check(String id, Map<String, Object> options) {
            if (!options.isEmpty()) {
                throw new IllegalArgumentException("the adapter fake takes no options, not " + new TreeSet<>(options.keySet()));
            }
        }

        @Override
        public ModelPort make(String id, Map<String, Object> options, Function<String, Optional<String>> settings,
                SecretPort secrets) {
            return new FakeModel(id);
        }

        @Override
        public ModelPort.KeyChecker checking(String id, Map<String, Object> options,
                Function<String, Optional<String>> settings) {
            return new FakeModel(id);
        }
    }

    /**
     * What the adapters of models behind a provider's API share, which they reach over HTTP at an address and with a key
     * (M3-11-2). A model's ID is deployment/model, and its deployment names its settings: the address
     * ENGINE_MODEL_<DEPLOYMENT>_BASE_URL and the key ENGINE_MODEL_<DEPLOYMENT>_API_KEY, in base64 through {@link
     * SecretPort}; a - of the deployment is a _ there. So the deployment is lower-case letters, digits and -, which keeps two
     * deployments from sharing their settings.
     */
    private abstract static class OfADeployment {

        private static final Pattern ID = Pattern.compile("([a-z0-9][a-z0-9-]*)/.+");
        /** What a key may hold: printable ASCII, without spaces. */
        private static final Pattern KEY = Pattern.compile("[\\x21-\\x7e]+");

        private final String name;
        private final String example;
        private final String addressRule;

        /**
         * @param name the adapter's name, as a region pack's models give it
         * @param example the address of the provider's own API, which a missing address is told with
         * @param addressRule what the address must be, which a wrong one is told with
         */
        OfADeployment(String name, String example, String addressRule) {
            this.name = name;
            this.example = example;
            this.addressRule = addressRule;
        }

        /**
         * An adapter of a model that is called with the platform's key.
         *
         * @param made makes it of the address and the key
         */
        final <T> T withKey(String id, Function<String, Optional<String>> settings, SecretPort secrets,
                BiFunction<URI, String, T> made) {
            String keySetting = "engine.model." + deployment(id).replace('-', '_') + ".api.key";
            String keyVariable = EnvironmentSecrets.variable(keySetting);
            String address = address(id, settings, ": the address of its API, such as ");
            byte[] key = secrets.secret(keySetting).orElseThrow(() -> new IllegalArgumentException(
                    keyVariable + " is required for the model " + id + ": the key of its API, in base64"));
            String text = new String(key, StandardCharsets.ISO_8859_1).strip();
            if (!KEY.matcher(text).matches()) {
                throw new IllegalArgumentException(keyVariable + " must hold the key of the API in base64, which is printable"
                        + " characters without spaces");
            }
            return at(id, address, uri -> made.apply(uri, text));
        }

        /** The address that the deployment of the model gives, or a refusal that names its variable and says what it is for. */
        final String address(String id, Function<String, Optional<String>> settings, String whatFor) {
            return settings.apply(addressSetting(id)).orElseThrow(() -> new IllegalArgumentException(
                    addressVariable(id) + " is required for the model " + id + whatFor + example));
        }

        /**
         * What is made of the address, or the address's rule when it is none or the adapter refused it. The ID, the key and the
         * options passed their checks before, so the address is what the adapter refused, as its message says without quoting
         * it.
         */
        final <T> T at(String id, String address, Function<URI, T> made) {
            URI uri;
            try {
                uri = new URI(address.strip());
            } catch (URISyntaxException notAnAddress) {
                // Its message quotes the address, whose user or query may hold a key.
                throw new IllegalArgumentException(addressVariable(id) + " " + addressRule);
            }
            try {
                return made.apply(uri);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(addressVariable(id) + " " + addressRule, e);
            }
        }

        private String addressVariable(String id) {
            return RoleSettings.variable(addressSetting(id));
        }

        private String addressSetting(String id) {
            return "engine.model." + deployment(id).replace('-', '_') + ".base.url";
        }

        /** The deployment of a model's ID, which names its settings. */
        final String deployment(String id) {
            Matcher matcher = ID.matcher(id);
            if (!matcher.matches()) {
                throw new IllegalArgumentException("the adapter " + name + " calls a model whose id is a deployment and a model,"
                        + " the deployment in lower-case letters, digits and -, since its settings are named after it, not "
                        + id);
            }
            return matcher.group(1);
        }

        /** A whole number that an option holds. */
        static long wholeNumber(String option, Object value) {
            if (!(value instanceof Integer || value instanceof Long)) {
                throw new IllegalArgumentException(option + " must be a whole number, not " + value);
            }
            return ((Number) value).longValue();
        }

        /** The text that an option holds. */
        static String text(String option, Object value) {
            if (!(value instanceof String given)) {
                throw new IllegalArgumentException(option + " must be text, not " + value);
            }
            return given;
        }
    }

    /**
     * An adapter of models that answer.
     *
     * @param <O> the options of the adapter's model, as it takes them
     */
    private abstract static class OverHttp<O> extends OfADeployment implements Adapter {

        OverHttp(String name, String example, String addressRule) {
            super(name, example, addressRule);
        }

        @Override
        public final void check(String id, Map<String, Object> options) {
            deployment(id);
            options(options);
        }

        @Override
        public final ModelPort make(String id, Map<String, Object> options, Function<String, Optional<String>> settings,
                SecretPort secrets) {
            O checked = options(options);
            return withKey(id, settings, secrets, (address, key) -> model(id, address, key, checked));
        }

        @Override
        public final ModelPort.KeyChecker checking(String id, Map<String, Object> options,
                Function<String, Optional<String>> settings) {
            O checked = options(options);
            String address = address(id, settings, ", as the keys that applications bring for it are checked there: the address of"
                    + " its API, such as ");
            return at(id, address, uri -> checkingModel(id, uri, checked));
        }

        /**
         * A model's options, checked.
         *
         * @throws IllegalArgumentException for an option the adapter does not take or a value it cannot send, naming it
         */
        abstract O options(Map<String, Object> options);

        /**
         * A new adapter for the model.
         *
         * @throws IllegalArgumentException for an address the adapter cannot call, without quoting it
         */
        abstract ModelPort model(String id, URI address, String key, O options);

        /**
         * A new adapter for the model with no key of the platform's (point 53-4-2-1), which checks keys, and calls the
         * model only with a key that the call goes with (points 53-5-1 and 53-5-2).
         *
         * @throws IllegalArgumentException for an address the adapter cannot call, without quoting it
         */
        abstract ModelPort.KeyChecker checkingModel(String id, URI address, O options);
    }

    /**
     * Models behind an OpenAI-compatible API (M3-11), whose deployment openai names the settings
     * ENGINE_MODEL_OPENAI_BASE_URL and ENGINE_MODEL_OPENAI_API_KEY. The address goes up to the API's version, such as
     * https://api.openai.com/v1. Its options are max_completion_tokens and reasoning_effort, as the adapter sends them.
     */
    private static final class OpenAi extends OverHttp<OpenAiModel.Options> {

        static final String EXAMPLE = "https://api.openai.com/v1";
        static final String ADDRESS_RULE =
                "must be the address of the API up to its version, http(s)://host[:port]/path, with no user, query or fragment";
        private static final String MAX_COMPLETION_TOKENS = "max_completion_tokens";
        private static final String REASONING_EFFORT = "reasoning_effort";
        private static final Set<String> OPTIONS = Set.of(MAX_COMPLETION_TOKENS, REASONING_EFFORT);

        OpenAi() {
            super("openai", EXAMPLE, ADDRESS_RULE);
        }

        @Override
        OpenAiModel.Options options(Map<String, Object> options) {
            for (String name : new TreeSet<>(options.keySet())) {
                if (!OPTIONS.contains(name)) {
                    throw new IllegalArgumentException("the adapter openai takes the options " + MAX_COMPLETION_TOKENS
                            + " and " + REASONING_EFFORT + ", not " + name);
                }
            }
            Long tokens = options.containsKey(MAX_COMPLETION_TOKENS)
                    ? wholeNumber(MAX_COMPLETION_TOKENS, options.get(MAX_COMPLETION_TOKENS)) : null;
            String effort = options.containsKey(REASONING_EFFORT) ? text(REASONING_EFFORT, options.get(REASONING_EFFORT)) : null;
            return new OpenAiModel.Options(tokens, effort);
        }

        @Override
        ModelPort model(String id, URI address, String key, OpenAiModel.Options options) {
            return new OpenAiModel(id, address, key, options);
        }

        @Override
        ModelPort.KeyChecker checkingModel(String id, URI address, OpenAiModel.Options options) {
            return OpenAiModel.checkingKeys(id, address, options);
        }
    }

    /**
     * Models that make vectors behind an OpenAI-compatible API (point 148), with the settings of {@link OpenAi}. Their one
     * option, dimensions, says how long the vectors are, and it must be given: vectors of another length are another space.
     */
    private static final class OpenAiVectors extends OfADeployment implements VectorAdapter {

        private static final String DIMENSIONS = "dimensions";
        /** What OpenAI's largest model for vectors gives. */
        private static final int MOST_DIMENSIONS = 3_072;

        OpenAiVectors() {
            super("openai", OpenAi.EXAMPLE, OpenAi.ADDRESS_RULE);
        }

        @Override
        public void check(String id, Map<String, Object> options) {
            deployment(id);
            options(options);
        }

        @Override
        public EmbeddingPort make(String id, Map<String, Object> options, Function<String, Optional<String>> settings,
                SecretPort secrets) {
            OpenAiEmbeddings.Options checked = options(options);
            return withKey(id, settings, secrets, (address, key) -> new OpenAiEmbeddings(id, address, key, checked));
        }

        private static OpenAiEmbeddings.Options options(Map<String, Object> options) {
            if (!options.keySet().equals(Set.of(DIMENSIONS))) {
                throw new IllegalArgumentException("the adapter openai takes the option " + DIMENSIONS
                        + " for a model that makes vectors, and no other, not " + new TreeSet<>(options.keySet()));
            }
            long dimensions = wholeNumber(DIMENSIONS, options.get(DIMENSIONS));
            if (dimensions < 1 || dimensions > MOST_DIMENSIONS) {
                throw new IllegalArgumentException(DIMENSIONS + " must be from 1 to " + MOST_DIMENSIONS + ", not " + dimensions);
            }
            return new OpenAiEmbeddings.Options((int) dimensions);
        }
    }

    /**
     * Claude, behind Anthropic's own API (M3-9-3), whose deployment anthropic names the settings
     * ENGINE_MODEL_ANTHROPIC_BASE_URL and ENGINE_MODEL_ANTHROPIC_API_KEY. The address stops before the API's version, such
     * as https://api.anthropic.com, as Anthropic's library adds /v1/messages itself; one that ends in a version would
     * have every call answered 404, so it is refused. Its options are max_tokens, which every request to the API gives,
     * and thinking, as the adapter sends them.
     */
    private static final class Anthropic extends OverHttp<AnthropicModel.Options> {

        private static final String MAX_TOKENS = "max_tokens";
        private static final String THINKING = "thinking";
        private static final Set<String> OPTIONS = Set.of(MAX_TOKENS, THINKING);
        /** The path of an address that ends in a version of the API, such as /v1. */
        private static final Pattern VERSIONED = Pattern.compile(".*/v[0-9]+/?");

        Anthropic() {
            super("anthropic", "https://api.anthropic.com",
                    "must be the address of the API without its version, http(s)://host[:port][/path], with no user, query or"
                            + " fragment");
        }

        @Override
        AnthropicModel.Options options(Map<String, Object> options) {
            for (String name : new TreeSet<>(options.keySet())) {
                if (!OPTIONS.contains(name)) {
                    throw new IllegalArgumentException("the adapter anthropic takes the options " + MAX_TOKENS + " and "
                            + THINKING + ", not " + name);
                }
            }
            if (!options.containsKey(MAX_TOKENS)) {
                throw new IllegalArgumentException("the adapter anthropic needs the option " + MAX_TOKENS
                        + ", the longest answer, which every request to the API gives");
            }
            long tokens = wholeNumber(MAX_TOKENS, options.get(MAX_TOKENS));
            String thinking = options.containsKey(THINKING) ? text(THINKING, options.get(THINKING)) : null;
            return new AnthropicModel.Options(tokens, thinking);
        }

        @Override
        ModelPort model(String id, URI address, String key, AnthropicModel.Options options) {
            return new AnthropicModel(id, unversioned(address), key, options);
        }

        @Override
        ModelPort.KeyChecker checkingModel(String id, URI address, AnthropicModel.Options options) {
            return AnthropicModel.checkingKeys(id, unversioned(address), options);
        }

        /** An address that does not end in a version of the API, which the library adds itself. */
        private static URI unversioned(URI address) {
            if (address.getRawPath() != null && VERSIONED.matcher(address.getRawPath()).matches()) {
                throw new IllegalArgumentException("The API's address ends in a version, which the library adds itself");
            }
            return address;
        }
    }
}
