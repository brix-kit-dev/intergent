package aie.modules.conversation.api;

import aie.core.tenancy.api.Acl;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.modules.knowledge.api.Filter;
import aie.modules.knowledge.api.KnowledgeBases;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Who answers an application's end users, by the host's own IDs, such as one assistant for its customers and one for its staff
 * (ADR-0007, rule 9). The host sets what each answers from and whom it is for, which counts from the next question on.
 */
public interface Assistants {

    /** The one that every application has from the start, for conversations that name none. */
    String DEFAULT = "default";
    /** What {@link #DEFAULT} is until the host sets it. */
    Settings DEFAULT_SETTINGS = new Settings(List.of(KnowledgeBases.DEFAULT), null, List.of(Acl.PUBLIC));
    /** How many one application has at most, {@link #DEFAULT} among them. */
    int MOST = 20;

    /** Makes an assistant of the caller's application, or sets the one that has this ID anew, the whole of it each time. */
    Put put(Owner caller, String externalId, Settings settings);

    /** The caller's application's assistant, or empty. */
    Optional<Assistant> find(Owner caller, String externalId);

    /**
     * The caller's application's assistants in the order of their IDs, compared byte by byte.
     *
     * @param after the ID behind which the list starts, or empty for all
     * @param limit how many at most
     */
    List<Assistant> list(Owner caller, String after, int limit);

    /**
     * Removes an assistant of the caller's application, and returns whether it was there. Its conversations stay, and can go on
     * once there is one with its ID again.
     *
     * @throws IllegalArgumentException for {@link #DEFAULT}, which every application keeps
     */
    boolean remove(Owner caller, String externalId);

    /** The IDs of the caller's application's assistants that are set to answer from this knowledge base, in their order. */
    List<String> answeringFrom(Owner caller, String knowledgeBase);

    /**
     * What an assistant is set to, for an end user who is in these groups now. It is empty when the application has none of
     * this ID, and when its acl does not let them in. Nobody is told which of the two, so that no one learns of an assistant
     * that is not for them.
     *
     * @param endUserId as tenancy's EndUsers gave it
     */
    Optional<Settings> open(Owner caller, String externalId, String endUserId, List<String> groups);

    record Assistant(String externalId, Settings settings, Instant createdAt, Instant updatedAt) {
    }

    /**
     * @param knowledgeBases the host's IDs of those it answers from, 1 to {@link KnowledgeBases#MOST_SEARCHED}, each once. One
     *     that is gone counts as empty
     * @param filter which of their documents, or null for all
     * @param acl whom it is for, as {@link Acl} says it, in one order and without repeats. What it tells them is still only what
     *     each document's own acl lets them see
     */
    record Settings(List<String> knowledgeBases, Filter filter, List<String> acl) {

        public Settings {
            knowledgeBases = knowledgeBases.stream().distinct().toList();
            acl = acl.stream().distinct().sorted().toList();
        }
    }

    sealed interface Put {

        record Made(Assistant assistant) implements Put {
        }

        /** It was there. */
        record Changed(Assistant assistant) implements Put {
        }

        /**
         * The application has no such knowledge base, so nothing was changed.
         *
         * @param externalId the first of those that were named and are not there
         */
        record NoKnowledgeBase(String externalId) implements Put {
        }

        /** The application has {@link #MOST} already, so none was made. */
        record OverLimit() implements Put {
        }
    }
}
