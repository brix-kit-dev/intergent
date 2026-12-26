package aie.core.tenancy.api;

/**
 * The Idempotency-Key of blueprint 6.2: a retry with the same key must not do the work twice. A key belongs to one
 * tenant and one application, and lives for 24 hours.
 *
 * <p>The answer is stored in a transaction of its own, because a transaction does not cross modules. A process that
 * dies between doing the work and storing the answer leaves a key that a retry can take over, so that retry runs the
 * work again.
 *
 * <p>A request that asks a model costs money each time it runs, so its key goes another way (point 81): it names the
 * answer's message from the moment it is taken, before anything is asked. Whatever becomes of the first request, every
 * retry gets that message, to follow it, or to ask for it under the same ID if the first never got so far, which only
 * one of them can do. Such a key lives for 24 hours after the last of them.
 */
public interface IdempotencyKeys {

    /** Tries to take the key for a request. The request may run only if this returns {@link Claim.Acquired}. */
    Claim claim(Key key, String fingerprint);

    /**
     * Tries to take the key for a request that asks for an answer, which is to be this message (point 81). Taken, the key
     * names the message at once; a key taken before by the same request gives {@link Claim.Answer} with the message it
     * names, whether that request still runs, was answered or died.
     *
     * @param messageId a new message ID, under which the answer is asked for if this returns {@link Claim.Acquired}
     * @throws IllegalArgumentException for a message ID that is null or empty
     */
    Claim claim(Key key, String fingerprint, String messageId);

    /** Stores the answer retries will get. The first answer stands, so a request that was overtaken cannot replace it. */
    void finish(Key key, int status, String body);

    /**
     * Stores that the request whose key names this message was refused before it was asked for, so retries get the refusal
     * instead. Only the first request may, and only until a retry has come, which may be asking for the message by then. A
     * key that names another message, or was refused before, stays as it is.
     */
    void refuse(Key key, String messageId, int status, String body);

    /**
     * Lets go of a key whose request did nothing, such as one turned away with 429, so that a retry with it runs the
     * request as if the key were new. Only a key still held is let go: a stored answer stands, and so does a key that
     * names a message, since a retry may ask for it.
     */
    void release(Key key);

    /** A key is only unique within its tenant and application. */
    record Key(String tenantId, String applicationId, String value) {
    }

    /** What became of a claim. */
    sealed interface Claim {

        /** The key is this request's. Run it, then call {@link IdempotencyKeys#finish}. */
        record Acquired() implements Claim {
        }

        /** Another request holds the key and has not finished: {@code idempotency_key_in_use}. */
        record InUse() implements Claim {
        }

        /** The key was used for a different request: {@code idempotency_key_reused}. */
        record Reused() implements Claim {
        }

        /** The same request already ran. This is its answer, to return as it is. */
        record Finished(int status, String body) implements Claim {
        }

        /**
         * The same request came before, and its answer is this message. It is there to be followed or read, unless the
         * request never got as far as asking for it: then it is to be asked for under this ID.
         */
        record Answer(String messageId) implements Claim {
        }
    }
}
