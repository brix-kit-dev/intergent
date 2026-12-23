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

/**
 * M3-12-3: each model's breaker, by M3-12 decision 5, on a clock the tests move; and, by point 53-5-3-2, each key's breaker
 * of a model, apart from the platform's.
 */
class BreakersTest {

    /** Where the clock starts: below zero, as {@link System#nanoTime} may be, and between two seconds. */
    private static final long START = -5_500_000_000L;
    /** The IDs of two keys that applications placed. */
    private static final String KEY = "mkey_01KCV3T5ZJ8Q9M4N2B7XWD6HRA";
    private static final String OTHER_KEY = "mkey_01KCV3T5ZJ8Q9M4N2B7XWD6HRB";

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

    /** Calls of the model with the key that end so, one after another. */
    private void calls(String model, String key, Outcome outcome, int count) {
        for (int call = 0; call < count; call++) {
            Permit permit = breakers.enter(model, key);
            assertThat(permit).as("call %d of %s with %s", call + 1, model, key).isNotNull();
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

    /** Opens the key's breaker of the model with ten failures. */
    private void open(String model, String key) {
        calls(model, key, Outcome.FAILED, 10);
        assertThat(breakers.skips(model, key)).isTrue();
    }

    /** The permits that 64 calls of the model with the key get, all at once, on 16 threads. */
    private List<Permit> atOnce(String model, String key) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Permit>> entered = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(16)) {
            for (int call = 0; call < 64; call++) {
                entered.add(threads.submit(() -> {
                    go.await();
                    return breakers.enter(model, key);
                }));
            }
            go.countDown();
            List<Permit> permits = new ArrayList<>();
            for (Future<Permit> each : entered) {
                permits.add(each.get());
            }
            return permits.stream().filter(Objects::nonNull).toList();
        }
    }

    /** The breakers' lines of the log, from "The breaker" on, each after its level. */
    private static List<String> breakerLines(CapturedOutput output) {
        return output.getOut().lines().filter(line -> line.contains("The breaker"))
                .map(line -> (line.contains(" WARN ") ? "WARN " : line.contains(" INFO ") ? "INFO " : "? ")
                        + line.substring(line.indexOf("The breaker")))
                .toList();
    }

    @Test
    void theNumbersAreTheEngines() {
        assertThat(Breakers.WINDOW).isEqualTo(Duration.ofSeconds(60));
        assertThat(Breakers.LEAST_CALLS).isEqualTo(10);
        assertThat(Breakers.OPEN_FOR).isEqualTo(Duration.ofSeconds(30));
        assertThat(Breakers.KEPT_IDLE).isEqualTo(Duration.ofSeconds(90));
        assertThat(Breakers.LOOKED_OVER_EVERY).isEqualTo(Duration.ofSeconds(1));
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
                        + " model error, ran out of time or fell silent: the gateway skips the model for 30 s");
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

