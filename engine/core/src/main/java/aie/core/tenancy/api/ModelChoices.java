package aie.core.tenancy.api;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which models an application that brings its own keys chose to answer each task (ADR-0002 decision 1, point 53-7-2), first
 * choice first. What it may choose is the region pack's to say ({@link ModelOffers}), and this only keeps what it chose:
 * whoever stores a choice checks it against the pack first, and whoever uses one checks it again, as a later pack may let
 * an application choose others. A choice counts only while the application has a key in use ({@link ModelKeys}); it stays
 * when the key is removed.
 */
public interface ModelChoices {

    /** The most models an application may choose for a task. */
    int MOST = 3;

    /**
     * Keeps the caller's choice for a task, in place of the one before, unless it has no key in use for one of these
     * providers. The caller's server key is kept with it. A key removed at the same time is removed before or after:
     * a choice never comes in between.
     *
     * @param task the task in the region pack, such as customer_chat
     * @param models the chosen models' IDs, first choice first: 1 to {@link #MOST}, each once
     * @param providers the providers of these models
     * @return the providers that the application has no key in use for, and then nothing was kept; or none, and it was
     * @throws IllegalArgumentException for a choice of no model, of more than {@link #MOST}, or of one twice
     * @throws IllegalStateException when the caller's application does not exist
     */
    Set<String> choose(Owner caller, String task, List<String> models, Set<String> providers);

    /** The caller's choices by task, each first choice first. A task it chose no models for is not there. */
    Map<String, List<String>> list(Owner caller);

    /**
     * What the application chose for a task, first choice first, or nothing when it chose none. The gateway asks it before
     * an answer that goes with the application's own keys.
     */
    List<String> chosen(String tenantId, String applicationId, String task);

    /**
     * As {@link #chosen(String, String, String)}, going on trying a busy database for as long as {@code trying}; with
     * nothing left, it tries once, if a connection is free at once. The gateway's reads before an answer's first call share
     * one such time (point 53-7-2). A store that does not wait reads as the other does.
     */
    default List<String> chosen(String tenantId, String applicationId, String task, Duration trying) {
        return chosen(tenantId, applicationId, task);
    }
}
