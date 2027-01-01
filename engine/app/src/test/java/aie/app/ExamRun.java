package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.TestDatabase;
import aie.app.Exam.Kind;
import aie.app.Exam.Part;
import aie.app.Exam.Question;
import aie.app.Exam.Shown;
import aie.ports.EmbeddingPort;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Sits the exams and prints how often the passages with the answer are among those that the model is shown (point 165). verify
 * never runs it, as with {@link EvalRun}; {@link ExamTest} keeps to what it found with the questions for practice.
 * <pre>
 * SHOP_VECTORS_KEY=&lt;OpenAI's key&gt; mvn -pl app -am test -Dtest=ExamRun -Dsurefire.failIfNoSpecifiedTests=false \
 *   -Dexam.part=final -Dexam.vectors=/exams/vectors.tsv -Dexam.also=/exams/public
 * </pre>
 * <ul>
 *   <li>{@code exam.part}: practice, which is also what it does without, or final. It names the questions for practice that
 *       found nothing, and never those of the final part: nothing may be changed for the sake of one of them.
 *   <li>{@code exam.vectors}: where it keeps the vectors, so that only new texts cost anything. Without it only the
 *       repository's are there.
 *   <li>{@code exam.also}: the folder of one more exam, such as the public one, whose documents may not be in the repository.
 *   <li>{@code exam.only}: the name of the one exam to sit.
 * </ul>
 */
class ExamRun {

    /** How many passages a search is asked for, to tell how the score would be with more of them or with fewer. */
    private static final int ASKED = 50;
    private static final List<Integer> FIRST = List.of(1, 3, 5, ExamRoom.SHOWN, 20, ASKED);

    @Test
    void howOftenThePassagesWithTheAnswerAreShown() throws Exception {
        Part part = Part.valueOf(System.getProperty("exam.part", "practice").toUpperCase(Locale.ROOT));
        String also = System.getProperty("exam.also");
        String only = System.getProperty("exam.only");
        List<Path> folders = new ArrayList<>(Exam.folders(Exam.OURS));
        if (also != null) {
            folders.add(Path.of(also));
        }
        List<Exam> exams = new ArrayList<>();
        for (Path folder : folders) {
            if (only == null || folder.endsWith(only)) {
                exams.add(Exam.read(folder));
            }
        }
        if (only == null || only.equals("shop")) {
            exams.add(Exam.shop());
        }
        exams.removeIf(exam -> of(exam, part, question -> true).isEmpty());
        assertThat(exams).as("the exams with questions of this part").isNotEmpty();
        EmbeddingPort vectors = vectors();
        try (PostgreSQLContainer container = TestDatabase.container()) {
            container.start();
            try (PgPool database = migrated(container); ExecutorService all = Executors.newFixedThreadPool(4)) {
                List<Future<String>> reports = new ArrayList<>();
                for (Exam exam : exams) {
                    reports.add(all.submit(() -> report(exam, part, ExamRoom.open(container, database, exam, vectors))));
                }
                for (Future<String> report : reports) {
                    System.out.println(report.get());
                }
            }
        }
    }

    private static EmbeddingPort vectors() throws IOException {
        String kept = System.getProperty("exam.vectors");
        return new RecordedVectors(kept == null ? RecordedVectors.EXAM : Path.of(kept));
    }

    static PgPool migrated(PostgreSQLContainer container) throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(container, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password="
                + TestDatabase.APP_PASSWORD).getExitCode()).isZero();
        assertThat(MigrateRole.run("--engine.database.url=" + container.getJdbcUrl(), "--engine.owner.password="
                + TestDatabase.OWNER_PASSWORD)).isZero();
        return PgRuntime.pool(container.getJdbcUrl(), TestDatabase.APP_PASSWORD, 10);
    }

    private static List<Question> of(Exam exam, Part part, Predicate<Question> which) {
        return exam.questions().stream().filter(question -> question.part() == part && which.test(question)).toList();
    }

    private static String report(Exam exam, Part part, ExamRoom room) {
        StringBuilder report = new StringBuilder("[exam] " + exam.name() + ", " + part.name().toLowerCase(Locale.ROOT) + ": "
                + Exam.kinds(of(exam, part, question -> true)));
        room.prepare(of(exam, part, question -> question.kind() != Kind.UNKNOWN));
        List<Question> answerable = of(exam, part, Question::isAnswerable);
        for (Map.Entry<String, BiFunction<Question, Integer, List<Shown>>> way : new TreeMap<String,
                BiFunction<Question, Integer, List<Shown>>>(Map.of("by both", room::shown, "by words", room::shownByWords)).entrySet()) {
            Map<Kind, List<Optional<Integer>>> found = new TreeMap<>();
            List<String> missed = new ArrayList<>();
            for (Question question : answerable) {
                Optional<Integer> after = question.foundAfter(way.getValue().apply(question, ASKED));
                found.computeIfAbsent(question.kind(), kind -> new ArrayList<>()).add(after);
                if (after.isEmpty() || after.get() > ExamRoom.SHOWN) {
                    missed.add(question.id() + after.map(place -> " (" + place + ")").orElse(""));
                }
            }
            report.append("\n[exam]   ").append(way.getKey()).append(", found among the first ").append(FIRST).append(':');
            line(report, "all", found.values().stream().flatMap(List::stream).toList());
            found.forEach((kind, places) -> line(report, kind.name().toLowerCase(Locale.ROOT).replace('_', ' '), places));
            if (part == Part.PRACTICE && !missed.isEmpty()) {
                report.append("\n[exam]     not shown: ").append(String.join(", ", missed));
            }
        }
        List<Question> forbidden = of(exam, part, question -> question.kind() == Kind.FORBIDDEN);
        if (!forbidden.isEmpty()) {
            report.append("\n[exam]   shown what they may not see: ").append(forbidden.stream().filter(question -> seesTooMuch(exam, question,
                    room.shown(question, ASKED))).count()).append(" of ").append(forbidden.size());
        }
        return report.toString();
    }

    private static void line(StringBuilder report, String name, List<Optional<Integer>> places) {
        report.append("\n[exam]     ").append(String.format("%-14s %3d:", name, places.size()));
        FIRST.forEach(first -> report.append(String.format(" %5.1f%%", 100.0 * places.stream().flatMap(Optional::stream)
                .filter(place -> place <= first).count() / places.size())));
        report.append(String.format("   mean of 1/place %.3f", places.stream().mapToDouble(place -> place.map(at -> 1.0 / at).orElse(0.0))
                .average().orElse(0)));
    }

    /** Whether any passage is from a document that the one who asks may not see. */
    static boolean seesTooMuch(Exam exam, Question question, List<Shown> passages) {
        return passages.stream().map(Shown::document).filter(Objects::nonNull).anyMatch(document -> !exam.isFor(question, document));
    }
}
