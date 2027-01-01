package aie.modules.knowledge.api;

import aie.core.gateway.api.Gateway;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.trust.api.DataClass;
import java.util.List;
import java.util.Map;

/** Finds what the documents of an application say on a question (blueprint 11.2). */
public interface Retrieval {

    /** How many passages one search returns at most. */
    int MAX_PASSAGES = 50;

    /**
     * The passages that fit the question best, the best first, by what it means and by its words. What comes closest in
     * meaning is among them, however little it has to do with the question. There are none in knowledge bases without
     * documents, nor when the meaning cannot be used and no word is found. They are of these knowledge bases of the caller's
     * application alone, of documents whose acl lets the one who asks in, and of data that a model which answers may read.
     *
     * <p>From here on the caller's log context holds the application's default data class under
     * {@code LogContext.DATA_CLASS}, until whoever runs the request clears it, as with {@code Answers}.
     *
     * @param knowledgeBases the host's IDs of those to search
     * @param externalUserId the host's ID of the user it asks for, who it says is that user, or null for nobody it knows, who
     *     sees what is for everyone
     * @param groups the host's IDs of the groups that this user is in now
     * @param filter which documents by their attributes, or null for all
     * @param limit how many at most, 1 to {@link #MAX_PASSAGES}
     */
    Result find(Owner caller, List<String> knowledgeBases, String externalUserId, List<String> groups, Filter filter, String question,
            int limit);

    /**
     * As {@link #find(Owner, List, String, List, Filter, String, int)}, for a question that a model is to answer. The gateway's
     * input check has let it through, so it is not checked again (blueprint 9.1). Nobody is there to be told of a knowledge
     * base that is gone, so it counts as one without documents (ADR-0007).
     *
     * <p>A question such as "how much is the large one?" says little without what was said before it (point 153). So it is
     * searched for twice, by itself and behind that, and what either finds counts the same. By itself it still finds what it
     * asks when it has nothing to do with what was said before.
     *
     * @param endUserId who asks, as tenancy's EndUsers gave it. One whom the host has not checked sees what is for everyone,
     *     whatever groups they come with (ADR-0007, rule 4)
     * @param filter which documents by their attributes, or null for all
     * @param before what was said just before the question in its conversation, of the call's class at most, or empty
     * @param dataClass the class of the call that is to answer it, as far as it is known, and at least the application's
     *     default: no model gets the question that may not read that (blueprint 7.3)
     */
    List<Passage> find(Owner caller, List<String> knowledgeBases, String endUserId, List<String> groups, Filter filter,
            Gateway.Checked question, String before, DataClass dataClass, int limit);

    sealed interface Result {

        record Found(List<Passage> passages) implements Result {

            public Found {
                passages = List.copyOf(passages);
            }
        }

        /**
         * The application has no such knowledge base, so nothing was searched.
         *
         * @param externalId the first of those that were named and are not there
         */
        record NoKnowledgeBase(String externalId) implements Result {
        }
    }

    /**
     * A piece of a document, and where it is from.
     *
     * @param knowledgeBase the host's ID of the one that the document is in
     * @param url where people read the document, or null
     * @param locale the document's language, or null
     * @param attributes the document's, as in {@link Documents.Document}, or none where a model is to answer, as it is not
     *     told them
     * @param version the document's version that it is from
     * @param dataClass the class the host gave the document
     */
    record Passage(String knowledgeBase, String externalId, String title, String url, String locale, Map<String, Object> attributes,
            int version, String text, DataClass dataClass) {
    }
}
