package aie.adapters.modelfake;

import aie.ports.EmbeddingPort;
import aie.ports.ModelPort;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The engine's stand-in for a model that makes vectors (point 148). It counts each pair of characters that follow one
 * another, so texts that share many pairs have vectors close to each other: enough to see a search by vectors work, though it
 * knows nothing of meaning. It answers in this process, the same way every time, and counts characters as tokens.
 *
 * <p>A text that holds {@value #DOWN} makes the call fail as a service that is down does, and one that holds {@value
 * #REJECTED} as one that would not take the request, so that a test can have each.
 */
public final class FakeEmbeddings implements EmbeddingPort {

    /** As long as those of the model that it stands in for. */
    public static final int DIMENSIONS = 1024;
    public static final String DOWN = "[fake down]";
    public static final String REJECTED = "[fake rejected]";

    @Override
    public int dimensions() {
        return DIMENSIONS;
    }

    @Override
    public Result embed(Request request) {
        if (request.texts().stream().anyMatch(text -> text.contains(DOWN))) {
            return new Failed(ModelPort.Failed.Kind.MODEL_ERROR, "A text holds " + DOWN, 0);
        }
        if (request.texts().stream().anyMatch(text -> text.contains(REJECTED))) {
            return new Failed(ModelPort.Failed.Kind.REJECTED, "A text holds " + REJECTED, 0);
        }
        List<float[]> vectors = new ArrayList<>();
        for (String text : request.texts()) {
            vectors.add(vector(text));
        }
        return new Embedded(List.copyOf(vectors), estimatedInput(request.texts()));
    }

    private static float[] vector(String text) {
        float[] vector = new float[DIMENSIONS];
        vector[0] = 1; // A text too short for a pair has a vector too, as one of nothing but zeros has no direction.
        String folded = text.toLowerCase(Locale.ROOT);
        for (int i = 0; i + 1 < folded.length(); i++) {
            vector[Math.floorMod(folded.substring(i, i + 2).hashCode(), DIMENSIONS)]++;
        }
        return vector;
    }
}
