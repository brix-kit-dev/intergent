package aie.modules.knowledge.api;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/** What a file is written in. The engine sees that by what the file holds, whatever it is called (ADR-0007). */
public enum FileFormat {

    /** Plain text or Markdown, which are kept alike. */
    TEXT,
    HTML;

    /** As much as a push without a file may bring: 1 MiB. */
    private static final long SMALL = 1024 * 1024;
    /** How much of a page may stand before its first tag, such as a comment on its licence. */
    private static final int START = 4096;
    /** A page begins with one of these, after what may stand before. Markdown may begin with other tags. */
    private static final Pattern PAGE = Pattern.compile("(?:\\s|<!--(?:(?!-->).)*+-->|<\\?xml[^>]*+>)*+<(?:!doctype\\s+html|html|head|body)\\b.*",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    /** Files of other formats that may hold letters alone. */
    private static final Pattern OTHER = Pattern.compile("(?:%PDF-|\\{\\\\rtf).*", Pattern.DOTALL);

    /** Whether a file of this size is taken in alone, for the memory that takes. */
    public static boolean isLarge(long size) {
        return size > SMALL;
    }

    /** The format's name in the database. */
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** The format of that name in the database. */
    public static FileFormat fromWireName(String name) {
        return valueOf(name.toUpperCase(Locale.ROOT));
    }

    /** The file's format, or empty when it is none that the engine takes, such as a text that is not in UTF-8. */
    public static Optional<FileFormat> of(Path file) throws IOException {
        StringBuilder start = new StringBuilder();
        try (BufferedReader text = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            char[] some = new char[8192];
            for (int read = text.read(some); read >= 0; read = text.read(some)) {
                for (int i = 0; i < read; i++) {
                    if (isNoText(some[i])) {
                        return Optional.empty();
                    }
                }
                start.append(some, 0, Math.min(read, START - start.length()));
            }
        } catch (CharacterCodingException e) {
            return Optional.empty();
        }
        String beginning = withoutMark(start.toString());
        return OTHER.matcher(beginning).matches() ? Optional.empty() : Optional.of(PAGE.matcher(beginning).matches() ? HTML : TEXT);
    }

    /** The text without the mark that some programs write at the start of a file to say that it is in UTF-8. */
    public static String withoutMark(String text) {
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    /**
     * As browsers tell a file that is no text, by the control characters that no text has. ESC is one here, unlike there: it
     * tells the Japanese encoding ISO-2022-JP, which has nothing else that UTF-8 has not.
     */
    private static boolean isNoText(char c) {
        return c < ' ' && c != '\t' && c != '\n' && c != '\r' && c != '\f';
    }
}
