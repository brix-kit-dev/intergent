package aie.ports;

import aie.ports.SearchPort.Hit;
import aie.ports.SearchPort.Which;
import java.util.List;
import java.util.Set;

/**
 * Keeps the vectors of the pieces of documents, by which a search finds what means the same in other words (blueprint
 * 11.2). The vectors of one space say nothing about those of another, so each is kept with its space's name (blueprint
 * 8.8).
 *
 * <p>It takes part in no transaction, as {@link SearchPort} says of itself, has the vectors of a version for as long as the
 * version is kept, and looks up which knowledge base a document is in.
 */
public interface VectorStorePort {

    /**
     * Takes in the vectors of some pieces of a version that follow one another. Those that it has stay as they are.
     *
     * @param first the position of the first of these pieces, from 1
     * @param vectors one for each piece, in their order
     * @throws DatabaseException when they could not be taken in, also since the version is there no more
     */
    void add(String tenantId, Version version, String space, long first, List<float[]> vectors);

    /**
     * The position of the last piece of the version that has a vector in the space, or 0. All before it have theirs too, as
     * long as they are added in their order.
     */
    long last(String tenantId, Version version, String space);

    /**
     * The pieces of one application that the asker may see whose vectors are the closest to the question's, by the angle
     * between them, the closest first. There is always a closest one, however little it has to do with the question.
     */
    List<Hit> find(String tenantId, Question question);

    /**
     * What is asked. All of it narrows the search itself, so that what the asker may not see takes no place among the hits.
     *
     * @param knowledgeBases the engine's IDs of those whose documents are searched
     * @param space the space of the question's vector, the only one that is searched
     * @param reader who asks, as an acl names them
     * @param dataClasses the names of the data classes to search
     * @param without the versions to leave out, as the caller knows that they are not published
     * @param limit how many hits at most
     */
    record Question(String applicationId, List<String> knowledgeBases, String space, float[] vector, String reader,
            List<String> dataClasses, Set<Which> without, int limit) {

        public Question {
            knowledgeBases = List.copyOf(knowledgeBases);
            dataClasses = List.copyOf(dataClasses);
            without = Set.copyOf(without);
        }
    }

    /**
     * A version of a document.
     *
     * @param dataClass the name of its data class
     * @param acl who may see it, of whom each is one word
     */
    record Version(String applicationId, String documentId, long number, String dataClass, List<String> acl) {

        public Version {
            acl = List.copyOf(acl);
        }
    }
}
