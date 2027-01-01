package aie.http;

import aie.core.tenancy.api.Acl;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** An acl as it comes in the body of a request, by the rules of the contract's Acl. */
final class AclRequests {

    private static final String ENTRY_RULE = "each entry of acl must be public, or user: or group: followed by an ID of 1 to "
            + SessionRequests.MAX_EXTERNAL_ID + " characters";

    private AclRequests() {
    }

    /**
     * It has no default, so that nothing is public because somebody forgot to say whom it is for (ADR-0007, rule 2).
     *
     * @param whom what it must say, such as who may see the document
     */
    static List<String> acl(@Nullable List<@Nullable String> sent, String whom) {
        if (sent == null || sent.isEmpty() || sent.size() > Acl.MAX_ENTRIES) {
            throw refused("acl must say " + whom + ", in a list of 1 to " + Acl.MAX_ENTRIES + " entries, such as [\"" + Acl.PUBLIC + "\"]");
        }
        for (String entry : sent) {
            if (entry == null || !Acl.ENTRY.matcher(entry).matches()) {
                throw refused(ENTRY_RULE);
            }
            if (entry.indexOf('\0') >= 0) {
                throw refused("acl cannot hold a NUL character");
            }
        }
        return sent;
    }

    private static ResponseStatusException refused(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }
}
