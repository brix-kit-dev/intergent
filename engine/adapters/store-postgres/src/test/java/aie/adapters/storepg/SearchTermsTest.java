package aie.adapters.storepg;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** How texts are cut for the search (point 146). A change here makes every index useless: see {@link SearchTerms#TOKENIZER}. */
class SearchTermsTest {

    @Test
    void japaneseAndChineseAreCutIntoTwoCharactersEach() {
        assertThat(SearchTerms.query("営業時間は？")).isEqualTo("'営業' | '業時' | '時間' | '間は'");
        assertThat(SearchTerms.query("退货政策")).isEqualTo("'退货' | '货政' | '政策'");
    }

    @Test
    void otherWordsStayWholeInSmallLetters() {
        assertThat(SearchTerms.query("Is the Shipping FREE to Osaka 24h？ ＡＢＣ")).isEqualTo("'shipping' | 'free' | 'osaka' | '24h' | 'abc'");
    }

    @Test
    void aVectorHasThePlacesOfEachTerm() {
        assertThat(SearchTerms.vector("Open?", "open now, open late")).isEqualTo("'open':1A,2,4 'now':3 'late':5");
        assertThat(SearchTerms.vector("営業中", "")).isEqualTo("'営業':1A '業中':2A");
        assertThat(SearchTerms.vector("？", "…！")).isEmpty();
    }

    /** Signs that mean something to PostgreSQL are part of a term, or gone. */
    @Test
    void noSignOfAQuestionIsAnOperator() {
        assertThat(SearchTerms.query("it's a & b | !c:* <-> (d) \\ 'e'")).isEqualTo("'it''s' | 'b' | 'c' | 'd' | 'e'");
        assertThat(SearchTerms.query(" ?!…")).isEmpty();
    }

    /** What is asked for may come after many polite words. */
    @Test
    void ofALongQuestionHiraganaGoesFirst() {
        String polite = "いつもたいへんおせわになっておりますところまことにおそれいりますがひとつおたずねしたいことがございましてごれんらくさせていただきましたどうぞよろしくおねがいいたします";

        assertThat(SearchTerms.query(polite + "。ギフト包装はSサイズ")).contains("'ギフ'", "'包装'", "'いつ'").doesNotContain("'たし'");
        assertThat(SearchTerms.query("包装はいくら")).as("a short one is searched whole").isEqualTo("'包装' | '装は' | 'はい' | 'いく' | 'くら'");
    }

    @Test
    void aLongQuestionIsCutShort() {
        String question = IntStream.range(0, 1_000).mapToObj(i -> "w" + i % 200).collect(Collectors.joining(" "));

        assertThat(SearchTerms.query(question).split(" \\| ")).hasSize(SearchTerms.ASKED).startsWith("'w0'", "'w1'").doesNotHaveDuplicates();
    }
}
