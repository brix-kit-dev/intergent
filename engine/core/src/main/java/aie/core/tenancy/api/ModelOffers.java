package aie.core.tenancy.api;

import java.util.List;
import java.util.Map;

/**
 * The models that an application which brings its own keys may choose for each task (ADR-0002 decision 1, point 53-7-2):
 * the choices of the task's route in the cell's region pack. The pack is fixed when the engine is built, so nothing a
 * tenant sets adds a model (R-2).
 */
@FunctionalInterface
public interface ModelOffers {

    /** The models to choose from by task, in the order they are shown. A task with none to choose is not there. */
    Map<String, List<Offer>> byTask();

    /**
     * A model an application may choose.
     *
     * @param model its ID in the region pack, such as anthropic/claude-haiku-5-5
     * @param provider the provider whose key calls it, named after its adapter, as for {@link ModelKeyProviders}
     */
    record Offer(String model, String provider) {
    }
}
