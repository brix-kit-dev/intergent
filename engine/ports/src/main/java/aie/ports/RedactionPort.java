package aie.ports;

import java.util.List;
import java.util.Set;

/**
 * Masking of personal data (blueprint 4.1): finds personal data in a text and puts a placeholder in its place, such as
 * {@code [phone]}, so that a model is not shown it. It names no vendor: the first adapter applies rules inside the
 * engine (M3 decision 5), and a dedicated service can take its place later without a change anywhere else. An adapter
 * that calls a service keeps its own time limit on the call (A-9). Rules always miss some personal data, so masking is
 * a layer of protection on top of the data class, never a reason to lower it (blueprint 7.3). The trust layer calls this
 * port for what a model is shown and what it says, and the gateway calls the trust layer. The log, which starts before
 * either, is masked by the same adapter directly.
 */
public interface RedactionPort {

    /**
     * Masks the personal data of one text.
     *
     * @param least how likely something must be personal data, at least, to be masked
     * @throws IllegalArgumentException for a text or a likelihood that is missing
     */
    Redacted redact(String text, Likelihood least);

    /**
     * Masks some texts that are read together, such as the history of a conversation, the oldest first: each as
     * {@link #redact(String, Likelihood)} does. An adapter that limits how much it reads limits it for all of them together
     * and reads the last ones first, as the time they take together is what others wait for (point 117).
     */
    default List<Redacted> redact(List<String> texts, Likelihood least) {
        return texts.stream().map(text -> redact(text, least)).toList();
    }

    /**
     * This masking for texts beside which everyone may read these, such as what a business publishes (point 134): a telephone
     * number or an email address that stands in one of them is no one's secret, and is left as it is, however it is written.
     * Everything else is masked as before. An adapter that cannot tell them apart masks them too.
     */
    default RedactionPort knowing(List<String> published) {
        return this;
    }

    /**
     * A text with its personal data masked.
     *
     * @param text the text with each piece of personal data it found replaced by the placeholder of its kind, or by
     *     {@code [number]} where a number may as well be something else
     * @param found the kinds of personal data that what it masked is or may be, none when the text is as it was
     */
    record Redacted(String text, Set<Kind> found) {
    }

    /** What kind of personal data a piece is. */
    enum Kind {
        /** A telephone number, masked as {@code [phone]}. */
        PHONE,
        /** An email address, masked as {@code [email]}. */
        EMAIL,
        /** A payment card number, masked as {@code [card]}. */
        CARD
    }

    /**
     * How likely something is personal data. Eleven digits can be the number of a telephone or of an order, and often
     * nothing in the text tells which. So whoever asks says how likely it must be (point 117): to hide a number from a model
     * takes little, since the answer comes all the same; to refuse a whole text takes more, since whoever wrote it can go no
     * further.
     */
    enum Likelihood {
        /** It may be, but it may as well be something else. */
        POSSIBLE,
        /** It is, as far as its form and the words before it tell. */
        LIKELY
    }
}
