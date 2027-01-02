package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.modeltokens.TokenCount;
import aie.modules.knowledge.internal.Chunks;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** How a document is cut (point 144): here a token is a character, except where the real count matters. */
@Timeout(30)
class ChunksTest {

    private static List<String> cut(String text) {
        return Chunks.of(text, String::length);
    }

    @Test
    void aShortTextIsOnePieceWithoutTheSpacesAroundIt() {
        assertThat(cut("\n  営業時間は10時から19時です。\n定休日は水曜日です。 \n")).containsExactly("営業時間は10時から19時です。\n定休日は水曜日です。");
        assertThat(cut(" \n\u3000\n ")).isEmpty();
    }

    /** Sentences of 100 characters: five fit in 512, and the last one of a piece, being within 128, starts the next. */
    @Test
    void aPieceHoldsWholeSentencesAndStartsWithTheEndOfTheOneBefore() {
        List<String> sentences = IntStream.range(0, 12).mapToObj(n -> "%02d".formatted(n) + "あ".repeat(97) + "。").toList();

        List<String> chunks = cut(String.join("", sentences));

        assertThat(chunks).containsExactly(String.join("", sentences.subList(0, 5)), String.join("", sentences.subList(4, 9)),
                String.join("", sentences.subList(8, 12)));
    }

    /** A long sentence leaves no room for the one before it, which then starts no piece twice. */
    @Test
    void aSentenceThatFillsAPieceStandsAlone() {
        String small = "a".repeat(99) + "\n";
        String large = "b".repeat(499) + "\n";

        assertThat(cut(small + large + small + large)).containsExactly(small.strip(), large.strip(), small.strip(), large.strip());
    }

    /** Full stops end a sentence in Japanese and Chinese wherever they are, and in English only before a space. */
    @Test
    void aNumberOrAnAddressIsNotCut() {
        String start = "x".repeat(495) + ". ";

        assertThat(cut(start + "It costs 3.50 at example.jp today."))
                .containsExactly(start.strip(), "It costs 3.50 at example.jp today.");
    }

    /** A text without an end of a sentence is cut anywhere but inside a character, and none of it is lost. */
    @Test
    void aSentenceTooLongForAPieceIsCut() {
        String text = "😀".repeat(1_500);

        List<String> chunks = cut(text);

        assertThat(chunks).allSatisfy(chunk -> {
            assertThat(chunk.length()).isLessThanOrEqualTo(Chunks.TOKENS);
            assertThat(chunk).matches("(😀)+");
        });
        assertThat(chunks.stream().mapToInt(String::length).sum()).isGreaterThanOrEqualTo(text.length());
    }

    /** Lines of 100 characters, and a heading of 10 with its line's end. */
    private static String lines(String of, int from, int to) {
        return IntStream.range(from, to).mapToObj(n -> of + "%02d".formatted(n) + "x".repeat(96) + "\n").collect(Collectors.joining());
    }

    /** A piece that starts below headings says them first, the highest first, and nothing of what was above them (point 167). */
    @Test
    void aPieceSaysTheHeadingsItIsBelow() {
        String text = "# Returns\n" + lines("a", 0, 1) + "## Shoes\n" + lines("b", 0, 6) + "## Hats\n" + lines("c", 0, 5);

        assertThat(cut(text)).containsExactly(
                ("# Returns\n" + lines("a", 0, 1) + "## Shoes\n" + lines("b", 0, 3)).strip(),
                ("# Returns\n## Shoes\n" + lines("b", 2, 6)).strip(),
                ("# Returns\n## Hats\n" + lines("c", 0, 4)).strip(),
                ("# Returns\n## Hats\n" + lines("c", 3, 5)).strip());
    }

    /** One on the same level or above it ends what a heading is for, also one that is too long to be said again. */
    @ParameterizedTest
    @ValueSource(strings = {"# Hours\n", "### Hours\n"})
    void aHeadingHoldsUntilTheNextOnItsLevel(String next) {
        assertThat(cut("### Shoes\n" + lines("a", 0, 5) + next + lines("b", 0, 9)).getLast()).startsWith(next + "b");
        String longer = next.strip() + "h".repeat(150) + "\n";
        assertThat(cut("### Shoes\n" + lines("a", 0, 5) + longer + lines("b", 0, 9)).getLast()).startsWith("b");
    }

    /** Not a tag, a number, seven signs, a sign alone, nor what a listing says. */
    @ParameterizedTest
    @ValueSource(strings = {"#sale\n", "#1 of 3\n", "####### Deep\n", "#  \n", "    # Code\n", "```\n# Code\n```\n", "~~~sh\n# Code\n~~~\n"})
    void whatIsNoHeading(String line) {
        assertThat(cut(line + lines("a", 0, 12)).getLast()).startsWith("a");
    }

    /** A heading goes with what is below it. One that fits with none of it is said there, and makes no piece of its own. */
    @Test
    void noPieceIsAHeadingAlone() {
        String sentence = "b".repeat(480) + "\n";

        assertThat(cut(lines("a", 0, 5) + "# Shoes\n" + sentence)).containsExactly(lines("a", 0, 5).strip(), "# Shoes\n" + sentence.strip());
        assertThat(cut("# Returns\n\n## Shoes\n" + "b".repeat(492) + "\n"))
                .containsExactly("# Returns\n## Shoes\n" + "b".repeat(492));
        assertThat(cut("# Returns\n## Shoes\n" + "b".repeat(505) + "\n")).containsExactly("# Returns\n## Shoes", "b".repeat(505));
        assertThat(cut(lines("a", 0, 5) + "# The end of it all")).containsExactly(lines("a", 0, 5).strip(), "# The end of it all");
    }

