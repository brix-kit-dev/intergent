package aie.adapters.modeltokens;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import aie.ports.ModelPort.Role;
import aie.ports.ModelPort.Turn;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What a call is taken to have used when its provider does not tell (point 122). */
class TokenCountTest {

    /**
     * What OpenAI itself counts. The first four are printed for this vocabulary in its cookbook, "How to count tokens with
     * tiktoken"; its token counting endpoint gave the others on 2026-12-27, for gpt-6-luna and gpt-5.6-luna alike. A
     * fourth of the characters, as an estimate went before, is 10 for the digits and 15 for the base64.
     */
    static Stream<Arguments> textsThatOpenAiCounted() {
        return Stream.of(
                arguments("tiktoken is great!", 6),
                arguments("antidisestablishmentarianism", 6),
                arguments("2 + 2 = 4", 7),
                arguments("お誕生日おめでとう", 8),
                arguments("予約の時間を明日の午後三時に変更したいのですが、可能でしょうか。", 20),
                arguments("토요일 오후에 예약할 수 있을까요? 네 명입니다.", 14),
                arguments("4 8 1 5 1 6 2 3 4 2 1 0 8 6 4 2 0 9 7 5", 39),
                arguments("{\"id\":17,\"name\":\"A-3\",\"size\":[12,7.5],\"ok\":true}", 23),
                arguments("dGhpcyBpcyBub3QgYSBrZXksIGp1c3Qgc29tZSB0ZXh0IGluIGJhc2U2NA==", 39),
                arguments("𠮷𡈽𡌛𡑮𡢽", 20),
                arguments("😀🎉🧑🏽‍💻", 11));
    }

    @ParameterizedTest
    @MethodSource("textsThatOpenAiCounted")
    void itCountsAsOpenAiDoes(String text, long tokens) {
        assertThat(TokenCount.of(text)).isEqualTo(tokens);
    }

    @Test
    void theInputHasItsTextsAndWhatTheMessagesAndTheReplyAdd() {
        assertThat(TokenCount.ofInput("2 + 2 = 4", List.of(new Turn(Role.USER, "antidisestablishmentarianism"),
                new Turn(Role.ASSISTANT, "")))).isEqualTo(7 + 6 + 3 * 4 + 3);
    }

    /** The vocabulary has names of its own, which the library refuses in a text unless told not to. Anyone can type one. */
    @ParameterizedTest
    @ValueSource(strings = {"<|endoftext|>", "<|endofprompt|>"})
    void aNameOfTheVocabularysOwnIsTextLikeAnyOther(String name) {
        assertThat(TokenCount.of(name)).isGreaterThan(1);
    }

    /** Half of a character that takes two chars, as a visitor's JSON may hold and as the end of a piece may leave. */
    @Test
    void halfACharacterCountsToo() {
        assertThat(TokenCount.of("\uD83D")).isEqualTo(1);
        assertThat(TokenCount.of("a" + "\uD83D\uDE00".repeat(200))).isBetween(200L, 210L);
    }

    /** Whole, a run of spaces has fewer tokens than its pieces have, and one of random letters takes far longer. */
    @Test
    void aLongTextCountsAsItsPieces() {
        String piece = " ".repeat(200);

        assertThat(TokenCount.of(piece.repeat(10))).isEqualTo(10 * TokenCount.of(piece));
    }
}
