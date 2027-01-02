package aie.guard.supply;

import static org.assertj.core.api.Assertions.assertThat;

import aie.guard.supply.DependencyLock.Entry;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Runs the rules on the real files, and keeps the rules themselves from being switched off. */
class RepositoryFilesTest {

    private static Path engine;
    private static Path repository;

    @BeforeAll
    static void findTheRepository() throws URISyntaxException {
        Path testClasses = Path.of(RepositoryFilesTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        engine = testClasses.getParent().getParent().getParent();
        repository = engine.getParent();
    }

    private static List<Path> workflows() throws IOException {
        try (Stream<Path> files = Files.list(repository.resolve(".github/workflows"))) {
            return files.toList();
        }
    }

    private static List<Path> poms() throws IOException {
        try (Stream<Path> files = Files.walk(engine)) {
            return files.filter(file -> file.getFileName().toString().equals("pom.xml"))
                    .filter(file -> !engine.relativize(file).toString().contains("target/"))
                    .toList();
        }
    }

    @Test
    void theRepositoryFollowsThePnpmRules() throws IOException {
        assertThat(PnpmPolicy.violations(repository)).isEmpty();
    }

    @Test
    void everyWorkflowFollowsTheRules() throws IOException {
        assertThat(workflows()).isNotEmpty();
        for (Path workflow : workflows()) {
            assertThat(WorkflowPolicy.violations(workflow.getFileName().toString(), Files.readString(workflow), LocalDate.now()))
                    .isEmpty();
        }
    }

    @Test
    void everyComposeFileFollowsTheRules() throws IOException {
        List<Path> composeFiles;
        try (Stream<Path> files = Files.walk(repository.resolve("deploy"))) {
            composeFiles = files.filter(file -> file.getFileName().toString().matches("compose.*\\.ya?ml")).toList();
        }
        assertThat(composeFiles).isNotEmpty();
        for (Path file : composeFiles) {
            assertThat(WorkflowPolicy.composeViolations(file.getFileName().toString(), Files.readString(file), LocalDate.now())).isEmpty();
        }
    }

    @Test
    void everyDockerfileFollowsTheRules() throws IOException {
        List<Path> dockerfiles;
        try (Stream<Path> files = Files.walk(repository)) {
            dockerfiles = files.filter(file -> file.getFileName().toString().toLowerCase(Locale.ROOT).contains("dockerfile"))
                    .filter(file -> !repository.relativize(file).toString().matches("(.*/)?(target|node_modules|\\.git)/.*")).toList();
        }
        assertThat(dockerfiles).isNotEmpty();
        for (Path file : dockerfiles) {
            assertThat(WorkflowPolicy.dockerfileViolations(file.getFileName().toString(), Files.readString(file), LocalDate.now())).isEmpty();
        }
    }

    @Test
    void ciRunsTheWholeCheck() throws IOException {
        assertThat(Files.readString(repository.resolve(".github/workflows/ci.yml")))
                .contains("run: engine/verify.sh\n");
        assertThat(Files.readString(engine.resolve("verify.sh")))
                .contains("mvn -B -ntp \"${retries[@]}\" -Dmaven.repo.local=\"$repository\" clean verify 2>&1 | tee \"$build_log\" || status=$?\n")
                .contains("[ \"$status\" -eq 0 ] || exit \"$status\"\n")
                .contains("\"${check[@]}\" check . \"$repository\"\n")
                .contains("set -euo pipefail\n");
    }

    /**
     * M3-13-3: the eval keys reach only the step that asks the cases, once the build's downloads matched the lock, and
     * that step downloads nothing. WorkflowPolicy lets eval.yml name each key once, so no other step can hold one. Since
     * M3-9-5 the step holds Anthropic's key too, and the run needs both.
     */
    @Test
    void theEvalKeysRunBesideCheckedFilesOnly() throws IOException {
        assertThat(Files.readString(repository.resolve(".github/workflows/eval.yml"))).contains("""
                      - name: Build and check the downloads
                        run: engine/evals.sh build "$RUNNER_TEMP/evals-repository"

                      - name: Ask the cases
                        env:
                          %s
                          %s
                        run: engine/evals.sh run "$RUNNER_TEMP/evals-repository"
                """.formatted(WorkflowPolicy.EVAL_OPENAI_KEY_LINE, WorkflowPolicy.EVAL_ANTHROPIC_KEY_LINE));
        assertThat(Files.readString(engine.resolve("evals.sh")))
                .contains("set -euo pipefail\n")
                .contains("""
                          mvn -B -ntp "${retries[@]}" -Dmaven.repo.local="$repository" -pl app,guard -am test \\
                            -Dtest=EvalCaseTest -Dsurefire.failIfNoSpecifiedTests=false
                          java -cp guard/target/classes aie.guard.supply.SupplyCheck check-downloads . "$repository"
                          exit 0
                        fi
                        """)
                .contains("""
                        openai_plain=$(printf %s "${EVAL_OPENAI_API_KEY:-}" | tr -d '\\r\\n')
                        anthropic_plain=$(printf %s "${EVAL_ANTHROPIC_API_KEY:-}" | tr -d '\\r\\n')
                        export -n EVAL_OPENAI_API_KEY EVAL_ANTHROPIC_API_KEY
                        missing=()
                        [ -n "$openai_plain" ] || missing+=(EVAL_OPENAI_API_KEY)
                        [ -n "$anthropic_plain" ] || missing+=(EVAL_ANTHROPIC_API_KEY)
                        if [ "${#missing[@]}" -ne 0 ]; then
                        """)
                .contains("""
                        openai_key=$(printf %s "$openai_plain" | base64 -w0)
                        anthropic_key=$(printf %s "$anthropic_plain" | base64 -w0)
                        # GitHub masks the secrets in the log, but not their base64 forms until it is asked to.
                        if [ "${GITHUB_ACTIONS:-}" = true ]; then
                          echo "::add-mask::$openai_key"
                          echo "::add-mask::$anthropic_key"
                        fi
                        """)
                .contains("""
                        ENGINE_MODEL_OPENAI_BASE_URL=https://api.openai.com/v1 ENGINE_MODEL_OPENAI_API_KEY=$openai_key \\
                          ENGINE_MODEL_ANTHROPIC_BASE_URL=https://api.anthropic.com ENGINE_MODEL_ANTHROPIC_API_KEY=$anthropic_key \\
                          TESTCONTAINERS_RYUK_DISABLED=true \\
                        """)
                .contains("""
                        leaks=$(cat "$run_log" app/target/evals/results.jsonl 2>/dev/null \\
                          | LC_ALL=C grep -acF -f <(printf '%s\\n' "$openai_plain" "$openai_key" "$anthropic_plain" "$anthropic_key") || true)
                        if [ "$leaks" != 0 ]; then
                        """)
                .contains("""
                          exit 1
                        fi
                        exit "$status"
                        """)
                .contains("""
                          mvn -o -B -ntp -Dmaven.repo.local="$repository" -pl app -am test \\
                        """);
    }

    /** Maven 3.8.7 gives up on the first 503 from Maven Central unless the build sets these (code point 18). */
    @Test
    void theBuildRetriesMavenCentral() throws IOException {
        assertThat(Files.readString(engine.resolve("verify.sh"))).contains("""

                retries=(
                  -Dmaven.wagon.http.serviceUnavailableRetryStrategy.class=standard
                  -Dmaven.wagon.http.serviceUnavailableRetryStrategy.retryInterval=5000
                  -Dmaven.wagon.http.serviceUnavailableRetryStrategy.maxRetries=10
                  -Dmaven.wagon.http.retryHandler.count=3
                  -Dmaven.wagon.httpconnectionManager.ttlSeconds=25
                )
                status=0
                mvn -B -ntp "${retries[@]}" -Dmaven.repo.local="$repository" clean verify 2>&1 | tee "$build_log" || status=$?
                """);
    }

    /**
     * Code point 28: a key in the build's output fails the build, also when the build failed anyway, and the message
     * shows it masked. A failed build still fails after the check. The saved output goes when the script ends. Since
     * point 53-2-1 the model providers' keys an application places fail it the same way.
     */
    @Test
    void theBuildOutputIsCheckedForKeys() throws IOException {
        assertThat(Files.readString(engine.resolve("verify.sh")))
                .contains("""
                        build_log=$(mktemp)
                        trap 'rm -rf "$repository" "$build_log"' EXIT
                        """)
                .contains("""
                        key_shape='(aie_(site_)?(live|test)_[a-z0-9]{1,8}_)[0-9A-Za-z]{40}'
                        keys() { LC_ALL=C grep -a "$@" -E "$key_shape" "$build_log"; }
                        if keys -q; then
                        """)
                .contains("""
                          keys -m 5 | LC_ALL=C sed -E "s/$key_shape/\\\\1<masked>/g" | cut -c1-300 >&2
                          exit 1
                        fi
                        """)
                .contains("""
                        model_key_shape='\\b(sk-([a-z]+[0-9]*-){0,2})[A-Za-z0-9_-]{20,}'
                        model_keys() { LC_ALL=C grep -a "$@" -E "$model_key_shape" "$build_log"; }
                        if model_keys -q; then
                        """)
                .contains("""
                          model_keys -m 5 | LC_ALL=C sed -E "s/$model_key_shape/\\\\1<masked>/g" | cut -c1-300 >&2
                          exit 1
                        fi
                        [ "$status" -eq 0 ] || exit "$status"

                        check=(java -cp guard/target/classes aie.guard.supply.SupplyCheck)
                        """);
    }

    /** S-6, M3-7-1: verify.sh fails the build when its log holds data the spot checks plant, even a build that failed. */
    @Test
    void theBuildOutputIsCheckedForPlantedData() throws IOException {
        assertThat(Files.readString(engine.resolve("verify.sh")))
                .containsPattern("(?m)^planted='[^']+'$")
                .contains("""
                        if LC_ALL=C grep -aqE "$planted" "$build_log"; then
                        """)
                .contains("""
                          exit 1
                        fi

                        # No key may reach a log""");
    }

    @Test
    void thePinRulesStayInTheBuild() throws IOException {
        assertThat(Files.readString(engine.resolve("pom.xml")))
                .contains("<id>s8-pinned-versions</id>")
                .contains("<requirePluginVersions>")
                .contains("<banDynamicVersions>")
                .contains("<requireNoRepositories>");
    }

    /**
     * The packaged jar's tests run after package, in their own execution; the default one leaves them out. Without
     * that execution they would run nowhere, and nothing would fail.
     */
    @Test
    void thePackagedJarRunsInTheBuild() throws IOException {
        assertThat(Files.readString(engine.resolve("app/pom.xml")))
                .contains("<id>packaged-jar</id>")
                .contains("<phase>integration-test</phase>")
                .contains("<groups>packaged-jar</groups>")
                .contains("<excludedGroups>packaged-jar</excludedGroups>");
    }

    /** A flag in a POM or in .mvn would switch a check off everywhere, with no change to CI. */
    @Test
    void nothingSwitchesACheckOff() throws IOException {
        assertThat(engine.resolve(".mvn")).doesNotExist();
        assertThat(repository.resolve(".mvn")).doesNotExist();
        assertThat(poms()).hasSizeGreaterThan(1);
        for (Path pom : poms()) {
            assertThat(Files.readString(pom)).as(pom.toString())
                    .doesNotContainPattern("<skip>|<fail>false|enforcer\\.skip|skipTests|maven\\.test\\.|testFailureIgnore");
        }
    }

    @Test
    void theLockIsWellFormed() throws IOException {
        List<Entry> entries = DependencyLock.read(engine.resolve("dependency-lock.txt"));

        assertThat(entries).isNotEmpty();
        assertThat(entries).extracting(Entry::path).isSorted().doesNotHaveDuplicates();
    }

    @Test
    void theExceptionsFileIsWellFormed() throws IOException {
        ReleaseAge.readExceptions(engine.resolve("release-age-exceptions.txt"));
    }

    @Test
    void thePolicyNeverAllowsTheGplFamily() throws IOException {
        assertThat(EngineLicenses.readPolicy(engine.resolve("license-policy.txt")))
                .isNotEmpty()
                .noneMatch(name -> name.matches("(?i).*(gpl|gnu|general public).*"));
    }
}
