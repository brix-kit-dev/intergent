package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.TestDatabase;
import aie.app.Exam.Evidence;
import aie.app.Exam.Kind;
import aie.app.Exam.Part;
import aie.app.Exam.Question;
import aie.app.Exam.Shown;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The exams are well made, and the knowledge base does no worse in those for practice than it did (point 165). */
class ExamTest {

    /**
     * Of the 40 questions for practice that have an answer, how many at least find the passages with it among those the model is
     * shown. It is what was last measured (docs/verification/knowledge-exam.md), and may rise and not fall.
     */
    private static final Map<String, Integer> FOUND = Map.of("help", 39, "manuals", 38, "policies", 37);

    static List<Exam> exams() throws IOException {
        return Exam.all(Exam.OURS);
    }

    @ParameterizedTest
    @MethodSource("exams")
    void anExamIsWellMade(Exam exam) {
        List<Question> questions = exam.questions();

        assertThat(questions).extracting(Question::id).doesNotHaveDuplicates().allMatch(id -> id.startsWith(exam.name() + "-"));
        assertThat(questions).hasSize(100).allSatisfy(question -> {
            assertThat(question.text()).isNotBlank();
            assertThat(question.answer()).isNotBlank();
            assertThat(question.before().isEmpty()).as(question.id()).isEqualTo(question.kind() != Kind.FOLLOW_UP);
            assertThat(question.evidence().isEmpty()).as(question.id()).isEqualTo(question.kind() == Kind.UNKNOWN);
            for (Evidence evidence : question.evidence()) {
                // Once, so that the passage which has it is the one with the answer.
                assertThat(Exam.squeezed(exam.document(evidence.document()).text()).split(Pattern.quote(
                        Exam.squeezed(evidence.text())), -1)).as("%s: %s", question.id(), evidence.text()).hasSize(2);
                assertThat(exam.isFor(question, evidence.document())).as(question.id()).isEqualTo(question.kind() != Kind.FORBIDDEN);
            }
        });
        for (Kind kind : Kind.values()) {
            assertThat(questions.stream().filter(question -> question.kind() == kind && question.part() == Part.PRACTICE))
                    .as("half of %s", kind).hasSize((int) questions.stream().filter(question -> question.kind() == kind).count() / 2);
        }
        assertThat(questions.stream().filter(question -> question.kind() == Kind.UNKNOWN)).as("without an answer").hasSizeGreaterThanOrEqualTo(15);
    }

    @Test
    void thePassagesWithTheAnswerAreShown() throws Exception {
        RecordedVectors vectors = new RecordedVectors(RecordedVectors.EXAM);
        try (PostgreSQLContainer container = TestDatabase.container()) {
            container.start();
            try (PgPool database = ExamRun.migrated(container)) {
                for (Exam exam : exams()) {
                    ExamRoom room = ExamRoom.open(container, database, exam, vectors);
                    List<Question> practice = exam.questions().stream().filter(question -> question.part() == Part.PRACTICE).toList();
                    int found = 0;
                    for (Question question : practice) {
                        List<Shown> shown = room.shown(question, ExamRoom.SHOWN);
                        assertThat(ExamRun.seesTooMuch(exam, question, shown)).as("%s is shown what is for others", question.id()).isFalse();
                        found += question.isAnswerable() && question.foundAfter(shown).isPresent() ? 1 : 0;
                    }
                    assertThat(found).as(exam.name()).isGreaterThanOrEqualTo(FOUND.get(exam.name()));
                }
            }
        }
    }
}
