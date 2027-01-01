package aie.modules.knowledge.api;

import aie.core.gateway.api.Gateway;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.trust.api.DataClass;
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
     * As {@link #find(Owner, String, int)}, for a question that a model is to answer. The gateway's input check has let it
     * through, so it is not checked again (blueprint 9.1).
     *
     * <p>A question such as "how much is the large one?" says little without what was said before it (point 153). So it is
     * searched for twice, by itself and behind that, and what either finds counts the same. By itself it still finds what it
     * asks when it has nothing to do with what was said before.
     *
     * @param before what was said just before the question in its conversation, of the call's class at most, or empty
     * @param dataClass the class of the call that is to answer it, as far as it is known, and at least the application's
     *     default: no model gets the question that may not read that (blueprint 7.3)
     */
    List<Passage> find(Owner caller, Gateway.Checked question, String before, DataClass dataClass, int limit);

    /**
     * A piece of a document, and where it is from.
     *
     * @param url where people read the document, or null
     * @param locale the document's language, or null
     * @param version the document's version that it is from
     * @param dataClass the class the host gave the document
     */
    record Passage(String externalId, String title, String url, String locale, int version, String text, DataClass dataClass) {
    }
}
