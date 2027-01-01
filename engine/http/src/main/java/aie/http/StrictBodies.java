package aie.http;

import com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.stereotype.Component;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.exc.InvalidFormatException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.type.LogicalType;

/**
 * Takes a request body only as a JSON object with the fields of the contract, each string in it only as a JSON string, and
 * each whole number only as a JSON number without a fraction (points 115, 124 and 146). Jackson on its own takes more: a bare
 * string for any request whose model has a constructor with one string, such as a message; a number, true or false for a
 * string; {@code "5"} or 5.7 for 5; and any other field, which it leaves out in silence, so a caller that misspells one never
 * learns that it did nothing (ADR-0005). Of a field that is there twice it takes the last (point 189), where another reader of
 * the same body, such as the host's own gateway, may have taken the first: who may see a document, say. What a caller once gets
 * away with has to work from then on, so it is refused like any value the model cannot read: with a 400 that names the field
 * ({@link UnreadableBodies}).
 *
 * <p>No string holds half of a surrogate pair either (point 141), which JSON can write and UTF-8 cannot. It stands for no
 * character, and whatever encodes the text later puts a question mark there, so two IDs of the host's could become one.
 */
@Component
class StrictBodies implements JsonMapperBuilderCustomizer {

    @Override
    public void customize(JsonMapper.Builder json) {
        json.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        json.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
        json.changeDefaultVisibility(visibility -> visibility.withScalarConstructorVisibility(Visibility.NONE));
        json.withCoercionConfig(LogicalType.Integer, whole -> {
            for (CoercionInputShape other : List.of(CoercionInputShape.String, CoercionInputShape.EmptyString,
                    CoercionInputShape.Float, CoercionInputShape.Boolean)) {
                whole.setCoercion(other, CoercionAction.Fail);
            }
        });
        json.addModule(new SimpleModule("strict strings").addDeserializer(String.class, new Strings()));
    }

    private static final class Strings extends ValueDeserializer<String> {

        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return (String) context.handleUnexpectedToken(String.class, parser);
            }
            String text = parser.getString();
            if (!StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
                // Without the text, as this message may reach a log.
                throw InvalidFormatException.from(parser, "Half of a surrogate pair", null, String.class);
            }
            return text;
        }
    }
}
