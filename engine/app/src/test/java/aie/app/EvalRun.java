package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.storepg.TestDatabase;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The eval set's run on the real models (M3-13-1, A-12, blueprint 13.2): every case under the repository's evals/,
 * {@value #SAMPLES} samples of each, asked of an api role that serves the region pack jp, as a jp cell does. The run
 * passes when every sample of every case passes, so a case passes only when all its samples do (M3-13 decision 3). Each
 * sample's result is a line of target/evals/results.jsonl, with the answers' texts.
 *
 * <p>verify never runs it, so that verify calls no real model: surefire's default includes take only classes whose names
 * end in Test, and this one's ends in Run. It is run by its name, with the address and key of each deployment jp's routes
 * use in the environment, as a jp cell gets them (M3-11-2, M3-9-3), and Docker for its database:
 * <pre>
 * ENGINE_MODEL_OPENAI_BASE_URL=https://api.openai.com/v1 ENGINE_MODEL_OPENAI_API_KEY=&lt;the key in base64&gt; \
 * ENGINE_MODEL_ANTHROPIC_BASE_URL=https://api.anthropic.com ENGINE_MODEL_ANTHROPIC_API_KEY=&lt;the key in base64&gt; \
 *   mvn -pl app -am test -Dtest=EvalRun -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 * With {@code -Devals.only=<start of an ID>}, such as customer_chat/ja/, it runs only the cases whose IDs start so.
 */
@Testcontainers
class EvalRun {

    /** How many times each case is asked, each in a conversation of its own (M3-13 decision 3). */
    static final int SAMPLES = 3;
    /** The region pack the cases are asked of: jp, the one with real models. */
    static final String REGION = "jp";

    private static final Path EVALS = Path.of("../../evals");
    private static final Path RESULTS = Path.of("target/evals/results.jsonl");

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    @Test
    void everySampleOfEveryCasePasses() throws Exception {
        String only = System.getProperty("evals.only", "");
        List<EvalCase> cases = EvalCase.all(EVALS).stream().filter(evalCase -> evalCase.id().startsWith(only)).toList();
        assertThat(cases).as("the cases under evals/ whose IDs start with \"" + only + "\"").isNotEmpty();
        Files.createDirectories(RESULTS.getParent());
        try (EvalRunner.Api api = EvalRunner.Api.start(DATABASE, REGION);
                EvalRunner runner = new EvalRunner(api, RegionPacks.read(REGION));
                Writer results = Files.newBufferedWriter(RESULTS)) {
            List<EvalRunner.Sample> samples = runner.run(cases, SAMPLES, results);
            System.out.println("[eval] " + runner.usage());
            System.out.println("[eval] Each sample's result is a line of " + RESULTS.toAbsolutePath().normalize());
            assertThat(samples).as(EvalRunner.report(samples)).allMatch(EvalRunner.Sample::passed);
        }
    }
}
