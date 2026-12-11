package aie.core.gateway.internal;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The breakers of the models one gateway calls, one for each model, on this instance and in its memory alone (blueprint
 * 8.6, M3-12 decision 5): instances share none. A breaker counts its model's calls of the last 60 s, by the second, and
 * among them those that failed as a model error or ran out of time. A request or a key the model would not take, a
 * refusal, an interrupt, a cancel or a call that threw tells nothing of the model's service, so it does not count at
 * all. Once at least 10 calls in the window have more than half of them failed, the breaker opens: for 30 s the gateway
 * skips the model and goes on to the next one of the route. Then it lets one trial call through, while the other answers
 * still skip the model. A trial that answers closes the breaker, and the count starts afresh; one that fails opens it
 * for 30 s more; one that tells nothing either way leaves the trial to the next call. A call that started before the
 * breaker last opened does not count, even once the breaker has closed again. The numbers are the engine's, in code. The
 * log tells each opening and closing, by the model and the counts, under the request whose call opened or closed it.
 */
final class Breakers {

    private static final Logger LOG = LoggerFactory.getLogger(Breakers.class);

    /** How far back a breaker counts its model's calls. */
    static final Duration WINDOW = Duration.ofSeconds(60);
    /** How many calls of the window a breaker needs before it may open. */
    static final int LEAST_CALLS = 10;
    /** How long an open breaker skips its model before it lets a trial call through. */
    static final Duration OPEN_FOR = Duration.ofSeconds(30);

    private static final long SECOND = Duration.ofSeconds(1).toNanos();
    /** The window's slots, one for each second. */
    private static final int SLOTS = (int) WINDOW.toSeconds();

    /** How a call went, as its model's breaker counts it. */
    enum Outcome {
        /** The model answered: it completed, or the output check stopped what it wrote. */
        ANSWERED,
        /** The model failed as a model error, or ran out of time. */
        FAILED,
        /**
         * Neither: the model would not take the request or its key, or refused it, or the call was cancelled, interrupted
         * or threw.
         */
        NEITHER
    }

    private final Map<String, Breaker> breakers;

    /**
     * Closed breakers, with no calls counted yet.
     *
     * @param clock the time in nanoseconds, as {@link System#nanoTime} tells it, which only goes forward
     * @param models the models' IDs, each of which gets a breaker of its own
     */
    Breakers(LongSupplier clock, Set<String> models) {
        Objects.requireNonNull(clock, "A breaker needs a clock");
        Map<String, Breaker> breakers = new HashMap<>();
        models.forEach(model -> breakers.put(model, new Breaker(model, clock)));
        this.breakers = Map.copyOf(breakers);
    }

    /**
     * A permit for a call of this model, which ends with how the call went; or null while the model's breaker skips it:
     * for 30 s after it opened, and after that while its trial call is under way. A permit given once the 30 s are over is
     * the trial's.
     *
     * @throws IllegalArgumentException for a model these breakers were not given
     */
    Permit enter(String model) {
        return breaker(model).enter();
    }

    /** Whether the model's breaker would skip a call of it now, as {@link #enter} would, without taking a trial's permit. */
    boolean skips(String model) {
        return breaker(model).skips();
    }

    private Breaker breaker(String model) {
        Breaker breaker = breakers.get(model);
        if (breaker == null) {
            throw new IllegalArgumentException("There is no breaker for the model " + model);
        }
        return breaker;
    }

    /** One call's place in its model's breaker. It ends once; a second end counts for nothing. */
    static final class Permit {

        private final Breaker breaker;
        /** How many times the breaker had opened when the call started. */
        private final long epoch;
        private final boolean trial;
        /** Whether it has ended, under its breaker's lock. */
        private boolean ended;

        private Permit(Breaker breaker, long epoch, boolean trial) {
            this.breaker = breaker;
            this.epoch = epoch;
            this.trial = trial;
        }

        /** Counts the call, as it went, in its model's breaker, which may open or close by it. */
        void end(Outcome outcome) {
            breaker.end(this, Objects.requireNonNull(outcome, "A call ends with an outcome, even NEITHER"));
        }
    }

