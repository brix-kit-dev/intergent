package aie.core.tenancy.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Whom a host gives a document or an assistant to: a list of entries, and whoever is in one of them is let in (ADR-0007, rules
 * 1 and 2).
 */
public final class Acl {

    /** Whoever asks, a visitor without an account included. */
    public static final String PUBLIC = "public";
    /** Before the host's ID of a user: that user alone, once the host has checked who it is. */
    public static final String USER = "user:";
    /** Before the host's ID of a group: whoever is in it, once the host has checked who they are. */
    public static final String GROUP = "group:";
    /** What an entry may be. IDs are compared as they are, so they may hold anything, spaces too. */
    public static final Pattern ENTRY = Pattern.compile("public|(user|group):[\\s\\S]{1,255}");
    public static final int MAX_ENTRIES = 100;

    private Acl() {
    }

    /** Whether these are entries that an acl may have, and neither none nor too many. */
    public static boolean isOne(List<String> entries) {
        return !entries.isEmpty() && entries.size() <= MAX_ENTRIES
                && entries.stream().allMatch(entry -> ENTRY.matcher(entry).matches());
    }

    /**
     * The entries that let someone in: that for everyone, their own, and those of their groups.
     *
     * @param externalUserId the host's ID of them, or empty for one whom the host has not checked. That one is in no group
     *     either, whatever anybody says (ADR-0007, rule 4)
     */
    public static List<String> entriesFor(Optional<String> externalUserId, List<String> groups) {
        List<String> entries = new ArrayList<>(List.of(PUBLIC));
        externalUserId.ifPresent(id -> {
            entries.add(USER + id);
            groups.forEach(group -> entries.add(GROUP + group));
        });
        return entries;
    }
}
