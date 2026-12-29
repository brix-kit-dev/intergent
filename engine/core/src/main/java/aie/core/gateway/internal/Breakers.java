package aie.core.gateway.internal;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The breakers of the models one gateway calls, on this instance and in its memory alone (blueprint 8.6, M3-12 decision
 * 5): instances share none. They go by the model and by who pays for the call (point 53-5-3-2): each model has one breaker
 * for the calls that go with the platform's own key, and one for the calls with each key an application placed, found by
 * the key's ID. Each counts its own calls alone, so a key whose calls fail leaves the platform's calls of the model and
 * every other key's alone, and calls with the platform's key that fail leave the keys' calls alone.
 *
 * <p>A key's breaker of a model is made at the first call of the model with the key. It is dropped once it has had no
 * call for 90 s and has none under way, which its window of 60 s and its 30 s open take, so the instance keeps the
 * breakers of the keys in use alone; a call after that starts one afresh. The instance looks for breakers to drop at a
 * call, at most once a second.
 *
 * <p>A breaker counts its calls of the last 60 s, by the second, and among them those that failed as a model error, ran
 * out of time or fell silent for longer than the route allows (point 84). A request or a key the model would not take, a
 * limit its service has reached (point 123), a refusal, an interrupt, a cancel or a call that threw tells nothing of the
 * model's service, so it does not count at all; {@link RoutedEmbeddings} counts some of these too, and says why. Once at
 * least 10 calls in the window have more than half of them failed, the breaker opens: for 30 s the gateway skips the
 * model for the calls the breaker is for, and goes on to the next model of the route. Then it lets one trial call
 * through, while the other answers still skip the model. A trial that answers closes the breaker, and the count starts
 * afresh; one that fails opens it for 30 s more; one that tells nothing either way leaves the trial to the next call. A
 * call that started before the breaker last opened does not count, even once the breaker has closed again. The numbers
 * are the engine's, in code. The log tells each opening and closing, by the model, the key's ID for a key's breaker
 * (never the key) and the counts, under the request whose call opened or closed it.
 */
final class Breakers {

    private static final Logger LOG = LoggerFactory.getLogger(Breakers.class);

    /** How far back a breaker counts its model's calls. */
    static final Duration WINDOW = Duration.ofSeconds(60);
    /** How many calls of the window a breaker needs before it may open. */
    static final int LEAST_CALLS = 10;
    /** How long an open breaker skips its model before it lets a trial call through. */
    static final Duration OPEN_FOR = Duration.ofSeconds(30);
    /** How long a key's breaker is kept with no call and none under way: its window and its time open (point 53-5-3-2). */
    static final Duration KEPT_IDLE = WINDOW.plus(OPEN_FOR);
    /** How often, at most, the instance looks for keys' breakers to drop. */
    static final Duration LOOKED_OVER_EVERY = Duration.ofSeconds(1);

    private static final long SECOND = Duration.ofSeconds(1).toNanos();
    /** The window's slots, one for each second. */
    private static final int SLOTS = (int) WINDOW.toSeconds();

    /** How a call went, as its model's breaker counts it. */
    enum Outcome {
        /** The model answered: it completed, or the output check stopped what it wrote. */
        ANSWERED,
        /** The model failed as a model error, ran out of time, or sent nothing for too long, or what its caller counts too. */
        FAILED,
        /**
         * Neither: the model would not take the request or its key, or no more requests just now, or refused it, or the call
         * was cancelled, interrupted or threw.
         */
        NEITHER
    }

    private final LongSupplier clock;
    /** The breakers of the calls with the platform's key, one for each model. */
    private final Map<String, Breaker> breakers;
    /** The breakers of the calls with the keys of applications, one for each key and model in use. */
    private final Map<KeyOfModel, Breaker> keys = new ConcurrentHashMap<>();
    /** When the keys' breakers were last looked over, by the clock. */
    private final AtomicLong lookedOver;

