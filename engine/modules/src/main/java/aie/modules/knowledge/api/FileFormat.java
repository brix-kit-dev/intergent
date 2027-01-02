package aie.modules.knowledge.api;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/** What a file is written in. The engine sees that by what the file holds, whatever it is called (ADR-0007), but for {@link #CSV}. */
public enum FileFormat {

    /** Plain text or Markdown, which are kept alike. */
    TEXT,
    HTML,
    PDF,
    /** Word since 2007. One with a password is known to be of Office alone, and passes for Word until somebody has the password. */
    DOCX,
    /** Excel and PowerPoint since 2007. */
    XLSX,
    PPTX,
    /** Values with commas or tabs between them: plain text to look at, and a table to read. */
    CSV;

    /** As much as a push without a file may bring: 1 MiB. */
    private static final long SMALL = 1024 * 1024;
    /** How much of a page may stand before its first tag, such as a comment on its licence. */
    private static final int START = 4096;
    /** A page begins with one of these, after what may stand before. Markdown may begin with other tags. */
    private static final Pattern PAGE = Pattern.compile("(?:\\s|<!--(?:(?!-->).)*+-->|<\\?xml[^>]*+>)*+<(?:!doctype\\s+html|html|head|body)\\b.*",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final String PDF_MARK = "%PDF-";
    /** How much may stand before the mark of a PDF, as its readers have it. */
    private static final int PDF_START = 1024;
    private static final String RTF_MARK = "{\\rtf";
    private static final HexFormat HEX = HexFormat.of();
    /** An archive, as the files of Office are, and a file of old Office, into which it puts one with a password. */
    private static final byte[] ZIP_MARK = HEX.parseHex("504b0304");
    private static final byte[] OLD_OFFICE_MARK = HEX.parseHex("d0cf11e0a1b11ae1");
    private static final String TYPES_OF_PARTS = "[Content_Types].xml";
    private static final String OFFICE = "application/vnd.openxmlformats-officedocument.";
    /** What the main part of each is called. One with macros, and one that only begins others, has another name. */
    private static final Map<String, FileFormat> MAIN_PARTS = Map.of(OFFICE + "wordprocessingml.document.main+xml", DOCX,
            OFFICE + "spreadsheetml.sheet.main+xml", XLSX, OFFICE + "presentationml.presentation.main+xml", PPTX);
    private static final Pattern CSV_NAME = Pattern.compile("(?i).*\\.[ct]sv");
    private static final byte[] LOCKED = "EncryptedPackage".getBytes(StandardCharsets.UTF_16LE);
    /** One archive at a time, as the list of its parts is held in memory, and may be as long as a file may be. */
    private static final Lock ARCHIVE = new ReentrantLock();

    /** Whether it takes a program of its own to read, outside the engine (ADR-0007 rule 8). */
    public boolean isParsed() {
        return this != TEXT;
    }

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

    /**
     * The file's format, or empty when it is none that the engine takes, such as a text that is not in UTF-8.
     *
     * @param name what it is called, which tells CSV from other plain text. Nothing in the file does
     */
    public static Optional<FileFormat> of(Path file, String name) throws IOException {
        Optional<FileFormat> text = ofText(file);
        if (text.isPresent()) {
            return text.get() == TEXT && CSV_NAME.matcher(name).matches() ? Optional.of(CSV) : text;
        }
        byte[] start;
        try (InputStream in = Files.newInputStream(file)) {
            start = in.readNBytes(PDF_START);
        }
        if (startsWith(start, ZIP_MARK)) {
            return ofArchive(file);
        }
        if (startsWith(start, OLD_OFFICE_MARK)) {
            return holds(file, LOCKED) ? Optional.of(DOCX) : Optional.empty();
        }
        return new String(start, StandardCharsets.ISO_8859_1).contains(PDF_MARK) ? Optional.of(PDF) : Optional.empty();
    }

    private static boolean startsWith(byte[] start, byte[] mark) {
        return start.length >= mark.length && Arrays.equals(start, 0, mark.length, mark, 0, mark.length);
    }

    /** By the list of its parts that each file of Office has. */
    private static Optional<FileFormat> ofArchive(Path file) throws IOException {
        ARCHIVE.lock();
        try (ZipFile zip = new ZipFile(file.toFile())) {
            ZipEntry types = zip.getEntry(TYPES_OF_PARTS);
            if (types == null) {
                return Optional.empty();
            }
            try (InputStream in = zip.getInputStream(types)) {
                String list = new String(in.readNBytes((int) SMALL), StandardCharsets.UTF_8);
                return MAIN_PARTS.entrySet().stream().filter(part -> list.contains('"' + part.getKey() + '"')).map(Map.Entry::getValue).findAny();
            }
        } catch (ZipException | EOFException e) {
            return Optional.empty(); // It is no whole archive.
        } finally {
            ARCHIVE.unlock();
        }
    }

    private static boolean holds(Path file, byte[] words) throws IOException {
        String sought = new String(words, StandardCharsets.ISO_8859_1);
        byte[] some = new byte[65_536];
        String before = "";
        try (InputStream in = Files.newInputStream(file)) {
            for (int read = in.read(some); read >= 0; read = in.read(some)) {
                String now = before + new String(some, 0, read, StandardCharsets.ISO_8859_1);
                if (now.contains(sought)) {
                    return true;
                }
                before = now.substring(Math.max(0, now.length() - sought.length()));
            }
        }
        return false;
    }

    /** Empty when the file holds anything but text. A PDF may be all letters, and other formats are. */
    private static Optional<FileFormat> ofText(Path file) throws IOException {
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
        if (beginning.startsWith(RTF_MARK)) {
            return Optional.empty();
        }
        return Optional.of(beginning.startsWith(PDF_MARK) ? PDF : PAGE.matcher(beginning).matches() ? HTML : TEXT);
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
