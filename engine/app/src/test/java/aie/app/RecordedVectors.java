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
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What {@code text-embedding-3-large} made of some texts, as the engine shows them to the model, so that the tests search by
 * real vectors and pay for none: {@link #SHOP} for a shop's documents and the questions to it (V-5), and {@link #EXAM} for the
 * exams and their questions for practice (point 165). A text that was cut or masked in another way than the recorded ones has
 * none here, and the test fails. To record what is missing, run the test once with OpenAI's key in {@value #KEY}, which costs a
 * few US cents at most, and commit the file. When every text has changed, empty the file before, or it keeps the old ones too.
 */
final class RecordedVectors implements EmbeddingPort {

    private static final String KEY = "SHOP_VECTORS_KEY";
    private static final int DIMENSIONS = 1_024;
    static final Path SHOP = Path.of("src/test/resources/shop/vectors.tsv");
    static final Path EXAM = Exam.OURS.resolve("vectors.tsv");

    private final Path file;
    /** By the start of the text's SHA-256: the vector in half precision, as the database keeps it, in Base64. */
    private final Map<String, String> vectors = new TreeMap<>();

    /** @param file which to read, and to add to */
    RecordedVectors(Path file) throws IOException {
        this.file = file;
        for (String line : Files.exists(file) ? Files.readAllLines(file) : List.<String>of()) {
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
        List<String> missing;
        synchronized (vectors) {
            missing = request.texts().stream().distinct().filter(text -> !vectors.containsKey(hash(text))).toList();
        }
        if (!missing.isEmpty()) {
            record(missing);
        }
        synchronized (vectors) {
            return new Embedded(request.texts().stream().map(text -> vector(vectors.get(hash(text)))).toList(), 0);
        }
    }

    private static float[] vector(String recorded) {
        ShortBuffer halves = ByteBuffer.wrap(Base64.getDecoder().decode(recorded)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        float[] vector = new float[halves.remaining()];
        for (int i = 0; i < vector.length; i++) {
            vector[i] = Float.float16ToFloat(halves.get(i));
        }
        return vector;
    }

    private void record(List<String> texts) {
        String key = System.getenv(KEY);
        if (key == null) {
            throw new AssertionError("No vector is recorded of the text \"" + texts.getFirst() + "\". See RecordedVectors for how to"
                    + " record it");
        }
        try (OpenAiEmbeddings openAi = new OpenAiEmbeddings("openai/text-embedding-3-large", URI.create("https://api.openai.com/v1"),
                key, new OpenAiEmbeddings.Options(DIMENSIONS))) {
            if (!(openAi.embed(new Request(texts, Duration.ofMinutes(1), null)) instanceof Embedded made)) {
                throw new AssertionError("The model made no vectors of " + texts.size() + " texts");
            }
            synchronized (vectors) {
                for (int i = 0; i < texts.size(); i++) {
                    vectors.put(hash(texts.get(i)), recorded(made.vectors().get(i)));
                }
                StringBuilder lines = new StringBuilder();
                vectors.forEach((hash, vector) -> lines.append(hash).append('\t').append(vector).append('\n'));
                Path whole = file.resolveSibling(file.getFileName() + ".new");
                Files.writeString(whole, lines);
                Files.move(whole, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String recorded(float[] made) {
        ByteBuffer halves = ByteBuffer.allocate(2 * made.length).order(ByteOrder.LITTLE_ENDIAN);
        for (float number : made) {
            halves.putShort(Float.floatToFloat16(number));
        }
        return Base64.getEncoder().encodeToString(halves.array());
    }

    private static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)), 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
