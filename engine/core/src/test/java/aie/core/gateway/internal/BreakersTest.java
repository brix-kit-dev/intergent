package aie.core.gateway.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.core.gateway.internal.Breakers.Outcome;
import aie.core.gateway.internal.Breakers.Permit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** M3-12-3: each model's breaker, by M3-12 decision 5, on a clock the tests move. */
class BreakersTest {

    /** Where the clock starts: below zero, as {@link System#nanoTime} may be, and between two seconds. */
    private static final long START = -5_500_000_000L;

    private final AtomicLong clock = new AtomicLong(START);
    private final Breakers breakers = new Breakers(clock::get, Set.of("m", "other"));

    /** Calls of the model that end so, one after another. */
    private void calls(String model, Outcome outcome, int count) {
        for (int call = 0; call < count; call++) {
            Permit permit = breakers.enter(model);
            assertThat(permit).as("call %d of %s", call + 1, model).isNotNull();
            permit.end(outcome);
        }
    }

    private void later(Duration by) {
        clock.addAndGet(by.toNanos());
    }

    /** Opens the model's breaker with ten failures. */
    private void open(String model) {
        calls(model, Outcome.FAILED, 10);
        assertThat(breakers.skips(model)).isTrue();
    }

    @Test
    void theNumbersAreTheEngines() {
        assertThat(Breakers.WINDOW).isEqualTo(Duration.ofSeconds(60));
        assertThat(Breakers.LEAST_CALLS).isEqualTo(10);
        assertThat(Breakers.OPEN_FOR).isEqualTo(Duration.ofSeconds(30));
    }

    /** A breaker opens once at least 10 calls of the last 60 s have more than half of them failed, and not before. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void itOpensOnceMoreThanHalfOfAtLeastTenCallsFailed(CapturedOutput output) {
        calls("m", Outcome.FAILED, 9);
        assertThat(breakers.skips("m")).as("9 calls are too few, all failed as they are").isFalse();
        assertThat(output).doesNotContain("The breaker");

        calls("m", Outcome.FAILED, 1);

        assertThat(breakers.skips("m")).isTrue();
        assertThat(breakers.enter("m")).isNull();
        assertThat(output.getOut().lines().filter(line -> line.contains("The breaker"))).singleElement().asString()
                .contains(" WARN ").endsWith("The breaker of the model m opens, as 10 of its 10 calls in the last 60 s failed as a"
                        + " model error or ran out of time: the gateway skips the model for 30 s");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void halfFailedIsNotEnough(CapturedOutput output) {
        calls("m", Outcome.ANSWERED, 5);
        calls("m", Outcome.FAILED, 5);
        assertThat(breakers.skips("m")).as("5 of 10").isFalse();

        calls("m", Outcome.FAILED, 1);

        assertThat(breakers.skips("m")).as("6 of 11").isTrue();
        assertThat(output).contains("The breaker of the model m opens, as 6 of its 11 calls in the last 60 s failed");
    }

    /**
     * A request the model would not take, a refusal, an interrupt or a cancel tells nothing of the model's service: it
     * counts neither as a call nor as a failure, so 10 failures among them open the breaker as 10 alone do.
     */
    @Test
    void whatTellsNothingDoesNotCount() {
        calls("m", Outcome.NEITHER, 30);
        calls("m", Outcome.FAILED, 9);
        calls("m", Outcome.NEITHER, 30);
        assertThat(breakers.skips("m")).isFalse();

        calls("m", Outcome.FAILED, 1);

        assertThat(breakers.skips("m")).isTrue();
    }

    /** A call counts for the second it ended in and the 59 after it. */
    @Test
    void aCallCountsForSixtySeconds() {
        calls("m", Outcome.FAILED, 9);
        calls("other", Outcome.FAILED, 9);

        later(Duration.ofSeconds(59).plusMillis(499));
        calls("m", Outcome.FAILED, 1);
        assertThat(breakers.skips("m")).as("the 9 failures of 59.499 s ago, 59 seconds back, still count").isTrue();

        later(Duration.ofMillis(1));
        calls("other", Outcome.FAILED, 1);
        assertThat(breakers.skips("other")).as("the 9 failures of 59.5 s ago, 60 seconds back, no longer count").isFalse();
        calls("other", Outcome.FAILED, 8);
        assertThat(breakers.skips("other")).isFalse();
        calls("other", Outcome.FAILED, 1);
        assertThat(breakers.skips("other")).isTrue();
    }

    /** A call more than 60 s old no longer counts, though no later call has taken its second's slot yet. */
    @Test
    void aCallOlderThanSixtySecondsNoLongerCounts() {
        calls("m", Outcome.FAILED, 9);
        later(Duration.ofSeconds(61));

        calls("m", Outcome.FAILED, 1);

        assertThat(breakers.skips("m")).as("the 9 failures of 61 s ago").isFalse();
    }

    @Test
    void eachModelHasABreakerOfItsOwn() {
        open("m");

        assertThat(breakers.skips("other")).isFalse();
        assertThat(breakers.enter("other")).isNotNull();
    }

    /** For 30 s an open breaker skips its model; then it lets one trial call through, and skips it while the trial is out. */
    @Test
    void anOpenBreakerLetsOneTrialCallThroughAfterThirtySeconds() {
        open("m");

        later(Duration.ofSeconds(30).minusNanos(1));
        assertThat(breakers.enter("m")).isNull();
        later(Duration.ofNanos(1));
        assertThat(breakers.skips("m")).as("a trial may go").isFalse();
        Permit trial = breakers.enter("m");

        assertThat(trial).isNotNull();
        assertThat(breakers.skips("m")).isTrue();
        assertThat(breakers.enter("m")).isNull();
        later(Duration.ofMinutes(5));
        assertThat(breakers.enter("m")).as("the trial is still out").isNull();
    }

