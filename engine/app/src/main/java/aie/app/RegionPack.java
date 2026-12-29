package aie.app;

import aie.core.gateway.api.ModelSpec;
import aie.core.gateway.internal.Route;
import aie.core.tenancy.api.ModelOffers;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * A region pack as the api role loads it (blueprint 12.2): the models this region may use, each with what its contract
 * allows, each task's route, and the region's policy. {@link RegionPacks} reads it from the engine's own jar, where every
 * pack is fixed when the engine is built, so nothing a tenant or an operator sets later can change which models it allows
 * or which tasks it offers (R-2).
 *
 * @param region the pack's name, such as jp
 * @param models the registry, by model ID
 * @param options each model's options for its adapter, by model ID, as its adapter checked them (M3-11-2); a model that
 *     sets none has none here
 * @param routes each task's route: the tasks the policy offers, and no other
 * @param vectors what makes the vectors of texts, when the policy offers that task, which has no route (point 148)
 * @param policy what the region offers and asks (M3-4-4)
 */
record RegionPack(String region, Map<String, ModelSpec> models, Map<String, Map<String, Object>> options,
        Map<String, Route> routes, Optional<Vectors> vectors, Policy policy) {

    RegionPack {
        models = Map.copyOf(models);
        Map<String, Map<String, Object>> copied = new HashMap<>();
        options.forEach((model, set) -> copied.put(model, Map.copyOf(set)));
        options = Map.copyOf(copied);
        routes = Map.copyOf(routes);
        Objects.requireNonNull(policy, "A region pack has its policy");
    }

    /** A pack without vectors. */
    RegionPack(String region, Map<String, ModelSpec> models, Map<String, Map<String, Object>> options, Map<String, Route> routes,
            Policy policy) {
        this(region, models, options, routes, Optional.empty(), policy);
    }

    /**
     * What makes the vectors of texts (point 148): one model, as the vectors of another are in another space (blueprint 8.8).
     *
     * @param timeout the longest one call may take
     */
    record Vectors(String model, Duration timeout) {
    }

    /**
     * The providers for which an application may place its own key (ADR-0002 decisions 1 and 8): the adapters of the
     * models that a tenant may pay for, by their paid_by. Any other provider is not found for a tenant's key.
     */
    Set<String> tenantKeyProviders() {
        return Set.copyOf(tenantKeyModels().keySet());
    }

    /**
     * The models that a tenant may pay for, by their paid_by, by the provider: the adapter of each. {@link RegionPacks}
     * has checked that each provider's are in one deployment, whose address checks a tenant's key for it (point
     * 53-4-2-1). Each provider's models are in the order of their IDs.
     */
    Map<String, List<String>> tenantKeyModels() {
        Map<String, List<String>> byProvider = new TreeMap<>();
        models.values().stream()
                .filter(model -> model.paidBy().contains(ModelSpec.Payer.TENANT))
                .sorted(Comparator.comparing(ModelSpec::id))
                .forEach(model -> byProvider.computeIfAbsent(model.adapter(), provider -> new ArrayList<>()).add(model.id()));
        byProvider.replaceAll((provider, ids) -> List.copyOf(ids));
        return byProvider;
    }

    /**
     * The models that an application with its own key may choose for each task, by the choices of its route, each with the
     * provider whose key calls it (ADR-0002 decision 1, point 53-7-2), by the tasks in the order of their names. A task with
     * none to choose is not there.
     */
    Map<String, List<ModelOffers.Offer>> offers() {
        Map<String, List<ModelOffers.Offer>> offers = new TreeMap<>();
        routes.forEach((task, route) -> {
            if (!route.choices().isEmpty()) {
                offers.put(task, route.choices().stream().map(model -> new ModelOffers.Offer(model, models.get(model).adapter())).toList());
            }
        });
        return offers;
    }

    /** A model's deployment: its ID up to the first /, or the whole ID when it has none, as the stand-in's fake does. */
    static String deployment(String id) {
        int slash = id.indexOf('/');
        return slash < 0 ? id : id.substring(0, slash);
    }

    /**
     * This pack with every route that names the model, to answer or to choose, cut down to that model alone, with its
     * prompt, time limit and checks, nothing to choose, and as long a silence as it may have in the whole route, and its
     * other routes as they are (M3-9-5, point 53-7-1). The eval run asks each model of a route the cases this way, so that
     * no fallback answers for it. It can only leave out models the pack routes to, never add one or change what a model's
     * contract allows (R-2): one that only a tenant may pay for is called with an application's own key.
     *
     * @throws IllegalArgumentException when no route names the model
     */
    RegionPack withOnly(String model) {
        if (routes.values().stream().noneMatch(route -> names(route, model))) {
            throw new IllegalArgumentException("No route of the region pack " + region + " names the model " + model);
        }
        Map<String, Route> cut = new HashMap<>();
        routes.forEach((task, route) -> cut.put(task, names(route, model) ? route.withOnly(model) : route));
        return new RegionPack(region, models, options, cut, vectors, policy);
    }

    private static boolean names(Route route, String model) {
        return route.models().contains(model) || route.choices().contains(model);
    }

    /**
     * What a region offers and asks (blueprint 9.1, 12.2, M3-4-4).
     *
     * @param tasks the tasks the region offers; a request for any other is refused, after identity and before the data
     *     class (the gate of blueprint 9.1)
     * @param aiDisclosure whether an answer must say that an AI wrote it: kept in the policy and checked for its form, and
     *     acted on once an operation needs it
     * @param timeZone the region's time zone, in which a tenant's budget month starts and ends (M3-6-2)
     */
    record Policy(Set<String> tasks, AiDisclosure aiDisclosure, ZoneId timeZone) {

        Policy {
            tasks = Set.copyOf(tasks);
            Objects.requireNonNull(aiDisclosure, "A region's policy says whether an answer must say an AI wrote it");
            Objects.requireNonNull(timeZone, "A region's policy names its time zone");
        }
    }

    /** Whether an answer must say that an AI wrote it, by its name in a pack. */
    enum AiDisclosure {
        REQUIRED("required"),
        NOT_REQUIRED("not_required");

        private final String wireName;

        AiDisclosure(String wireName) {
            this.wireName = wireName;
        }

        String wireName() {
            return wireName;
        }
    }
}
