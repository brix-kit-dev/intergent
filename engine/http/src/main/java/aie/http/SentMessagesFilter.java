package aie.http;

import aie.modules.conversation.api.Messages;
import aie.modules.knowledge.api.Retrieval;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The instance's requests hold no more of the conversations' messages together than {@link #ROOM} (point 101). An answer
 * that no one reads stays in memory until its connection is given up, and a client that reads a little now and then keeps
 * it there for as long as it likes. So without a limit, some hundreds of clients that ask for much and read nothing would
 * fill the memory, and an instance whose memory is full answers no one.
 *
 * <p>A request takes room for the messages it has read, one or a page, as soon as it has read them, before it waits for
 * anything else; one that asks a question for the question and the user's groups, which it holds while its answer is
 * written and sent; one that pushes, changes, reads or lists documents for their texts and what is said of them, which it
 * holds while the database, slow as it may be, takes them (point 144); one that sets, reads or lists assistants for what
 * they are set to; one that starts a session or a conversation for the user's groups; and one that searches for the
 * question, the groups and the filter, and then for the passages it found (point 146). It holds the room until it ends,
 * however it ends. What it takes is what the messages take in memory, past the first {@link #FREE} bytes: their texts, and
 * {@link #MESSAGE} for each message read. One that finds no room is refused at once, with 429 and Retry-After, before
 * anything is asked, kept or sent. {@link Room} says whose room it takes: half is for servers and half for visitors, with
 * a share for each tenant's.
 *
 * <p>What else a request sends is small, and bounded by the connections ({@link TomcatConnections}): one answer of a model,
 * whose length its route limits ({@code max_tokens}), for a question, a cancel or a retry, or a batch of an answer's events
 * on a stream.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 8)
class SentMessagesFilter extends OncePerRequestFilter {

    /**
     * 32 MiB: 16 for servers, 8 of them for one tenant's at most, and 16 for visitors, 2 of them for one tenant's at most.
     * Those 2 have room for 14 pages of 100 short messages, for some 70 pages of 20, for 3 of the pages with the longest
     * texts, or for 16 of the longest questions, all of them unread; a client that reads its page has it within moments.
     * While others fill much of a half, a tenant has less of it ({@link Room}).
     */
    static final long ROOM = 32L * 1024 * 1024;
    /**
     * 8 KiB, the part of any request that takes no room, as for its body: what these parts hold is bounded by the
     * connections, as what Tomcat holds for them is ({@link TomcatConnections}). Most messages and questions are smaller,
     * so a share that is full refuses only long ones, and pages of more than a few messages.
     */
    static final int FREE = 8 * 1024;
    /**
     * What a message takes besides its text, as it is read and written: its IDs and times, and the JSON around them. It was
     * measured at 1.0 to 1.4 KiB, in a page of 100 that no one read.
     */
    static final int MESSAGE = 1536;
    /** What a citation takes besides its texts, measured at some 500 bytes (point 152). */
    private static final int CITATION = 512;
    /** What each of many texts takes besides its characters: the objects that Java keeps it in, and its place among the others. */
    private static final int TEXT = 64;
    /** A client that reads has its page within a second or so. */
    static final Duration RETRY_AFTER = Duration.ofSeconds(1);

    /** The request attribute with the {@link Held} of a request that took room. */
    private static final String HELD = SentMessagesFilter.class.getName() + ".held";

    private final Room room = new Room(ROOM);

    /** The room a request holds, and whose it is; changed in place, so that a full heap loses none of it. */
    private static final class Held {

        private final Room.Holder holder;
        private long bytes;

        Held(Room.Holder holder) {
            this.holder = holder;
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            chain.doFilter(request, response);
        } finally {
            if (request.getAttribute(HELD) instanceof Held held) {
                room.giveBack(held.holder, held.bytes);
            }
        }
    }

    /**
     * Takes room for the messages the request has just read, until it ends. When it reads them again, as a page is read
     * again once an answer on it was ended, it holds room for the new ones in place of the old.
     *
     * @throws ErrorResponseException with 429 and Retry-After, when its share has none
     */
    void hold(HttpServletRequest request, List<Messages.Message> messages) {
        hold(request, messages.stream().mapToLong(message -> MESSAGE + bytes(message.text())
                + message.citations().stream().mapToLong(SentMessagesFilter::bytes).sum()).sum());
    }

    /**
     * Takes room for the text of the document the request pushes, until it ends.
     *
     * @throws ErrorResponseException with 429 and Retry-After, when its share has none
     */
    void hold(HttpServletRequest request, String text) {
        hold(request, text, List.of());
    }

    /**
     * Takes room for the question that the request asks, or the document that it pushes, and for the texts that come with it,
     * until it ends. These may take more: 200 groups, each of 255 characters, take up to 200 KiB (point 160), and so do the
     * 100 values of a filter (point 162). A part of it that is no text, such as a number, counts as a short one.
     *
     * @throws ErrorResponseException with 429 and Retry-After, when its share has none
     */
    void hold(HttpServletRequest request, String text, List<String> others) {
        hold(request, bytes(text) + bytes(others.stream()));
    }

    /**
     * Takes room for what the request has read to list it, such as documents, until it ends: as for so many messages with these
     * texts. A page of 100 documents may hold 8 MB, when each has the longest acl and attributes (point 163).
     *
     * @throws ErrorResponseException with 429 and Retry-After, when its share has none
     */
    void hold(HttpServletRequest request, int listed, Stream<String> texts) {
        hold(request, (long) listed * MESSAGE + bytes(texts));
    }

    /**
     * Takes room for the passages of documents that the request has read, until it ends.
     *
     * @throws ErrorResponseException with 429 and Retry-After, when its share has none
     */
    void holdPassages(HttpServletRequest request, List<Retrieval.Passage> passages) {
        hold(request, passages.stream().mapToLong(SentMessagesFilter::bytes).sum());
    }

    /**
     * A passage takes as much as a message besides its text, its two IDs included. Its title and address may be longer than
     * that, and its document's attributes much longer, as each passage has them of its own.
     */
    private static long bytes(Retrieval.Passage passage) {
        // The address is there twice: as it was read, and in the parts of a URI.
        return MESSAGE + bytes(passage.text()) + bytes(passage.title()) + (passage.url() == null ? 0 : 2 * bytes(passage.url()))
                + bytes(AttributeRequests.texts(passage.attributes()));
    }

    private static long bytes(Stream<String> texts) {
        return texts.mapToLong(text -> TEXT + bytes(text)).sum();
    }

    private static long bytes(Messages.Citation citation) {
        return CITATION + bytes(citation.knowledgeBase()) + bytes(citation.externalId()) + bytes(citation.title())
                + (citation.url() == null ? 0 : 2 * bytes(citation.url()));
    }

    /** Takes or gives back room, until the request holds what so many bytes take past the first {@link #FREE}. */
    private void hold(HttpServletRequest request, long all) {
        long bytes = Math.max(0, all - FREE);
        Held held = (Held) request.getAttribute(HELD);
        if (held == null) {
            // Noted before it takes anything, so that whatever it takes is given back.
            held = new Held(Room.Holder.of(request));
            request.setAttribute(HELD, held);
        }
        long more = bytes - held.bytes;
        if (more < 0) {
            room.giveBack(held.holder, -more);
        } else if (more > 0 && !room.take(held.holder, more)) {
            ErrorResponseException busy = new ErrorResponseException(HttpStatus.TOO_MANY_REQUESTS, ProblemDetail.forStatusAndDetail(
                    HttpStatus.TOO_MANY_REQUESTS, "This instance has no room for so much of the tenant's messages and documents now, so"
                            + " try again after Retry-After, or ask for fewer at once"), null);
            busy.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(RETRY_AFTER.toSeconds()));
            throw busy;
        }
        held.bytes = bytes;
    }

    /** What the holder's messages hold now. */
    long held(Room.Holder holder) {
        return room.held(holder);
    }

    /** What Java holds of a text at most: two bytes for each char; a text all in Latin-1 takes half of that. */
    private static long bytes(String text) {
        return 2L * text.length();
    }
}
