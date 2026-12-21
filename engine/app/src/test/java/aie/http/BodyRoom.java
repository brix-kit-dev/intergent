package aie.http;

import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationContext;

/** What the request bodies of a running engine hold, for tests outside this package (point 92). */
public final class BodyRoom {

    private BodyRoom() {
    }

    /** The bytes the bodies of the tenant's requests hold now, or, for none, the bodies read before any credential. */
    public static long held(ApplicationContext context, @Nullable String tenant) {
        return context.getBean(BodyLimitFilter.class).held(tenant);
    }
}
