package aie.http;

import com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.stereotype.Component;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

/**
 * Takes a request body only as a JSON object with the fields of the contract, and each string in it only as a JSON string
 * (points 115 and 124). Jackson on its own takes more: a bare string for any request whose model has a constructor with
 * one string, such as a message; a number, true or false for a string; and any other field, which it leaves out in
 * silence, so a caller that misspells one never learns that it did nothing (ADR-0005). What a caller once gets away with
 * has to work from then on, so it is refused like any value the model cannot read: with a 400 that names the field
 * ({@link UnreadableBodies}).
 */
@Component
class StrictBodies implements JsonMapperBuilderCustomizer {

    @Override
    public void customize(JsonMapper.Builder json) {
        json.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        json.changeDefaultVisibility(visibility -> visibility.withScalarConstructorVisibility(Visibility.NONE));
        json.addModule(new SimpleModule("strict strings").addDeserializer(String.class, new Strings()));
    }

    private static final class Strings extends ValueDeserializer<String> {

        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) {
            return parser.hasToken(JsonToken.VALUE_STRING) ? parser.getString()
                    : (String) context.handleUnexpectedToken(String.class, parser);
        }
    }
}
