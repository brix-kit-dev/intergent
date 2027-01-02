package aie.guard.supply;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class WorkflowPolicyTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-11-06");
    private static final String COMMIT = "3d3c42e5aac5ba805825da76410c181273ba90b1";
    private static final String DIGEST = "sha256:" + "a".repeat(64);
    private static final String HASH = "b".repeat(64);
    private static final String LEGAL = """
            name: CI
            on:
              push:
            permissions:
              contents: read
            jobs:
              verify:
                runs-on: ubuntu-24.04
                container:
                  image: eclipse-temurin:21@%s # JDK 21, released 2026-10-26
                env:
                  MAVEN_SHA256: %s # Maven 3.8.7, released 2022-12-24
                steps:
                  - uses: actions/checkout@%s # v7.0.1, released 2026-07-17
                    with:
                      persist-credentials: false
                  - run: |
                      curl -fSL --no-progress-meter --retry 20 --retry-delay 30 -o /tmp/m.tgz https://example.org/m.tgz
                      echo "$MAVEN_SHA256  /tmp/m.tgz" | sha256sum -c -
                  - run: engine/verify.sh
            """.formatted(DIGEST, HASH, COMMIT);

    /**
     * The eval gate's workflow as M3-13-3 writes it: on push and schedule, with the eval keys handed to one step, OpenAI's
     * and, since M3-9-5, Anthropic's.
     */
    private static final String EVAL = LEGAL.replace("on:\n  push:\n", """
            on:
              push:
                branches: ["**"]
                paths:
                  - prompts/**
              schedule:
                - cron: "17 3 * * 1"
            """) + """
                  - name: Ask the cases
                    env:
                      %s
                      %s
                    run: engine/evals.sh run "$RUNNER_TEMP/evals-repository"
            """.formatted(WorkflowPolicy.EVAL_OPENAI_KEY_LINE, WorkflowPolicy.EVAL_ANTHROPIC_KEY_LINE);

    private static List<String> violations(String text) {
        return WorkflowPolicy.violations("ci.yml", text, TODAY);
    }

    private static List<String> evalViolations(String text) {
        return WorkflowPolicy.violations("eval.yml", text, TODAY);
    }

    private static String replaced(String from, String to) {
        assertThat(LEGAL).contains(from);
        return LEGAL.replace(from, to);
    }

    @Test
    void theLegalWorkflowPasses() {
        assertThat(violations(LEGAL)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"v7", "v7.0.1", "main", "3d3c42e"})
    void anActionNotPinnedToACommitFails(String reference) {
        assertThat(violations(replaced("@" + COMMIT, "@" + reference)))
                .singleElement().asString().contains("S-8", "ci.yml:14", "not pinned to a commit");
    }

    @Test
    void anImageWithoutADigestFails() {
        assertThat(violations(replaced("eclipse-temurin:21@" + DIGEST, "eclipse-temurin:21")))
                .singleElement().asString().contains("S-8", "ci.yml:10", "not pinned to a digest");
    }

    @Test
    void aBadDownloadHashFails() {
        assertThat(violations(replaced(HASH, "abc")))
                .singleElement().asString().contains("S-8", "ci.yml:12", "not pinned to a sha256");
    }

    @Test
    void aPinWithoutAReleaseDateFails() {
        assertThat(violations(replaced(" # v7.0.1, released 2026-07-17", "")))
                .singleElement().asString().contains("S-8", "ci.yml:14", "released YYYY-MM-DD");
    }

    @ParameterizedTest
    @CsvSource({"2026-10-31,true", "2026-10-30,false"})
    void aToolHasToWaitSevenDays(String released, boolean tooNew) {
        List<String> problems = violations(replaced("released 2026-07-17", "released " + released));

        assertThat(!problems.isEmpty()).isEqualTo(tooNew);
        if (tooNew) {
            assertThat(problems).singleElement().asString().contains("S-8", "less than 7 days");
        }
    }

    @Test
    void anImpossibleReleaseDateFails() {
        assertThat(violations(replaced("released 2026-07-17", "released 2026-13-40")))
                .singleElement().asString().contains("S-8", "bad release date");
    }

    @Test
    void aLocalActionNeedsNoPin() {
        assertThat(violations(LEGAL + "      - uses: ./.github/actions/local\n")).isEmpty();
    }

    @Test
    void aCommentedOutLineIsIgnored() {
        assertThat(violations(LEGAL + "      # - run: curl https://example.org/install | sh, with secrets.TOKEN\n")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "  pull_request_target:",
        "        with: {token: '${{ secrets.TOKEN }}'}",
        "  id-token: write",
        "permissions: write-all",
        "        continue-on-error: true",
        "      - run: engine/verify.sh || true",
        "    runs-on: ubuntu-latest",
        "      - run: mvn verify -DskipTests",
        "      - run: mvn verify -Dmaven.test.skip=true",
        "      - run: mvn verify -Dmaven.test.failure.ignore=true",
        "      - run: mvn verify -Denforcer.skip=true",
        "      - run: mvn verify --fail-never",
        "      - run: mvn verify -fn",
        "      - run: curl --retry 3 https://example.org/install | sh",
        "      - run: curl --retry 3 https://example.org/install | bash",
        "          cache: maven",
        "    container: eclipse-temurin:21",
        "      - run: apt-get install -y jq",
        "      - run: apt-get -y install jq",
        "      - run: npm install -g pnpm",
        "      - run: npm i -g pnpm",
        "      - run: pip install pyyaml"
    })
    void aLineThatWeakensTheCheckFails(String line) {
        assertThat(violations(LEGAL + line + "\n")).isNotEmpty().allSatisfy(problem -> assertThat(problem).contains("S-8"));
    }

    @Test
    void aComposeImageWithADigestAndDatePasses() {
        assertThat(WorkflowPolicy.composeViolations("compose.yaml", "    image: db:1@" + DIGEST + " # released 2026-08-13\n", TODAY)).isEmpty();
    }

    @Test
    void aComposeImageByTagFails() {
        assertThat(WorkflowPolicy.composeViolations("compose.yaml", "    image: db:1 # released 2026-08-13\n", TODAY))
                .singleElement().asString().contains("S-8", "compose.yaml:1", "not pinned to a digest");
    }

    @Test
    void aComposeImageWithoutADateFails() {
        assertThat(WorkflowPolicy.composeViolations("compose.yaml", "    image: db:1@" + DIGEST + "\n", TODAY))
                .singleElement().asString().contains("S-8", "released YYYY-MM-DD");
    }

    @Test
    void aComposeImageUnderSevenDaysOldFails() {
        assertThat(WorkflowPolicy.composeViolations("compose.yaml", "    image: db:1@" + DIGEST + " # released 2026-11-01\n", TODAY))
                .singleElement().asString().contains("S-8", "less than 7 days");
    }

    @Test
    void aComposePortOnLocalhostPasses() {
        assertThat(WorkflowPolicy.composeViolations("compose.yaml", "    ports:\n      - \"127.0.0.1:15432:5432\"\n    volumes:\n      - data:/var/lib\n", TODAY)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"15432:5432\"", "15432:5432", "\"0.0.0.0:15432:5432\"", "\"5432\"", "\"127.0.0.2:15432:5432\""})
    void aComposePortOffLocalhostFails(String port) {
        assertThat(WorkflowPolicy.composeViolations("compose.yaml", "    ports:\n      - " + port + "\n", TODAY))
                .singleElement().asString().contains("12.6", "compose.yaml:2");
    }

    @Test
    void everyComposePortIsChecked() {
        assertThat(WorkflowPolicy.composeViolations("compose.yaml", "    ports:\n      - \"127.0.0.1:1:1\"\n      - \"2:2\"\n", TODAY))
                .singleElement().asString().contains("12.6", "compose.yaml:3");
    }

    @Test
    void portsWrittenOnOneLineFail() {
        assertThat(WorkflowPolicy.composeViolations("compose.yaml", "    ports: [\"15432:5432\"]\n", TODAY))
                .singleElement().asString().contains("12.6", "as a list");
    }

    @Test
    void aCacheActionFails() {
        assertThat(violations(LEGAL + "      - uses: actions/cache@" + COMMIT + " # v5, released 2026-01-01\n"))
                .singleElement().asString().contains("S-8", "cache");
    }

    @Test
    void permissionsMustBeReadOnly() {
        assertThat(violations(replaced("permissions:\n  contents: read\n", "")))
                .singleElement().asString().contains("S-8", "contents: read");
    }

    @Test
    void checkoutMustDropItsCredentials() {
        assertThat(violations(replaced("persist-credentials: false", "fetch-depth: 1")))
                .singleElement().asString().contains("S-8", "persist-credentials");
    }

    @Test
    void aDownloadMustBeChecked() {
        assertThat(violations(replaced("sha256sum -c -", "cat")))
                .singleElement().asString().contains("S-8", "sha256sum -c");
    }

    /** --retry-delay alone is left, so it must not count as --retry. */
    @Test
    void aDownloadWithoutRetriesFails() {
        assertThat(violations(replaced("--retry 20 ", "")))
                .singleElement().asString().contains("CI", "ci.yml:18", "must retry");
    }

    @Test
    void aDownloadThatRetriesZeroTimesFails() {
        assertThat(violations(replaced("--retry 20 ", "--retry 0 ")))
                .singleElement().asString().contains("CI", "ci.yml:18", "must retry");
    }

    @Test
    void retriesOnAContinuedLineCount() {
        assertThat(violations(replaced("--no-progress-meter --retry 20", "--no-progress-meter \\\n            --retry 20"))).isEmpty();
    }

    @Test
    void aContinuedDownloadIsNamedByItsFirstLine() {
        assertThat(violations(replaced("--retry 20 --retry-delay 30 ", "\\\n            --retry-delay 30 ")))
                .singleElement().asString().contains("CI", "ci.yml:18", "must retry");
    }

    @Test
    void aBackslashAtTheEndOfACommentContinuesNothing() {
        String text = replaced("          curl -fSL --no-progress-meter --retry 20 ", "          # fetch Maven \\\n          curl -fSL --no-progress-meter ");

        assertThat(violations(text)).singleElement().asString().contains("CI", "ci.yml:19", "must retry");
    }

    @Test
    void everyCurlInACommandIsChecked() {
        assertThat(violations(LEGAL + "      - run: curl --retry 3 -o a https://example.org/a && curl -o b https://example.org/b\n"))
                .singleElement().asString().contains("CI", "ci.yml:21", "must retry");
    }

    @Test
    void aDownloadWithWgetFails() {
        assertThat(violations(replaced("curl -fSL --no-progress-meter --retry 20 --retry-delay 30 -o", "wget -O")))
                .singleElement().asString().contains("CI", "ci.yml:18", "download with curl");
    }

    @Test
    void theEvalWorkflowMayHoldTheEvalKeys() {
        assertThat(EVAL).isNotEqualTo(LEGAL).contains("\n  schedule:\n", "\n          " + WorkflowPolicy.EVAL_OPENAI_KEY_LINE
                + "\n          " + WorkflowPolicy.EVAL_ANTHROPIC_KEY_LINE + "\n");
        assertThat(WorkflowPolicy.EVAL_KEY_LINES).containsExactly(WorkflowPolicy.EVAL_OPENAI_KEY_LINE,
                WorkflowPolicy.EVAL_ANTHROPIC_KEY_LINE);
        assertThat(evalViolations(EVAL)).isEmpty();
        for (String key : WorkflowPolicy.EVAL_KEY_LINES) {
            assertThat(evalViolations(EVAL.replace("          " + key + "\n", ""))).as("either key alone").isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ci.yml", "evals.yml", "eval.yaml", "Eval.yml", "release.yml"})
    void noOtherWorkflowMayHoldThem(String name) {
        assertThat(WorkflowPolicy.violations(name, EVAL, TODAY)).satisfiesExactly(
                problem -> assertThat(problem).contains("S-8", name + ":28", "CI holds no secrets but the eval keys"),
                problem -> assertThat(problem).contains("S-8", name + ":29", "CI holds no secrets but the eval keys"));
    }

    /** Every other way to name a secret fails, also in eval.yml, which already holds each key once. */
    @ParameterizedTest
    @ValueSource(strings = {
        "          OTHER: ${{ secrets.OTHER }}",
        "          OPENAI_API_KEY: ${{ secrets.EVAL_OPENAI_API_KEY }}",
        "          EVAL_OPENAI_API_KEY: ${{ secrets.OTHER }}",
        "          EVAL_OPENAI_API_KEY: ${{secrets.EVAL_OPENAI_API_KEY}}",
        "          EVAL_OPENAI_API_KEY: ${{ secrets.EVAL_OPENAI_API_KEY }} # the eval key",
        "          EVAL_OPENAI_API_KEY: ${{ SECRETS.EVAL_OPENAI_API_KEY }}",
        "          KEY: ${{ secrets['EVAL_OPENAI_API_KEY'] }}",
        "          ANTHROPIC_API_KEY: ${{ secrets.EVAL_ANTHROPIC_API_KEY }}",
        "          EVAL_ANTHROPIC_API_KEY: ${{ secrets.EVAL_OPENAI_API_KEY }}",
        "          EVAL_OPENAI_API_KEY: ${{ secrets.EVAL_ANTHROPIC_API_KEY }}",
        "          EVAL_ANTHROPIC_API_KEY: ${{secrets.EVAL_ANTHROPIC_API_KEY}}",
        "          EVAL_ANTHROPIC_API_KEY: ${{ secrets.EVAL_ANTHROPIC_API_KEY }} # the eval key",
        "          ALL: ${{ toJSON(secrets) }}",
        "    secrets: inherit",
        "      - run: echo \"${{ Secrets.EVAL_OPENAI_API_KEY }}\" | base64"
    })
    void aSecretNamedAnyOtherWayFails(String line) {
        assertThat(evalViolations(EVAL + line + "\n"))
                .singleElement().asString().contains("S-8", "eval.yml:31", "CI holds no secrets but the eval keys");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void eachEvalKeyIsNamedOnce(int key) {
        assertThat(evalViolations(EVAL + "      - run: engine/evals.sh run\n        env:\n          "
                + WorkflowPolicy.EVAL_KEY_LINES.get(key) + "\n"))
                .singleElement().asString().contains("S-8", "eval.yml:33", "each eval key is named once");
    }

    @ParameterizedTest
    @ValueSource(strings = {"pull_request:", "workflow_dispatch:", "workflow_run:", "issue_comment:", "release:", "- push",
        "push: {}", "\"schedule\":"})
    void theEvalKeyRunsOnlyOnPushAndSchedule(String event) {
        assertThat(evalViolations(EVAL.replace("on:\n", "on:\n  " + event + "\n")))
                .singleElement().asString().contains("S-8", "eval.yml:3", "only on push and schedule: " + event);
    }

    /** Either key alone holds the workflow to push and schedule (M3-9-5). */
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void eitherEvalKeyAloneRunsOnlyOnPushAndSchedule(int key) {
        String alone = EVAL.replace("          " + WorkflowPolicy.EVAL_KEY_LINES.get(1 - key) + "\n", "");

        assertThat(alone).isNotEqualTo(EVAL).contains(WorkflowPolicy.EVAL_KEY_LINES.get(key));
        assertThat(evalViolations(alone.replace("on:\n", "on:\n  pull_request:\n")))
                .singleElement().asString().contains("S-8", "eval.yml:3", "only on push and schedule: pull_request:");
    }

    @ParameterizedTest
    @ValueSource(strings = {"on: [push, schedule]\n", "on: push\n", "on: # events\n  push:\n", "\"on\":\n  push:\n", "true:\n  push:\n"})
    void theEvalKeysOnIsABlock(String on) {
        String text = EVAL.replace("on:\n  push:\n", on);

        assertThat(text).isNotEqualTo(EVAL);
        assertThat(evalViolations(text)).isNotEmpty().allSatisfy(problem -> assertThat(problem).contains("S-8", "write on:"));
    }

    /** A spelling of on the trigger pattern does not know leaves the events unchecked, so it fails too. */
    @ParameterizedTest
    @ValueSource(strings = {"\"o\\u006e\":\n", "? on\n:\n", "name2: x\n"})
    void theEvalKeyNeedsAPlainOn(String on) {
        String text = EVAL.replace("on:\n", on);

        assertThat(text).isNotEqualTo(EVAL);
        assertThat(evalViolations(text)).singleElement().asString().contains("S-8", "eval.yml", "write on: as a block");
    }

    /** A second on: in any spelling might be the one GitHub reads, so it fails before its events are read. */
    @ParameterizedTest
    @ValueSource(strings = {"on:", "\"on\":", "'on':", "true:", "on :"})
    void theEvalKeysOnIsWrittenOnce(String on) {
        assertThat(evalViolations(EVAL + on + "\n  pull_request:\n"))
                .singleElement().asString().contains("S-8", "eval.yml:31", "write on: once");
    }

    @ParameterizedTest
    @ValueSource(strings = {"    pull_request:", "   pull_request:", " pull_request:"})
    void anEventIndentedOtherwiseFails(String event) {
        assertThat(evalViolations(EVAL.replace("on:\n", "on:\n" + event + "\n")))
                .singleElement().asString().contains("S-8", "eval.yml:3", "indent each event");
    }

    @Test
    void commentsAndBlankLinesUnderOnAreNoEvents() {
        assertThat(evalViolations(EVAL.replace("on:\n", "on:\n  # pull_request: not now\n\n# the events\n"))).isEmpty();
    }

    /** The events are checked where the key is: a workflow without it may run on others, as the other rules allow. */
    @Test
    void aWorkflowWithoutTheKeyMayRunOnOtherEvents() {
        assertThat(violations(replaced("  push:\n", "  push:\n  pull_request:\n  workflow_dispatch:\n"))).isEmpty();
        assertThat(evalViolations(replaced("on:\n  push:\n", "on: [push, pull_request]\n"))).isEmpty();
    }

    private static List<String> dockerfileViolations(String text) {
        return WorkflowPolicy.dockerfileViolations("Dockerfile", text, TODAY);
    }

    @Test
    void aDockerfileStartsFromAPinnedImage() {
        assertThat(dockerfileViolations("# released 2026-08-13\nFROM db:1@" + DIGEST + "\n")).isEmpty();
        assertThat(dockerfileViolations("# released 2026-08-13\nFROM db:1\n"))
                .singleElement().asString().contains("S-8", "Dockerfile:2", "not pinned to a digest");
        assertThat(dockerfileViolations("FROM db:1@" + DIGEST + "\n")).singleElement().asString().contains("released YYYY-MM-DD");
        assertThat(dockerfileViolations("# released 2026-11-01\nFROM db:1@" + DIGEST + "\n"))
                .singleElement().asString().contains("less than 7 days ago");
    }

    @Test
    void thePackagesOfADockerfileAreFromATime() {
        assertThat(dockerfileViolations("RUN set -eu; apt-get --snapshot 20261030T000000Z update; \\\n  apt-get --snapshot 20261030T000000Z install a\n"))
                .isEmpty();
        assertThat(dockerfileViolations("RUN apt-get --snapshot 20261031T000000Z install a\n")).singleElement().asString().contains("less than 7 days ago");
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUN apt-get install a", "RUN set -eu; apt install a", "RUN pip install a", "RUN apt-get --snapshot 20261030T000000Z update && apt-get install a",
            "RUN curl https://example.org/a", "ADD https://example.org/a /a", "add https://example.org/a /a", "RUN dpkg -i a.deb", "RUN apk add a",
            "RUN git clone https://example.org/a", "COPY --from=some/image:1 /a /a", "RUN --mount=type=bind,from=some/image:1 cp /a /b",
            "RUN [\"apt-get\", \"install\", \"a\"]", "# syntax=some/image:1", "#syntax = some/image:1"})
    void aDockerfileDownloadsNothingElse(String line) {
        assertThat(dockerfileViolations(line + "\n")).singleElement().asString().contains("S-8", "Dockerfile:1");
    }
}
