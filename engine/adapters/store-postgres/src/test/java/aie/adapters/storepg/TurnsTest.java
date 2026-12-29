package aie.adapters.storepg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.ports.DatabaseBusyException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Point 112: whose transaction gets a connection next. In {ten_a=5+7}, ten_a uses 5 connections, and 7 of its transactions wait. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TurnsTest {

    private static final Duration LONG = Duration.ofSeconds(20);

    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final CountDownLatch over = new CountDownLatch(1);

    @AfterEach
    void endAll() {
        over.countDown();
        threads.close();
    }

    /** Starts so many transactions of this line. Each keeps the connection that it gets until it is told. */
    private void keep(Turns turns, String line, int count, CountDownLatch told) {
        for (int i = 0; i < count; i++) {
            threads.submit(() -> turns.inTurn(line, LONG, () -> {
                try {
                    return told.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }));
        }
    }

    private static void await(Turns turns, String lines) throws InterruptedException {
        for (int i = 0; i < 1_000 && !turns.toString().equals(lines); i++) {
            Thread.sleep(10);
        }
        assertThat(turns).hasToString(lines);
    }

    /** How many connections this line gets at once, without waiting for any. */
    private static int atOnce(Turns turns, String line) {
        try {
            return turns.inTurn(line, Duration.ZERO, () -> 1 + atOnce(turns, line));
        } catch (DatabaseBusyException e) {
            return 0;
        }
    }

    /** Though the other line came first, and waits as well. */
    @Test
    void aFreeConnectionGoesToTheLineThatUsesTheFewest() throws Exception {
        Turns turns = new Turns(5);
        CountDownLatch first = new CountDownLatch(1);
        keep(turns, "ten_a", 3, over);
        await(turns, "{ten_a=3+0}");
        keep(turns, "ten_b", 1, first);
        await(turns, "{ten_a=3+0, ten_b=1+0}");
        keep(turns, "ten_b", 4, over);
        await(turns, "{ten_a=3+0, ten_b=2+3}");
        keep(turns, "ten_a", 2, over);
        await(turns, "{ten_a=3+2, ten_b=2+3}");

        first.countDown();
        await(turns, "{ten_a=3+2, ten_b=2+2}");
    }

    /**
     * A request with a key begins with a lookup, so the lookups come first until they use half of the connections, whatever
     * their kinds. From then on the tenants' transactions do, though a tenant uses more of them than each kind of lookup, so
     * that no flood of lookups takes the other half from them.
     */
    @Test
    void theLookupsComeFirstUntilTheyUseHalf() throws Exception {
        Turns turns = new Turns(10);
        CountDownLatch five = new CountDownLatch(1);
        CountDownLatch four = new CountDownLatch(1);
        CountDownLatch aLookup = new CountDownLatch(1);
        keep(turns, "ten_a", 5, five);
        keep(turns, "ten_a", 4, four);
        keep(turns, "ten_a", 1, over);
        await(turns, "{ten_a=10+0}");
        keep(turns, "ten_b", 6, over);
        await(turns, "{ten_a=10+0, ten_b=0+6}");
        keep(turns, Turns.LOOKUPS + "keys", 1, aLookup);
        await(turns, "{ten_a=10+0, ten_b=0+6, the lookups of keys=0+1}");
        keep(turns, Turns.LOOKUPS + "keys", 3, over);
        await(turns, "{ten_a=10+0, ten_b=0+6, the lookups of keys=0+4}");
        keep(turns, Turns.LOOKUPS + "sites", 4, over);
        await(turns, "{ten_a=10+0, ten_b=0+6, the lookups of keys=0+4, the lookups of sites=0+4}");

        five.countDown();
        await(turns, "{ten_b=0+6, the lookups of keys=3+1, the lookups of sites=2+2, ten_a=5+0}");
        four.countDown();
        await(turns, "{ten_b=4+2, the lookups of keys=3+1, the lookups of sites=2+2, ten_a=1+0}");
        aLookup.countDown();
        await(turns, "{ten_b=4+2, the lookups of sites=3+1, ten_a=1+0, the lookups of keys=2+1}");
    }

    /** The searches of a tenant use a fifth of the connections, though the others are free, and its other transactions pass them. */
    @Test
    void theSearchesOfATenantUseAFifthAtMost() throws Exception {
        Turns turns = new Turns(10);
        CountDownLatch first = new CountDownLatch(1);
        keep(turns, Turns.SEARCHES + "ten_a", 2, first);
        await(turns, "{the searches of ten_a=2+0}");
        keep(turns, Turns.SEARCHES + "ten_a", 3, over);
        await(turns, "{the searches of ten_a=2+3}");
        keep(turns, "ten_a", 1, over);
        keep(turns, Turns.SEARCHES + "ten_b", 1, over);
        for (int i = 0; i < 1_000 && !turns.toString().contains("the searches of ten_b=1+0"); i++) {
            Thread.sleep(10);
        }
        assertThat(turns.toString()).contains("the searches of ten_a=2+3", "ten_a=1+0", "the searches of ten_b=1+0");

        first.countDown();
        for (int i = 0; i < 1_000 && !turns.toString().contains("the searches of ten_a=2+1"); i++) {
            Thread.sleep(10);
        }
        assertThat(turns.toString()).contains("the searches of ten_a=2+1");
        assertThat(atOnce(new Turns(1), Turns.SEARCHES + "ten_a")).as("of a single connection").isEqualTo(1);
    }

    /** Has these come one after the other, each for the line it begins with. It says in which order they had their turns. */
    private List<String> come(Turns turns, String... all) throws InterruptedException {
        List<String> order = new CopyOnWriteArrayList<>();
        for (String one : all) {
            String before = turns.toString();
            threads.submit(() -> turns.inTurn(one.substring(0, 5), LONG, () -> order.add(one)));
            while (turns.toString().equals(before)) {
                Thread.sleep(1);
            }
        }
        return order;
    }

    /** A transaction waits behind those of its own line, and not behind the others', though they came first. */
    @Test
    void linesThatUseAsManyTakeTurns() throws Exception {
        Turns turns = new Turns(3);
        CountDownLatch first = new CountDownLatch(1);
        keep(turns, "ten_a", 2, over);
        await(turns, "{ten_a=2+0}");
        keep(turns, "ten_b", 1, first);
        await(turns, "{ten_a=2+0, ten_b=1+0}");
        List<String> order = come(turns, "ten_a 1", "ten_a 2", "ten_b 1", "ten_b 2", "ten_c 1", "ten_d 1", "ten_c 2");
        await(turns, "{ten_a=2+2, ten_b=1+2, ten_c=0+2, ten_d=0+1}");

        first.countDown();
        await(turns, "{ten_a=2+0}");

        assertThat(order).containsExactly("ten_c 1", "ten_d 1", "ten_b 1", "ten_c 2", "ten_b 2", "ten_a 1", "ten_a 2");
    }

    /**
     * One that gets no connection in time says why. Neither it, nor one that fails as it waits, nor work that fails keeps a
     * connection or a place in the line, or gives back one too many.
     */
    @Test
    void everyConnectionComesBackOnce() throws Exception {
        Turns turns = new Turns(4);
        keep(turns, "ten_a", 3, over);
        await(turns, "{ten_a=3+0}");
        assertThatThrownBy(() -> turns.inTurn("ten_b", LONG, () -> {
            throw new NoClassDefFoundError("made up by the test");
        })).isInstanceOf(NoClassDefFoundError.class);
        assertThat(turns).hasToString("{ten_a=3+0}");
        keep(turns, "ten_b", 2, over);
        await(turns, "{ten_a=3+0, ten_b=1+1}");

        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> turns.inTurn("ten_a", Duration.ofMillis(20), () -> 1)).isInstanceOf(DatabaseBusyException.class)
                    .hasMessage("No connection came free in time: 4 of 4 in use and 2 waiting, 3 and 1 of them for ten_a."
                            + " Nothing of the transaction was done");
        }
        assertThatThrownBy(() -> turns.inTurn("ten_a", Duration.ofSeconds(Long.MAX_VALUE), () -> 1))
                .as("longer than a wait can be").isInstanceOf(ArithmeticException.class);
        assertThat(turns).hasToString("{ten_a=3+0, ten_b=1+1}");

        over.countDown();
        await(turns, "{}");
        assertThat(atOnce(turns, "ten_a")).isEqualTo(4);
    }

    /** A thread interrupted while it waits leaves its line. One interrupted before gets a connection that is free. */
    @Test
    void anInterruptedThreadWaitsNoMore() throws Exception {
        Turns turns = new Turns(1);
        keep(turns, "ten_a", 1, over);
        await(turns, "{ten_a=1+0}");
        List<Object> seen = new CopyOnWriteArrayList<>();
        Thread waiting = Thread.startVirtualThread(() -> {
            try {
                turns.inTurn("ten_a", LONG, () -> seen.add("it ran"));
            } catch (DatabaseBusyException e) {
                seen.add(e.getMessage());
                seen.add(Thread.currentThread().isInterrupted());
            }
        });
        await(turns, "{ten_a=1+1}");

        waiting.interrupt();
        waiting.join();
        assertThat(seen).containsExactly("The wait for a connection was interrupted, so nothing of the transaction was done", true);
        assertThat(turns).hasToString("{ten_a=1+0}");

        over.countDown();
        await(turns, "{}");
        Thread.currentThread().interrupt();
        assertThat(atOnce(turns, "ten_a")).isEqualTo(1);
        assertThat(Thread.interrupted()).as("it stays interrupted").isTrue();
    }

    /** By arrival, a tenant whose transactions are many waits no longer than one that has a few. */
    @Test
    void byArrivalWhoeverCameFirstGoesFirst() throws Exception {
        Turns turns = new Turns(1);
        CountDownLatch first = new CountDownLatch(1);
        keep(turns, "ten_a", 1, first);
        await(turns, "{ten_a=1+0}");
        List<String> order = come(turns, "ten_b 1", "ten_b 2", "ten_c 1", "ten_b 3", "ten_a 1");

        turns.goByArrival();
        first.countDown();
        await(turns, "{}");

        assertThat(order).containsExactly("ten_b 1", "ten_b 2", "ten_c 1", "ten_b 3", "ten_a 1");
    }

    /** Whatever happens at whatever moment: threads that give up, are interrupted while they wait or work, or work for longer. */
    @Test
    void neverMoreRunThanThereAreConnections() throws Exception {
        Turns turns = new Turns(10);
        List<String> lines = List.of("ten_a", "ten_b", "ten_c", Turns.LOOKUPS + "keys");
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        long end = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        List<Thread> all = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            all.add(Thread.startVirtualThread(() -> {
                ThreadLocalRandom random = ThreadLocalRandom.current();
                while (System.nanoTime() < end) {
                    String line = lines.get(random.nextInt(lines.size()));
                    try {
                        turns.inTurn(line, Duration.ofNanos(random.nextInt(2_000_000)), () -> {
                            most.accumulateAndGet(running.incrementAndGet(), Math::max);
                            try {
                                Thread.sleep(Duration.ofNanos(random.nextInt(2_000_000)));
                            } catch (InterruptedException e) {
                                throw new IllegalStateException(e);
                            } finally {
                                running.decrementAndGet();
                            }
                            return null;
                        });
                    } catch (DatabaseBusyException | IllegalStateException e) {
                        Thread.interrupted();
                    }
                }
            }));
        }
        while (System.nanoTime() < end) {
            all.get(ThreadLocalRandom.current().nextInt(all.size())).interrupt();
            Thread.sleep(Duration.ofNanos(100_000));
        }
        for (Thread each : all) {
            each.join();
        }

        assertThat(most.get()).isBetween(8, 10);
        assertThat(turns).hasToString("{}");
        assertThat(atOnce(turns, "ten_a")).as("each connection came back once").isEqualTo(10);
    }
}
