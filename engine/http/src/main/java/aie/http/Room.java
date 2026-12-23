package aie.http;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import jakarta.servlet.http.HttpServletRequest;
import java.util.HashMap;
import java.util.Map;

/**
 * Room in the instance's memory, in bytes, for one kind of thing that requests hold for as long as their clients take:
 * the request bodies that come (point 92, {@link BodyLimitFilter}), or the messages that go out (point 101,
 * {@link SentMessagesFilter}); each kind has a room of its own. Half of a room is the servers', for requests with server
 * keys, and one tenant's servers hold at most half of that. Half is the visitors', for requests with browsers' tokens,
 * and one tenant's visitors hold at most a sixteenth of the room; what a request holds before any credential is known
 * takes a visitors' share of its own, as {@link #BEFORE_ANY_CREDENTIAL}. A public site key lets anyone be a visitor: one
 * site key fills no room but its tenant's visitors' share, and the site keys of eight tenants, or of seven and what comes
 * before any credential, fill the visitors' half, though never the servers'. What a request may hold without any room is
 * for its filter to say. Room is taken for all the bytes asked for or none, and given back as each filter says.
 */
final class Room {

    /** Who holds room: a tenant's servers, with its server key, or its visitors, with browsers' tokens. */
    enum Side {
        SERVERS,
        VISITORS
    }

    /** The visitors' share that requests hold before any credential, as no tenant's: no tenant ID is empty. */
    static final String BEFORE_ANY_CREDENTIAL = "";

    /** Whose share a request takes room from. */
    record Holder(Side side, String tenant) {

        /**
         * The servers of the server key's tenant, whomever the request acts for, or the visitors of the caller's tenant,
         * or, while the request has no caller, no tenant's visitors.
         */
        static Holder of(HttpServletRequest request) {
            if (request.getAttribute(ApiKeyFilter.SERVER_TENANT) instanceof String server) {
                return new Holder(Side.SERVERS, server);
            }
            return new Holder(Side.VISITORS, request.getAttribute(ApiKeyFilter.CALLER) instanceof Owner owner
                    ? owner.tenantId() : BEFORE_ANY_CREDENTIAL);
        }
    }

    private final long room;
    private final Map<String, Long> servers = new HashMap<>();
    private final Map<String, Long> visitors = new HashMap<>();
    private long serversHeld;
    private long visitorsHeld;

    Room(long room) {
        this.room = room;
    }

    /** Takes room for so many bytes, if the holder's side and share have it. */
    synchronized boolean take(Holder holder, long bytes) {
        Map<String, Long> tenants = tenants(holder.side());
        long tenantHeld = tenants.getOrDefault(holder.tenant(), 0L);
        long share = holder.side() == Side.SERVERS ? room / 4 : room / 16;
        if (held(holder.side()) + bytes > room / 2 || tenantHeld + bytes > share) {
            return false;
        }
        // The map before the totals: should the heap run out in between, the totals, which all tenants share, stay right.
        tenants.put(holder.tenant(), tenantHeld + bytes);
        add(holder.side(), bytes);
        return true;
    }

    /** What the holder holds now. */
    synchronized long held(Holder holder) {
        return tenants(holder.side()).getOrDefault(holder.tenant(), 0L);
    }

    /** Gives back room that the holder took. */
    synchronized void giveBack(Holder holder, long bytes) {
        if (bytes == 0) {
            return;
        }
        Map<String, Long> tenants = tenants(holder.side());
        long tenantHeld = tenants.get(holder.tenant()) - bytes;
        if (tenantHeld == 0) {
            tenants.remove(holder.tenant());
        } else {
            tenants.put(holder.tenant(), tenantHeld);
        }
        add(holder.side(), -bytes);
    }

    private Map<String, Long> tenants(Side side) {
        return side == Side.SERVERS ? servers : visitors;
    }

    private long held(Side side) {
        return side == Side.SERVERS ? serversHeld : visitorsHeld;
    }

    private void add(Side side, long bytes) {
        if (side == Side.SERVERS) {
            serversHeld += bytes;
        } else {
            visitorsHeld += bytes;
        }
    }
}
