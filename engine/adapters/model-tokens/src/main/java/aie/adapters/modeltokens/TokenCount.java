package aie.adapters.modeltokens;

import aie.ports.ModelPort.Turn;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import java.util.List;

/**
 * Counts the tokens of a text here, for a call whose provider has not told what it used, or never will: one that is under
 * way, was stopped, broke or was lost (point 122). It counts by o200k_base, the vocabulary that OpenAI has published for
 * its models, which JTokkit reads as OpenAI's own tiktoken does. Over a whole evaluation it came to 2.5 % more than
 * gpt-6-luna's own count. The first count loads the vocabulary, about a second and 30 MB, so an adapter counts something
 * while it is built.
 */
public final class TokenCount {

    /**
     * The longest piece the library gets at once, in characters. A long run without a space, such as capitals at random,
     * takes it far longer than prose does, and in pieces a third of that. A text came to 2.5 % more tokens so at most,
     * but for a long run of one sign, which has few either way.
     */
    private static final int PIECE = 200;
    /** What each message adds to its text, the prompt's and each turn's. */
    private static final int MESSAGE = 4;
    /** What the reply adds. */
    private static final int REPLY = 3;
    private static final Encoding O200K = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);

    private TokenCount() {
    }

    /** The tokens of a text, whatever it holds. */
    public static long of(String text) {
        long tokens = 0;
        for (int from = 0; from < text.length(); from += PIECE) {
            tokens += O200K.countTokensOrdinary(text.substring(from, Math.min(from + PIECE, text.length())));
        }
        return tokens;
    }

    /** The tokens of a call's input: its prompt, its turns, and what the messages and the reply add. */
    public static long ofInput(String instructions, List<Turn> turns) {
        return MESSAGE + of(instructions) + turns.stream().mapToLong(turn -> MESSAGE + of(turn.text())).sum() + REPLY;
    }
}
