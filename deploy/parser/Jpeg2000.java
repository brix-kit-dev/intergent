import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Locale;
import javax.imageio.IIOException;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.spi.IIORegistry;
import javax.imageio.spi.ImageReaderSpi;
import javax.imageio.stream.ImageInputStream;

/**
 * Opens pictures in JPEG 2000, as scanners put into a PDF, with OpenJPEG. Java has no reader for them, and the one that the
 * PDF library names is under terms of its own. A large one takes ten times its dots in memory, so it is opened as large as it
 * is needed: such a picture is made of steps, each half as large as the one before.
 */
final class Jpeg2000 extends ImageReader {

    private static final int START = 0xFF4F;
    private static final int SIZE = 0xFF51;
    private static final int CODING = 0xFF52;
    private static final int TILE = 0xFF90;

    private int width;
    private int height;
    /** How often it can be halved. */
    private int steps;

    private Jpeg2000(ImageReaderSpi provider) {
        super(provider);
    }

    /** From here on, libraries find it under the name of the format. */
    static void register() {
        IIORegistry.getDefaultInstance().registerServiceProvider(new Provider());
    }

    /** Reads how large it is, which is at the start, or after the boxes around it. Each part has a sign of its own, and its length. */
    private void look() throws IOException {
        if (width > 0) {
            return;
        }
        ImageInputStream from = (ImageInputStream) getInput();
        from.seek(0);
        long signs = from.readUnsignedInt();
        while (signs != ((long) START << 16 | SIZE)) {
            signs = (signs << 8 | from.readUnsignedByte()) & 0xFFFF_FFFFL;
        }
        for (int sign = SIZE; sign != TILE; sign = from.readUnsignedShort()) {
            long next = from.getStreamPosition() + from.readUnsignedShort();
            if (sign == SIZE) {
                from.skipBytes(2);
                width = from.readInt();
                height = from.readInt();
                width -= from.readInt();
                height -= from.readInt();
            } else if (sign == CODING) {
                from.skipBytes(5);
                steps = from.readUnsignedByte();
            }
            from.seek(next);
        }
        if (width <= 0 || height <= 0) {
            throw new IIOException("The picture has no size");
        }
    }

    @Override
    public int getNumImages(boolean search) {
        return 1;
    }

    @Override
    public int getWidth(int picture) throws IOException {
        look();
        return width;
    }

    @Override
    public int getHeight(int picture) throws IOException {
        look();
        return height;
    }

    @Override
    public Iterator<ImageTypeSpecifier> getImageTypes(int picture) {
        throw new UnsupportedOperationException(); // Nobody asks.
    }

    @Override
    public IIOMetadata getStreamMetadata() {
        return null;
    }

    @Override
    public IIOMetadata getImageMetadata(int picture) {
        return null;
    }

    /**
     * The library asks twice. At first it names no part of the picture, as it wants to know the colors alone, and any size will do.
     * Then it says that it needs each second dot, or each third, and so on.
     */
    @Override
    public BufferedImage read(int picture, ImageReadParam how) throws IOException {
        look();
        Rectangle part = how.getSourceRegion();
        int halved = Math.min(steps, part == null ? steps : Integer.numberOfTrailingZeros(how.getSourceXSubsampling()));
        ImageReader opened = ImageIO.getImageReadersByFormatName("tiff").next();
        Path made = Files.createTempFile("picture", ".tif"); // Java reads it, and it is made ten times as fast as a PNG.
        try {
            open(halved, made);
            try (ImageInputStream from = ImageIO.createImageInputStream(made.toFile())) {
                opened.setInput(from, true, true);
                ImageReadParam rest = opened.getDefaultReadParam();
                if (part != null) {
                    int scale = 1 << halved;
                    rest.setSourceRegion(new Rectangle(part.x / scale, part.y / scale, Math.ceilDiv(part.width, scale), Math.ceilDiv(part.height, scale)));
                    rest.setSourceSubsampling(how.getSourceXSubsampling() / scale, how.getSourceYSubsampling() / scale, 0, 0);
                }
                return opened.read(0, rest);
            }
        } finally {
            opened.dispose();
            Files.delete(made);
        }
    }

    private void open(int halved, Path made) throws IOException {
        ImageInputStream from = (ImageInputStream) getInput();
        from.seek(0);
        // Without the boxes around it, a picture begins with a sign of its own. The program goes by the name.
        Path picture = Files.createTempFile("picture", from.readUnsignedShort() == START ? ".j2k" : ".jp2");
        from.seek(0);
        try {
            try (OutputStream to = Files.newOutputStream(picture)) {
                byte[] some = new byte[64 * 1024];
                for (int read = from.read(some); read >= 0; read = from.read(some)) {
                    to.write(some, 0, read);
                }
            }
            int end = new ProcessBuilder("opj_decompress", "-r", Integer.toString(halved), "-i", picture.toString(), "-o", made.toString())
                    .redirectErrorStream(true).redirectOutput(Redirect.DISCARD).start().waitFor();
            if (end != 0) {
                throw new IIOException("OpenJPEG ended with " + end);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IIOException("Nobody waits for the picture any more", e);
        } finally {
            Files.delete(picture);
        }
    }

    private static final class Provider extends ImageReaderSpi {

        Provider() {
            super("OpenJPEG", "2", new String[] {"JPEG2000", "jpeg2000"}, new String[] {"jp2"}, new String[] {"image/jp2"}, Jpeg2000.class.getName(),
                    new Class<?>[] {ImageInputStream.class}, null, false, null, null, null, null, false, null, null, null, null);
        }

        @Override
        public boolean canDecodeInput(Object source) {
            return false; // It is asked for by its name alone.
        }

        @Override
        public ImageReader createReaderInstance(Object extension) {
            return new Jpeg2000(this);
        }

        @Override
        public String getDescription(Locale locale) {
            return "JPEG 2000";
        }
    }
}
