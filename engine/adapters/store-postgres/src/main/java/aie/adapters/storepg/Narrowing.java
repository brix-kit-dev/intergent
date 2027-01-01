package aie.adapters.storepg;

import aie.ports.DocumentFilter;
import aie.ports.SearchScope;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Narrows a search, in the table of words and in that of vectors alike, to the versions of documents that its
 * {@link SearchScope} has.
 *
 * <p>With IS TRUE, PostgreSQL lists these versions once and looks each piece up in the list. Without, it may go through all of
 * them for every piece, as it did before it had counted what was pushed: 10,000 pieces of as many documents then took half a
 * minute, and not 0.1 seconds.
 */
final class Narrowing {

    /**
     * What the asker may see now: of each document in some knowledge bases of the application the version that is published, if
     * its class is one of these, and every list of its readers has one of these in it. It has one list, its acl, and more only
     * while a newer version is still to come. PostgreSQL goes through all of them for every piece also when it expects a list
     * that its memory does not hold, which the grouping prevents, however many entries let the asker in.
     */
    private static final String SEEN = """
            ((document_id, version) IN (SELECT r.document_id, r.version FROM knowledge_readers r
                        WHERE r.tenant_id = ? AND r.application_id = ? AND r.knowledge_base_id = ANY (?) AND r.reader = ANY (?)
                            AND r.data_class = ANY (?)
                        GROUP BY r.document_id, r.version HAVING bit_or(r.lists) = max(r.all_lists))) IS TRUE""";
    /** What the host says fits. The filter is in a SELECT of its own, which PostgreSQL runs once, and so reads it once. */
    private static final String FITTING = """
            ((document_id, version) IN (SELECT v.document_id, v.version FROM knowledge_document_versions v
                        WHERE v.tenant_id = ? AND v.application_id = ? AND v.attributes @@ (SELECT ?::jsonpath))) IS TRUE""";

    private Narrowing() {
    }

    /** It needs {@link #arguments} in its place. */
    static String condition(SearchScope scope) {
        return scope.filter() == null ? SEEN : SEEN + " AND " + FITTING;
    }

    static List<Object> arguments(String tenantId, SearchScope scope) {
        List<Object> arguments = new ArrayList<>(List.of(tenantId, scope.applicationId(), scope.knowledgeBases(), scope.readers(),
                scope.dataClasses()));
        if (scope.filter() != null) {
            arguments.addAll(List.of(tenantId, scope.applicationId(), path(scope.filter())));
        }
        return arguments;
    }

    /**
     * The filter in PostgreSQL's language for JSON, as a path that is true of the attributes that fit. What is not there, or is of
     * another type than what it is compared with, is never true in it.
     */
    private static String path(DocumentFilter filter) {
        return switch (filter) {
            case DocumentFilter.All all -> joined(all.filters(), " && ");
            case DocumentFilter.Any any -> joined(any.filters(), " || ");
            case DocumentFilter.In in -> attribute(in.attribute(), in.values(), "==", " || ");
            case DocumentFilter.NotIn notIn -> attribute(notIn.attribute(), notIn.values(), "!=", " && ");
            case DocumentFilter.Ordered ordered -> attribute(ordered.attribute(), List.of(ordered.value()), switch (ordered.order()) {
                case AFTER -> ">";
                case AFTER_OR_SAME -> ">=";
                case BEFORE -> "<";
                case BEFORE_OR_SAME -> "<=";
            }, "");
        };
    }

    private static String joined(List<DocumentFilter> filters, String sign) {
        return filters.stream().map(Narrowing::path).collect(Collectors.joining(sign, "(", ")"));
    }

    /** Such as {@code exists($."year" ? (@ == 2025 || @ == 2026))}. */
    private static String attribute(String name, List<Object> values, String sign, String join) {
        return values.stream().map(value -> "@ " + sign + " " + written(value))
                .collect(Collectors.joining(join, "exists($." + quoted(name) + " ? (", "))"));
    }

    private static String written(Object value) {
        return switch (value) {
            case String text -> quoted(text);
            case BigDecimal number -> number.toPlainString();
            case Boolean flag -> flag.toString();
            default -> throw new IllegalArgumentException("An attribute is compared with a string, a number or a boolean");
        };
    }

    private static String quoted(String text) {
        return '"' + text.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }
}
