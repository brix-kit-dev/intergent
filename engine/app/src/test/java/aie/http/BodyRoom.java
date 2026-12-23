package aie.http;

import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationContext;

/** What the request bodies of a running engine hold, for tests outside this package (point 92). */
public final class BodyRoom {

    private BodyRoom() {
    }

    /** The bytes the bodies from the tenant's servers hold now. */
    public static long servers(ApplicationContext context, String tenant) {
        return context.getBean(BodyLimitFilter.class).held(new Room.Holder(Room.Side.SERVERS, tenant));
    }

    /** The bytes the bodies from the tenant's visitors hold now, or, for none, those read before any credential. */
    public static long visitors(ApplicationContext context, @Nullable String tenant) {
        return context.getBean(BodyLimitFilter.class).held(new Room.Holder(Room.Side.VISITORS,
                tenant == null ? Room.BEFORE_ANY_CREDENTIAL : tenant));
    }
}