    /** What the end of a call did to its breaker, for the log, which is written outside the breaker's lock. */
    private enum Change {
        NONE, OPENED, OPENED_AGAIN, CLOSED
    }

    /** One model's breaker. Answers on many threads use it at once, each for a moment, under its lock. */
    private static final class Breaker {

        private final String model;
        private final LongSupplier clock;
        /** The second each slot counts, by the clock, which only goes forward; a slot of an older second is counted afresh. */
        private final long[] seconds = new long[SLOTS];
        private final int[] calls = new int[SLOTS];
        private final int[] failures = new int[SLOTS];
        private boolean open;
        /** When the breaker last opened, by the clock. */
        private long openedAt;
        private boolean trialUnderWay;
        /**
         * How many times the breaker has opened. A call other than the trial starts only while the breaker is closed: its
         * permit holds a smaller number than this once the breaker has opened since.
         */
        private long epoch;

        Breaker(String model, LongSupplier clock) {
            this.model = model;
            this.clock = clock;
            Arrays.fill(seconds, Long.MIN_VALUE);
        }

        synchronized Permit enter() {
            if (!open) {
                return new Permit(this, epoch, false);
            }
            if (trialUnderWay || clock.getAsLong() - openedAt < OPEN_FOR.toNanos()) {
                return null;
            }
            trialUnderWay = true;
            return new Permit(this, epoch, true);
        }

        synchronized boolean skips() {
            return open && (trialUnderWay || clock.getAsLong() - openedAt < OPEN_FOR.toNanos());
        }

        void end(Permit permit, Outcome outcome) {
            int[] counted = new int[2];
            Change change;
            synchronized (this) {
                if (permit.ended) {
                    return;
                }
                permit.ended = true;
                change = permit.trial ? afterTrial(outcome) : count(permit, outcome, counted);
            }
            switch (change) {
                case OPENED -> LOG.warn("The breaker of the model {} opens, as {} of its {} calls in the last {} s failed as a model"
                        + " error or ran out of time: the gateway skips the model for {} s", model, counted[1], counted[0],
                        WINDOW.toSeconds(), OPEN_FOR.toSeconds());
                case OPENED_AGAIN -> LOG.warn("The breaker of the model {} opens again, as its trial call failed as a model error or"
                        + " ran out of time: the gateway skips the model for {} s more", model, OPEN_FOR.toSeconds());
                case CLOSED -> LOG.info("The breaker of the model {} closes, as its trial call answered: the gateway calls the model"
                        + " again", model);
                case NONE -> {
                }
            }
        }

        /** The trial's end: it closes the breaker, opens it again, or leaves the trial to the next call. */
        private Change afterTrial(Outcome outcome) {
            trialUnderWay = false;
            return switch (outcome) {
                case ANSWERED -> {
                    open = false;
                    Arrays.fill(seconds, Long.MIN_VALUE);
                    yield Change.CLOSED;
                }
                case FAILED -> {
                    openedAt = clock.getAsLong();
                    yield Change.OPENED_AGAIN;
                }
                case NEITHER -> Change.NONE;
            };
        }

        /**
         * A call other than the trial, counted in the slot of the second it ended in, unless the breaker has opened since it
         * started; a failure may open the breaker: the window's calls and failures go in {@code counted} then.
         */
        private Change count(Permit permit, Outcome outcome, int[] counted) {
            if (permit.epoch != epoch || outcome == Outcome.NEITHER) {
                return Change.NONE;
            }
            long now = clock.getAsLong();
            long second = Math.floorDiv(now, SECOND);
            int slot = Math.floorMod(second, SLOTS);
            if (seconds[slot] != second) {
                seconds[slot] = second;
                calls[slot] = 0;
                failures[slot] = 0;
            }
            calls[slot]++;
            if (outcome != Outcome.FAILED) {
                return Change.NONE;
            }
            failures[slot]++;
            for (int each = 0; each < SLOTS; each++) {
                if (seconds[each] > second - SLOTS) {
                    counted[0] += calls[each];
                    counted[1] += failures[each];
                }
            }
            if (counted[0] < LEAST_CALLS || 2L * counted[1] <= counted[0]) {
                return Change.NONE;
            }
            open = true;
            openedAt = now;
            epoch++;
            return Change.OPENED;
        }
    }
}
