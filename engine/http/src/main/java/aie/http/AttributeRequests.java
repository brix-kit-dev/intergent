package aie.http;

import aie.http.api.model.Filter.TypeEnum;
import aie.http.api.model.KeptFilter;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.Filter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * The attributes of documents in request bodies, and the filters over them, as the contract's Attributes and Filter allow them
 * (ADR-0007, rule 6). A value may be of several types there, which leaves it open in the generated models, so its type is checked
 * here too. Each refusal names the place as {@link UnreadableBodies} does.
 */
final class AttributeRequests {

    private static final String TEXT = "a string of at most " + Documents.MAX_ATTRIBUTE_TEXT + " characters";
    private static final String TYPES = Arrays.stream(TypeEnum.values()).map(TypeEnum::getValue).collect(Collectors.joining(", "));

    private AttributeRequests() {
    }

    /** As the engine keeps them, or none without any. */
    static Map<String, Object> attributes(@Nullable Map<String, @Nullable Object> sent) {
        if (sent == null) {
            return Map.of();
        }
        if (sent.size() > Documents.MAX_ATTRIBUTES) {
            throw refused("attributes may have at most " + Documents.MAX_ATTRIBUTES + " entries");
        }
        Map<String, Object> attributes = new HashMap<>();
        sent.forEach((name, value) -> attributes.put(name("each name in attributes", name), value("each value in attributes", value, true)));
        return attributes;
    }

    /** Null without one. */
    static @Nullable Filter filter(aie.http.api.model.@Nullable Filter sent) {
        return sent == null ? null : new Parts().filter("filter", sent);
    }

    /** As the contract has it. */
    static KeptFilter shown(Filter filter) {
        return switch (filter) {
            case Filter.All all -> new KeptFilter(TypeEnum.AND.getValue()).filters(shown(all.filters()));
            case Filter.Any any -> new KeptFilter(TypeEnum.OR.getValue()).filters(shown(any.filters()));
            case Filter.Compared compared -> new KeptFilter(TypeEnum.valueOf(compared.comparison().name()).getValue())
                    .key(compared.attribute()).value(switch (compared.comparison()) {
                        case IN, NIN -> compared.values();
                        case EQ, NE, GT, GTE, LT, LTE -> compared.values().getFirst();
                    });
        };
    }

    private static List<KeptFilter> shown(List<Filter> filters) {
        return filters.stream().map(AttributeRequests::shown).toList();
    }

    /** Takes a filter part by part, no further than to the first that is too many, however many more a body has room for. */
    private static final class Parts {

        private int joined;
        private int compared;

        private Filter filter(String at, aie.http.api.model.@Nullable Filter sent) {
            if (sent == null) {
                throw refused(at + " must be an object");
            }
            return switch (sent.getType()) {
                case null -> throw refused(at + ".type must be one of: " + TYPES);
                case AND -> new Filter.All(joined(at, sent));
                case OR -> new Filter.Any(joined(at, sent));
                case EQ, NE, GT, GTE, LT, LTE, IN, NIN -> compared(at, sent);
            };
        }

        private List<Filter> joined(String at, aie.http.api.model.Filter sent) {
            if (++joined > Filter.MAX_JOINED) {
                throw refused("filter may have at most " + Filter.MAX_JOINED + " parts of the types and, or in all");
            }
            if (sent.getKey() != null || sent.getValue() != null) {
                throw refused(at + " of the type " + sent.getType() + " takes no key and no value");
            }
            if (sent.getFilters() == null || sent.getFilters().isEmpty()) {
                throw refused(at + ".filters must have at least 1 entry");
            }
            List<Filter> filters = new ArrayList<>();
            for (aie.http.api.model.Filter each : sent.getFilters()) {
                filters.add(filter(at + ".filters[" + filters.size() + "]", each));
            }
            return filters;
        }

        private Filter compared(String at, aie.http.api.model.Filter sent) {
            if (sent.getFilters() != null) {
                throw refused(at + " of the type " + sent.getType() + " takes no filters");
            }
            String attribute = name(at + ".key", sent.getKey());
            Filter.Comparison comparison = Filter.Comparison.valueOf(sent.getType().name());
            return new Filter.Compared(comparison, attribute, switch (comparison) {
                case EQ, NE -> List.of(compared(at + ".value", sent.getValue(), true));
                case GT, GTE, LT, LTE -> List.of(compared(at + ".value", sent.getValue(), false));
                case IN, NIN -> values(at + ".value", sent.getValue());
            });
        }

        private List<Object> values(String at, @Nullable Object sent) {
            if (!(sent instanceof List<?> list) || list.isEmpty()) {
                throw refused(at + " must be a list with at least 1 entry");
            }
            List<Object> values = new ArrayList<>();
            for (Object each : list) {
                values.add(compared(at + "[" + values.size() + "]", each, false));
            }
            if (values.stream().map(Object::getClass).distinct().count() > 1) {
                throw refused(at + " must be a list of strings alone or of numbers alone");
            }
            return values;
        }

        private Object compared(String at, @Nullable Object sent, boolean flags) {
            if (++compared > Filter.MAX_COMPARED) {
                throw refused("filter may compare with at most " + Filter.MAX_COMPARED + " values in all");
            }
            return value(at, sent, flags);
        }
    }

    private static String name(String at, @Nullable String name) {
        if (name == null || name.isEmpty() || name.codePointCount(0, name.length()) > Documents.MAX_ATTRIBUTE_NAME) {
            throw refused(at + " must have 1 to " + Documents.MAX_ATTRIBUTE_NAME + " characters");
        }
        // StrictBodies sees to this in every string but the names in an object.
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(name)) {
            throw refused(at + " cannot hold half of a surrogate pair");
        }
        return withoutNul(at, name);
    }

    /** A String, a BigDecimal or, where flags may stand, a Boolean. */
    private static Object value(String at, @Nullable Object sent, boolean flags) {
        return switch (sent) {
            case String text when text.codePointCount(0, text.length()) <= Documents.MAX_ATTRIBUTE_TEXT -> withoutNul(at, text);
            case Double number when number.isInfinite() -> throw refused(at + " is out of range");
            case Number number -> new BigDecimal(number.toString());
            case Boolean flag when flags -> flag;
            case null, default -> throw refused(at + " must be " + TEXT + (flags ? ", a number, or true or false" : " or a number"));
        };
    }

    private static String withoutNul(String at, String text) {
        if (text.indexOf('\0') >= 0) {
            throw refused(at + " cannot hold a NUL character");
        }
        return text;
    }

    /** What a filter holds in memory, as a text for each of its parts, for {@link SentMessagesFilter}. None without one. */
    static Stream<String> texts(@Nullable Filter filter) {
        return switch (filter) {
            case null -> Stream.empty();
            case Filter.All all -> joined(all.filters());
            case Filter.Any any -> joined(any.filters());
            case Filter.Compared compared -> Stream.concat(Stream.of(compared.attribute()), compared.values().stream().map(Object::toString));
        };
    }

    private static Stream<String> joined(List<Filter> filters) {
        return Stream.concat(Stream.of(""), filters.stream().flatMap(AttributeRequests::texts));
    }

    /** As of a filter. */
    static Stream<String> texts(Map<String, Object> attributes) {
        return Stream.concat(attributes.keySet().stream(), attributes.values().stream().map(Object::toString));
    }

    private static ResponseStatusException refused(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }
}
