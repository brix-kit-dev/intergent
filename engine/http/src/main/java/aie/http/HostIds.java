package aie.http;

import aie.modules.knowledge.api.Documents;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** The IDs that a host has given its knowledge bases and documents, as they stand in an address, and the lists in their order. */
final class HostIds {

    private static final int MAX_PAGE = 100;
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
     * An ID of the path, as the contract's ExternalKnowledgeBaseId and ExternalDocumentId allow it, checked before anything
     * is looked up. Spring takes what follows a semicolon for a parameter of the path and drops it, so {@code price;jp}
     * would name the same document as {@code price;cn}: the address as it came tells.
     *
     * @param part which part of the address it is, from 1, as in /1/2/3
     * @param name of the parameter
     */
    static String inPath(HttpServletRequest request, int part, String name, String id) {
        if (!Documents.EXTERNAL_ID.matcher(id).matches() || request.getRequestURI().split("/", -1)[part].indexOf(';') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name
                    + " must be 1 to 200 letters, digits or . _ : -, and neither . nor ..");
        }
        return id;
    }
}
