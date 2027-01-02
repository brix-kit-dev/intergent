package aie.ports;

import java.io.InputStream;
import java.util.List;

/**
 * Reads files that take a program of their own to read, such as PDF, in a place apart from the engine (ADR-0007 rule 8). Such
 * a program may fall to a hostile file, so each file is read in an environment that nothing was in before, and what comes of
 * it is as little to be trusted as the file.
 */
public interface ParserPort {

    /**
     * Reads one file, which takes seconds or minutes.
     *
     * @param format what the file is written in, such as {@code pdf}
     * @param file the whole file. Whoever opened it closes it
     * @param size how many bytes it has
     * @throws ParserException when the parser broke off, for which the file may be the reason
     */
    Parsed parse(String format, InputStream file, long size);

    /**
     * Reads the letters in the pictures of some pages of a PDF, which takes seconds for each.
     *
     * @param pages which ones, from 1. The answer has them in this order, or only the first ones of them when these took long
     * @throws ParserException when the parser broke off, for which the file may be the reason
     */
    Parsed recognize(InputStream file, long size, List<Integer> pages);

    /** What came of a file. */
    sealed interface Parsed {

        /**
         * The file as web pages, with its headings, lists and tables.
         *
         * @param html one for each page of a PDF, and one in all for any other file
         * @param pictures which pages of a PDF are pictures, as a scanner makes them, or cannot be read but by their looks, from 1
         */
        record Pages(List<String> html, List<Integer> pictures) implements Parsed {

            public Pages {
                html = List.copyOf(html);
                pictures = List.copyOf(pictures);
            }
        }

        /** The file cannot be read, now or later. */
        record Refused(Reason reason) implements Parsed {
        }

        /** The parser reads another file now. */
        record Busy() implements Parsed {
        }

        /** No parser answers. The file is not the reason, as nobody has looked at it. */
        record Absent() implements Parsed {
        }
    }

    enum Reason {
        /** It opens with a password alone. */
        ENCRYPTED,
        /** It is broken, or is not what it seemed to be. */
        UNREADABLE,
        /** It has too many pages, holds too much once unpacked, or takes too long. */
        TOO_LARGE
    }
}
