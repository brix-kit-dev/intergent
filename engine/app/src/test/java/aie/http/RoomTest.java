package aie.http;

import static org.assertj.core.api.Assertions.assertThat;

import aie.http.Room.Holder;
import aie.http.Room.Side;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Whose the room in an instance's memory is (points 92, 101 and 119), with the 32 MiB that an api has of each kind. */
class RoomTest {

    private static final long KIB = 1024;
    private static final long MIB = 1024 * KIB;

    private final Room room = new Room(32 * MIB);

    /** How many KiB each of so many tenants gets, one after another, when it takes 32 KiB as often as it can. */
    private List<Long> takeAllTheyCan(Side side, int tenants) {
        List<Long> each = new ArrayList<>();
        for (int tenant = 0; tenant < tenants; tenant++) {
            Holder holder = new Holder(side, "ten_" + tenant);
            while (room.take(holder, 32 * KIB)) {
                // As much as it can.
            }
            each.add(room.held(holder) / KIB);
        }
        return each;
    }

    /**
     * Point 119: of tenants whose visitors take all they can, one after another, each holds no more than stays free of the
     * visitors' half, though 128 KiB, enough for a page of 50 short messages, whatever stays free.
     */
    @Test
    void theVisitorsOfATenantHoldNoMoreThanStaysFreeOfTheirHalf() {
        List<Long> each = takeAllTheyCan(Side.VISITORS, 13);

        assertThat(each.subList(0, 7)).containsOnly(2 * MIB / KIB);
        assertThat(each.subList(7, 13)).containsExactly(MIB / KIB, 512L, 256L, 128L, 128L, 0L);
        assertThat(room.take(new Holder(Side.SERVERS, "ten_0"), 8 * MIB)).as("the servers have their half").isTrue();
    }

    @Test
    void theServersOfATenantHoldNoMoreThanStaysFreeOfTheirHalf() {
        List<Long> each = takeAllTheyCan(Side.SERVERS, 9);

        assertThat(each).containsExactly(8 * MIB / KIB, 4 * MIB / KIB, 2 * MIB / KIB, MIB / KIB, 512L, 256L, 128L, 128L, 0L);
        assertThat(room.take(new Holder(Side.VISITORS, "ten_0"), 2 * MIB)).as("the visitors have their half").isTrue();
    }

    /** A request that reads its messages again, more of them or fewer, holds room for the last it read, and none once it ends. */
    @Test
    void aRequestHoldsRoomForWhatItReadLast() throws Exception {
        SentMessagesFilter filter = new SentMessagesFilter();
        Holder servers = new Holder(Side.SERVERS, "ten_a");
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(ApiKeyFilter.SERVER_TENANT, servers.tenant());
        List<Long> held = new ArrayList<>();

        filter.doFilter(request, new MockHttpServletResponse(), (asked, answered) -> {
            for (long kib : List.of(100L, 300L, 200L, 0L, 50L)) {
                filter.hold(request, "x".repeat((int) ((kib * KIB + SentMessagesFilter.FREE) / 2)));
                held.add(filter.held(servers) / KIB);
            }
        });

        assertThat(held).containsExactly(100L, 300L, 200L, 0L, 50L);
        assertThat(filter.held(servers)).as("once it has ended").isZero();
    }
}