    @Test
    void onlyOneOfManyCallsAtOnceIsTheTrial() throws Exception {
        open("m");
        later(Breakers.OPEN_FOR);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Permit>> entered = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(16)) {
            for (int call = 0; call < 64; call++) {
                entered.add(threads.submit(() -> {
                    go.await();
                    return breakers.enter("m");
                }));
            }
            go.countDown();
            List<Permit> permits = new ArrayList<>();
            for (Future<Permit> each : entered) {
                permits.add(each.get());
            }
            assertThat(permits).filteredOn(Objects::nonNull).hasSize(1);
        }
    }

    /** A trial that answers closes the breaker, and the count starts afresh: the failures before it no longer count. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aTrialThatAnswersClosesTheBreaker(CapturedOutput output) {
        open("m");
        later(Breakers.OPEN_FOR);

        breakers.enter("m").end(Outcome.ANSWERED);

        assertThat(breakers.skips("m")).isFalse();
        assertThat(output.getOut().lines().filter(line -> line.contains("closes"))).singleElement().asString().contains(" INFO ")
                .endsWith("The breaker of the model m closes, as its trial call answered: the gateway calls the model again");
        calls("m", Outcome.FAILED, 9);
        assertThat(breakers.skips("m")).as("the 10 failures of 30 s ago no longer count").isFalse();
        calls("m", Outcome.FAILED, 1);
        assertThat(breakers.skips("m")).isTrue();
    }

    /** A trial that fails opens the breaker for 30 s more, from the trial's end. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aTrialThatFailsOpensTheBreakerAgain(CapturedOutput output) {
        open("m");
        later(Breakers.OPEN_FOR);
        Permit trial = breakers.enter("m");
        later(Duration.ofSeconds(4));

        trial.end(Outcome.FAILED);

        assertThat(output.getOut().lines().filter(line -> line.contains("opens again"))).singleElement().asString()
                .contains(" WARN ").endsWith("The breaker of the model m opens again, as its trial call failed as a model error or"
                        + " ran out of time: the gateway skips the model for 30 s more");
        later(Duration.ofSeconds(30).minusNanos(1));
        assertThat(breakers.enter("m")).isNull();
        later(Duration.ofNanos(1));
        assertThat(breakers.enter("m")).as("the next trial").isNotNull();
        assertThat(output).doesNotContain("closes");
    }

    /** A trial that tells nothing either way leaves the breaker open, and the trial to the next call, at once. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aTrialThatTellsNothingLeavesTheTrialToTheNextCall(CapturedOutput output) {
        open("m");
        later(Breakers.OPEN_FOR);

        breakers.enter("m").end(Outcome.NEITHER);

        assertThat(breakers.skips("m")).isFalse();
        Permit next = breakers.enter("m");
        assertThat(next).isNotNull();
        assertThat(breakers.enter("m")).as("the next call is the trial").isNull();
        next.end(Outcome.ANSWERED);
        assertThat(breakers.skips("m")).isFalse();
        assertThat(output).contains("closes").doesNotContain("opens again");
    }

    /** A call that started before the breaker opened does not count when it ends, while the breaker is open or once it closed. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aCallThatStartedBeforeTheBreakerOpenedDoesNotCount(CapturedOutput output) {
        Permit beforeOpening = breakers.enter("m");
        Permit beforeClosing = breakers.enter("m");
        open("m");

        beforeOpening.end(Outcome.FAILED);
        later(Breakers.OPEN_FOR);
        breakers.enter("m").end(Outcome.ANSWERED);
        beforeClosing.end(Outcome.FAILED);

        assertThat(output.getOut().lines().filter(line -> line.contains("The breaker"))).hasSize(2);
        calls("m", Outcome.FAILED, 9);
        assertThat(breakers.skips("m")).as("9 failures since it closed").isFalse();
    }

    @Test
    void aPermitEndsOnce() {
        calls("m", Outcome.FAILED, 8);
        Permit twice = breakers.enter("m");

        twice.end(Outcome.FAILED);
        twice.end(Outcome.FAILED);

        assertThat(breakers.skips("m")).as("9 failures").isFalse();
        calls("m", Outcome.FAILED, 1);
        assertThat(breakers.skips("m")).isTrue();
    }

    /** A trial's permit ends once too: ended again while the next trial is out, it neither closes the breaker nor frees the trial. */
    @Test
    void aTrialsPermitEndsOnceToo() {
        open("m");
        later(Breakers.OPEN_FOR);
        Permit trial = breakers.enter("m");
        trial.end(Outcome.FAILED);
        later(Breakers.OPEN_FOR);
        Permit next = breakers.enter("m");

        trial.end(Outcome.ANSWERED);
        trial.end(Outcome.NEITHER);

        assertThat(next).isNotNull();
        assertThat(breakers.skips("m")).as("the next trial is still out").isTrue();
        assertThat(breakers.enter("m")).isNull();
    }

    @Test
    void thereIsNoBreakerForAModelItWasNotGiven() {
        assertThatThrownBy(() -> breakers.enter("x")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("There is no breaker for the model x");
        assertThatThrownBy(() -> breakers.skips("x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Breakers(null, Set.of("m"))).isInstanceOf(NullPointerException.class)
                .hasMessage("A breaker needs a clock");
        assertThatThrownBy(() -> breakers.enter("m").end(null)).isInstanceOf(NullPointerException.class);
    }
}
