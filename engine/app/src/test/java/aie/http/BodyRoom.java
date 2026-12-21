package aie.http;

import org.springframework.context.ApplicationContext;

/** What the request bodies of a running engine hold, for tests outside this package (point 92). */
public final class BodyRoom {

    private BodyRoom() {
    }

    /** The bytes the bodies of the tenant's requests hold now. */
    public static long held(ApplicationContext context, String tenant) {
        return context.getBean(BodyLimitFilter.class).held(tenant);
    }
}