    /**
     * Closed breakers, with no calls counted yet, and none for any key.
     *
     * @param clock the time in nanoseconds, as {@link System#nanoTime} tells it, which only goes forward
     * @param models the models' IDs, each of which gets a breaker of its own for the calls with the platform's key
     */
    Breakers(LongSupplier clock, Set<String> models) {
        this.clock = Objects.requireNonNull(clock, "A breaker needs a clock");
        Map<String, Breaker> breakers = new HashMap<>();
        models.forEach(model -> breakers.put(model, new Breaker(model, null, clock)));
        this.breakers = Map.copyOf(breakers);
        this.lookedOver = new AtomicLong(clock.getAsLong());
    }

    /**
     * A permit for a call of this model with the platform's key, which ends with how the call went; or null while the
     * model's breaker skips it: for 30 s after it opened, and after that while its trial call is under way. A permit given
     * once the 30 s are over is the trial's.
     *
     * @throws IllegalArgumentException for a model these breakers were not given
     */
    Permit enter(String model) {
        Permit permit = breaker(model).enter();
        lookOver();
        return permit;
    }

    /**
     * Whether the model's breaker of the calls with the platform's key would skip a call of it now, as {@link
     * #enter(String)} would, without taking a trial's permit.
     */
    boolean skips(String model) {
        return breaker(model).skips();
    }

    /**
     * Whether the model's breaker of the calls with the platform's key is closed, so that it takes every call now. One that
     * is open takes none, or one trial once its 30 s are over (point 84).
     *
     * @throws IllegalArgumentException for a model these breakers were not given
     */
    boolean takesAll(String model) {
        return !breaker(model).isOpen();
    }

    /**
     * A permit for a call of this model with the key an application placed, found by the key's ID, from the key's own
     * breaker of the model, which ends as {@link #enter(String)}'s does; or null while that breaker skips the model (point
     * 53-5-3-2). The first call of the model with the key makes the breaker; one that has had no call for 90 s and has none
     * under way is dropped, and this call starts one afresh.
     *
     * @throws IllegalArgumentException for a model these breakers were not given
     */
    Permit enter(String model, String modelKeyId) {
        KeyOfModel key = key(model, modelKeyId);
        long now = clock.getAsLong();
        Permit[] entered = new Permit[1];
        keys.compute(key, (same, breaker) -> {
            Breaker live = breaker == null || breaker.idle(now) ? new Breaker(model, modelKeyId, clock) : breaker;
            entered[0] = live.enter();
            return live;
        });
        lookOver();
        return entered[0];
    }

    /**
     * Whether the key's breaker of the model would skip a call of it now, as {@link #enter(String, String)} would, without
     * taking a trial's permit. A key with no breaker of the model is not skipped, and this makes none.
     */
    boolean skips(String model, String modelKeyId) {
        Breaker breaker = keys.get(key(model, modelKeyId));
        return breaker != null && breaker.skips();
    }

    /**
     * Whether the key's breaker of the model is closed, as {@link #takesAll(String)} says of the platform's. A key with no
     * breaker of the model takes all, and this makes none.
     */
    boolean takesAll(String model, String modelKeyId) {
        Breaker breaker = keys.get(key(model, modelKeyId));
        return breaker == null || !breaker.isOpen();
    }

    /** How many breakers of keys the instance keeps now. */
    int keysKept() {
        return keys.size();
    }

    private KeyOfModel key(String model, String modelKeyId) {
        breaker(model);
        return new KeyOfModel(Objects.requireNonNull(modelKeyId, "A key's breaker is found by the key's ID"), model);
    }

    /**
     * Drops the keys' breakers that have had no call for 90 s and have none under way, once a second has passed since the
     * last time. Each is dropped under its key's lock, which a call with the key takes as well, so none is dropped while a
     * call of it starts.
     */
    private void lookOver() {
        long now = clock.getAsLong();
        long last = lookedOver.get();
        if (now - last < LOOKED_OVER_EVERY.toNanos() || !lookedOver.compareAndSet(last, now)) {
            return;
        }
        keys.keySet().forEach(key -> keys.computeIfPresent(key, (same, breaker) -> breaker.idle(now) ? null : breaker));
    }

    /** The key of an application, by its ID, and a model it calls. */
    private record KeyOfModel(String modelKeyId, String model) {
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

