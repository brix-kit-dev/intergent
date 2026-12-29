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
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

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

    /** The largest documents there can be, 1 MiB of them, of the kinds that take the longest to count. */
    static Stream<Named<String>> theLargestDocuments() {
        return Stream.of(Named.of("prose", "ご注文の商品は、通常2営業日以内に発送いたします。".repeat(14_000)),
                Named.of("one letter", "x".repeat(1_048_576)),
                Named.of("short lines", "a\n".repeat(524_288)),
                Named.of("empty lines", "a" + "\n".repeat(1_048_575)),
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
