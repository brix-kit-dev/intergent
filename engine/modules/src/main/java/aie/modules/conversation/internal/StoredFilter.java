package aie.modules.conversation.internal;

import aie.modules.knowledge.api.Filter;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * A filter as an assistant's row keeps it, in a list of texts: each part says what it is, and how many follow that belong to
 * it. So {@code year >= 2026 and region in (jp, global)} is {@code and, 2, gte, year, 1, number, 2026, in, region, 2, string,
 * jp, string, global}. No filter is an empty list.
 */
final class StoredFilter {

    private static final String AND = "and";
    private static final String OR = "or";

    private StoredFilter() {
    }

    /** @param filter or null for none */
    static List<String> written(Filter filter) {
        List<String> parts = new ArrayList<>();
        if (filter != null) {
            write(filter, parts);
        }
        return parts;
    }

    /** What {@link #written} made, or null for none. */
    static Filter read(List<String> parts) {
        return parts.isEmpty() ? null : read(parts.iterator());
    }

    private static void write(Filter filter, List<String> parts) {
        switch (filter) {
            case Filter.All all -> write(AND, all.filters(), parts);
            case Filter.Any any -> write(OR, any.filters(), parts);
            case Filter.Compared compared -> {
                parts.addAll(List.of(compared.comparison().name().toLowerCase(Locale.ROOT), compared.attribute(),
                        String.valueOf(compared.values().size())));
                compared.values().forEach(value -> parts.addAll(List.of(type(value), value.toString())));
            }
        }
    }

    private static void write(String join, List<Filter> filters, List<String> parts) {
        parts.addAll(List.of(join, String.valueOf(filters.size())));
        filters.forEach(each -> write(each, parts));
    }

    private static Filter read(Iterator<String> parts) {
        String type = parts.next();
        return switch (type) {
            case AND -> new Filter.All(some(parts.next(), () -> read(parts)));
            case OR -> new Filter.Any(some(parts.next(), () -> read(parts)));
            default -> new Filter.Compared(Filter.Comparison.valueOf(type.toUpperCase(Locale.ROOT)), parts.next(),
                    some(parts.next(), () -> value(parts.next(), parts.next())));
        };
    }

    private static <T> List<T> some(String count, Supplier<T> next) {
        return IntStream.range(0, Integer.parseInt(count)).mapToObj(each -> next.get()).toList();
    }

    private static String type(Object value) {
        return switch (value) {
            case String text -> "string";
            case BigDecimal number -> "number";
            case Boolean flag -> "boolean";
            default -> throw new IllegalArgumentException("An attribute is a string, a number or a boolean");
        };
    }

    private static Object value(String type, String text) {
        return switch (type) {
            case "string" -> text;
            case "number" -> new BigDecimal(text);
            case "boolean" -> Boolean.valueOf(text);
            default -> throw new IllegalStateException("No attribute is a " + type);
        };
    }
}
