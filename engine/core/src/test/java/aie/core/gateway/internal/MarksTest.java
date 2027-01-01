package aie.core.gateway.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What goes out of an answer that names its documents (point 152), however it comes in pieces. */
class MarksTest {

    /**
     * The text without its marks, and the documents they name, the same whether it comes whole or a character at a time, but
     * for the spaces before a mark, which are gone by then.
     */
    private static String read(String text, int documents) {
        Marks whole = new Marks(documents);
        String clean = whole.piece(text) + whole.end();
        Marks slow = new Marks(documents);
        StringBuilder slowly = new StringBuilder();
        text.chars().forEach(c -> slowly.append(slow.piece(String.valueOf((char) c))));
        slowly.append(slow.end());
        assertThat(slowly.toString().replaceAll("\\h", "")).isEqualTo(clean.replaceAll("\\h", ""));
        assertThat(slow.cited()).isEqualTo(whole.cited());
        return clean + " " + whole.cited();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Open at 10 [doc2].           | Open at 10. [1]
            10時からです[doc1]。           | 10時からです。 [0]
            10時からです。[doc3][doc1]     | 10時からです。 [2, 0]
            Yes [doc1, doc2; 3] and [doc1]. | Yes and. [0, 1, 2]
            はい［ＤＯＣ１］               | はい［ＤＯＣ１］ []
            はい［doc２］                  | はい [1]
            はい【Doc 1、doc 2】。         | はい。 [0, 1]
            Yes [doc4] [doc0] [doc100].  | Yes. []
            """)
    void aMarkGoesAndSaysWhichDocumentsItNames(String said, String read) {
        assertThat(read(said, 3)).isEqualTo(read);
    }

    @ParameterizedTest
    @ValueSource(strings = {"See [1] and [document 2].", "[doc]", "doc1", "(doc1)", "[doc1234]", "A [", "a  b [d] [do] c ", "[docs1]",
            "[doc    1]", "[doc1,2,3,4,5,6,7,8,9,10,11]", " \t\u3000 \u00a0x", "[", " [ "})
    void anythingElseIsText(String said) {
        assertThat(read(said, 3)).isEqualTo(said + " []");
    }

    /** What cannot be a mark any more goes out at once, so that the answer streams as it is written. */
    @Test
    void onlyWhatMayBeAMarkWaits() {
        Marks marks = new Marks(1);

        assertThat(List.of(marks.piece("Open at 10"), marks.piece(" "), marks.piece("[do"), marks.piece("g] "), marks.piece("or [doc1]"),
                marks.piece(". ["), marks.end())).containsExactly("Open at 10", " ", "", "[dog] ", "or", ".", " [");
        assertThat(marks.cited()).containsExactly(0);
    }

    /** An answer that reaches its longest within a mark. */
    @ParameterizedTest
    @ValueSource(strings = {"[d", " [do", "[doc", "[doc1", "[doc1, doc2", "［ＤＯＣ", "【 Doc 1 "})
    void halfAMarkAtTheEndIsShownToNobody(String half) {
        assertThat(read("Open at 10 [doc2]." + half, 3)).isEqualTo("Open at 10." + (half.startsWith("［Ｄ") ? half : "") + " [1]");
    }

    @Test
    void aTextOfAnotherHasNoMarks() {
        assertThat(Marks.without("[doc1] a[doc2, 3] ［doc4］ [1] [dog] [doc")).isEqualTo("(doc1) a(doc2, 3) (doc4) [1] [dog] [doc");
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "\u00a0", "\u180e", "\u3000", "[", "[ ", "[doc1, ", "[doc", "[doc1"})
    void anAnswerMadeToBeSlowIsReadInAMoment(String part) {
        String answer = part.repeat(32_000 / part.length());
        long began = System.nanoTime();

        assertThat(read(answer, 3)).isEqualTo((part.contains("doc") ? answer.substring(part.length()).stripTrailing() : answer) + " []");
        assertThat(Marks.without(answer)).isEqualTo(answer);

        assertThat(Duration.ofNanos(System.nanoTime() - began)).as("a moment, on the busiest machine").isLessThan(Duration.ofSeconds(5));
    }
}
