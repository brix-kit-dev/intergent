package aie.http;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

/**
 * Takes a request body only in UTF-8, as JSON between systems is (RFC 8259, 8.1; point 189). Spring on its own reads it in the
 * charset that its Content-Type names, where all the bytes that stand for no character become the same one, so that two IDs of
 * a host's could become one; and the parser takes UTF-16 and UTF-32 when it sees them. A caller that names another charset
 * learns of it with a 415, and one that sends other bytes with a 400, as with any JSON that cannot be read.
 */
@ControllerAdvice
class Utf8Bodies extends RequestBodyAdviceAdapter {

    private static final String CHARSET_RULE = "The body must be JSON in UTF-8, and its Content-Type may name no other charset";

    @Override
    public boolean supports(MethodParameter parameter, Type target, Class<? extends HttpMessageConverter<?>> converter) {
        return true;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage message, MethodParameter parameter, Type target,
            Class<? extends HttpMessageConverter<?>> converter) throws IOException {
        MediaType type = message.getHeaders().getContentType();
        Charset charset = type == null ? null : type.getCharset();
        if (charset != null && !charset.equals(StandardCharsets.UTF_8)) {
            throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, CHARSET_RULE);
        }
        InputStream body = new Strict(message.getBody());
        return new HttpInputMessage() {
            @Override
            public InputStream getBody() {
                return body;
            }

            @Override
            public HttpHeaders getHeaders() {
                return message.getHeaders();
            }
        };
    }

    /**
     * Refuses bytes that are no UTF-8. The parser refuses most of them, but takes an A of two bytes for an A, and turns to
     * UTF-16 or UTF-32 by the zero bytes that each of their brackets has. No JSON in UTF-8 has one: a NUL is an escape there.
     */
    private static final class Strict extends FilterInputStream {

        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
        /** What was read and not looked at yet: at the end of each turn the start of a character at most. */
        private final ByteBuffer bytes = ByteBuffer.allocate(1024);
        private final CharBuffer chars = CharBuffer.allocate(1024);

        Strict(InputStream body) {
            super(body);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] into, int from, int length) throws IOException {
            int read = super.read(into, from, length);
            for (int at = 0; at < read;) {
                int some = Math.min(read - at, bytes.remaining());
                bytes.put(into, from + at, some);
                at += some;
                check(false);
            }
            if (read < 0) {
                check(true);
            }
            return read;
        }

        /** A byte makes one character at most, so there is room for all of them. */
        private void check(boolean last) throws CharacterCodingException {
            CoderResult result = decoder.decode(bytes.flip(), chars.clear(), last);
            bytes.compact();
            if (result.isError()) {
                result.throwException();
            }
            if (chars.flip().chars().anyMatch(c -> c == 0)) {
                throw new MalformedInputException(1);
            }
        }
    }
}
