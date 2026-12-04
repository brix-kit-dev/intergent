package aie.app;

import aie.adapters.modelfake.FakeModel;
import aie.adapters.modelopenai.OpenAiModel;
import aie.adapters.moderationrules.RuleModeration;
import aie.adapters.redactionrules.RuleRedaction;
import aie.adapters.secretsenv.EnvironmentSecrets;
import aie.core.gateway.api.Gateway;
import aie.core.gateway.api.ModelSpec;
import aie.core.gateway.internal.RoutingGateway;
import aie.core.metering.api.Budgets;
import aie.core.metering.api.Metering;
import aie.core.trust.api.Audit;
import aie.core.trust.api.Checks;
import aie.core.trust.internal.TrustChecks;
import aie.modules.conversation.api.Answers;
import aie.ports.ModelPort;
import aie.ports.SecretPort;
import aie.ports.TelemetryPort;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The adapters this engine has, the tasks it asks the gateway for, and the gateway built from a region pack (blueprint
 * 8.3 and 8.4) with the trust layer's checks (blueprint 9.1). Which models a region uses and how each task is routed is
 * the region pack's, not this class's (M3-1). Where a model's service is and the key it takes are the role's settings, by
 * the model's deployment, so that the packs in the repository hold neither (M3-11-2).
 */
final class Models {

