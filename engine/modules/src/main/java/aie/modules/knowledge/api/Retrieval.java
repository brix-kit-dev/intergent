package aie.modules.knowledge.api;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import java.util.List;

/** Finds what the documents of an application say on a question (blueprint 11.2). */
public interface Retrieval {

    /** How many passages one search returns at most. */
    int MAX_PASSAGES = 50;

    /**
     * The passages that fit the question best, the best first, by what it means and by its words. What comes closest in
     * meaning is among them, however little it has to do with the question. There are none in an application without
     * documents, nor when the meaning cannot be used and no word is found. They are of the caller's application alone, of
     * what everyone may see, and of data that a model which answers may read.
     *
     * <p>From here on the caller's log context holds the application's default data class under
     * {@code LogContext.DATA_CLASS}, until whoever runs the request clears it, as with {@code Answers}.
     *
     * @param limit how many at most, 1 to {@link #MAX_PASSAGES}
     */
    List<Passage> find(Owner caller, String question, int limit);

    /**
     * A piece of a document, and where it is from.
     *
     * @param url where people read the document, or null
     * @param locale the document's language, or null
     * @param version the document's version that it is from
     */
    record Passage(String externalId, String title, String url, String locale, int version, String text) {
    }
}
