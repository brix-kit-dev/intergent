package aie.http;

import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.KnowledgeBases;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * The IDs that a host has given its assistants, knowledge bases and documents, as they stand in an address or a body, and the
 * lists in their order.
 */
final class HostIds {

    private static final int MAX_PAGE = 100;
    private static final String BASES_RULE = "knowledge_bases must be a list of 1 to " + KnowledgeBases.MOST_SEARCHED
            + " IDs of knowledge bases";
    private static final String ID_RULE = " must be 1 to 200 letters, digits or . _ : -, and neither . nor ..";
    static final String LIMIT_RULE = "limit must be a whole number from 1 to " + MAX_PAGE;

    private HostIds() {
    }

    /**
     * The ID behind which a page of a list begins, or empty for the first page. A cursor is the next_cursor of the page before:
     * the ID of the last one on it.
     */
    static String after(int limit, @Nullable String cursor) {
        if (limit < 1 || limit > MAX_PAGE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, LIMIT_RULE);
        }
        if (cursor != null && !Documents.EXTERNAL_ID.matcher(cursor).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "cursor must be a next_cursor of this list");
        }
        return cursor == null ? "" : cursor;
    }

    /**
     * An ID of the path, as the contract's ExternalAssistantId, ExternalKnowledgeBaseId and ExternalDocumentId allow it, checked
     * before anything is looked up. Spring takes what follows a semicolon for a parameter of the path and drops it, so {@code price;jp}
     * would name the same document as {@code price;cn}: the address as it came tells.
     *
     * @param part which part of the address it is, from 1, as in /1/2/3
     * @param name of the parameter
     */
    static String inPath(HttpServletRequest request, int part, String name, String id) {
        if (!Documents.EXTERNAL_ID.matcher(id).matches() || request.getRequestURI().split("/", -1)[part].indexOf(';') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name + ID_RULE);
        }
        return id;
    }

    /** An ID that a body names, by the same rule as {@link #inPath}. */
    static String inBody(String name, String id) {
        if (!Documents.EXTERNAL_ID.matcher(id).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name + ID_RULE);
        }
        return id;
    }

    /** Those that a body names in knowledge_bases. One that is named twice counts once. */
    static List<String> knowledgeBases(@Nullable List<@Nullable String> named) {
        if (named == null || named.isEmpty() || named.size() > KnowledgeBases.MOST_SEARCHED
                || named.stream().anyMatch(id -> id == null || !Documents.EXTERNAL_ID.matcher(id).matches())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, BASES_RULE);
        }
        return named.stream().distinct().toList();
    }

    static String noKnowledgeBase(String externalId) {
        return "There is no knowledge base " + externalId;
    }
}
