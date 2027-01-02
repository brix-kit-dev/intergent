package aie.app;

import aie.adapters.pagetext.PageText;
import aie.modules.knowledge.internal.FileTexts;
import aie.ports.BlobException;
import aie.ports.BlobPort;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** A storage of files in memory, which a test may bring down. {@code S3BlobsTest} asks a real one. */
final class StandInBlobs implements BlobPort {

    /** For the tests in which no document comes as a file. */
    static final FileTexts NO_FILES = new FileTexts(new StandInBlobs(), new StandInParser(), PageText::of);

    /** What is kept, by tenant and name. */
    final Map<String, byte[]> files = new ConcurrentHashMap<>();
    volatile boolean down;
    /** The name of one that it does not remove, or null. */
    volatile String held;
    /** What happens as a file is opened, or null. */
    volatile Step onOpen;

    interface Step {
        void run() throws Exception;
    }

    @Override
    public void put(String tenantId, String name, Path file) {
        check();
        try {
            files.put(tenantId + "/" + name, Files.readAllBytes(file));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public Optional<InputStream> open(String tenantId, String name) {
        check();
        Step step = onOpen;
        if (step != null) {
            try {
                step.run();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        return Optional.ofNullable(files.get(tenantId + "/" + name)).map(ByteArrayInputStream::new);
    }

    @Override
    public void remove(String tenantId, String name) {
        check();
        if (name.equals(held)) {
            throw new BlobException("The storage of files could not remove a file", null);
        }
        files.remove(tenantId + "/" + name);
    }

    private void check() {
        if (down) {
            throw new BlobException("The storage of files is down", null);
        }
    }
}
