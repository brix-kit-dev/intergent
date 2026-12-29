package aie.app;

import aie.adapters.modelopenai.OpenAiEmbeddings;
import aie.ports.EmbeddingPort;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What {@code text-embedding-3-large} made of a shop's documents and of the questions to it (V-5), as the engine shows them to
 * the model, so that the tests search by real vectors and pay for none. A text that was cut or masked in another way than
 * the recorded ones has none here, and the test fails. To record what is missing, run the test once with OpenAI's key in
 * {@value #KEY}, which costs less than a US cent, and commit {@code shop/vectors.tsv}.
 */
final class RecordedVectors implements EmbeddingPort {

    private static final String KEY = "SHOP_VECTORS_KEY";
    private static final int DIMENSIONS = 1_024;
    private static final Path FILE = Path.of("src/test/resources/shop/vectors.tsv");

    /** By the start of the text's SHA-256: the vector in half precision, as the database keeps it, in Base64. */
    private final Map<String, String> vectors = new TreeMap<>();

    RecordedVectors() throws IOException {
        for (String line : Files.readAllLines(FILE)) {
            String[] parts = line.split("\t");
            vectors.put(parts[0], parts[1]);
        }
    }

    @Override
    public int dimensions() {
        return DIMENSIONS;
    }

    @Override
    public Result embed(Request request) {
        return new Embedded(request.texts().stream().map(this::vector).toList(), 0);
    }

    private float[] vector(String text) {
        String recorded = vectors.computeIfAbsent(hash(text), missing -> record(text));
        ShortBuffer halves = ByteBuffer.wrap(Base64.getDecoder().decode(recorded)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        float[] vector = new float[halves.remaining()];
        for (int i = 0; i < vector.length; i++) {
            vector[i] = Float.float16ToFloat(halves.get(i));
        }
        return vector;
    }

    private String record(String text) {
        String key = System.getenv(KEY);
        if (key == null) {
            throw new AssertionError("No vector is recorded of the text \"" + text + "\". See RecordedVectors for how to record it");
        }
        try (OpenAiEmbeddings openAi = new OpenAiEmbeddings("openai/text-embedding-3-large", URI.create("https://api.openai.com/v1"),
                key, new OpenAiEmbeddings.Options(DIMENSIONS))) {
            float[] made = ((Embedded) openAi.embed(new Request(List.of(text), Duration.ofMinutes(1), null))).vectors().getFirst();
            ByteBuffer halves = ByteBuffer.allocate(2 * made.length).order(ByteOrder.LITTLE_ENDIAN);
            for (float number : made) {
                halves.putShort(Float.floatToFloat16(number));
            }
            String recorded = Base64.getEncoder().encodeToString(halves.array());
            Map<String, String> all = new TreeMap<>(vectors);
            all.put(hash(text), recorded);
            StringBuilder lines = new StringBuilder();
            all.forEach((hash, vector) -> lines.append(hash).append('\t').append(vector).append('\n'));
            Files.writeString(FILE, lines);
            return recorded;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)), 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
