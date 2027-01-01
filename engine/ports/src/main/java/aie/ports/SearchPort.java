package aie.ports;

import java.util.List;
import java.util.Set;

/**
 * Finds pieces of documents by the words they share with a question (blueprint 11.2). How texts are cut into words is the
 * index's own matter, the same for documents and questions.
 *
 * <p>It takes part in no transaction, as what is behind it may one day be no database. So the pieces of a version come into
 * the index before the version is published, and a search may find some of one that is not published yet, or no more: the
 * caller looks before it shows any. The index has the pieces of a version for as long as the version is kept, and looks up
 * which knowledge base a document is in. One outside the database would have to be told of both.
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
     * @param dataClass the name of its data class
     * @param acl who may see it, of whom each is one word
     */
    record Version(String applicationId, String documentId, long number, String title, String dataClass, List<String> acl) {

        public Version {
            acl = List.copyOf(acl);
        }
    }

    /**
     * What is asked. All of it narrows the search itself, so that what the asker may not see takes no place among the hits.
     *
     * @param knowledgeBases the engine's IDs of those whose documents are searched
     * @param reader who asks, as an acl names them
     * @param dataClasses the names of the data classes to search
     * @param without the versions to leave out, as the caller knows that they are not published
     * @param limit how many hits at most
     */
    record Question(String applicationId, List<String> knowledgeBases, String text, String reader, List<String> dataClasses,
            Set<Which> without, int limit) {

        public Question {
            knowledgeBases = List.copyOf(knowledgeBases);
            dataClasses = List.copyOf(dataClasses);
            without = Set.copyOf(without);
        }
    }

    /** Which version of which document. */
    record Which(String documentId, long version) {
    }

    /** @param position which piece of the version it is, from 1 */
    record Hit(String documentId, long version, long position) {
    }
}
