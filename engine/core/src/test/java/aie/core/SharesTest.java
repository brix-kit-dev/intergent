package aie.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Point 119: how the tenants of an instance share what it has only so much of. */
class SharesTest {

    /** What each of so many holders gets, one after another, when it takes one more as often as it can. */
    private static List<Long> takeAllTheyCan(Shares shares, int holders) {
        List<Long> each = new ArrayList<>();
        for (int holder = 0; holder < holders; holder++) {
            while (shares.take("ten_" + holder, 1)) {
                // As much as it can.
            }
            each.add(shares.held("ten_" + holder));
        }
        return each;
    }

    @Test
    void whoHoldsMoreLeavesMore() {
        assertThat(takeAllTheyCan(new Shares(64, 64, 1), 8)).as("half of what is free").containsExactly(32L, 16L, 8L, 4L, 2L, 1L, 1L, 0L);
        assertThat(takeAllTheyCan(new Shares(64, 8, 1), 12)).as("at most 8 each")
                .containsExactly(8L, 8L, 8L, 8L, 8L, 8L, 8L, 4L, 2L, 1L, 1L, 0L);
        assertThat(takeAllTheyCan(new Shares(100, 40, 5), 7)).as("5 of what is free, however little that is")
                .containsExactly(40L, 30L, 15L, 7L, 5L, 3L, 0L);
        assertThat(takeAllTheyCan(new Shares(1, 1, 1), 2)).containsExactly(1L, 0L);
    }

    /** What comes free goes to those who hold little first, so those who came early do not keep all they once took. */
    @Test
    void whatIsGivenBackIsForThoseWhoHoldLittleFirst() {
        Shares shares = new Shares(8, 8, 1);
        assertThat(takeAllTheyCan(shares, 5)).containsExactly(4L, 2L, 1L, 1L, 0L);

        shares.giveBack("ten_0", 1);
        assertThat(shares.mayTake("ten_0", 1)).isFalse();
        assertThat(shares.mayTake("ten_2", 1)).isFalse();
        assertThat(shares.take("ten_4", 1)).isTrue();

        shares.giveBack("ten_4", 1);
        shares.giveBack("ten_3", 1);
        shares.giveBack("ten_2", 1);
        assertThat(shares.held("ten_2")).isZero();
        assertThat(shares.mayTake("ten_0", 1)).as("its fourth, of 3 free").isFalse();
        assertThat(shares.mayTake("ten_1", 1)).as("its third, of 3 free").isFalse();
        shares.giveBack("ten_1", 2);
        assertThat(shares.take("ten_0", 1)).as("its fourth, of 5 free").isTrue();
    }

    @Test
    void itIsAllOrNothing() {
        Shares shares = new Shares(100, 40, 5);

        assertThat(shares.take("ten_a", 41)).as("more than the most").isFalse();
        assertThat(shares.held("ten_a")).isZero();
        assertThat(shares.take("ten_a", 40)).isTrue();
        assertThat(shares.take("ten_b", 31)).as("more than would stay free").isFalse();
        assertThat(shares.take("ten_b", 30)).isTrue();
        assertThat(shares.take("ten_c", 27)).isFalse();
        assertThat(shares.take("ten_c", 15)).isTrue();
        assertThat(shares.take("ten_d", 8)).isFalse();
        assertThat(shares.take("ten_d", 7)).isTrue();
        assertThat(shares.take("ten_e", 6)).isFalse();
        assertThat(shares.take("ten_e", 5)).as("little, of 8 free").isTrue();
        assertThat(shares.take("ten_f", 4)).as("little, but more than is free").isFalse();
        assertThat(shares.take("ten_f", 3)).isTrue();
    }