    /** The adapters by the name a region pack's models give. */
    static final Map<String, Adapter> ADAPTERS = Map.of("fake", new Fake(), "openai", new OpenAi());
    /** The tasks the engine asks the gateway for, so a region pack must route each of them. */
    static final Set<String> TASKS = Set.of(Answers.TASK);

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
    }

    /**
     * The adapters of the models that a pack's routes use, by model ID. The role closes them as it stops, since one may
     * hold connections and threads, as one behind OpenAI's library does from the moment it is made.
     *
     * @param byModel each routed model's adapter
     */
    record Adapters(Map<String, ModelPort> byModel) implements AutoCloseable {

        Adapters {
            byModel = Map.copyOf(byModel);
        }

        /**
         * Closes every adapter that can be closed, each even when another fails to.
         *
         * @throws IllegalStateException when one or more failed to close, with their failures as suppressed
         */
        @Override
        public void close() {
            IllegalStateException failed = new IllegalStateException("A model adapter did not close");
            for (ModelPort adapter : byModel.values()) {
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
     * so that a setting that is missing or wrong stops the role before it serves. A model that no route uses gets none and
     * needs no settings. When one cannot be made, those made before it are closed.
     *
     * @param settings the role's setting of a name, or empty when it is missing or blank
     * @param secrets where the models' keys come from
     * @throws IllegalArgumentException for a route to a model the pack does not have, a model whose adapter this engine
     *     does not have, or naming the variable of a setting that is missing or wrong, never its value
     */
    static Adapters adapters(RegionPack pack, Function<String, Optional<String>> settings, SecretPort secrets) {
        Set<String> routed = new TreeSet<>();
        pack.routes().values().forEach(route -> routed.addAll(route.models()));
        Map<String, ModelPort> made = new LinkedHashMap<>();
        try {
            for (String id : routed) {
                ModelSpec spec = pack.models().get(id);
                if (spec == null) {
                    throw new IllegalArgumentException("A route names the model " + id + ", which is not among the models");
                }
                Adapter adapter = ADAPTERS.get(spec.adapter());
                if (adapter == null) {
                    throw new IllegalArgumentException("The model " + id + " needs the adapter " + spec.adapter()
                            + ", which this engine does not have");
                }
                made.put(id, adapter.make(id, pack.options().getOrDefault(id, Map.of()), settings, secrets));
            }
        } catch (RuntimeException e) {
            new Adapters(made).closeAfter(e);
            throw e;
        }
        return new Adapters(made);
    }

    /**
     * The gateway of a region pack: each model its routes use called through its adapter, with the highest class of data
     * its contract lets it take, and its routes, behind the trust layer's checks and with its audit.
     *
     * @param adapters the adapters of the models the pack's routes use, from {@link #adapters}
     * @param audit the trust layer's audit, which the gateway adds its entries to (M3-5-1): the role's database
     * @param metering where the gateway records what each call used and cost (M3-6-1): the role's database
     * @param budgets where the gateway asks a tenant's monthly budget before it checks its text (M3-6-2)
     * @param telemetry where the gateway's span of each model call goes (M3-7-3-2): the role's tracing
     * @param tenantCalls how many model calls one tenant may have under way on this instance at once (M3-6-3)
     * @param insideTx whether the calling thread is inside a database transaction, so that the gateway can refuse such a
     *     call (A-14): {@code insideTx} of the role's pool
     * @throws IllegalArgumentException for a route to a model that has no adapter among those given
     */
    static Gateway gateway(RegionPack pack, Adapters adapters, Audit audit, Metering metering, Budgets budgets,
            TelemetryPort telemetry, int tenantCalls, BooleanSupplier insideTx) {
        Map<String, RoutingGateway.Model> registry = new LinkedHashMap<>();
        adapters.byModel().forEach((id, adapter) -> {
            ModelSpec spec = pack.models().get(id);
            registry.put(id, new RoutingGateway.Model(adapter, spec.maxDataClass(), spec.price()));
        });
        return new RoutingGateway(registry, pack.routes(), checks(), audit, metering, budgets, telemetry, tenantCalls, insideTx);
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
    }

    /**
     * Models behind an OpenAI-compatible API (M3-11). A model's ID is deployment/model, and its deployment names its
     * settings: for openai, the address ENGINE_MODEL_OPENAI_BASE_URL and the key ENGINE_MODEL_OPENAI_API_KEY, in base64
     * through {@link SecretPort}; a - of the deployment is a _ there. So the deployment is lower-case letters, digits and -,
     * which keeps two deployments from sharing their settings. Its options are max_completion_tokens and
     * reasoning_effort, as the adapter sends them.
     */
    private static final class OpenAi implements Adapter {

        private static final Pattern ID = Pattern.compile("([a-z0-9][a-z0-9-]*)/.+");
        private static final String MAX_COMPLETION_TOKENS = "max_completion_tokens";
        private static final String REASONING_EFFORT = "reasoning_effort";
        private static final Set<String> OPTIONS = Set.of(MAX_COMPLETION_TOKENS, REASONING_EFFORT);
        /** What a key may hold: printable ASCII, without spaces. */
        private static final Pattern KEY = Pattern.compile("[\\x21-\\x7e]+");
        private static final String ADDRESS_RULE =
                "must be the address of the API up to its version, http(s)://host[:port]/path, with no user, query or fragment";

        @Override
        public void check(String id, Map<String, Object> options) {
            deployment(id);
            options(options);
        }

        @Override
        public ModelPort make(String id, Map<String, Object> options, Function<String, Optional<String>> settings,
                SecretPort secrets) {
            String deployment = deployment(id).replace('-', '_');
            String addressSetting = "engine.model." + deployment + ".base.url";
            String keySetting = "engine.model." + deployment + ".api.key";
            String addressVariable = RoleSettings.variable(addressSetting);
            String keyVariable = EnvironmentSecrets.variable(keySetting);
            String address = settings.apply(addressSetting).orElseThrow(() -> new IllegalArgumentException(
                    addressVariable + " is required for the model " + id + ": the address of its API, such as"
                            + " https://api.openai.com/v1"));
            byte[] key = secrets.secret(keySetting).orElseThrow(() -> new IllegalArgumentException(
                    keyVariable + " is required for the model " + id + ": the key of its API, in base64"));
            String text = new String(key, StandardCharsets.ISO_8859_1).strip();
            if (!KEY.matcher(text).matches()) {
                throw new IllegalArgumentException(keyVariable + " must hold the key of the API in base64, which is printable"
                        + " characters without spaces");
            }
            URI baseUrl;
            try {
                baseUrl = new URI(address.strip());
            } catch (URISyntaxException notAnAddress) {
                // Its message quotes the address, whose user or query may hold a key.
                throw new IllegalArgumentException(addressVariable + " " + ADDRESS_RULE);
            }
            OpenAiModel.Options checked = options(options);
            try {
                return new OpenAiModel(id, baseUrl, text, checked);
            } catch (IllegalArgumentException e) {
                // The ID, the key and the options passed above, so the address is what the adapter refused, as its own
                // message says without quoting it.
                throw new IllegalArgumentException(addressVariable + " " + ADDRESS_RULE, e);
            }
        }

        /** The deployment of a model's ID, which names its settings. */
        private static String deployment(String id) {
            Matcher matcher = ID.matcher(id);
            if (!matcher.matches()) {
                throw new IllegalArgumentException("the adapter openai calls a model whose id is a deployment and a model,"
                        + " the deployment in lower-case letters, digits and -, since its settings are named after it, not "
                        + id);
            }
            return matcher.group(1);
        }

        private static OpenAiModel.Options options(Map<String, Object> options) {
            for (String name : new TreeSet<>(options.keySet())) {
                if (!OPTIONS.contains(name)) {
                    throw new IllegalArgumentException("the adapter openai takes the options " + MAX_COMPLETION_TOKENS
                            + " and " + REASONING_EFFORT + ", not " + name);
                }
            }
            Long tokens = null;
            if (options.containsKey(MAX_COMPLETION_TOKENS)) {
                Object value = options.get(MAX_COMPLETION_TOKENS);
                if (!(value instanceof Integer || value instanceof Long)) {
                    throw new IllegalArgumentException(MAX_COMPLETION_TOKENS + " must be a whole number, not " + value);
                }
                tokens = ((Number) value).longValue();
            }
            String effort = null;
            if (options.containsKey(REASONING_EFFORT)) {
                if (!(options.get(REASONING_EFFORT) instanceof String value)) {
                    throw new IllegalArgumentException(REASONING_EFFORT + " must be text, not " + options.get(REASONING_EFFORT));
                }
                effort = value;
            }
            return new OpenAiModel.Options(tokens, effort);
        }
    }
}
