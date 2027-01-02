package aie.http;

import aie.modules.knowledge.api.UploadedFiles;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.commons.fileupload2.core.FileUploadException;
import org.apache.commons.fileupload2.core.MultipartInput;
import org.apache.commons.io.input.BoundedInputStream;
import org.jspecify.annotations.Nullable;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.support.DefaultMultipartHttpServletRequest;

/**
 * Takes the form in which a host uploads a file (point 170), once the caller is known: the file goes to the instance's disk
 * as it comes, and never whole into memory, and is deleted there when the request ends. Tomcat and Spring would read such a
 * form past the engine's filters, so they read none; here it comes through {@link BodyLimitFilter}, which counts it. It runs
 * before {@link IdempotencyFilter}, as only the whole file tells whether the same upload came before.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 6)
class UploadFilter extends OncePerRequestFilter {

    private static final String PATH = "/v1/files";
    /** The one field of the form, as the contract names it. */
    private static final String FIELD = "file";
    /** What the form has around the file: a boundary and a few headers. */
    private static final int AROUND = 64 * 1024;
    static final int MAX_BODY = Math.toIntExact(UploadedFiles.MAX_SIZE) + AROUND;
    private static final int MAX_HEADERS = 8 * 1024;
    /** RFC 2046, 5.1.1. */
    private static final int MAX_BOUNDARY = 70;
    private static final String DISPOSITION = "content-disposition:";
    /** What Java reads in the place of bytes that are not in UTF-8. */
    private static final char NOT_UTF_8 = '\uFFFD';
    private static final String RECEIVED = "aie.http.upload.received";

    /** Whether the request uploads a file. */
    static boolean handles(HttpServletRequest request) {
        return HttpMethod.POST.matches(request.getMethod()) && PATH.equals(request.getServletPath());
    }

    /** The file that came with the request, or null when it uploads none. */
    static @Nullable Received received(HttpServletRequest request) {
        return (Received) request.getAttribute(RECEIVED);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !handles(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Path place = Files.createTempFile("upload", null);
        try {
            Received file = receive(request, place);
            request.setAttribute(RECEIVED, file);
            MultiValueMap<String, MultipartFile> files = new LinkedMultiValueMap<>();
            files.add(FIELD, file);
            chain.doFilter(new DefaultMultipartHttpServletRequest(request, files, Map.of(), Map.of()), response);
        } catch (Refused refused) {
            response.sendError(refused.status.value(), refused.getMessage());
        } finally {
            Files.deleteIfExists(place);
        }
    }

    /**
     * Reads the form from the stream that {@link BodyLimitFilter} counts. A line in the file that looks like the form's
     * boundary would end the file early, so whatever there is beside the one file, its headers and the boundaries is refused.
     */
    private static Received receive(HttpServletRequest request, Path place) throws IOException, Refused {
        byte[] boundary = boundary(request.getContentType());
        BoundedInputStream body = BoundedInputStream.builder().setInputStream(request.getInputStream()).get();
        MultipartInput form = MultipartInput.builder().setInputStream(body).setBoundary(boundary).setMaxPartHeaderSize(MAX_HEADERS).get();
        form.setHeaderCharset(StandardCharsets.UTF_8);
        try {
            if (!form.skipPreamble()) {
                body.read(); // A body that was refused says so again. The form's reader has kept it to itself.
                throw notOneFile();
            }
            String headers = form.readHeaders();
            Received file = keep(form, headers, place);
            if (form.readBoundary()) {
                throw notOneFile();
            }
            body.transferTo(OutputStream.nullOutputStream());
            long around = 2L * boundary.length + "--\r\n\r\n----".length() + headers.getBytes(StandardCharsets.UTF_8).length;
            long more = body.getCount() - around - file.size();
            if (more != 0 && more != "\r\n".length()) {
                throw notOneFile();
            }
            return file;
        } catch (FileUploadException e) {
            BodyLimitFilter.Refused limit = BodyLimitFilter.refused(e);
            if (limit != null) {
                throw limit;
            }
            throw notOneFile();
        }
    }

    private static byte[] boundary(@Nullable String contentType) throws Refused {
        MediaType type;
        try {
            type = contentType == null ? null : MediaType.parseMediaType(contentType);
        } catch (InvalidMediaTypeException e) {
            type = null;
        }
        if (type == null || !MediaType.MULTIPART_FORM_DATA.equalsTypeAndSubtype(type)) {
            throw new Refused(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "A file is uploaded as multipart/form-data");
        }
        String boundary = type.getParameter("boundary");
        if (boundary != null && boundary.startsWith("\"")) {
            boundary = boundary.substring(1, boundary.length() - 1);
        }
        if (boundary == null || boundary.isEmpty() || boundary.length() > MAX_BOUNDARY) {
            throw notOneFile();
        }
        return boundary.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static Received keep(MultipartInput form, String headers, Path place) throws IOException, Refused {
        ContentDisposition field = field(headers);
        if (field == null || !field.isFormData() || !FIELD.equals(field.getName()) || field.getFilename() == null) {
            throw notOneFile();
        }
        String name = name(field.getFilename());
        MessageDigest digest = sha256();
        long size;
        try (OutputStream out = new DigestOutputStream(Files.newOutputStream(place), digest)) {
            // Not closed, as that reads on: a body that was refused would throw the same failure again, which Java forbids.
            size = form.newInputStream().transferTo(out);
        }
        if (size == 0) {
            throw new Refused(HttpStatus.BAD_REQUEST, "The file is empty");
        }
        if (size > UploadedFiles.MAX_SIZE) {
            throw new BodyLimitFilter.TooLarge(MAX_BODY);
        }
        return new Received(name, size, HexFormat.of().formatHex(digest.digest()), place);
    }

    /** What the form says of the field, or null when it says nothing, or two things. */
    private static @Nullable ContentDisposition field(String headers) {
        List<String> said = headers.lines().filter(line -> line.toLowerCase(Locale.ROOT).startsWith(DISPOSITION))
                .map(line -> line.substring(DISPOSITION.length()).strip()).toList();
        try {
            return said.size() == 1 ? ContentDisposition.parse(said.getFirst()) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The name alone, as some clients send the folders too. */
    private static String name(String sent) throws Refused {
        String name = sent.substring(Math.max(sent.lastIndexOf('/'), sent.lastIndexOf('\\')) + 1).strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > UploadedFiles.MAX_NAME
                || name.chars().anyMatch(c -> Character.isISOControl(c) || c == NOT_UTF_8)) {
            throw new Refused(HttpStatus.BAD_REQUEST, "The file must have a name of 1 to " + UploadedFiles.MAX_NAME
                    + " characters, in UTF-8 and without control characters");
        }
        return name;
    }

    private static Refused notOneFile() {
        return new Refused(HttpStatus.BAD_REQUEST, "The form must come whole, and have one field, " + FIELD + ", with a file and its name");
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime has SHA-256", e);
        }
    }

    /**
     * A file as it came, for as long as its request runs.
     *
     * @param hash the SHA-256 of what it holds, in hexadecimal digits
     */
    record Received(String name, long size, String hash, Path place) implements MultipartFile {

        /** What makes another upload the same one: the name, and what the file holds. */
        byte[] identity() {
            return (hash + " " + name).getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public String getName() {
            return FIELD;
        }

        @Override
        public String getOriginalFilename() {
            return name;
        }

        @Override
        public @Nullable String getContentType() {
            return null; // The engine goes by what a file holds.
        }

        @Override
        public boolean isEmpty() {
            return size == 0;
        }

        @Override
        public long getSize() {
            return size;
        }

        @Override
        public byte[] getBytes() throws IOException {
            return Files.readAllBytes(place);
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return Files.newInputStream(place);
        }

        @Override
        public void transferTo(File destination) throws IOException {
            Files.copy(place, destination.toPath());
        }
    }

    /** A form that is refused before anything is kept. It carries no stack. */
    private static final class Refused extends Exception {

        private static final long serialVersionUID = 1L;

        private final HttpStatus status;

        Refused(HttpStatus status, String detail) {
            super(detail, null, false, false);
            this.status = status;
        }
    }
}