    /** However ten holders come and go, there is one of the 64 for an eleventh: it takes eleven to fill them. */
    @Test
    void howeverTheyComeAndGoTenLeaveOneForTheNext() {
        Random random = new Random(119);
        for (int round = 0; round < 2_000; round++) {
            Shares shares = new Shares(64, 8, 1);
            Map<String, Long> held = new HashMap<>();
            for (int step = 0; step < 300; step++) {
                String holder = "ten_" + random.nextInt(10);
                if (random.nextInt(8) > 0) {
                    if (shares.take(holder, 1)) {
                        held.merge(holder, 1L, Long::sum);
                    }
                } else if (held.getOrDefault(holder, 0L) > 0) {
                    shares.giveBack(holder, 1);
                    held.merge(holder, -1L, Long::sum);
                }
                assertThat(shares.held(holder)).isEqualTo(held.getOrDefault(holder, 0L)).isBetween(0L, 8L);
                assertThat(shares.mayTake("ten_new", 1)).as("ten others hold %s", held).isTrue();
            }
        }
    }

    @Test
    void manyAtOnceNeverTakeMoreThanTheyMayAndLeaveNothingBehind() throws Exception {
        Shares shares = new Shares(4, 4, 1);
        AtomicInteger taken = new AtomicInteger();
        CyclicBarrier together = new CyclicBarrier(8);
        try (ExecutorService threads = Executors.newFixedThreadPool(8)) {
            List<Future<Integer>> most = new ArrayList<>();
            for (int thread = 0; thread < 8; thread++) {
                String holder = "ten_" + thread % 2;
                most.add(threads.submit(() -> {
                    together.await();
                    int seen = 0;
                    for (int i = 0; i < 50_000; i++) {
                        if (shares.take(holder, 1)) {
                            seen = Math.max(seen, taken.incrementAndGet());
                            taken.decrementAndGet();
                            shares.giveBack(holder, 1);
                        }
                    }
                    return seen;
                }));
            }
            for (Future<Integer> each : most) {
                assertThat(each.get()).isBetween(0, 3);
            }
        }
        assertThat(shares.holders()).isZero();
        assertThat(takeAllTheyCan(shares, 4)).as("all of it is there again").containsExactly(2L, 1L, 1L, 0L);
    }

    /** Visitors come by the thousand, and each would leave a line behind. */
    @Test
    void whoHoldsNothingIsForgotten() {
        Shares shares = new Shares(8, 2, 1);
        for (int i = 0; i < 100; i++) {
            assertThat(shares.take("eu_" + i, 1)).isTrue();
            assertThat(shares.take("eu_other" + i, 3)).isFalse();
            assertThat(shares.mayTake("eu_another" + i, 1)).isTrue();
            assertThat(shares.holders()).isEqualTo(1);
            shares.giveBack("eu_" + i, 1);
        }
        assertThat(shares.holders()).isZero();
    }

    /** An instance whose heap has run out still gives back what its requests held, or it would have less for good. */
    @Test
    void givingBackNeedsNoMemory() {
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        Shares shares = new Shares(1L << 40, 1L << 40, 1L << 40);
        List<String> holders = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            holders.add("ten_" + i);
        }
        long allocated = Long.MAX_VALUE;
        for (int round = 0; round < 2; round++) { // The first loads what the second then needs no more.
            for (String holder : holders) {
                shares.take(holder, 100_000);
            }
            long before = threads.getCurrentThreadAllocatedBytes();
            for (int i = 0; i < holders.size(); i++) {
                shares.giveBack(holders.get(i), 40_000);
                shares.giveBack(holders.get(i), 60_000);
            }
            allocated = threads.getCurrentThreadAllocatedBytes() - before;
        }
        assertThat(shares.holders()).isZero();
        assertThat(allocated).as("bytes for 2,000 of them").isLessThan(2_000);
    }

    @Test
    void sharesOfNothingAreRefused() {
        assertThatThrownBy(() -> new Shares(0, 1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Shares(8, 8, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Shares(8, 1, 2)).isInstanceOf(IllegalArgumentException.class);
    }
}
