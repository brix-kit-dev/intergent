package aie.http;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.http.UploadFilter.Received;
import aie.http.api.FilesApi;
import aie.modules.knowledge.api.FileFormat;
import aie.modules.knowledge.api.UploadedFiles;
import aie.modules.knowledge.api.UploadedFiles.Kept;
import aie.modules.knowledge.api.UploadedFiles.Upload;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * The files that hosts upload, to push them as documents after (point 170, ADR-0007 rule 8). {@link UploadFilter} has taken
 * the file by the time a request comes here. Server keys only, as the contract's x-callers say (S-10).
 */
@RestController
class FilesController implements FilesApi {

    private final UploadedFiles files;
    private final HttpServletRequest request;

    FilesController(UploadedFiles files, HttpServletRequest request) {
        this.files = files;
        this.request = request;
    }

    @Override
    public ResponseEntity<aie.http.api.model.UploadedFile> createFile(MultipartFile file, @Nullable String idempotencyKey,
            @Nullable String engineVersion, @Nullable String traceparent, @Nullable String onBehalfOf) {
        Received came = Objects.requireNonNull(UploadFilter.received(request), "No file on a request to upload one");
        FileFormat format = format(came).orElseThrow(() -> new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "The engine takes PDF, Word (docx), Excel (xlsx), PowerPoint (pptx), and plain text, CSV, Markdown and HTML in UTF-8, "
                        + "and this file holds something else"));
        Owner caller = Objects.requireNonNull((Owner) request.getAttribute(ApiKeyFilter.CALLER), "No caller on a /v1 request");
        return switch (files.keep(caller, new Upload(came.name(), format, came.size(), came.hash(), came.place()))) {
            case Kept.Done done -> ResponseEntity.status(HttpStatus.CREATED).body(new aie.http.api.model.UploadedFile(done.file().id(),
                    done.file().name(), done.file().size(), done.file().expiresAt().atOffset(ZoneOffset.UTC)));
            case Kept.OverLimit refused -> throw new OverLimit(refused.size());
            case Kept.NoStorage none -> throw new NoStorage();
        };
    }

    private static Optional<FileFormat> format(Received came) {
        try {
            return FileFormat.of(came.place(), came.name());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @ExceptionHandler(NoStorage.class)
    ResponseEntity<Object> noStorage(NoStorage refused) {
        return Problems.busy();
    }

    @ExceptionHandler(OverLimit.class)
    ResponseEntity<Object> overLimit(OverLimit refused) {
        return Problems.response(HttpStatus.UNPROCESSABLE_CONTENT.value(), "knowledge_limit_exceeded", refused.getMessage(),
                HttpHeaders.EMPTY);
    }

    /** It carries no stack. */
    private static final class OverLimit extends RuntimeException {

        private static final long serialVersionUID = 1L;

        OverLimit(long size) {
            super("With this file the application's files would have " + size + " bytes, and they may have " + UploadedFiles.MAX_IN_ALL
                    + ", so it was not kept. Remove documents that came as files first", null, false, false);
        }
    }

    /** It carries no stack. */
    private static final class NoStorage extends RuntimeException {

        private static final long serialVersionUID = 1L;

        NoStorage() {
            super(null, null, false, false);
        }
    }
}
