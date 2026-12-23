package aie.core.gateway.internal;

import aie.core.trust.api.CheckMode;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Where a task goes (blueprint 8.4): the models that may answer it, first choice first, the longest one answer may
 * take, how its answer is checked, and each model's prompt. A route always names its checks, so a task cannot reach a
 * model unchecked by leaving them out (A-15); the checks themselves come with the trust layer (M3-4). Every model has
 * the prompt of its family, so a fallback to another family is told what that family needs (blueprint 8.7). The models
 * after the first are its fallbacks, in order (M3-12-1), so a route names each model once.
 *
 * @param models the models' IDs in the registry, in order of preference, each once
 * @param timeout the longest one answer may take, all its model calls together; each call gets what is left of it (A-9,
 *     M3-12-1)
 * @param silence the longest a model may send nothing, before its first piece or between two, before another model
 *     answers instead (point 84); the gateway waits longer when no other can
 * @param checks how the answer is checked while it streams (blueprint 9.2)
 * @param prompts each model's prompt, by model ID: one for every model of the route and no other (M3-2)
 */
public record Route(List<String> models, Duration timeout, Duration silence, CheckMode checks, Map<String, Prompt> prompts) {

    /**
     * How many times its silence a route waits for a model when no other can answer instead: it is the last that is called
     * now, or a part of its answer has gone out (point 84). A slow answer is better than none.
     */
    public static final int LAST_ONE_WAITS = 3;

    /** A route that names no silence, so that its models may send nothing for all of its time. */
    public Route(List<String> models, Duration timeout, CheckMode checks, Map<String, Prompt> prompts) {
        this(models, timeout, timeout, checks, prompts);
    }

    public Route {
        if (models == null || models.isEmpty() || models.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("A route needs at least one model, not " + models);
        }
        if (new HashSet<>(models).size() < models.size()) {
            throw new IllegalArgumentException("A route names each of its models once, as the rest are its fallbacks in order,"
                    + " not " + models);
        }
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("A route needs a time limit above zero, not " + timeout);
        }
        if (silence == null || silence.isNegative() || silence.isZero() || silence.compareTo(timeout) > 0) {
            throw new IllegalArgumentException("A route allows a silence above zero and no longer than its time limit of "
                    + timeout + ", not " + silence);
        }
        if (checks == null) {
            throw new IllegalArgumentException("A route needs its checks: sentence, full or input");
        }
        if (prompts == null || !prompts.keySet().equals(new HashSet<>(models)) || prompts.values().stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("A route needs a prompt for each of its models " + models + " and no other, not "
                    + (prompts == null ? null : prompts.keySet()));
        }
        models = List.copyOf(models);
        prompts = Map.copyOf(prompts);
    }

    /**
     * This route cut down to one of its models, with its prompt, which the gateway waits for as long as in the whole route
     * (point 84). Alone, a model is the last there is and gets {@link #LAST_ONE_WAITS} times the silence, so one that others
     * stand behind gets that part of it here.
     *
     * @throws IllegalArgumentException for a model the route does not name
     */
    public Route withOnly(String model) {
        if (!models.contains(model)) {
            throw new IllegalArgumentException("The route goes to " + models + ", not to " + model);
        }
        Duration alone = model.equals(models.getLast()) ? silence : silence.dividedBy(LAST_ONE_WAITS);
        return new Route(List.of(model), timeout, alone, checks, Map.of(model, prompts.get(model)));
    }
}
