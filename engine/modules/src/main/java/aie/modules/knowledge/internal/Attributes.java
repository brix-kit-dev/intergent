package aie.modules.knowledge.internal;

import aie.ports.Row;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Writes and reads the attributes of a version. The database keeps them as one JSON object, which a search looks into. */
final class Attributes {

    /** The JSON object of some attributes. It takes the names, the types and the values of their {@link Columns}. */
    static final String OBJECT = """
            (SELECT coalesce(jsonb_object_agg(a.name, CASE a.type WHEN 'string' THEN to_jsonb(a.value) ELSE a.value::jsonb END), '{}')
                        FROM unnest(?, ?, ?) AS a (name, type, value))""";
    /** What {@link #of} reads, of the version v. */
    static final String COLUMNS = """
            ARRAY(SELECT key FROM jsonb_each(v.attributes) ORDER BY key) AS attribute_names,
                ARRAY(SELECT jsonb_typeof(value) FROM jsonb_each(v.attributes) ORDER BY key) AS attribute_types,
                ARRAY(SELECT value #>> '{}' FROM jsonb_each(v.attributes) ORDER BY key) AS attribute_values""";

    private Attributes() {
    }

    /** Some attributes, one after another. */
    record Columns(List<String> names, List<String> types, List<String> values) {
    }

    static Columns columns(Map<String, Object> attributes) {
        List<String> names = new ArrayList<>();
        List<String> types = new ArrayList<>();
        List<String> values = new ArrayList<>();
        attributes.forEach((name, value) -> {
            names.add(name);
            types.add(switch (value) {
                case String text -> "string";
                case BigDecimal number -> "number";
                case Boolean flag -> "boolean";
                default -> throw new IllegalArgumentException("An attribute is a string, a number or a boolean");
            });
            values.add(value.toString());
        });
        return new Columns(names, types, values);
    }

    /** In the order of their names. */
    static Map<String, Object> of(Row row) {
        List<String> names = row.strings("attribute_names");
        List<String> types = row.strings("attribute_types");
        List<String> values = row.strings("attribute_values");
        Map<String, Object> attributes = new TreeMap<>();
        for (int i = 0; i < names.size(); i++) {
            String value = values.get(i);
            attributes.put(names.get(i), switch (types.get(i)) {
                case "string" -> value;
                case "number" -> new BigDecimal(value);
                default -> Boolean.valueOf(value);
            });
        }
        return attributes;
    }
}
