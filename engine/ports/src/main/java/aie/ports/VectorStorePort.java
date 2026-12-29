package aie.ports;

import java.util.List;

/**
 * Keeps the vectors of the pieces of documents, by which a search finds what means the same in other words (blueprint
 * 11.2). The vectors of one space say nothing about those of another, so each is kept with its space's name (blueprint
 * 8.8).
 *
 * <p>It takes part in no transaction, as {@link SearchPort} says of itself, and has the vectors of a version for as long as
 * the version is kept.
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
    long last(String tenantId, String documentId, long version, String space);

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
