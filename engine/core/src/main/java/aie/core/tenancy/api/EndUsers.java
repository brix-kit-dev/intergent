package aie.core.tenancy.api;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import java.util.Optional;

/**
 * The end users of blueprint 7.1: the host's users as the engine knows them. The engine keeps no accounts, only the
 * host's own ID, and gives each end user a random ID of its own, which is all other records refer to.
 */
public interface EndUsers {

    /**
     * The end user behind the host's ID in the caller's application, whom the host has checked to be this user, made the
     * first time the ID is seen. The same ID always gives the same end user, also when two requests bring it at the same
     * moment.
     *
     * @throws IllegalArgumentException without an ID, because only {@link #anonymous} makes end users without one, or
     *     for an ID that holds a NUL, which the database cannot store
     */
    String resolve(Owner caller, String externalId);

    /**
     * Like {@link #resolve}, for a user whom the host has not checked and who may be anyone. It is never the end user that
     * {@link #resolve} gives for the same ID, so neither reaches what the other has said (ADR-0005).
     *
     * @throws IllegalArgumentException as {@link #resolve}
     */
    String resolveUnverified(Owner caller, String externalId);

    /**
     * A new end user of the caller's application for one anonymous session (blueprint 6.5). It has no host ID, so it is
     * never found again, and two sessions of one visitor are two end users.
     */
    String anonymous(Owner caller);

    /**
     * The host's ID of an end user of the caller's application, if the host has checked who they are. Empty for one whom it
     * has not checked, whatever ID came with them, for an anonymous one, and for one that is there no more: nobody knows who
     * these are, so what is for one user is not for them (ADR-0007, rule 4).
     */
    Optional<String> externalId(Owner caller, String endUserId);
}
