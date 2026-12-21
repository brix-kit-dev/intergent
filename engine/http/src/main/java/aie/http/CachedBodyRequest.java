package aie.http;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * A request whose body a filter read up front, to look at it before the request reads it: the idempotency fingerprint,
 * the site key. Once the request has read the body to its end, the copy lets it go, and gives back the room it held
 * (point 92), so a request that goes on for minutes, as one that streams its answer does, holds neither. A copy made of
 * a copy, as the Idempotency-Key's filter makes of the site key's, takes its room over ({@link #handOver()}). The body
 * is read once, as Tomcat's is: a read after that finds it ended.
 */
final class CachedBodyRequest extends HttpServletRequestWrapper {

    private static final byte[] READ = new byte[0];

    private final int length;
    private Runnable giveBack;
    private byte[] body;

    CachedBodyRequest(HttpServletRequest request, byte[] body, Runnable giveBack) {
        super(request);
        this.length = body.length;
        this.giveBack = giveBack;
        this.body = body;
    }

    /**
     * Hands the room this copy holds over to a copy made of it, which gives it back once the request has read that one:
     * this copy, read to its end, gives back none (point 92).
     */
    Runnable handOver() {
        Runnable room = giveBack;
        giveBack = () -> { };
        return room;
    }

    /** The body, for the filter that read it, before the request reads it. */
    byte[] body() {
        return body;
    }

    @Override
    public ServletInputStream getInputStream() {
        ByteArrayInputStream in = new ByteArrayInputStream(body);
        return new ServletInputStream() {

            @Override
            public int read() {
                return ended(in.read());
            }

            @Override
            public int read(byte[] buffer, int offset, int length) {
                return ended(in.read(buffer, offset, length));
            }

            /** At the body's end, the request has it all, so the copy and its room go. */
            private int ended(int got) {
                if (got < 0) {
                    body = READ;
                    giveBack.run();
                }
                return got;
            }

            @Override
            public boolean isFinished() {
                return in.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            /** The engine reads request bodies in blocking mode only. */
            @Override
            public void setReadListener(ReadListener listener) {
                throw new UnsupportedOperationException("Request bodies are read in blocking mode");
            }
        };
    }

    @Override
    public BufferedReader getReader() {
        String encoding = getCharacterEncoding();
        Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
        return new BufferedReader(new InputStreamReader(getInputStream(), charset));
    }

    @Override
    public int getContentLength() {
        return length;
    }

    @Override
    public long getContentLengthLong() {
        return length;
    }
}