    /** Each piece of a long table starts with its header, and no row is cut (point 167). */
    @ParameterizedTest
    @ValueSource(strings = {"| Plan | Price |\n|---|:-:|\n", "Plan | Price\n--- | ---\n"})
    void aPieceOfATableSaysItsHeader(String header) {
        String rows = IntStream.range(0, 12).mapToObj(n -> "| %02d. ".formatted(n) + "あ。".repeat(44) + " | 1 |\n").collect(Collectors.joining());

        List<String> chunks = cut("# Prices\n" + header + rows + "\nAfter the table.\n" + lines("a", 0, 3));

        assertThat(chunks).hasSize(5);
        assertThat(chunks.subList(0, 4)).allSatisfy(chunk -> assertThat(chunk).startsWith("# Prices\n" + header + "| "));
        assertThat(chunks.subList(0, 3)).allSatisfy(chunk -> assertThat(chunk).endsWith(" | 1 |"));
        assertThat(chunks.getLast()).startsWith("# Prices\nAfter the table.\na00");
    }

    /** Lines with the sign are no table without the line below the header, nor one whose header is empty. */
    @Test
    void whatIsNoTable() {
        assertThat(cut("a | b\n" + lines("| ", 0, 12)).getLast()).startsWith("| 0");
        assertThat(cut("||\n|---|\n" + lines("| ", 0, 12)).getLast()).startsWith("| 0");
        assertThat(cut("a | b\n\n--- | ---\n" + lines("| ", 0, 12)).getLast()).startsWith("| 0");
    }

    /** However much is above it, a piece is no larger, and most of it is its own. */
    @Test
    void whatIsSaidAgainLeavesRoom() {
        String headings = IntStream.rangeClosed(1, 6).mapToObj(n -> "#".repeat(n) + " " + "h".repeat(50) + "\n").collect(Collectors.joining());

        List<String> chunks = cut(headings + lines("a", 0, 40));

        assertThat(chunks).allSatisfy(chunk -> assertThat(chunk.length()).isLessThanOrEqualTo(Chunks.TOKENS));
        assertThat(chunks.subList(1, chunks.size())).allSatisfy(chunk -> assertThat(chunk).startsWith("##### " + "h".repeat(50) + "\n###### ")
                .contains("\na"));
    }

    /** The number of pieces is known near enough before the text is cut (point 147). */
    @Test
    void aboutHowManyThereAre() throws IOException, URISyntaxException {
        assertThat(Chunks.about("a")).isEqualTo(1);
        assertThat(Chunks.about("a".repeat(1_048_576))).isBetween(500, 1_000);
        for (String language : List.of("ja", "en", "zh")) {
            StringBuilder all = new StringBuilder();
            try (Stream<Path> pages = Files.list(Path.of(ChunksTest.class.getResource("/shop/" + language).toURI()))) {
                for (Path page : pages.toList()) {
                    all.append(Files.readString(page)).append('\n');
                }
            }
            String text = all.toString().repeat(10);
            int really = Chunks.of(text, TokenCount::of).size();
            assertThat(Chunks.about(text)).as(language).isBetween(really * 3 / 4, really * 5 / 4);
        }
    }

    /** Of a file of 50 MiB, all that is far more than an application may have would fill the memory for nothing. */
    @Test
    void aTextOfTooManyPiecesIsNotReadToItsEnd() {
        for (String line : List.of("a\n", "a. ", "# a\n", "a | b\n--- | ---\n")) {
            AtomicLong counted = new AtomicLong();
            ToLongFunction<String> tokens = text -> {
                counted.addAndGet(text.length());
                return text.length();
            };

            assertThat(Chunks.of(line.repeat(1_000_000), tokens, 10)).as(line).isEmpty();
            assertThat(counted).as(line).hasValueLessThan(20_000);
        }
        String fits = "Open from ten. ".repeat(30);
        assertThat(Chunks.of(fits, String::length, 1)).contains(List.of(fits.strip()));
        assertThat(Chunks.of(fits.repeat(2), String::length, 1)).isEmpty();
    }

    /** The largest documents there can be, 1 MiB of them, of the kinds that take the longest to count. */
    static Stream<Named<String>> theLargestDocuments() {
        return Stream.of(Named.of("prose", "ご注文の商品は、通常2営業日以内に発送いたします。".repeat(14_000)),
                Named.of("one letter", "x".repeat(1_048_576)),
                Named.of("short lines", "a\n".repeat(524_288)),
                Named.of("empty lines", "a" + "\n".repeat(1_048_575)),
                Named.of("headings", "# a\n## b\n".repeat(104_857)),
                Named.of("rows", "a | b\n--- | ---\n" + "1 | 2\n".repeat(174_000)),
                Named.of("tables", "a | b\n--- | ---\n\n".repeat(61_680)),
                Named.of("emoji", "😀".repeat(262_144)),
                Named.of("capitals at random", atRandom(1_048_576, 'A', 'Z')),
                Named.of("characters at random", atRandom(349_525, 0x4E00, 0x9FFF)),
                Named.of("rare characters at random", atRandom(262_144, 0x20000, 0x2A6DF)));
    }

    private static String atRandom(int length, int first, int last) {
        StringBuilder text = new StringBuilder();
        new Random(144).ints(length, first, last + 1).forEach(text::appendCodePoint);
        return text.toString();
    }

    /** With the real count of tokens, a document is cut within seconds, into pieces that are each small enough. */
    @ParameterizedTest
    @MethodSource("theLargestDocuments")
    void theLargestDocumentIsCutInTime(String text) {
        assertThat(Chunks.of(text, TokenCount::of)).hasSizeBetween(1, 5_000)
                .allSatisfy(chunk -> assertThat(TokenCount.of(chunk)).isLessThanOrEqualTo(Chunks.TOKENS + 10));
    }
}
