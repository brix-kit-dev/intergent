package aie.ports;

import java.util.List;

/**
 * Finds pieces of documents by the words they share with a question (blueprint 11.2). How texts are cut into words is the
 * index's own matter, the same for documents and questions.
 *
 * <p>It takes part in no transaction, as what is behind it may one day be no database. So the pieces of a version come into
 * the index before the version is published, and nobody may see it until then. What a search finds may be gone a moment later,
 * or no longer for whoever asked: the caller looks before it shows any. The index has the pieces of a version for as long as
 * the version is kept, and looks up who may see it: which knowledge base it is in, its class and whom its acl names. One
 * outside the database would have to be told of all that.
 */
public interface SearchPort {

    /**
     * Takes the pieces of a version in, in place of what the index has of it.
     *
     * @throws DatabaseException when they could not be taken in, also since the version is there no more
     */
    void add(String tenantId, Version version, List<String> pieces);

    /**
     * The pieces of one application that share a word with the question, or whose document's title does, and that the asker
     * may see, the best first.
     */
    List<Hit> find(String tenantId, Question question);

    /**
     * A version of a document.
     *
     * @param title of the document, whose words count for each of its pieces, and for more than the piece's own
     */
    record Version(String applicationId, String documentId, long number, String title) {
    }

    /**
     * What is asked. All of it narrows the search itself, so that what the asker may not see takes no place among the hits.
     *
     * @param knowledgeBases the engine's IDs of those whose documents are searched
     * @param readers who asks: every entry of an acl that lets them in
     * @param dataClasses the names of the data classes to search
     * @param limit how many hits at most
     */
    record Question(String applicationId, List<String> knowledgeBases, String text, List<String> readers, List<String> dataClasses,
            int limit) {

        public Question {
            knowledgeBases = List.copyOf(knowledgeBases);
            readers = List.copyOf(readers);
            dataClasses = List.copyOf(dataClasses);
        }
    }

    /** @param position which piece of the version it is, from 1 */
    record Hit(String documentId, long version, long position) {
    }
}
