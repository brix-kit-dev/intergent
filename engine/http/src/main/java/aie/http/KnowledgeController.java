package aie.http;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.trust.api.DataClass;
import aie.http.api.KnowledgeApi;
import aie.http.api.model.DocumentList;
import aie.http.api.model.KnowledgeUsage;
import aie.http.api.model.KnowledgeUsagePieces;
import aie.http.api.model.PatchDocumentRequest;
import aie.http.api.model.PutDocumentRequest;
import aie.http.api.model.RetrieveRequest;
import aie.http.api.model.RetrieveResponse;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.Documents.Change;
import aie.modules.knowledge.api.Documents.Content;
import aie.modules.knowledge.api.Documents.Document;
import aie.modules.knowledge.api.Documents.Pushed;
import aie.modules.knowledge.api.Filter;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.modules.knowledge.api.PageReader;
import aie.modules.knowledge.api.Retrieval;
import aie.modules.knowledge.api.Retrieval.Passage;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
 * The knowledge operations of the contract (points 144 to 146, ADR-0006): a host pushes the documents that answers draw on
 * into its knowledge bases, by its own IDs, and searches them. Server keys only, as the contract's x-callers say (S-10); with On-Behalf-Of, the
 * documents are those of the lower tenant's application the key acts as.
 */
@RestController
class KnowledgeController implements KnowledgeApi {

    private static final String BASES_RULE = "knowledge_bases must be a list of 1 to " + KnowledgeBases.MOST_SEARCHED
            + " IDs of knowledge bases";
    private static final String URL_RULE = "url must be an http or https address of at most " + Documents.MAX_URL + " characters";
    private static final String ACL_RULE = "acl must say who may see the document, in a list of 1 to " + Documents.MAX_READERS
            + " entries, such as [\"" + Documents.PUBLIC + "\"]";
    private static final String READER_RULE = "each entry of acl must be public, or user: or group: followed by an ID of 1 to "
            + SessionRequests.MAX_EXTERNAL_ID + " characters";

    private static final Change NOTHING = new Change(null, null, null, null, null);

    /** How many passages a search returns when it does not say. */
    private static final int PASSAGES = 10;
    /** A question is a sentence or two, and all that is searched for is in its first words. */
    private static final int MAX_QUERY = 2_000;

    private final KnowledgeBases bases;
    private final Documents documents;
    private final Retrieval retrieval;
    private final PageReader pages;
    private final SentMessagesFilter sent;
    private final HttpServletRequest request;

    KnowledgeController(KnowledgeBases bases, Documents documents, Retrieval retrieval, PageReader pages, SentMessagesFilter sent,
            HttpServletRequest request) {
        this.bases = bases;
        this.documents = documents;
        this.retrieval = retrieval;
        this.pages = pages;
        this.sent = sent;
        this.request = request;
    }

