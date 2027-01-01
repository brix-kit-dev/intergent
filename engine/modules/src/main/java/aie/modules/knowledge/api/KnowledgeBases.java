package aie.modules.knowledge.api;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * What an application's documents are kept in, by the host's own IDs (ADR-0007, rule 5). A host makes a knowledge base before
 * it pushes anything into it, so that a slip in an address makes no new one. {@link #DEFAULT} alone is there from the start.
 */
public interface KnowledgeBases {

    /** The one that every application has. A search that names none goes through it alone. */
    String DEFAULT = "default";
    int MAX_NAME = 100;
    /** How many an application has at most, {@link #DEFAULT} among them (ADR-0007). */
    int MOST = 100;
    /** How many one search goes through at most (ADR-0007). */
    int MOST_SEARCHED = 10;

    /** Makes a knowledge base of the caller's application, or gives the one that has this ID another name. */
    Put put(Owner caller, String externalId, String name);

    /** The caller's application's knowledge base, or empty. */
    Optional<KnowledgeBase> find(Owner caller, String externalId);

    /** The first of these that the caller's application does not have, or empty when it has all. */
    Optional<String> missing(Owner caller, List<String> externalIds);

    /**
     * The caller's application's knowledge bases in the order of their IDs, compared byte by byte.
     *
     * @param after the ID behind which the list starts, or empty for all
     * @param limit how many at most
     */
    List<KnowledgeBase> list(Owner caller, String after, int limit);

    /**
     * Removes a knowledge base of the caller's application with all that is in it, and returns whether it was there. Nothing
     * finds any of it from then on, and its ID may name a new one. The worker deletes the documents a little later.
     *
     * @throws IllegalArgumentException for {@link #DEFAULT}, which every application keeps
     */
    boolean remove(Owner caller, String externalId);

    record KnowledgeBase(String externalId, String name, Instant createdAt) {
    }

    sealed interface Put {

        record Made(KnowledgeBase base) implements Put {
        }

        /** It was there. */
        record Named(KnowledgeBase base) implements Put {
        }

        /** The application has {@link #MOST} already, so none was made. */
        record OverLimit() implements Put {
        }
    }
}
