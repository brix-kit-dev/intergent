package aie.http;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ModelChoices;
import aie.core.tenancy.api.ModelOffers;
import aie.core.tenancy.api.ModelOffers.Offer;
import aie.http.api.ModelChoicesApi;
import aie.http.api.model.AvailableModel;
import aie.http.api.model.ModelChoice;
import aie.http.api.model.ModelChoiceList;
import aie.http.api.model.PutModelChoiceRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/**
 * The model-choices operations of the contract (point 53-7-2, ADR-0002 decision 1): an application that brings its own keys
 * reads which models it may choose for each task, and chooses. What it may choose is the region pack's to say, so nothing
 * here adds a model (R-2). Server keys only, as the contract's x-callers say (S-10); with On-Behalf-Of, the choices are
 * those of the lower tenant's application the key acts as.
 */
@RestController
class ModelChoicesController implements ModelChoicesApi {

    /** The contract's Task. */
    private static final Pattern TASK = Pattern.compile("[a-z][a-z0-9_]{0,63}");
    private static final String TASK_RULE = "task must be 1 to 64 lower-case letters, digits and _, starting with a letter";
    /** The contract's Limit: a page holds 1 to 100 tasks, and 20 when the caller asks for no number. */
    private static final int MIN_PAGE = 1;
    private static final int MAX_PAGE = 100;
    private static final String LIMIT_RULE = "limit must be a whole number from " + MIN_PAGE + " to " + MAX_PAGE;
    /** A cursor is the next_cursor of a page before: its last task. */
    private static final String CURSOR_RULE = "cursor must be a next_cursor of this list";

    private final ModelChoices choices;
    private final ModelOffers offers;
    private final HttpServletRequest request;

    ModelChoicesController(ModelChoices choices, ModelOffers offers, HttpServletRequest request) {
        this.choices = choices;
        this.offers = offers;
        this.request = request;
    }

    @Override
    public ResponseEntity<ModelChoice> getModelChoice(String task, @Nullable String engineVersion, @Nullable String traceparent,
            @Nullable String onBehalfOf) {
        List<Offer> offered = offered(task);
        return ResponseEntity.ok(shown(task, offered, choices.list(caller()).getOrDefault(task, List.of())));
    }

    /**
     * The tasks in the order of their names, one page after the cursor. A region has a few tasks at most, so the page is cut
     * here.
     */
    @Override
    public ResponseEntity<ModelChoiceList> listModelChoices(Integer limit, @Nullable String cursor, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        if (limit < MIN_PAGE || limit > MAX_PAGE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, LIMIT_RULE);
        }
        if (cursor != null && !TASK.matcher(cursor).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, CURSOR_RULE);
        }
        TreeMap<String, List<Offer>> byTask = new TreeMap<>(offers.byTask());
        Map<String, List<Offer>> rest = cursor == null ? byTask : byTask.tailMap(cursor, false);
        Map<String, List<String>> chosen = choices.list(caller());
        List<ModelChoice> page = rest.entrySet().stream().limit(limit)
                .map(task -> shown(task.getKey(), task.getValue(), chosen.getOrDefault(task.getKey(), List.of()))).toList();
        return ResponseEntity.ok(new ModelChoiceList(page, rest.size() > limit ? page.getLast().getTask() : null));
    }

    /**
     * Keeps the choice in place of the one before. The task is checked first, then the models against those it offers, and
     * then whether the application has its own key for the provider of each, which the store does as it keeps the choice.
     */
    @Override
    public ResponseEntity<ModelChoice> putModelChoice(String task, PutModelChoiceRequest body, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        List<Offer> offered = offered(task);
        List<String> models = models(body.getModels(), offered);
        Set<String> providers = offered.stream().filter(offer -> models.contains(offer.model())).map(Offer::provider)
                .collect(Collectors.toSet());
        Set<String> without = choices.choose(caller(), task, models, providers);
        if (!without.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "models may be chosen only once the application has placed"
                    + " its own key for their provider, with PUT /v1/model-keys/{provider}: it has none for " + String.join(", ", without));
        }
        return ResponseEntity.ok(shown(task, offered, models));
    }

    /**
     * A limit that is not a whole number never reaches listModelChoices, since Spring cannot make it an Integer. It gets the
     * limit's own rule, as a number out of range does. Of this controller's parameters only the limit is not text.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Object> notAWholeNumber(MethodArgumentTypeMismatchException mismatch) {
        return Problems.response(HttpStatus.BAD_REQUEST.value(), LIMIT_RULE, HttpHeaders.EMPTY);
    }

    /** What the task of the path offers. One that offers nothing here is not found, whether the engine has it or not. */
    private List<Offer> offered(String task) {
        if (!TASK.matcher(task).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, TASK_RULE);
        }
        List<Offer> offered = offers.byTask().get(task);
        if (offered == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return offered;
    }

    /** The chosen models. The detail names those there are to choose, and repeats nothing the caller sent. */
    private static List<String> models(@Nullable List<@Nullable String> models, List<Offer> offered) {
        List<String> available = offered.stream().map(Offer::model).toList();
        if (models == null || models.isEmpty() || models.size() > ModelChoices.MOST || new HashSet<>(models).size() < models.size()
                || !available.containsAll(models)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "models must be 1 to " + ModelChoices.MOST
                    + " of the task's available models, each once: " + String.join(", ", available));
        }
        return List.copyOf(models);
    }

    private static ModelChoice shown(String task, List<Offer> offered, List<String> chosen) {
        return new ModelChoice(task, offered.stream().map(offer -> new AvailableModel(offer.model(), offer.provider())).toList(), chosen);
    }

    /** ApiKeyFilter has put the caller here before any /v1 request reaches a controller. */
    private Owner caller() {
        return Objects.requireNonNull((Owner) request.getAttribute(ApiKeyFilter.CALLER), "No caller on a /v1 request");
    }
}
