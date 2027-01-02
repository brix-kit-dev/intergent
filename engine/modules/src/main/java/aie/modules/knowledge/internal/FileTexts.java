package aie.modules.knowledge.internal;

import aie.core.jobs.api.JobHandler;
import aie.modules.knowledge.api.FileFormat;
import aie.modules.knowledge.api.PageReader;
import aie.ports.BlobException;
import aie.ports.BlobPort;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** What uploaded files say, for the job that takes them in. */
public final class FileTexts {

    /** How long a page may be without the pictures inside it, in characters, for the memory that reading it takes. */
    static final int MAX_PAGE = 10 * 1024 * 1024;
    /** A picture inside a page, as some programs write them. It may be most of the page, and says nothing. */
    private static final Pattern PICTURE = Pattern.compile("data:[A-Za-z0-9.+/-]{3,60};base64,[A-Za-z0-9+/=]*+");

    private final BlobPort blobs;
    private final PageReader pages;

    public FileTexts(BlobPort blobs, PageReader pages) {
        this.blobs = blobs;
        this.pages = pages;
    }

    /**
     * The file's text, all of it in memory.
     *
     * @throws JobHandler.Failed when there is nothing to read in it, or too much
     */
    String read(String tenantId, String fileId, FileFormat format) {
        String text = whole(tenantId, fileId);
        if (format == FileFormat.HTML) {
            text = PICTURE.matcher(text).replaceAll("");
            if (text.length() > MAX_PAGE) {
                throw new JobHandler.Failed("file_too_large");
            }
            text = pages.read(text);
        }
        if (text.isBlank()) {
            throw new JobHandler.Failed("file_unreadable");
        }
        return text;
    }

    private String whole(String tenantId, String fileId) {
        try (InputStream file = blobs.open(tenantId, fileId).orElseThrow(
                () -> new IllegalStateException("The storage of files has lost the file " + fileId + " of " + tenantId))) {
            return FileFormat.withoutMark(new String(file.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new BlobException("The storage of files broke off while a file was read", e);
        }
    }
}