    /**
     * Point 84: a breaker takes every call only while it is closed; one that lets a trial in takes one, and is not skipped
     * all the same. Of the calls let in, those that came before it opened see it opened since; the trial never does, for
     * its own end decides.
     */
    @Test
    void anOpenBreakerTakesOneCallAtMostAndOnlyEarlierCallsSeeItOpenedSince() {
        Permit before = breakers.enter("m");
        assertThat(breakers.takesAll("m")).isTrue();
        assertThat(before.openedSince()).isFalse();
        open("m");

        assertThat(breakers.takesAll("m")).isFalse();
        assertThat(before.openedSince()).isTrue();
        later(Breakers.OPEN_FOR);
        assertThat(breakers.skips("m")).as("a trial may go").isFalse();
        assertThat(breakers.takesAll("m")).as("but it is one call").isFalse();
        Permit trial = breakers.enter("m");
        assertThat(trial.openedSince()).isFalse();
        trial.end(Outcome.ANSWERED);
        assertThat(breakers.takesAll("m")).isTrue();
        assertThat(breakers.takesAll("m", KEY)).as("a key with no breaker of the model").isTrue();
        calls("m", KEY, Outcome.FAILED, 10);
        assertThat(breakers.takesAll("m", KEY)).isFalse();
        assertThat(breakers.takesAll("m")).as("the platform's").isTrue();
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
                .contains(" WARN ").endsWith("The breaker of the model m opens again, as its trial call failed as a model error,"
                        + " ran out of time or fell silent: the gateway skips the model for 30 s more");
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

    /** Point 53-5-3-2: a key's breaker is of a model the breakers were given, and is found by the key's ID. */
    @Test
    void aKeysBreakerIsOfAModelItWasGivenAndFoundByTheKeysId() {
        assertThatThrownBy(() -> breakers.enter("x", KEY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("There is no breaker for the model x");
        assertThatThrownBy(() -> breakers.skips("x", KEY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("There is no breaker for the model x");
        assertThatThrownBy(() -> breakers.enter("m", null)).isInstanceOf(NullPointerException.class)
                .hasMessage("A key's breaker is found by the key's ID");
        assertThatThrownBy(() -> breakers.skips("m", null)).isInstanceOf(NullPointerException.class)
                .hasMessage("A key's breaker is found by the key's ID");
        assertThat(breakers.keysKept()).isZero();
    }

    /**
     * Point 53-5-3-2: each key that an application placed has a breaker of its own for each model, apart from the
     * platform's and from every other key's, so the one that opens leaves the others closed.
     */
    @Test
    void eachKeyHasABreakerOfItsOwnForEachModel() {
        open("m", KEY);

        assertThat(breakers.enter("m", KEY)).isNull();
        assertThat(breakers.skips("m")).as("the platform's").isFalse();
        assertThat(breakers.enter("m")).isNotNull();
        assertThat(breakers.skips("m", OTHER_KEY)).as("another key's").isFalse();
        assertThat(breakers.enter("m", OTHER_KEY)).isNotNull();
        assertThat(breakers.skips("other", KEY)).as("the key's of another model").isFalse();
        assertThat(breakers.enter("other", KEY)).isNotNull();
    }

    /** Point 53-5-3-2: the platform's breaker that opens leaves every key's breaker of the model closed. */
    @Test
    void thePlatformsBreakerLeavesTheKeysAlone() {
        breakers.enter("m", KEY).end(Outcome.ANSWERED);
        open("m");

        assertThat(breakers.skips("m", KEY)).isFalse();
        assertThat(breakers.enter("m", KEY)).isNotNull();
        assertThat(breakers.skips("m", OTHER_KEY)).isFalse();
        assertThat(breakers.enter("m", OTHER_KEY)).isNotNull();
    }

    /**
     * Point 53-5-3-2: a key's breaker counts, opens, lets a trial through and closes as the platform's does, and the log
     * names the key by its ID.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aKeysBreakerOpensTriesAndClosesAsThePlatformsDoes(CapturedOutput output) {
        calls("m", KEY, Outcome.ANSWERED, 5);
        calls("m", KEY, Outcome.NEITHER, 20);
        calls("m", KEY, Outcome.FAILED, 5);
        assertThat(breakers.skips("m", KEY)).as("5 of 10").isFalse();

        calls("m", KEY, Outcome.FAILED, 1);

        assertThat(breakers.skips("m", KEY)).as("6 of 11").isTrue();
        later(Breakers.OPEN_FOR.minusNanos(1));
        assertThat(breakers.enter("m", KEY)).isNull();
        later(Duration.ofNanos(1));
        Permit trial = breakers.enter("m", KEY);
        assertThat(trial).isNotNull();
        assertThat(breakers.skips("m", KEY)).isTrue();
        assertThat(breakers.enter("m", KEY)).as("while the trial is out").isNull();
        trial.end(Outcome.FAILED);
        later(Breakers.OPEN_FOR);
        breakers.enter("m", KEY).end(Outcome.ANSWERED);
        assertThat(breakers.skips("m", KEY)).isFalse();
        assertThat(breakerLines(output)).containsExactly(
                "WARN The breaker of the model m with the key " + KEY + " opens, as 6 of its 11 calls in the last 60 s failed"
                        + " as a model error, ran out of time or fell silent: the gateway skips the model with this key for 30 s",
                "WARN The breaker of the model m with the key " + KEY + " opens again, as its trial call failed as a model error,"
                        + " ran out of time or fell silent: the gateway skips the model with this key for 30 s more",
                "INFO The breaker of the model m with the key " + KEY + " closes, as its trial call answered: the gateway calls"
                        + " the model with this key again");
        calls("m", KEY, Outcome.FAILED, 9);
        assertThat(breakers.skips("m", KEY)).as("the count started afresh").isFalse();
    }

    /** Point 53-5-3-2: a key's breaker of a model is made at the first call of it with the key; asking makes none. */
    @Test
    void aKeysBreakerIsMadeAtTheFirstCallWithTheKey() {
        assertThat(breakers.skips("m", KEY)).isFalse();
        assertThat(breakers.keysKept()).isZero();

        breakers.enter("m", KEY).end(Outcome.ANSWERED);
        breakers.enter("m", KEY).end(Outcome.ANSWERED);
        assertThat(breakers.keysKept()).isEqualTo(1);
        breakers.enter("other", KEY).end(Outcome.ANSWERED);
        breakers.enter("m", OTHER_KEY).end(Outcome.ANSWERED);
        breakers.enter("m").end(Outcome.ANSWERED);
        assertThat(breakers.keysKept()).as("the platform's are no keys'").isEqualTo(3);
    }

    /** Point 53-5-3-2: many first calls with a key at once make one breaker; once it opens, one of many is its trial. */
    @Test
    void callsWithAKeyAtOnceShareItsOneBreaker() throws Exception {
        List<Permit> first = atOnce("m", KEY);

        assertThat(first).hasSize(64);
        assertThat(breakers.keysKept()).isEqualTo(1);
        first.forEach(permit -> permit.end(Outcome.FAILED));
        assertThat(breakers.skips("m", KEY)).isTrue();
        later(Breakers.OPEN_FOR);
        assertThat(atOnce("m", KEY)).hasSize(1);
    }

    /**
     * Point 53-5-3-2: the breakers are looked over at a call with a key or with the platform's, once a second has passed
     * since the last time, and a key's breaker that has had no call for 90 s by then is dropped; one of 90 s less a
     * nanosecond is kept. A call with the key after that starts one afresh: here no longer open.
     */
    @Test
    void aKeysBreakerIsDroppedOnceItHasHadNoCallForNinetySeconds() {
        open("m", KEY);
        later(Duration.ofSeconds(88));
        breakers.enter("m", OTHER_KEY).end(Outcome.ANSWERED);
        later(Duration.ofSeconds(2).minusNanos(1));
        breakers.enter("m").end(Outcome.ANSWERED);
        assertThat(breakers.keysKept()).as("with no call for 90 s less a nanosecond").isEqualTo(2);

        later(Duration.ofMillis(999));
        breakers.enter("m").end(Outcome.ANSWERED);
        assertThat(breakers.keysKept()).as("looked over less than a second ago").isEqualTo(2);

        later(Duration.ofMillis(1));
        breakers.enter("m").end(Outcome.ANSWERED);
        assertThat(breakers.keysKept()).as("looked over a second after the last time").isEqualTo(1);
        assertThat(breakers.enter("m", KEY)).isNotNull();
        assertThat(breakers.enter("m", KEY)).as("afresh: no trial").isNotNull();
    }

    /** Point 53-5-3-2: a call with a key looks the breakers over as well. */
    @Test
    void aCallWithAKeyLooksTheBreakersOverToo() {
        breakers.enter("m", KEY).end(Outcome.ANSWERED);
        later(Breakers.KEPT_IDLE);

        breakers.enter("other", OTHER_KEY).end(Outcome.ANSWERED);

        assertThat(breakers.keysKept()).isEqualTo(1);
        assertThat(breakers.skips("other", OTHER_KEY)).isFalse();
    }

    /**
     * Point 53-5-3-2: a call with a key whose breaker has had no call for 90 s starts it afresh at once, whether or not the
     * breakers have been looked over: one of 90 s less a nanosecond, open, still lets one trial call through and holds the
     * rest.
     */
    @Test
    void aCallWithAKeyAfterNinetySecondsStartsItsBreakerAfresh() {
        open("m", KEY);
        open("other", KEY);
        later(Breakers.KEPT_IDLE.minusNanos(1));
        assertThat(breakers.enter("m", KEY)).as("the trial").isNotNull();
        assertThat(breakers.enter("m", KEY)).as("while the trial is out").isNull();

        later(Duration.ofNanos(1));

        assertThat(breakers.enter("other", KEY)).isNotNull();
        assertThat(breakers.enter("other", KEY)).as("afresh: no trial").isNotNull();
    }

    /**
     * Point 53-5-3-2: a key's breaker with a call under way is kept, however long the call takes: here a trial out for 5
     * minutes, which holds the other calls with the key until it ends, and a call of another model. Once they end, it is
     * kept for 90 s more.
     */
    @Test
    void aKeysBreakerWithACallUnderWayIsKept() {
        open("m", KEY);
        later(Breakers.OPEN_FOR);
        Permit trial = breakers.enter("m", KEY);
        Permit call = breakers.enter("other", KEY);
        later(Duration.ofMinutes(5));
        breakers.enter("m", OTHER_KEY).end(Outcome.ANSWERED);

        assertThat(breakers.keysKept()).isEqualTo(3);
        assertThat(breakers.enter("m", KEY)).as("the trial is still out").isNull();

        trial.end(Outcome.ANSWERED);
        call.end(Outcome.ANSWERED);
        later(Breakers.KEPT_IDLE.minusNanos(1));
        breakers.enter("m").end(Outcome.ANSWERED);
        assertThat(breakers.keysKept()).as("90 s less a nanosecond after the calls ended").isEqualTo(3);
        later(Breakers.LOOKED_OVER_EVERY);
        breakers.enter("m").end(Outcome.ANSWERED);
        assertThat(breakers.keysKept()).isZero();
    }
}
