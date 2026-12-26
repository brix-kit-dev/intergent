package aie.http;

import aie.core.Shares;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Room in the instance's memory, in bytes, for one kind of thing that requests hold for as long as their clients take:
 * the request bodies that come (point 92, {@link BodyLimitFilter}), or the messages that go out (point 101,
 * {@link SentMessagesFilter}); each kind has a room of its own. Half of a room is the servers', for requests with server
 * keys; half is the visitors', for requests with browsers' tokens. No tenant holds more of a half than stays free in it,
 * so its servers hold at most half of theirs ({@link Shares}, point 119), but a 256th of the room it may have whatever
 * stays free, which in an api's 32 MiB is 128 KiB: enough for a page of 50 short messages, or for any question that is not
 * sent with its characters escaped. One tenant's visitors hold at most a sixteenth of the room besides; what a request
 * holds before any credential is known takes a visitors' share of its own, as {@link #BEFORE_ANY_CREDENTIAL}. A public
 * site key lets anyone be a visitor: one fills no room but its tenant's visitors' share, and those of many tenants never
 * take the servers' half. What a request may hold without any room is for its filter to say. Room is taken for all the
 * bytes asked for or none, and given back as each filter says.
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

    private final Shares servers;
    private final Shares visitors;

    Room(long room) {
        this.servers = new Shares(room / 2, room / 2, room / 256);
        this.visitors = new Shares(room / 2, room / 16, room / 256);
    }

    /** Takes room for so many bytes, if the holder's side and share have it. */
    boolean take(Holder holder, long bytes) {
        return shares(holder).take(holder.tenant(), bytes);
    }

    /** What the holder holds now. */
    long held(Holder holder) {
        return shares(holder).held(holder.tenant());
    }

    /** Gives back room that the holder took. */
    void giveBack(Holder holder, long bytes) {
        if (bytes > 0) {
            shares(holder).giveBack(holder.tenant(), bytes);
        }
    }

    private Shares shares(Holder holder) {
        return holder.side() == Side.SERVERS ? servers : visitors;
    }
}
