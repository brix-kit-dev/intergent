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
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * What uploaded files say, for the job that takes them in. Plain text is read here. Every other file is opened by the parser
 * alone, outside the engine, and here only the pages that it makes of one (ADR-0007 rule 8).
 */
public final class FileTexts {

    /** How long the pages may be that the parser makes of a file, in characters, for the memory that reading them takes. */
    static final int MAX_PAGES = 10 * 1024 * 1024;

    /** The same for what is seen on one page, which says {@link ScannedPages#MAX_TEXT} letters at the most. Its tags are few. */
    private static final int MAX_PAGE = 10 * ScannedPages.MAX_TEXT;

    private static final String TOO_LARGE = "file_too_large";

    private static final Pattern BLANKS = Pattern.compile("\\s+");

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

    /** What the parser reads in the pictures of these pages of a PDF, which takes a minute or two. */
    Parsed recognize(String tenantId, String fileId, long size, List<Integer> pages) {
        try (InputStream file = open(tenantId, fileId)) {
            return parser.recognize(file, size, pages);
        } catch (IOException e) {
            throw brokeOff(e);
        }
    }

    /**
     * What one sees on each of these pages, which may be nothing.
     *
     * @throws JobHandler.Failed when one says more than any page does
     */
    List<String> ofPictures(List<String> html) {
        return html.stream().map(page -> atMost(ScannedPages.MAX_TEXT, pages.read(atMost(MAX_PAGE, page)))).toList();
    }

    /**
     * The text of the pages that the parser made of a file.
     *
     * @param pictures what one sees on the pages that are pictures, by their numbers
     * @throws JobHandler.Failed when there is nothing to read in them, or too much
     */
    String ofPages(List<String> html, Map<Integer, String> pictures) {
        if (length(html, pictures) > MAX_PAGES) {
            throw new JobHandler.Failed(TOO_LARGE);
        }
        return read(IntStream.range(0, html.size()).mapToObj(page -> both(pictures.getOrDefault(page + 1, ""), pages.read(html.get(page))))
                .filter(text -> !text.isBlank()).collect(Collectors.joining("\n\n")));
    }

    /**
     * What one sees on a page, and the lines that the file itself says of it and nobody saw, such as a price that was misread or what
     * was typed into a form, which the parser gives with the last page.
     */
    private static String both(String seen, String said) {
        if (seen.isBlank()) {
            return said;
        }
        String letters = BLANKS.matcher(seen).replaceAll("");
        return Stream.concat(Stream.of(seen), said.lines().filter(line -> !letters.contains(BLANKS.matcher(line).replaceAll(""))))
                .collect(Collectors.joining("\n\n"));
    }

    static long length(List<String> html, Map<Integer, String> pictures) {
        return Stream.concat(html.stream(), pictures.values().stream()).mapToLong(String::length).sum();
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

    private static String atMost(int length, String text) {
        if (text.length() > length) {
            throw new JobHandler.Failed(TOO_LARGE);
        }
        return text;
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
