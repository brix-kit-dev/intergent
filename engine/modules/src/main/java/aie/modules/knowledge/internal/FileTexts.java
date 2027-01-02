package aie.modules.knowledge.internal;

import aie.core.jobs.api.JobHandler;
import aie.modules.knowledge.api.FileFormat;
import aie.modules.knowledge.api.PageReader;
import aie.ports.BlobException;
import aie.ports.BlobPort;
import aie.ports.ParserPort;
import aie.ports.ParserPort.Parsed;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * What uploaded files say, for the job that takes them in. Plain text is read here. Every other file is opened by the parser
 * alone, outside the engine, and here only the page that it makes of one (ADR-0007 rule 8).
 */
public final class FileTexts {

    /** How long a page may be that the parser makes, in characters, for the memory that reading it takes. */
    static final int MAX_PAGE = 10 * 1024 * 1024;

    private final BlobPort blobs;
    private final ParserPort parser;
    private final PageReader pages;

    public FileTexts(BlobPort blobs, ParserPort parser, PageReader pages) {
        this.blobs = blobs;
        this.parser = parser;
        this.pages = pages;
    }

    /** What the parser makes of a file that it has to read, which may take minutes. */
    Parsed parse(String tenantId, String fileId, FileFormat format, long size) {
        try (InputStream file = open(tenantId, fileId)) {
            return parser.parse(format.wireName(), file, size);
        } catch (IOException e) {
            throw brokeOff(e);
        }
    }

    /**
     * The text of a page that the parser made.
     *
     * @throws JobHandler.Failed when there is nothing to read in it, or too much
     */
    String ofPage(String html) {
        if (html.length() > MAX_PAGE) {
            throw new JobHandler.Failed("file_too_large");
        }
        return read(pages.read(html));
    }

    /**
     * The text of a file of plain text, all of it in memory.
     *
     * @throws JobHandler.Failed when there is nothing to read in it
     */
    String ofText(String tenantId, String fileId) {
        try (InputStream file = open(tenantId, fileId)) {
            return read(FileFormat.withoutMark(new String(file.readAllBytes(), StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw brokeOff(e);
        }
    }

    private static String read(String text) {
        if (text.isBlank()) {
            throw new JobHandler.Failed("file_unreadable");
        }
        return text;
    }

    private InputStream open(String tenantId, String fileId) throws IOException {
        return blobs.open(tenantId, fileId).orElseThrow(
                () -> new IllegalStateException("The storage of files has lost the file " + fileId + " of " + tenantId));
    }

    private static BlobException brokeOff(IOException e) {
        return new BlobException("The storage of files broke off while a file was read", e);
    }
}
