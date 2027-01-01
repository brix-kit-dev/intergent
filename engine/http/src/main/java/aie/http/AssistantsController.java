package aie.http;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.http.api.AssistantsApi;
import aie.http.api.model.AssistantList;
import aie.http.api.model.PutAssistantRequest;
import aie.modules.conversation.api.Assistants;
import aie.modules.conversation.api.Assistants.Assistant;
import aie.modules.conversation.api.Assistants.Put;
import aie.modules.conversation.api.Assistants.Settings;
import jakarta.servlet.http.HttpServletRequest;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/**
 * The assistants of an application (ADR-0007, rule 9). Only server keys reach it, as the contract's operations say (S-10); with
 * On-Behalf-Of, the assistants are those of the lower tenant's application the key acts as.
 */
@RestController
class AssistantsController implements AssistantsApi {

    private static final String KEPT_RULE = Assistants.DEFAULT + " cannot be removed, as every application keeps it, but you can set"
            + " whom it is for";

    private final Assistants assistants;
    private final SentMessagesFilter sent;
    private final HttpServletRequest request;

    AssistantsController(Assistants assistants, SentMessagesFilter sent, HttpServletRequest request) {
        this.assistants = assistants;
        this.sent = sent;
        this.request = request;
    }

    @Override
    public ResponseEntity<aie.http.api.model.Assistant> putAssistant(String assistant, PutAssistantRequest body,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        String id = id(assistant);
        Settings settings = new Settings(HostIds.knowledgeBases(body.getKnowledgeBases()), AttributeRequests.filter(body.getFilter()),
                AclRequests.acl(body.getAcl(), "who may use the assistant"));
        sent.hold(request, 1, texts(settings));
        return switch (assistants.put(caller(), id, settings)) {
            case Put.Made made -> ResponseEntity.status(HttpStatus.CREATED).body(shown(made.assistant()));
            case Put.Changed changed -> ResponseEntity.ok(shown(changed.assistant()));
            case Put.NoKnowledgeBase none -> throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    HostIds.noKnowledgeBase(none.externalId()) + ". Make it first");
            case Put.OverLimit full -> throw new Full();
        };
    }

    @Override
    public ResponseEntity<aie.http.api.model.Assistant> getAssistant(String assistant, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        Assistant found = assistants.find(caller(), id(assistant))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        sent.hold(request, 1, texts(found.settings()));
        return ResponseEntity.ok(shown(found));
    }

    @Override
    public ResponseEntity<AssistantList> listAssistants(Integer limit, @Nullable String cursor, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        List<Assistant> found = assistants.list(caller(), HostIds.after(limit, cursor), limit + 1);
        sent.hold(request, found.size(), found.stream().map(Assistant::settings).flatMap(AssistantsController::texts));
        List<Assistant> page = found.subList(0, Math.min(limit, found.size()));
        return ResponseEntity.ok(new AssistantList(page.stream().map(AssistantsController::shown).toList(),
                found.size() > limit ? page.getLast().externalId() : null));
    }

    @Override
    public ResponseEntity<Void> deleteAssistant(String assistant, @Nullable String engineVersion, @Nullable String traceparent,
            @Nullable String onBehalfOf) {
        String id = id(assistant);
        if (id.equals(Assistants.DEFAULT)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, KEPT_RULE);
        }
        if (!assistants.remove(caller(), id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return ResponseEntity.noContent().build();
    }

    /** A limit that is no whole number never reaches listAssistants, since Spring cannot make it an Integer. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Object> notAWholeNumber(MethodArgumentTypeMismatchException mismatch) {
        return Problems.response(HttpStatus.BAD_REQUEST.value(), HostIds.LIMIT_RULE, HttpHeaders.EMPTY);
    }

    @ExceptionHandler(Full.class)
    ResponseEntity<Object> full(Full full) {
        return Problems.response(HttpStatus.UNPROCESSABLE_CONTENT.value(), "knowledge_limit_exceeded", "The application has "
                + Assistants.MOST + " assistants, as many as it may, so none was made", HttpHeaders.EMPTY);
    }

    /** What an assistant holds in memory besides what every one has. */
    private static Stream<String> texts(Settings settings) {
        return Stream.of(settings.knowledgeBases().stream(), settings.acl().stream(), AttributeRequests.texts(settings.filter()))
                .flatMap(Function.identity());
    }

    private static aie.http.api.model.Assistant shown(Assistant assistant) {
        Settings settings = assistant.settings();
        return new aie.http.api.model.Assistant(assistant.externalId(), settings.knowledgeBases(), settings.acl(),
                assistant.createdAt().atOffset(ZoneOffset.UTC), assistant.updatedAt().atOffset(ZoneOffset.UTC))
                .filter(settings.filter() == null ? null : AttributeRequests.shown(settings.filter()));
    }

    private String id(String assistant) {
        return HostIds.inPath(request, 3, "assistant", assistant);
    }

    /** ApiKeyFilter has put the caller here before any /v1 request reaches a controller. */
    private Owner caller() {
        return Objects.requireNonNull((Owner) request.getAttribute(ApiKeyFilter.CALLER), "No caller on a /v1 request");
    }

    /** One assistant more than an application may have, for {@link #full}. It carries no stack. */
    private static final class Full extends RuntimeException {

        private static final long serialVersionUID = 1L;

        Full() {
            super(null, null, false, false);
        }
    }
}
