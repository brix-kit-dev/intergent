package aie.http;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.http.api.KnowledgeBasesApi;
import aie.http.api.model.KnowledgeBaseList;
import aie.http.api.model.PutKnowledgeBaseRequest;
import aie.modules.conversation.api.Assistants;
import aie.modules.knowledge.api.KnowledgeBases.KnowledgeBase;
import aie.modules.knowledge.api.KnowledgeBases.Put;
import aie.modules.knowledge.api.KnowledgeBases;
import jakarta.servlet.http.HttpServletRequest;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/**
 * The knowledge-bases operations of the contract (point 158, ADR-0007 rule 5). Server keys only, as the contract's x-callers
 * say (S-10); with On-Behalf-Of, the knowledge bases are those of the lower tenant's application the key acts as.
 */
@RestController
class KnowledgeBasesController implements KnowledgeBasesApi {

    private static final String NAME_RULE = "name must have 1 to " + KnowledgeBases.MAX_NAME + " characters, and not spaces alone,"
            + " nor a NUL character";
    private static final String KEPT_RULE = KnowledgeBases.DEFAULT + " cannot be removed, as every application keeps it, but each of"
            + " its documents can";

    private final KnowledgeBases bases;
    private final Assistants assistants;
    private final HttpServletRequest request;

    KnowledgeBasesController(KnowledgeBases bases, Assistants assistants, HttpServletRequest request) {
        this.bases = bases;
        this.assistants = assistants;
        this.request = request;
    }

    @Override
    public ResponseEntity<aie.http.api.model.KnowledgeBase> putKnowledgeBase(String knowledgeBase, PutKnowledgeBaseRequest body,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        return switch (bases.put(caller(), id(knowledgeBase), name(body.getName()))) {
            case Put.Made made -> ResponseEntity.status(HttpStatus.CREATED).body(shown(made.base()));
            case Put.Named named -> ResponseEntity.ok(shown(named.base()));
            case Put.OverLimit full -> throw new Full();
        };
    }

    @Override
    public ResponseEntity<aie.http.api.model.KnowledgeBase> getKnowledgeBase(String knowledgeBase, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        return bases.find(caller(), id(knowledgeBase)).map(base -> ResponseEntity.ok(shown(base)))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @Override
    public ResponseEntity<KnowledgeBaseList> listKnowledgeBases(Integer limit, @Nullable String cursor, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        List<KnowledgeBase> found = bases.list(caller(), HostIds.after(limit, cursor), limit + 1);
        List<KnowledgeBase> page = found.subList(0, Math.min(limit, found.size()));
        return ResponseEntity.ok(new KnowledgeBaseList(page.stream().map(KnowledgeBasesController::shown).toList(),
                found.size() > limit ? page.getLast().externalId() : null));
    }

    /**
     * Assistants belong to another module, so one may be set to answer from it right after the look. Then it answers from
     * nothing there, as ADR-0007 has it.
     */
    @Override
    public ResponseEntity<Void> deleteKnowledgeBase(String knowledgeBase, @Nullable String engineVersion, @Nullable String traceparent,
            @Nullable String onBehalfOf) {
        String id = id(knowledgeBase);
        if (id.equals(KnowledgeBases.DEFAULT)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, KEPT_RULE);
        }
        List<String> using = assistants.answeringFrom(caller(), id);
        if (!using.isEmpty() && bases.find(caller(), id).isPresent()) {
            throw new InUse(using);
        }
        if (!bases.remove(caller(), id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return ResponseEntity.noContent().build();
    }

    /** A limit that is no whole number never reaches listKnowledgeBases, since Spring cannot make it an Integer. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Object> notAWholeNumber(MethodArgumentTypeMismatchException mismatch) {
        return Problems.response(HttpStatus.BAD_REQUEST.value(), HostIds.LIMIT_RULE, HttpHeaders.EMPTY);
    }

    @ExceptionHandler(Full.class)
    ResponseEntity<Object> full(Full full) {
        return Problems.response(HttpStatus.UNPROCESSABLE_CONTENT.value(), "knowledge_limit_exceeded", "The application has "
                + KnowledgeBases.MOST + " knowledge bases, as many as it may, so none was made", HttpHeaders.EMPTY);
    }

    @ExceptionHandler(InUse.class)
    ResponseEntity<Object> inUse(InUse inUse) {
        return Problems.response(HttpStatus.CONFLICT.value(), "knowledge_base_in_use", inUse.getMessage(), HttpHeaders.EMPTY);
    }

    private static aie.http.api.model.KnowledgeBase shown(KnowledgeBase base) {
        return new aie.http.api.model.KnowledgeBase(base.externalId(), base.name(), base.createdAt().atOffset(ZoneOffset.UTC));
    }

    private String id(String knowledgeBase) {
        return HostIds.inPath(request, 3, "knowledge_base", knowledgeBase);
    }

    private static String name(@Nullable String name) {
        if (name == null || name.isBlank() || name.codePointCount(0, name.length()) > KnowledgeBases.MAX_NAME || name.indexOf('\0') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, NAME_RULE);
        }
        return name;
    }

    /** ApiKeyFilter has put the caller here before any /v1 request reaches a controller. */
    private Owner caller() {
        return Objects.requireNonNull((Owner) request.getAttribute(ApiKeyFilter.CALLER), "No caller on a /v1 request");
    }

    /** One knowledge base more than an application may have, for {@link #full}. It carries no stack. */
    private static final class Full extends RuntimeException {

        private static final long serialVersionUID = 1L;

        Full() {
            super(null, null, false, false);
        }
    }

    /** A knowledge base that assistants answer from, for {@link #inUse}. It carries no stack. */
    private static final class InUse extends RuntimeException {

        private static final long serialVersionUID = 1L;

        InUse(List<String> assistants) {
            super("It was not removed, as these assistants answer from it: " + String.join(", ", assistants), null, false, false);
        }
    }
}
