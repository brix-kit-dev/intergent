package aie.core.tenancy.api;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import java.time.Instant;
import java.util.List;

/**
 * The host's groups that an end user is in, for one session of theirs (ADR-0007, rule 3). The host says them when it starts the
 * session, and the browser cannot see or change them: its token names the session alone. What another session of the same
 * user was given does not count, and nobody is in a group for longer than a token lives.
 */
public interface SessionGroups {

    /** How many groups somebody may come with at most. */
    int MAX_GROUPS = 200;

    /**
     * Keeps the groups of a session of the caller's application.
     *
     * @param sessionId the engine's ID of it, as its token has it
     * @param groups the host's IDs of them, compared as they are
     * @param until when its token ends, after which they are removed
     */
    void keep(Owner caller, String sessionId, List<String> groups, Instant until);

    /** The groups of a session of the caller's application. None when it came with none, or they have been removed. */
    List<String> of(Owner caller, String sessionId);
}
