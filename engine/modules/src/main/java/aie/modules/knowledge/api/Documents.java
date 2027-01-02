package aie.modules.knowledge.api;

import aie.core.tenancy.api.Acl;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.trust.api.DataClass;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The documents that hosts push for answers to draw on, by the host's own IDs (ADR-0006). Each is in one of the application's
 * {@link KnowledgeBases}, and its ID is of that one alone (ADR-0007, rule 5).
 */
public interface Documents {

    /**
     * The host's ID of a document, or of a knowledge base. It stands in the address, so it holds no slash, and is no . or ..,
     * which mean another path.
     */
    Pattern EXTERNAL_ID = Pattern.compile("(?!\\.{1,2}$)[A-Za-z0-9._:-]{1,200}");
    int MAX_TITLE = 300;
    int MAX_URL = 2048;
    /** How many attributes a document has at most, and how many characters a name and a string among them (ADR-0007, rule 6). */
    int MAX_ATTRIBUTES = 16;
    int MAX_ATTRIBUTE_NAME = 64;
    int MAX_ATTRIBUTE_TEXT = 512;

    /** How many pieces the documents of one application have at most (ADR-0006), as a search looks at every one of them. */
    int MAX_PIECES = 10_000;

    /**
     * Takes a document, the whole of it each time, in place of the one the application pushed under this ID before. That one
     * is found until a worker has taken the new one in, by whoever may see both. The same title and text as before are not
     * taken in again, unless that failed: the rest is changed as {@link #change} does.
     */
    Pushed push(Owner caller, String knowledgeBase, String externalId, Content content);

    /**
     * Changes what the host says of a document, and not its text, so nothing is taken in again and it takes effect at once.
     * While the text that was pushed last is still to come, whoever may see the one before is only ever fewer: see ADR-0007,
     * rule 7.
     *
     * @return the document as it is now, or empty when there is none
     */
    Optional<Document> change(Owner caller, String knowledgeBase, String externalId, Change change);

    /** The caller's application's document as it was pushed last, without its text, or empty. */
    Optional<Document> find(Owner caller, String knowledgeBase, String externalId);

    /**
     * The documents in a knowledge base of the caller's application, whoever may see them, in the order of their IDs, compared
     * byte by byte.
     *
     * @param after the ID behind which the list starts, or empty for all
     * @param limit how many at most
     * @return empty when there is no such knowledge base
     */
    Optional<List<Document>> list(Owner caller, String knowledgeBase, String after, int limit);

    /** How many pieces the documents of the caller's application have, in all of its knowledge bases, of {@link #MAX_PIECES}. */
    long pieces(Owner caller);

    /**
     * Removes the caller's application's document: its texts and all that was made of them. Searches find nothing of it from
     * then on, and a job that is taking it in brings nothing back.
     *
     * @return whether there was one
     */
    boolean remove(Owner caller, String knowledgeBase, String externalId);

    /**
     * What a host pushes: a text, or an uploaded file that holds it ({@link UploadedFiles}).
     *
     * @param text the document's text, or null when it is in a file
     * @param fileId the file, or null when the text is here
     * @param url where people read it, or null
     * @param locale its language as a tag in standard form, or null
     * @param dataClass which models may read it (blueprint 7.3), or null for the application's default
     * @param acl who may see it: 1 to {@link Acl#MAX_ENTRIES} of what {@link Acl#ENTRY} allows, any of whom is let in. It is kept
     *     in one order and without repeats, so that the same list in another order is the same push.
     * @param attributes what the host says of it in its own terms, by which a {@link Filter} finds it: at most
     *     {@link #MAX_ATTRIBUTES}, each a String, a BigDecimal or a Boolean
     */
    record Content(String title, String text, String fileId, String url, String locale, DataClass dataClass, List<String> acl,
            Map<String, Object> attributes) {

        public Content {
            if ((text == null) == (fileId == null)) {
                throw new IllegalArgumentException("A document has its text or the file that holds it");
            }
            acl = inOneOrder(acl);
            attributes = inOneForm(attributes);
        }

        /** With its text. */
        public Content(String title, String text, String url, String locale, DataClass dataClass, List<String> acl,
                Map<String, Object> attributes) {
            this(title, text, null, url, locale, dataClass, acl, attributes);
        }
    }

    /**
     * What a host changes of a document. What is null stays as it is.
     *
     * @param acl as in {@link Content}
     * @param attributes as in {@link Content}, in place of all that were there
     */
    record Change(String url, String locale, DataClass dataClass, List<String> acl, Map<String, Object> attributes) {

        public Change {
            acl = acl == null ? null : inOneOrder(acl);
            attributes = attributes == null ? null : inOneForm(attributes);
        }
    }

    private static List<String> inOneOrder(List<String> acl) {
        return acl.stream().distinct().sorted().toList();
    }

    /** Sorted by name, and with every number written one way, so that attributes that say the same are equal. */
    private static Map<String, Object> inOneForm(Map<String, Object> attributes) {
        Map<String, Object> sorted = new TreeMap<>(attributes);
        sorted.replaceAll((name, value) -> value instanceof BigDecimal number ? inOneForm(number) : value);
        return Collections.unmodifiableMap(sorted);
    }

    private static BigDecimal inOneForm(BigDecimal number) {
        BigDecimal shortest = number.stripTrailingZeros();
        return shortest.scale() < 0 ? shortest.setScale(0) : shortest;
    }

    sealed interface Pushed {

        record Taken(Document document) implements Pushed {
        }

        /** The application has no such knowledge base, so nothing was kept. */
        record NoKnowledgeBase() implements Pushed {
        }

        /** The application has no such file, or another document has taken it, so nothing was kept. */
        record NoFile() implements Pushed {
        }

        /** No model that answers takes a class this high, so nothing was kept. Only a document that is new is refused for it. */
        record AboveCeiling(DataClass dataClass, DataClass ceiling) implements Pushed {
        }

        /**
         * The application would have more than {@link #MAX_PIECES} with this document, so nothing was kept.
         *
         * @param pieces how many it would have, about
         */
        record OverLimit(long pieces) implements Pushed {
        }
    }

    /**
     * A document as it stands.
     *
     * @param knowledgeBase the host's ID of the one it is in
     * @param version counts what was pushed under this ID, from 1, and from 1 again once the document was removed
     * @param searchableVersion the version that searches find, or null before the first was taken in
     * @param pieces how many pieces the latest version has, about, until it was taken in. Of a file nobody has read yet it is as
     *     many as the version before had, or 1
     * @param jobId the job that takes the latest version in
     * @param updatedAt when the latest version was pushed, or what the host says of it was changed after that
     * @param waitsForBudget whether a step that costs money, such as making its vectors, waits since the documents of the tenant
     *     have spent their part of the month's budget, or the whole of it is spent. Searches find the document meanwhile
     */
    record Document(String knowledgeBase, String externalId, String title, String url, String locale, DataClass dataClass,
            List<String> acl, Map<String, Object> attributes, int version, Integer searchableVersion, int pieces, String jobId,
            Instant createdAt, Instant updatedAt, boolean waitsForBudget) {

        public Document {
            attributes = inOneForm(attributes);
        }

        /** Whether searches find what was pushed last. */
        public boolean isSearchable() {
            return searchableVersion != null && searchableVersion == version;
        }
    }
}
