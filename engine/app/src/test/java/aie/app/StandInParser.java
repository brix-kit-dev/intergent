package aie.app;

import static java.nio.charset.StandardCharsets.UTF_8;

import aie.ports.ParserException;
import aie.ports.ParserPort;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Reads files in the test's own process. {@code TikaParserTest} asks a real one. */
final class StandInParser implements ParserPort {

    /** What it was asked to read, as format and size. */
    final List<String> asked = new CopyOnWriteArrayList<>();
    /** What it answers, or null for the file as it is. */
    volatile Parsed answer;
    volatile boolean broken;

    /** What it answers for the pictures of pages, or null for their numbers. */
    volatile Parsed recognized;

    /** A file of one page, which says this. */
    static Parsed.Pages page(String html) {
        return new Parsed.Pages(List.of(html), List.of());
    }

    @Override
    public Parsed recognize(InputStream file, long size, List<Integer> pages) {
        asked.add("pages " + pages.getFirst() + " to " + pages.getLast());
        if (broken) {
            throw new ParserException("The parser of files broke off", null);
        }
        return recognized == null ? new Parsed.Pages(pages.stream().map(page -> "<p>Seen on " + page + "</p>").toList(), List.of()) : recognized;
    }

    @Override
    public Parsed parse(String format, InputStream file, long size) {
        asked.add(format + " " + size);
        if (broken) {
            throw new ParserException("The parser of files broke off", null);
        }
        try {
            byte[] content = file.readAllBytes();
            return answer == null ? page(new String(content, UTF_8)) : answer;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
