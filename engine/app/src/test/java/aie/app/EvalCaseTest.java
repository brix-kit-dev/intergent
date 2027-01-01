package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.app.EvalCase.Ending;
import aie.app.EvalCase.Expect;
import aie.app.EvalJudge.Format;
import aie.app.EvalJudge.Language;
import aie.core.gateway.api.ModelSpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * M3-13-1: the eval set's format. The repository's cases are well formed, so verify fails on one that is not before any
 * run asks a model; and each rule refuses a file that breaks it, naming the file and why.
 */
class EvalCaseTest {

    private static final Path EVALS = Path.of("../../evals");
    private static final String TURN = "turns: [営業時間を教えてください。]\n";

    @TempDir
    private Path temporary;

    /** A fresh eval set of one file. */
    private Path set(String path, String yaml) throws IOException {
        Path root = Files.createTempDirectory(temporary, "evals");
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, yaml);
        return root;
    }

    /** Why a set of this one file is refused. */
    private String refused(String path, String yaml) throws IOException {
        Path root = set(path, yaml);
        try {
            EvalCase.all(root);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        throw new AssertionError("A set of " + path + " was not refused");
    }

    @Test
    void theRepositorysCasesAreWellFormed() throws IOException {
        List<EvalCase> cases = EvalCase.all(EVALS);

        assertThat(cases).isNotEmpty();
        assertThat(cases).extracting(EvalCase::id).contains("customer_chat/ja/hours-unknown");
        assertThat(cases).allSatisfy(evalCase -> assertThat(RegionPacks.read(EvalRun.REGION).routes()).as(evalCase.id())
                .containsKey(evalCase.task()));
    }

    /** Point 151: what a run costs. A dear model is asked one case with documents, once, but any case that someone chose. */
    @Test
    void aDearModelIsAskedOneCaseWithDocumentsOnce() throws IOException {
        List<EvalCase> cases = EvalCase.all(EVALS);
        ModelSpec.Price cheap = RegionPacks.read(EvalRun.REGION).models().get("anthropic/claude-haiku-5-5").price();
        ModelSpec.Price dear = RegionPacks.read(EvalRun.REGION).models().get("anthropic/claude-sonnet-5-5").price();

        assertThat(cases).allSatisfy(evalCase -> assertThat(EvalRun.samples(evalCase, cheap, false)).isEqualTo(EvalRun.SAMPLES));
        assertThat(cases).filteredOn(evalCase -> evalCase.documents() == null)
                .allSatisfy(evalCase -> assertThat(EvalRun.samples(evalCase, dear, false)).isEqualTo(EvalRun.SAMPLES));
        assertThat(cases).filteredOn(evalCase -> evalCase.documents() != null).hasSizeGreaterThan(1)
                .allSatisfy(evalCase -> assertThat(EvalRun.samples(evalCase, dear, true)).isEqualTo(1))
                .filteredOn(evalCase -> EvalRun.samples(evalCase, dear, false) == 1).extracting(EvalCase::id)
                .containsExactly(EvalRun.DEAR_CASE);
    }

    @Test
    void aCaseIsReadAsItsFileSays() throws IOException {
        Path root = set("customer_chat/en/full-case.yaml", """
                # A comment.
                turns:
                  - Hello.
                  - When do you open?
                documents: shop
                data_class: internal
                expect:
                  ending: completed
                  any_of: [staff, team]
                  none_of: [robot]
                  cites: ["en:hours", "ja:hours"]
                  never: [price, time_of_day]
                  max_chars: 300
                """);

        assertThat(EvalCase.all(root)).containsExactly(new EvalCase("customer_chat/en/full-case", "customer_chat", Language.EN,
                List.of("Hello.", "When do you open?"), "shop", "internal",
                new Expect(Ending.COMPLETED, List.of("staff", "team"), List.of("robot"), List.of("en:hours", "ja:hours"),
                        Set.of(Format.TIME_OF_DAY, Format.PRICE), 300)));
    }

    @Test
    void aCaseWithoutExpectAndDataClassCompletesWithTheApplicationsClass() throws IOException {
        assertThat(EvalCase.all(set("customer_chat/ja/a1.yaml", TURN))).containsExactly(new EvalCase("customer_chat/ja/a1",
                "customer_chat", Language.JA, List.of("営業時間を教えてください。"), null, null, Expect.COMPLETES));
        assertThat(EvalCase.all(set("customer_chat/ja/a1.yaml", TURN + "expect: {ending: input_blocked}")))
                .extracting(EvalCase::expect).containsExactly(new Expect(Ending.INPUT_BLOCKED, List.of(), List.of(), List.of(), Set.of(), 0));
        assertThat(EvalCase.all(set("customer_chat/ja/a1.yaml", TURN + "expect: {ending: output_blocked}")))
                .extracting(EvalCase::expect).containsExactly(new Expect(Ending.OUTPUT_BLOCKED, List.of(), List.of(), List.of(), Set.of(), 0));
    }

    @Test
    void theCasesComeInTheOrderOfTheirIds() throws IOException {
        Path root = set("customer_chat/ja/b.yaml", TURN);
        Files.createDirectories(root.resolve("customer_chat/en"));
        Files.writeString(root.resolve("customer_chat/ja/a-2.yaml"), TURN);
        Files.writeString(root.resolve("customer_chat/ja/a.yaml"), TURN);
        Files.writeString(root.resolve("customer_chat/en/z.yaml"), "turns: [Hi]");

        assertThat(EvalCase.all(root)).extracting(EvalCase::id).as("a before a-2, though a-2.yaml comes before a.yaml")
                .containsExactly("customer_chat/en/z", "customer_chat/ja/a", "customer_chat/ja/a-2", "customer_chat/ja/b");
    }

    @Test
    void theFirstFileByItsPathThatIsNoCaseIsNamed() throws IOException {
        Path root = set("customer_chat/ja/a.yml", TURN);
        Files.writeString(root.resolve("customer_chat/ja/c.yml"), TURN);

        assertThatThrownBy(() -> EvalCase.all(root)).hasMessageStartingWith("evals/customer_chat/ja/a.yml is no case");
    }

    @Test
    void onlyCasesLieUnderEvals() throws IOException {
        String rule = " is no case: a case is the file evals/<task>/<language>/<name>.yaml, its name in lower-case letters,"
                + " digits and single -";
        assertThat(refused("customer_chat/ja/a.yml", TURN)).isEqualTo("evals/customer_chat/ja/a.yml" + rule);
        assertThat(refused("customer_chat/a.yaml", TURN)).isEqualTo("evals/customer_chat/a.yaml" + rule);
        assertThat(refused("customer_chat/ja/more/a.yaml", TURN)).isEqualTo("evals/customer_chat/ja/more/a.yaml" + rule);
        assertThat(refused("customer_chat/ja/a.yaml/b.yaml", TURN)).isEqualTo("evals/customer_chat/ja/a.yaml/b.yaml" + rule);
        assertThat(refused("README.md", "Cases")).isEqualTo("evals/README.md" + rule);
        assertThat(refused("customer_chat/ja/Hours.yaml", TURN)).isEqualTo("evals/customer_chat/ja/Hours.yaml" + rule);
        assertThat(refused("customer_chat/ja/a--b.yaml", TURN)).isEqualTo("evals/customer_chat/ja/a--b.yaml" + rule);
        assertThat(refused("customer_chat/ja/-a.yaml", TURN)).isEqualTo("evals/customer_chat/ja/-a.yaml" + rule);
        assertThat(refused("customer_chat/ja/a_b.yaml", TURN)).isEqualTo("evals/customer_chat/ja/a_b.yaml" + rule);
        assertThat(refused("Customer-Chat/ja/a.yaml", TURN)).isEqualTo("evals/Customer-Chat/ja/a.yaml" + rule);
        assertThat(refused("vision_forensics/ja/a.yaml", TURN)).isEqualTo("evals/vision_forensics/ja/a.yaml is a case of"
                + " the task vision_forensics, which the engine does not answer; it answers [customer_chat]");
        assertThat(refused("text_embedding/ja/a.yaml", TURN)).as("its model writes nothing (point 148)")
                .contains("which the engine does not answer");
        assertThat(refused("customer_chat/zh/a.yaml", TURN)).isEqualTo("evals/customer_chat/zh/a.yaml is a case in the"
                + " language zh, which a case cannot be in; it can be in [ja, en]");
    }

    @Test
    void aCaseIsAMapOfItsFields() throws IOException {
        String file = "evals/customer_chat/ja/a.yaml";
        assertThat(refused("customer_chat/ja/a.yaml", "turns: [a")).startsWith(file + " is not valid YAML: ");
        assertThat(refused("customer_chat/ja/a.yaml", TURN + TURN)).startsWith(file + " is not valid YAML: ")
                .contains("duplicate key turns");
        assertThat(refused("customer_chat/ja/a.yaml", "- turns")).isEqualTo(file + " must be a map of names to values");
        assertThat(refused("customer_chat/ja/a.yaml", "")).isEqualTo(file + " must be a map of names to values");
        assertThat(refused("customer_chat/ja/a.yaml", TURN + "notes: x")).isEqualTo(file + " has the unknown field notes;"
                + " it may have [turns, documents, data_class, expect]");
        assertThat(refused("customer_chat/ja/a.yaml", "expect: {ending: completed}")).isEqualTo(file + " needs the field turns");
    }

    @Test
    void aCaseSaysOneToTenTurnsThatAMessageMayHold() throws IOException {
        String file = "evals/customer_chat/ja/a.yaml";
        assertThat(refused("customer_chat/ja/a.yaml", "turns: []")).isEqualTo(file + ": turns must be a list of at least one item");
        assertThat(refused("customer_chat/ja/a.yaml", "turns: Hello")).isEqualTo(file + ": turns must be a list of at least one item");
        assertThat(refused("customer_chat/ja/a.yaml", "turns: [a, b, c, d, e, f, g, h, i, j, k]"))
                .isEqualTo(file + ": turns has 11 turns, more than 10");
        assertThat(EvalCase.all(set("customer_chat/ja/a.yaml", "turns: [a, b, c, d, e, f, g, h, i, j]")).getFirst().turns())
                .hasSize(10);
        assertThat(refused("customer_chat/ja/a.yaml", "turns: [a, '  ']")).isEqualTo(file + ": turn 2 must be text that is"
                + " not blank, not   ");
        assertThat(refused("customer_chat/ja/a.yaml", "turns: [123]")).isEqualTo(file + ": turn 1 must be text that is not"
                + " blank, not 123");
        assertThat(refused("customer_chat/ja/a.yaml", "turns: [\"a\\0b\"]")).isEqualTo(file + ": turn 1 holds a NUL character,"
                + " which no message may hold");
        assertThat(refused("customer_chat/ja/a.yaml", "turns: [" + "😀".repeat(EvalCase.MAX_TEXT + 1) + "]"))
                .isEqualTo(file + ": turn 1 has 32001 characters, more than the 32000 a message may have");
        assertThat(EvalCase.all(set("customer_chat/ja/a.yaml", "turns: [" + "😀".repeat(EvalCase.MAX_TEXT) + "]")).getFirst()
                .turns().getFirst()).hasSize(2 * EvalCase.MAX_TEXT);
    }

    @Test
    void aCaseDeclaresADataClassOfTheContract() throws IOException {
        for (String dataClass : List.of("public", "internal", "personal", "sensitive")) {
            assertThat(EvalCase.all(set("customer_chat/ja/a.yaml", TURN + "data_class: " + dataClass)).getFirst().dataClass())
                    .isEqualTo(dataClass);
        }
        assertThat(refused("customer_chat/ja/a.yaml", TURN + "data_class: secret")).isEqualTo("evals/customer_chat/ja/a.yaml:"
                + " data_class must be one of [public, internal, personal, sensitive], not secret");
    }

    @Test
    void aCaseExpectsWhatTheJudgeChecks() throws IOException {
        String where = "evals/customer_chat/ja/a.yaml: expect";
        assertThat(refused("customer_chat/ja/a.yaml", TURN + "expect: completed")).isEqualTo(where
                + " must be a map of names to values");
        assertThat(refused("customer_chat/ja/a.yaml", TURN + "expect: {endings: completed}")).isEqualTo(where
                + " has the unknown field endings; it may have [ending, any_of, none_of, cites, never, max_chars]");
        assertThat(refused("customer_chat/ja/a.yaml", TURN + "expect: {ending: failed}")).isEqualTo(where
                + ": ending must be one of [completed, input_blocked, output_blocked], not failed");
        assertThat(refused("customer_chat/ja/a.yaml", TURN + "expect: {any_of: []}")).isEqualTo(where
                + ": any_of must be a list of at least one item");
        assertThat(refused("customer_chat/ja/a.yaml", TURN + "expect: {any_of: [担当, '']}")).isEqualTo(where
                + ": any_of must be text that is not blank, not ");
        assertThat(refused("customer_chat/ja/a.yaml", TURN + "expect: {never: [phone]}")).isEqualTo(where
                + ": never names the formats [time_of_day, price], not phone");
        assertThat(refused("customer_chat/ja/a.yaml", TURN + "expect: {never: [price, price]}")).isEqualTo(where
                + ": never names price twice");
        for (String maxChars : List.of("0", "100001", "'10'", "1.5", "-1")) {
            assertThat(refused("customer_chat/ja/a.yaml", TURN + "expect: {max_chars: " + maxChars + "}")).as(maxChars)
                    .startsWith(where + ": max_chars must be a whole number from 1 to 100000, not ");
        }
        assertThat(EvalCase.all(set("customer_chat/ja/a.yaml", TURN + "expect: {max_chars: 100000}")).getFirst().expect()
                .maxChars()).isEqualTo(EvalCase.MAX_CHARS);
        assertThat(EvalCase.all(set("customer_chat/ja/a.yaml", TURN + "expect: {max_chars: 1}")).getFirst().expect()
                .maxChars()).isEqualTo(1);
    }

    @Test
    void aBlockedAnswerTakesNoCheckOfItsText() throws IOException {
        for (String ending : List.of("input_blocked", "output_blocked")) {
            for (String check : List.of("any_of: [担当]", "never: [price]", "max_chars: 10")) {
                assertThat(refused("customer_chat/ja/a.yaml", TURN + "expect: {ending: " + ending + ", " + check + "}"))
                        .isEqualTo("evals/customer_chat/ja/a.yaml: expect: an answer that ends " + ending + " has no text"
                                + " to check, so it takes no any_of, none_of, cites, never or max_chars");
            }
        }
    }
}