        /**
         * Whether its breaker is open now. A call that is not a trial is let in only while the breaker is closed, so then it
         * opened since, as other calls of its model failed meanwhile (point 84). One that opened and closed again since
         * reads closed, as the model has answered its trial. Never for a trial, whose own end decides whether the breaker
         * closes.
         */
        boolean openedSince() {
            return !trial && breaker.isOpen();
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

    /**
     * One model's breaker, of the calls with the platform's key or with one key of an application. Answers on many threads
     * use it at once, each for a moment, under its lock.
     */
    private static final class Breaker {

        private final String model;
        /** The ID of the key whose calls it counts, or null for the platform's key. */
        private final String modelKeyId;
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
        /** How many of its permits have not ended yet. */
        private int underWay;
        /**
         * When its last call ended, or else when it was made, by the clock: a call that started since is under way, or ended
         * since.
         */
        private long used;

        Breaker(String model, String modelKeyId, LongSupplier clock) {
            this.model = model;
            this.modelKeyId = modelKeyId;
            this.clock = clock;
            Arrays.fill(seconds, Long.MIN_VALUE);
            this.used = clock.getAsLong();
        }

        synchronized Permit enter() {
            long now = clock.getAsLong();
            boolean trial = open;
            if (trial && (trialUnderWay || now - openedAt < OPEN_FOR.toNanos())) {
                return null;
            }
            if (trial) {
                trialUnderWay = true;
            }
            underWay++;
            return new Permit(this, epoch, trial);
        }

        synchronized boolean skips() {
            return open && (trialUnderWay || clock.getAsLong() - openedAt < OPEN_FOR.toNanos());
        }

        synchronized boolean isOpen() {
            return open;
        }

        /** Whether it has had no call for 90 s by now, and has none under way. */
        synchronized boolean idle(long now) {
            return underWay == 0 && now - used >= KEPT_IDLE.toNanos();
        }

        void end(Permit permit, Outcome outcome) {
            int[] counted = new int[2];
            Change change;
            synchronized (this) {
                if (permit.ended) {
                    return;
                }
                permit.ended = true;
                long now = clock.getAsLong();
                underWay--;
                used = now;
                change = permit.trial ? afterTrial(outcome, now) : count(permit, outcome, counted, now);
            }
            switch (change) {
                case OPENED -> LOG.warn("The breaker of {} opens, as {} of its {} calls in the last {} s failed as a model error, ran"
                        + " out of time or fell silent: the gateway skips {} for {} s", name(), counted[1], counted[0],
                        WINDOW.toSeconds(), skipped(), OPEN_FOR.toSeconds());
                case OPENED_AGAIN -> LOG.warn("The breaker of {} opens again, as its trial call failed as a model error, ran out of"
                        + " time or fell silent: the gateway skips {} for {} s more", name(), skipped(), OPEN_FOR.toSeconds());
                case CLOSED -> LOG.info("The breaker of {} closes, as its trial call answered: the gateway calls {} again", name(),
                        skipped());
                case NONE -> {
                }
            }
        }

        /** What the log calls it: the model, and the key's ID for a key's breaker. */
        private String name() {
            return modelKeyId == null ? "the model " + model : "the model " + model + " with the key " + modelKeyId;
        }

        /** What the log says the gateway skips while it is open. */
        private String skipped() {
            return modelKeyId == null ? "the model" : "the model with this key";
        }

        /** The trial's end: it closes the breaker, opens it again, or leaves the trial to the next call. */
        private Change afterTrial(Outcome outcome, long now) {
            trialUnderWay = false;
            return switch (outcome) {
                case ANSWERED -> {
                    open = false;
                    Arrays.fill(seconds, Long.MIN_VALUE);
                    yield Change.CLOSED;
                }
                case FAILED -> {
                    openedAt = now;
                    yield Change.OPENED_AGAIN;
                }
                case NEITHER -> Change.NONE;
            };
        }

        /**
         * A call other than the trial, counted in the slot of the second it ended in, unless the breaker has opened since it
         * started; a failure may open the breaker: the window's calls and failures go in {@code counted} then.
         */
        private Change count(Permit permit, Outcome outcome, int[] counted, long now) {
            if (permit.epoch != epoch || outcome == Outcome.NEITHER) {
                return Change.NONE;
            }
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
