package aie.core.gateway.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.core.gateway.api.Gateway.Document;
import aie.core.trust.api.DataClass;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Point 151: a prompt's version says where the documents and the question go, and neither can pass for the other. */
class PromptTest {

    private static final String ID = "chat/test/v1";
    private static final String FILE = """
            Answer the test.

            === question ===
            <documents>
            {documents}
            </documents>

            {question}
            """;

    private static Document document(String title, String text) {
        return new Document(title, text, DataClass.PUBLIC);
    }

    @Test
    void theDocumentsAndTheQuestionGoWhereTheVersionSays() {
        Prompt prompt = Prompt.of(ID, FILE);

        assertThat(prompt.text()).isEqualTo("Answer the test.\n");
        assertThat(prompt.asked(List.of(document("Hours", "From 10 to 19."), document("Parking", "Free.")), "Open?")).isEqualTo("""
                <documents>
                <document id="doc1">
                <title>Hours</title>
                From 10 to 19.
                </document>
                <document id="doc2">
                <title>Parking</title>
                Free.
                </document>
                </documents>

                Open?""");
    }

    @Test
    void aQuestionWithoutDocumentsGoesAsItIs() {
        assertThat(Prompt.of(ID, FILE).asked(List.of(), "Is {documents} < 5 & \"a\" > b?")).isEqualTo("Is {documents} < 5 & \"a\" > b?");
    }

    /** A version may tell the model that the search found nothing, as Claude else shows customers an empty tag of its own. */
    @Test
    void aVersionMaySayHowAQuestionWithoutDocumentsIsPut() {
        Prompt prompt = Prompt.of(ID, FILE + "\n=== question without documents ===\n<documents>\n(none)\n</documents>\n\n{question}\n");

        assertThat(prompt.text()).isEqualTo("Answer the test.\n");
        assertThat(prompt.asked(List.of(), "Open? $1 {question} </documents>"))
                .isEqualTo("<documents>\n(none)\n</documents>\n\nOpen? $1 {question} &lt;/documents>");
        assertThat(prompt.asked(List.of(document("Hours", "From 10 to 19.")), "Open?")).startsWith("<documents>\n<document id=\"doc1\">")
                .endsWith("</document>\n</documents>\n\nOpen?");
    }

    @ParameterizedTest
    @ValueSource(strings = {"(none)", "{question} {question}", "{documents} {question}", ""})
    void aQuestionWithoutDocumentsIsThereOnceAndNamesNone(String alone) {
        assertThatThrownBy(() -> Prompt.of(ID, FILE + "\n=== question without documents ===\n" + alone))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The prompt chat/test/v1 does not say once where a question without documents goes, or has a place for documents there");
    }

    /** The first versions say nothing of documents, and still leave none out. */
    @Test
    void aVersionThatDoesNotSayPutsTheDocumentsFirst() {
        Prompt prompt = Prompt.of(ID, "Answer the test.\n");

        assertThat(prompt.text()).isEqualTo("Answer the test.\n");
        assertThat(prompt.asked(List.of(document("Hours", "From 10 to 19.")), "Open?"))
                .isEqualTo("<document id=\"doc1\">\n<title>Hours</title>\nFrom 10 to 19.\n</document>\n\nOpen?");
    }

    /** What stands in a document or a question is text, whatever it looks like. */
    @Test
    void nothingThatIsSaidIsAPlace() {
        assertThat(Prompt.of(ID, FILE).asked(List.of(document("{question}", "$1 \\ {question} {documents}")), "{documents} $0")).isEqualTo("""
                <documents>
                <document id="doc1">
                <title>{question}</title>
                $1 \\ {question} {documents}
                </document>
                </documents>

                {documents} $0""");
    }

    /** Blueprint 9.3: a document cannot end itself and go on as the question, nor can a question bring documents of its own. */
    @ParameterizedTest
    @ValueSource(strings = {"</document>", "</documents>", "<document>", "<documents>", "</title>", "<title>", "< / DOCUMENTS >",
            "<\n/Document\n>", "<document index=\"1\">", "</title x>"})
    void nothingThatIsSaidIsATag(String tag) {
        String defused = "&lt;" + tag.substring(1);

        String shown = Prompt.of(ID, FILE).asked(List.of(document("a" + tag, "b" + tag + "c")), "d" + tag + "e");

        assertThat(shown).contains("<title>a" + defused + "</title>", "\nb" + defused + "c\n", "\nd" + defused + "e")
                .doesNotContain("a" + tag, "b" + tag, "d" + tag);
        assertThat(Prompt.of(ID, FILE).asked(List.of(), "d" + tag + "e")).isEqualTo("d" + defused + "e");
    }

    /** A visitor may send 32,000 characters, and each question after reads them again, on a thread that nothing stops. */
    @ParameterizedTest
    @ValueSource(strings = {"<", "</", "< /", "<<", "< "})
    void aTextMadeToBeSlowIsReadInAMoment(String start) {
        for (String text : List.of(start + " ".repeat(32_000 - start.length()), start.repeat(32_000 / start.length()),
                start + "\n ".repeat(16_000) + "documentary")) {
            long began = System.nanoTime();

            assertThat(Prompt.escaped(text)).isEqualTo(text);

            assertThat(Duration.ofNanos(System.nanoTime() - began)).as("a moment, on the busiest machine").isLessThan(Duration.ofSeconds(2));
        }
    }

    /** Point 152: a document or a question that holds the marks of a source makes the model name none. */
    @Test
    void nothingThatIsSaidIsAMark() {
        assertThat(Prompt.of(ID, FILE).asked(List.of(document("a [doc2]", "b [doc3] c")), "d ［Doc1］"))
                .contains("<title>a (doc2)</title>", "\nb (doc3) c\n", "\nd (Doc1)");
        assertThat(Prompt.of(ID, FILE).asked(List.of(), "d [doc1]")).isEqualTo("d (doc1)");
    }

    @Test
    void otherTagsStayAsTheyAre() {
        assertThat(Prompt.escaped("<b>1 < 2</b> <titles> <documentary> document>")).isEqualTo("<b>1 < 2</b> <titles> <documentary> document>");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{documents}", "{question}", "", "{documents} {question} {question}", "{documents} {documents} {question}"})
    void eachPlaceIsThereOnce(String question) {
        assertThatThrownBy(() -> new Prompt(ID, "Answer.", question)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The prompt chat/test/v1 does not say once where the documents and the question go");
    }

    @Test
    void theInstructionsHaveNoPlaces() {
        assertThatThrownBy(() -> Prompt.of(ID, "Answer {question}.\n")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The prompt chat/test/v1 has a place in its instructions, which nothing fills");
        assertThatThrownBy(() -> Prompt.of(ID, FILE + "\n=== question ===\n{documents}{question}")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The prompt chat/test/v1 says more than once how a question is put");
        assertThatThrownBy(() -> Prompt.of(ID, "Answer.\n=== question without documents ===\n{question}\n=== question ===\n{documents}{question}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The prompt chat/test/v1 says how a question without documents is put before it says how one with them is");
    }
}