    /** The document as it is kept: 202 while a job is to take it in, and 200 when its text was pushed before and is found. */
    @Override
    public ResponseEntity<aie.http.api.model.Document> putDocument(String knowledgeBase, String externalId, PutDocumentRequest body,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        String base = knowledgeBase(knowledgeBase);
        String id = externalId(externalId);
        Content content = new Content(title(body.getTitle()), text(body.getContent(), body.getFormat()), url(body.getUrl()),
                SessionRequests.locale(body.getLocale()), dataClass(body.getDataClass()), acl(body.getAcl()),
                AttributeRequests.attributes(body.getAttributes()));
        sent.hold(request, content.text(), texts(content.acl(), content.attributes()));
        return switch (documents.push(caller(), base, id, content)) {
            case Pushed.Taken taken -> ResponseEntity.status(taken.document().isSearchable() ? HttpStatus.OK : HttpStatus.ACCEPTED)
                    .body(shown(taken.document()));
            case Pushed.NoKnowledgeBase none -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, noKnowledgeBase(base)
                    + ". Make it first");
            case Pushed.AboveCeiling refused -> throw new NotTaken("no_eligible_model", "The document is "
                    + refused.dataClass().wireName() + ", but the models that answer take data up to "
                    + refused.ceiling().wireName() + ", so nothing was kept");
            case Pushed.OverLimit refused -> throw new NotTaken("knowledge_limit_exceeded", "With this document the application would"
                    + " have about " + refused.pieces() + " pieces of text, and it may have " + Documents.MAX_PIECES
                    + ", so nothing was kept. Remove others first");
        };
    }

    /** What the body leaves out stays, and null is as if left out, as in every body: only another push takes something away. */
    @Override
    public ResponseEntity<aie.http.api.model.Document> patchDocument(String knowledgeBase, String externalId, PatchDocumentRequest body,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        String base = knowledgeBase(knowledgeBase);
        String id = externalId(externalId);
        Change change = new Change(url(body.getUrl()), SessionRequests.locale(body.getLocale()), dataClass(body.getDataClass()),
                body.getAcl() == null ? null : acl(body.getAcl()),
                body.getAttributes() == null ? null : AttributeRequests.attributes(body.getAttributes()));
        if (change.equals(NOTHING)) {
            throw refused("the body must have at least one of acl, attributes, data_class, url and locale");
        }
        sent.hold(request, "", texts(change.acl(), change.attributes()));
        return documents.change(caller(), base, id, change).map(document -> ResponseEntity.ok(shown(document)))
                .orElseThrow(() -> notIn(base));
    }

    @Override
    public ResponseEntity<aie.http.api.model.Document> getDocument(String knowledgeBase, String externalId,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        String base = knowledgeBase(knowledgeBase);
        Document found = documents.find(caller(), base, externalId(externalId)).orElseThrow(() -> notIn(base));
        sent.hold(request, 1, texts(found));
        return ResponseEntity.ok(shown(found));
    }

    @Override
    public ResponseEntity<DocumentList> listDocuments(String knowledgeBase, Integer limit, @Nullable String cursor,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        String base = knowledgeBase(knowledgeBase);
        List<Document> found = documents.list(caller(), base, HostIds.after(limit, cursor), limit + 1)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, noKnowledgeBase(base)));
        sent.hold(request, found.size(), found.stream().flatMap(KnowledgeController::texts));
        List<Document> page = found.subList(0, Math.min(limit, found.size()));
        return ResponseEntity.ok(new DocumentList(page.stream().map(KnowledgeController::shown).toList(),
                found.size() > limit ? page.getLast().externalId() : null));
    }

    @Override
    public ResponseEntity<KnowledgeUsage> getKnowledgeUsage(@Nullable String engineVersion, @Nullable String traceparent,
            @Nullable String onBehalfOf) {
        return ResponseEntity.ok(new KnowledgeUsage(new KnowledgeUsagePieces(Math.toIntExact(documents.pieces(caller())),
                Documents.MAX_PIECES)));
    }

    @Override
    public ResponseEntity<Void> deleteDocument(String knowledgeBase, String externalId, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        String base = knowledgeBase(knowledgeBase);
        if (!documents.remove(caller(), base, externalId(externalId))) {
            throw notIn(base);
        }
        return ResponseEntity.noContent().build();
    }

    /** Who slipped in the name of a knowledge base is told so, and does not take it that the document is gone. */
    private ResponseStatusException notIn(String base) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, bases.find(caller(), base).isPresent() ? null : noKnowledgeBase(base));
    }

    /** It changes nothing, so an Idempotency-Key is passed by ({@link IdempotencyFilter}). */
    @Override
    public ResponseEntity<RetrieveResponse> retrieve(RetrieveRequest body, @Nullable String idempotencyKey, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        String query = body.getQuery();
        if (query == null || query.isBlank() || query.codePointCount(0, query.length()) > MAX_QUERY) {
            throw refused("query must have 1 to " + MAX_QUERY + " characters, and not spaces alone");
        }
        int limit = body.getLimit() == null ? PASSAGES : body.getLimit();
        if (limit < 1 || limit > Retrieval.MAX_PASSAGES) {
            throw refused("limit must be 1 to " + Retrieval.MAX_PASSAGES);
        }
        String user = body.getExternalUserId() == null ? null : SessionRequests.externalUserId(body.getExternalUserId());
        List<String> groups = SessionRequests.groups(body.getGroups());
        if (user == null && !groups.isEmpty()) {
            throw refused("groups needs external_user_id, the user who is in them");
        }
        Filter filter = AttributeRequests.filter(body.getFilter());
        sent.hold(request, query, Stream.concat(groups.stream(), AttributeRequests.texts(filter)).toList());
        return switch (retrieval.find(caller(), searched(body.getKnowledgeBases()), user, groups, filter, withoutNul("query", query),
                limit)) {
            case Retrieval.Result.NoKnowledgeBase none -> throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    noKnowledgeBase(none.externalId()));
            case Retrieval.Result.Found found -> {
                sent.holdPassages(request, found.passages());
                yield ResponseEntity.ok(new RetrieveResponse(found.passages().stream().map(KnowledgeController::shown).toList()));
            }
        };
    }

    /** Those that a search names, or the default one. One that is named twice is searched once. */
    private static List<String> searched(@Nullable List<String> named) {
        if (named == null) {
            return List.of(KnowledgeBases.DEFAULT);
        }
        if (named.isEmpty() || named.size() > KnowledgeBases.MOST_SEARCHED
                || named.stream().anyMatch(id -> id == null || !Documents.EXTERNAL_ID.matcher(id).matches())) {
            throw refused(BASES_RULE);
        }
        return named.stream().distinct().toList();
    }

    private static String noKnowledgeBase(String externalId) {
        return "There is no knowledge base " + externalId;
    }

    private static aie.http.api.model.Passage shown(Passage passage) {
        return new aie.http.api.model.Passage(passage.knowledgeBase(), passage.externalId(), passage.title(), passage.attributes(),
                passage.version(), passage.text())
                .url(passage.url() == null ? null : URI.create(passage.url()))
                .locale(passage.locale());
    }

    /** A limit that is no whole number never reaches listDocuments, since Spring cannot make it an Integer. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Object> notAWholeNumber(MethodArgumentTypeMismatchException mismatch) {
        return Problems.response(HttpStatus.BAD_REQUEST.value(), HostIds.LIMIT_RULE, HttpHeaders.EMPTY);
    }

    @ExceptionHandler(NotTaken.class)
    ResponseEntity<Object> notTaken(NotTaken refused) {
        return Problems.response(HttpStatus.UNPROCESSABLE_CONTENT.value(), refused.code, refused.getMessage(),
                HttpHeaders.EMPTY);
    }

    /** What is said of a document beside its text, which may take some 80 KB. */
    private static List<String> texts(@Nullable List<String> acl, @Nullable Map<String, Object> attributes) {
        return Stream.concat(acl == null ? Stream.empty() : acl.stream(),
                attributes == null ? Stream.empty() : AttributeRequests.texts(attributes)).toList();
    }

    /** What a document holds in memory besides what every one has. */
    private static Stream<String> texts(Document document) {
        return Stream.concat(Stream.of(document.title(), document.url() == null ? "" : document.url()),
                texts(document.acl(), document.attributes()).stream());
    }

    private static aie.http.api.model.Document shown(Document document) {
        return new aie.http.api.model.Document(document.knowledgeBase(), document.externalId(), document.title(),
                document.dataClass().wireName(), document.acl(), document.attributes(), document.version(), document.searchableVersion(),
                document.pieces(), document.jobId(),
                document.createdAt().atOffset(ZoneOffset.UTC), document.updatedAt().atOffset(ZoneOffset.UTC))
                .url(document.url() == null ? null : URI.create(document.url()))
                .locale(document.locale());
    }

    private String knowledgeBase(String id) {
        return HostIds.inPath(request, 3, "knowledge_base", id);
    }

    private String externalId(String id) {
        return HostIds.inPath(request, 5, "external_id", id);
    }

    private static String title(@Nullable String title) {
        if (title == null || title.isBlank() || title.codePointCount(0, title.length()) > Documents.MAX_TITLE) {
            throw refused("title must have 1 to " + Documents.MAX_TITLE + " characters, and not spaces alone");
        }
        return withoutNul("title", title);
    }

    /** Text and Markdown as they came, and of a page its text. */
    private String text(@Nullable String content, PutDocumentRequest.@Nullable FormatEnum format) {
        if (content == null || content.isBlank()) {
            throw refused("content must have at least 1 character, and not spaces alone");
        }
        String text = withoutNul("content", content);
        if (format != PutDocumentRequest.FormatEnum.HTML) {
            return text;
        }
        String read = pages.read(text);
        if (read.isEmpty()) {
            throw refused("content is a page without text, as one that a script fills in the browser. Push what it shows");
        }
        return read;
    }

    private static String withoutNul(String field, String value) {
        if (value.indexOf('\0') >= 0) {
            throw refused(field + " cannot hold a NUL character");
        }
        return value;
    }

    /** A visitor's browser will follow it, so it can be no javascript: or data: address. */
    private static @Nullable String url(@Nullable String url) {
        if (url == null) {
            return null;
        }
        try {
            URI address = new URI(url);
            boolean web = "https".equalsIgnoreCase(address.getScheme()) || "http".equalsIgnoreCase(address.getScheme());
            if (web && address.getRawAuthority() != null && url.length() <= Documents.MAX_URL) {
                return url;
            }
        } catch (URISyntaxException notAnAddress) {
            // Refused below, with the rule.
        }
        throw refused(URL_RULE);
    }

    private static @Nullable DataClass dataClass(PutDocumentRequest.@Nullable DataClassEnum named) {
        return named == null ? null : DataClass.fromWireName(named.getValue()).orElseThrow();
    }

    private static @Nullable DataClass dataClass(PatchDocumentRequest.@Nullable DataClassEnum named) {
        return named == null ? null : DataClass.fromWireName(named.getValue()).orElseThrow();
    }

    /** It has no default, so that nothing is public because somebody forgot to say who may see it (ADR-0007, rule 2). */
    private static List<String> acl(@Nullable List<@Nullable String> acl) {
        if (acl == null || acl.isEmpty() || acl.size() > Documents.MAX_READERS) {
            throw refused(ACL_RULE);
        }
        for (String reader : acl) {
            if (reader == null || !Documents.READER.matcher(reader).matches()) {
                throw refused(READER_RULE);
            }
            withoutNul("acl", reader);
        }
        return acl;
    }

    private static ResponseStatusException refused(String rule) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, rule);
    }

    /** ApiKeyFilter has put the caller here before any /v1 request reaches a controller. */
    private Owner caller() {
        return Objects.requireNonNull((Owner) request.getAttribute(ApiKeyFilter.CALLER), "No caller on a /v1 request");
    }

    /** A document that the engine does not take, for {@link #notTaken}. It carries no stack. */
    private static final class NotTaken extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String code;

        NotTaken(String code, String detail) {
            super(detail, null, false, false);
            this.code = code;
        }
    }
}
