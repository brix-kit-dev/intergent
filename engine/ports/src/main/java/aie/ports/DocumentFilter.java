package aie.ports;

import java.util.List;

/**
 * Which documents a search goes through, by the attributes that their hosts gave them (ADR-0007, rule 6). A document without
 * the attribute that is looked at does not fit, and nor does one where it is of another type than the values here, whatever is
 * asked of it. A value is a String, a BigDecimal or a Boolean. Strings are compared by the code points of their characters.
 */
public sealed interface DocumentFilter {

    /** Those that fit each of these. */
    record All(List<DocumentFilter> filters) implements DocumentFilter {

        public All {
            filters = List.copyOf(filters);
        }
    }

    /** Those that fit one of these or more. */
    record Any(List<DocumentFilter> filters) implements DocumentFilter {

        public Any {
            filters = List.copyOf(filters);
        }
    }

    /**
     * Those whose attribute is one of these.
     *
     * @param values one or more, all of one type
     */
    record In(String attribute, List<Object> values) implements DocumentFilter {

        public In {
            values = List.copyOf(values);
        }
    }

    /**
     * Those whose attribute is none of these.
     *
     * @param values one or more, all of one type
     */
    record NotIn(String attribute, List<Object> values) implements DocumentFilter {

        public NotIn {
            values = List.copyOf(values);
        }
    }

    /**
     * Those whose attribute comes before this or after it.
     *
     * @param value a string or a number
     */
    record Ordered(String attribute, Order order, Object value) implements DocumentFilter {
    }

    /** Where an attribute is, seen from what it is compared with. */
    enum Order { AFTER, AFTER_OR_SAME, BEFORE, BEFORE_OR_SAME }
}
