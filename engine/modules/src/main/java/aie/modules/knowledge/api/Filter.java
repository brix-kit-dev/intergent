package aie.modules.knowledge.api;

import java.util.List;

/**
 * Narrows a search to documents by their attributes (ADR-0007, rule 6), as the contract's Filter says it. It keeps nobody from
 * seeing a document, as only an acl does.
 */
public sealed interface Filter {

    /** How many values a filter compares with at most, those of all its parts together. */
    int MAX_COMPARED = 100;
    /** How many {@link All} and {@link Any} it has at most, and so how deep they may stand in each other. */
    int MAX_JOINED = 100;

    /** Documents that fit each of these, of which there is one at least. */
    record All(List<Filter> filters) implements Filter {

        public All {
            filters = List.copyOf(filters);
        }
    }

    /** Documents that fit one of these or more. There is one at least. */
    record Any(List<Filter> filters) implements Filter {

        public Any {
            filters = List.copyOf(filters);
        }
    }

    /**
     * Documents whose attribute stands so to these values. One without the attribute does not, and nor does one where it is of
     * another type.
     *
     * @param values of one type, as in {@link Documents.Content}: one, or for IN and NIN one or more. Booleans only go with EQ
     *     and NE
     */
    record Compared(Comparison comparison, String attribute, List<Object> values) implements Filter {

        public Compared {
            values = List.copyOf(values);
        }
    }

    /** As the contract names them. */
    enum Comparison { EQ, NE, GT, GTE, LT, LTE, IN, NIN }
}
