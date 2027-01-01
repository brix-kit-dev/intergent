package aie.http;

import java.math.BigInteger;
import java.nio.charset.CharacterCodingException;
import java.time.temporal.Temporal;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.exc.InputCoercionException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.exc.InvalidFormatException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.PropertyBindingException;
import tools.jackson.databind.exc.ValueInstantiationException;

/**
 * The detail of a 400 for a body that the generated model cannot read. It names the field and says what the contract
 * wants there, from the model's own types. It never repeats a value the caller sent, nor what the parser said, because
 * the parser's words name the engine's classes.
 */
final class UnreadableBodies {

    private static final Set<Class<?>> WHOLE_NUMBERS = Set.of(
            byte.class, short.class, int.class, long.class, Byte.class, Short.class, Integer.class, Long.class, BigInteger.class);
    /** What a misspelt field may look like. A name of another shape may be anything the caller has, so it is not repeated. */
    private static final Pattern PLAIN_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");

    private static final String NOT_UTF_8 = "The body must be JSON in UTF-8";

    private UnreadableBodies() {
    }

    /** {@code cause} is what Spring found under the failure. Spring gives none when there was no body. */
    static String detail(@Nullable Throwable cause) {
        if (cause == null) {
            return "The request needs a JSON body";
        }
        List<JacksonException.Reference> path = cause instanceof JacksonException jackson ? jackson.getPath() : List.of();
        if (cause instanceof PropertyBindingException unknown) {
            return PLAIN_NAME.matcher(unknown.getPropertyName()).matches()
                    ? field(path) + " is not a field of this request"
                    : "The body has a field that this request does not take";
        }
        // The parser reports a number too large for its field like broken JSON, so it comes first.
        if (cause instanceof InputCoercionException && !path.isEmpty()) {
            return field(path) + " is out of range";
        }
        if (cause instanceof StreamReadException unread) {
            return says(unread, "Duplicate ") && unread.processor() instanceof JsonParser parser
                    ? twice(parser.streamReadContext().currentName(), path) : "The body is not valid JSON";
        }
        if (cause.getCause() instanceof CharacterCodingException) {
            return NOT_UTF_8;
        }
        if (!(cause instanceof JacksonException)) {
            return "The body cannot be read";
        }
        if (path.isEmpty()) {
            return "The body must be a single JSON object";
        }
        if (cause instanceof InvalidFormatException invalid && invalid.getTargetType() == String.class) {
            return field(path) + " cannot hold half of a surrogate pair";
        }
        String expected = expected(cause instanceof MismatchedInputException mismatch ? mismatch.getTargetType()
                : cause instanceof ValueInstantiationException instantiation ? instantiation.getType().getRawClass()
                : null);
        return expected == null ? field(path) + " has a value of the wrong type" : field(path) + " must be " + expected;
    }

    /** The parser has one exception for all that is wrong with JSON, and only its message says what. */
    private static boolean says(StreamReadException unread, String start) {
        String message = unread.getOriginalMessage();
        return message != null && message.startsWith(start);
    }

    /** Inside a field the name may be the key of a map, which is the caller's own, and the parser does not say. */
    private static String twice(@Nullable String name, List<JacksonException.Reference> path) {
        return path.isEmpty() && name != null && PLAIN_NAME.matcher(name).matches() ? name + " is there twice"
                : "A name is there twice in " + (path.isEmpty() ? "the body" : field(path));
    }

    /** The field as the caller wrote it, such as scopes[1]. The keys of a map are the caller's own, so they stay out. */
    private static String field(List<JacksonException.Reference> path) {
        StringBuilder field = new StringBuilder();
        for (JacksonException.Reference step : path) {
            if (step.from() instanceof Map<?, ?> || step.from() instanceof Class<?> type && Map.class.isAssignableFrom(type)) {
                return "each value in " + (field.isEmpty() ? "the body" : field);
            }
            if (step.getPropertyName() == null) {
                field.append('[').append(step.getIndex()).append(']');
            } else {
                field.append(field.isEmpty() ? "" : ".").append(step.getPropertyName());
            }
        }
        return field.toString();
    }

    /** What a value of this type looks like in JSON, or null when the type does not say. */
    private static @Nullable String expected(@Nullable Class<?> type) {
        if (type == null) {
            return null;
        }
        if (type.isEnum()) {
            // A generated enum gives its JSON value as its string.
            return "one of: " + Arrays.stream(type.getEnumConstants()).map(String::valueOf).collect(Collectors.joining(", "));
        }
        if (CharSequence.class.isAssignableFrom(type) || type == char.class || type == Character.class) {
            return "a string";
        }
        if (type == boolean.class || type == Boolean.class) {
            return "true or false";
        }
        if (WHOLE_NUMBERS.contains(type)) {
            return "a whole number";
        }
        if (type.isPrimitive() || Number.class.isAssignableFrom(type)) {
            return "a number";
        }
        if (Temporal.class.isAssignableFrom(type)) {
            return "a date and time such as 2026-01-01T00:00:00Z";
        }
        if (type.isArray() || Collection.class.isAssignableFrom(type)) {
            return "an array";
        }
        return "an object";
    }
}
