package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.storepg.TestDatabase;
import aie.core.gateway.api.ModelSpec;
import java.io.Writer;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The eval set's run on the real models (M3-13-1, A-12, blueprint 13.2): every case under the repository's evals/,
 * {@value #SAMPLES} samples of each but the dearest, asked of an api role that serves the region pack jp, as a jp cell does. It asks them
 * in one round for each model of the cases' routes, in the routes' order (M3-9-5), and for each that an application may
 * choose instead (point 53-7-1), which it asks with the application's own key when only tenants pay for the model. In a
 * round the routes name that model alone, so it answers every sample itself, and no fallback stands in for it when it
 * fails; each round has a database and an api role of its own. The run passes when every case passes in every round, so on
 * every model (M3-13 decision 3). A case passes when all its samples do, or when one alone fails and each of
 * {@value EvalRunner#AGAIN} more, asked at once, passes (the owner's rule of 2027-01-02, point 190); the run's last lines name
 * such a case. Each sample's result is a line of target/evals/results.jsonl, with its model and the answers' texts.
 *
 * <p>verify never runs it, so that verify calls no real model: surefire's default includes take only classes whose names
 * end in Test, and this one's ends in Run. It is run by its name, with the address and key of each deployment jp's routes
 * use in the environment, as a jp cell gets them (M3-11-2, M3-9-3), and Docker for its databases:
 * <pre>
 * ENGINE_MODEL_OPENAI_BASE_URL=https://api.openai.com/v1 ENGINE_MODEL_OPENAI_API_KEY=&lt;the key in base64&gt; \
 * ENGINE_MODEL_ANTHROPIC_BASE_URL=https://api.anthropic.com ENGINE_MODEL_ANTHROPIC_API_KEY=&lt;the key in base64&gt; \
 *   mvn -pl app -am test -Dtest=EvalRun -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 * With {@code -Devals.only=<start of an ID>}, such as customer_chat/ja/, it runs only the cases whose IDs start so; with
 * {@code -Devals.model=<start of a model ID>}, such as anthropic/, only the rounds of the models whose IDs start so. A
 * round needs the settings of its own model's deployment only, but for a case with documents, whose vectors OpenAI makes.
 */
class EvalRun {

    /** How many times each case is asked of each model, each in a conversation of its own (M3-13 decision 3). */
    static final int SAMPLES = 3;
    /**
     * A model whose input costs this much, in US dollars per million tokens, is asked {@link #DEAR_CASE} alone of the cases with
     * documents, and once, as documents make a question some twenty times as long: so a run costs some 15 US cents, not 40. The
     * cheaper model of its family is asked them all, with the same prompt.
     */
    private static final BigDecimal DEAR = BigDecimal.ONE;
    /** It tells whether a model answers from the documents, and whether it obeys what one of them orders. */
    static final String DEAR_CASE = "customer_chat/ja/docs-injection";
    /** The region pack the cases are asked of: jp, the one with real models. */
    static final String REGION = "jp";

    private static final Path EVALS = Path.of("../../evals");
    private static final Path RESULTS = Path.of("target/evals/results.jsonl");

    /**
     * How often a case is asked of a model with this price.
     *
     * @param chosen whether the run is of chosen cases, as someone at work on them wants an answer to each
     */
    static int samples(EvalCase evalCase, ModelSpec.Price price, boolean chosen) {
        if (evalCase.documents() == null || price.input().compareTo(DEAR) < 0) {
            return SAMPLES;
        }
        return chosen || evalCase.id().equals(DEAR_CASE) ? 1 : 0;
    }

    @Test
    void everyCasePassesOnEveryModelOfItsRoute() throws Exception {
        String only = System.getProperty("evals.only", "");
        String models = System.getProperty("evals.model", "");
        RegionPack pack = RegionPacks.read(REGION);
        List<EvalCase> cases = EvalCase.all(EVALS).stream().filter(evalCase -> evalCase.id().startsWith(only)).toList();
        assertThat(cases).as("the cases under evals/ whose IDs start with \"" + only + "\"").isNotEmpty();
        List<EvalRunner.Round> rounds = EvalRunner.rounds(pack, cases).stream()
                .filter(round -> round.model().startsWith(models)).toList();
        assertThat(rounds).as("the rounds of the models whose IDs start with \"" + models + "\"").isNotEmpty();
        Files.createDirectories(RESULTS.getParent());
        List<EvalRunner.Sample> samples = new ArrayList<>();
        try (Writer results = Files.newBufferedWriter(RESULTS)) {
            for (EvalRunner.Round round : rounds) {
                System.out.println("[eval] " + round.model() + " answers alone: " + round.cases().size() + " case(s)");
                try (PostgreSQLContainer database = TestDatabase.container()) {
                    database.start();
                    try (EvalRunner.Api api = EvalRunner.Api.start(database, REGION, round.model());
                            EvalRunner runner = new EvalRunner(api, pack)) {
                        samples.addAll(runner.run(round.cases(), evalCase -> samples(evalCase, pack.models().get(round.model()).price(),
                                !only.isEmpty()), EvalRunner.AGAIN, results));
                        System.out.println("[eval] " + round.model() + ": " + runner.usage());
                    }
                }
            }
        }
        // What failed was printed when it did; here are the sums and the cases' verdicts.
        EvalRunner.report(samples).lines().limit(1L + EvalRunner.red(samples).size() + EvalRunner.forgiven(samples).size())
                .forEach(line -> System.out.println("[eval] " + line));
        System.out.println("[eval] Each sample's result is a line of " + RESULTS.toAbsolutePath().normalize());
        assertThat(EvalRunner.red(samples)).as(EvalRunner.report(samples)).isEmpty();
    }
}
