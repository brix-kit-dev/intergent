package aie.http;

import org.springframework.context.ApplicationContext;

/** What the messages that a running engine is sending hold, for tests outside this package (point 101). */
public final class SentRoom {

    private SentRoom() {
    }

    /** The bytes the messages for the tenant's servers hold now. */
    public static long servers(ApplicationContext context, String tenant) {
        return context.getBean(SentMessagesFilter.class).held(new Room.Holder(Room.Side.SERVERS, tenant));
    }

    /** The bytes the messages for the tenant's visitors hold now. */
    public static long visitors(ApplicationContext context, String tenant) {
        return context.getBean(SentMessagesFilter.class).held(new Room.Holder(Room.Side.VISITORS, tenant));
    }
}
