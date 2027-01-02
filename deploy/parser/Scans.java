import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.ProcessBuilder.Redirect;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.PDFStreamEngine;
import org.apache.pdfbox.contentstream.operator.DrawObject;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.OperatorName;
import org.apache.pdfbox.contentstream.operator.state.Concatenate;
import org.apache.pdfbox.contentstream.operator.state.Restore;
import org.apache.pdfbox.contentstream.operator.state.Save;
import org.apache.pdfbox.contentstream.operator.state.SetGraphicsStateParameters;
import org.apache.pdfbox.contentstream.operator.state.SetMatrix;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.MissingResourceException;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.rendering.PageDrawer;
import org.apache.pdfbox.rendering.PageDrawerParameters;
import org.apache.pdfbox.util.Matrix;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.AttributesImpl;

/** Reads the letters in the pictures of a PDF's pages, as Tesseract sees them. */
final class Scans {

    /** A trace less than 300, so that a picture of 600 is twice as fine for sure, and is opened at half its size. */
    private static final float DOTS_PER_INCH = 299.9f;
    private static final float POINTS_PER_INCH = 72;
    /** What a page may have in dots, which A3 has. A larger one is drawn smaller. */
    private static final float MOST_DOTS = 18_000_000;
    /** As many as the container has processors. */
    private static final int AT_ONCE = 2;

    /** After this, no other page is begun, so that the two under way are done within the five minutes that a file has. */
    private static final Duration ENOUGH = Duration.ofMinutes(2);

    /** A line of a table or a frame is at least this long and at most this thick, in dots. No stroke of a letter is both. */
    private static final int LONG = 110;
    private static final int THIN = 9;
    private static final int GAP = 2;

    /** How sure Tesseract must be of a line, out of 100. Below this, it is a pattern or a part of a picture more often than words. */
    private static final double SURE = 50;
    /** Below this, a whole page is written from top to bottom, for which there is a model of its own. Across, it is some 70 at the least. */
    private static final double SURE_OF_PAGE = 50;
    private static final int LINE = 4;
    private static final int WORD = 5;

    private Scans() {
    }

    /** Whether pictures cover at least half of the page. Some scanners make many strips of one. */
    static boolean isPicture(PDPage page) throws IOException {
        PDRectangle size = page.getCropBox();
        float[] covered = new float[1];
        PDFStreamEngine drawn = new PDFStreamEngine() {
            @Override
            protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
                if (operator.getName().equals(OperatorName.DRAW_OBJECT) && operands.getFirst() instanceof COSName name
                        && getResources().isImageXObject(name)) {
                    Matrix place = getGraphicsState().getCurrentTransformationMatrix();
                    covered[0] += place.getScalingFactorX() * place.getScalingFactorY();
                } else {
                    super.processOperator(operator, operands);
                }
            }
        };
        drawn.addOperator(new Concatenate(drawn));
        drawn.addOperator(new DrawObject(drawn));
        drawn.addOperator(new SetGraphicsStateParameters(drawn));
        drawn.addOperator(new Save(drawn));
        drawn.addOperator(new Restore(drawn));
        drawn.addOperator(new SetMatrix(drawn));
        drawn.processPage(page);
        return covered[0] > size.getWidth() * size.getHeight() / 2;
    }

    /** Writes each of these pages by itself, whatever is on it, or only the first ones when they take long. Pages count from 1. */
    static void read(Path file, List<Integer> numbers, OutputStream out) throws Exception {
        Jpeg2000.register();
        ExecutorService readers = Executors.newFixedThreadPool(AT_ONCE);
        try (PDDocument pdf = Loader.loadPDF(file.toFile())) {
            PDFRenderer pictures = new Pictures(pdf);
            pictures.setSubsamplingAllowed(true);
            Deque<Future<Optional<List<String>>>> read = new ArrayDeque<>();
            long start = System.nanoTime();
            for (int number : numbers) {
                if (read.size() > AT_ONCE && !write(read.remove().get(), out)) { // Few pictures at a time, for the memory that each takes.
                    return;
                }
                BufferedImage picture = picture(pdf, pictures, number - 1);
                boolean first = number == numbers.getFirst();
                read.add(readers.submit(() -> first || System.nanoTime() - start < ENOUGH.toNanos() ? Optional.of(paragraphs(picture)) : Optional.empty()));
            }
            while (!read.isEmpty() && write(read.remove().get(), out)) {
                // The next one.
            }
        } finally {
            readers.shutdownNow();
        }
    }

    /** The library leaves out a picture that it cannot open, and says nothing. Then nobody would know that the page is missing. */
    private static final class Pictures extends PDFRenderer {

        Pictures(PDDocument pdf) {
            super(pdf);
        }

        @Override
        protected PageDrawer createPageDrawer(PageDrawerParameters parameters) throws IOException {
            return new PageDrawer(parameters) {
                @Override
                protected void operatorException(Operator operator, List<COSBase> operands, IOException e) throws IOException {
                    if (operator.getName().equals(OperatorName.DRAW_OBJECT) && !(e instanceof MissingResourceException)) {
                        throw e;
                    }
                    super.operatorException(operator, operands, e);
                }
            };
        }
    }

    private static BufferedImage picture(PDDocument pdf, PDFRenderer pictures, int page) throws IOException {
        PDRectangle size = pdf.getPage(page).getCropBox();
        double inches = size.getWidth() / POINTS_PER_INCH * size.getHeight() / POINTS_PER_INCH;
        float dots = (float) Math.min(DOTS_PER_INCH, Math.sqrt(MOST_DOTS / inches));
        return pictures.renderImageWithDPI(page, dots, ImageType.GRAY);
    }

    private static List<String> paragraphs(BufferedImage picture) throws Exception {
        withoutLines(picture);
        Words across = words(picture, "jpn");
        if (across.sure() >= SURE_OF_PAGE) {
            return across.paragraphs();
        }
        Words down = words(picture, "jpn_vert");
        return (down.sure() > across.sure() ? down : across).paragraphs();
    }

    /** Whether there was a page to write, as none is read once it took long enough. */
    private static boolean write(Optional<List<String>> read, OutputStream out) throws IOException, SAXException {
        if (read.isEmpty()) {
            return false;
        }
        ContentHandler page = new Reader.Html(out);
        for (String paragraph : read.get()) {
            page.startElement("", "p", "p", new AttributesImpl());
            page.characters(paragraph.toCharArray(), 0, paragraph.length());
            page.endElement("", "p", "p");
        }
        page.endDocument();
        out.write(Reader.END_OF_PAGE);
        return true;
    }

    /**
     * With {@code --psm 1}, it sees for itself whether the page lies on its side, and where its columns and blocks are. It tells
     * of each word in a row: the kind of row, the page, the block, the paragraph, the line, the word, its place in four numbers,
     * how sure it is, and the word.
     */
    private static Words words(BufferedImage picture, String model) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("tesseract", "-", "-", "-l", model, "--psm", "1", "--dpi", "300", "tsv").redirectError(Redirect.DISCARD);
        builder.environment().put("OMP_THREAD_LIMIT", "1"); // Two pages at once are faster than one with two threads.
        Process reader = builder.start();
        Thread in = Thread.ofVirtual().start(() -> send(picture, reader));
        List<String> paragraphs = new ArrayList<>();
        try (BufferedReader rows = new BufferedReader(new InputStreamReader(reader.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder paragraph = new StringBuilder();
            StringBuilder line = new StringBuilder();
            int height = 0;
            Rectangle before = null;
            boolean columns = false;
            double sure = 0;
            double sureOfAll = 0;
            int letters = 0;
            String paragraphNow = "";
            String lineNow = "";
            for (String row = rows.readLine(); row != null; row = rows.readLine()) {
                String[] cells = row.split("\t", 12);
                if (cells.length == 12 && cells[0].equals(Integer.toString(LINE))) {
                    height = Math.min(Integer.parseInt(cells[8]), Integer.parseInt(cells[9]));
                }
                if (cells.length < 12 || !cells[0].equals(Integer.toString(WORD)) || cells[11].isBlank()) {
                    continue;
                }
                String ofParagraph = cells[2] + " " + cells[3];
                String ofLine = ofParagraph + " " + cells[4];
                if (!ofLine.equals(lineNow)) {
                    end(line, sure, columns, paragraph, paragraphs);
                    columns = false;
                    sure = 0;
                    lineNow = ofLine;
                }
                if (!ofParagraph.equals(paragraphNow)) {
                    end(paragraph, paragraphs);
                    paragraphNow = ofParagraph;
                }
                Rectangle place = new Rectangle(Integer.parseInt(cells[6]), Integer.parseInt(cells[7]), Integer.parseInt(cells[8]), Integer.parseInt(cells[9]));
                if (!line.isEmpty() && gap(before, place) > 2 * height) {
                    columns = true;
                    line.append(' ');
                    line.append(cells[11].strip());
                } else {
                    Letters.add(line, cells[11].strip());
                }
                before = place;
                int length = cells[11].strip().length();
                sure += Double.parseDouble(cells[10]) * length;
                sureOfAll += Double.parseDouble(cells[10]) * length;
                letters += length;
            }
            end(line, sure, columns, paragraph, paragraphs);
            end(paragraph, paragraphs);
            in.join();
            if (reader.waitFor() != 0) {
                throw new IOException("Tesseract ended with " + reader.exitValue());
            }
            return new Words(paragraphs, letters == 0 ? 0 : sureOfAll / letters);
        }
    }

    /** @param sure how sure Tesseract is of them, out of 100 */
    private record Words(List<String> paragraphs, double sure) {
    }

    /** How far two words are apart, in whichever way the line runs on the picture. */
    private static int gap(Rectangle word, Rectangle next) {
        return Math.max(Math.max(next.x - word.x - word.width, word.x - next.x - next.width),
                Math.max(next.y - word.y - word.height, word.y - next.y - next.height));
    }

    /** @param columns whether there are wide gaps in the line. Then it is a row of a table, and none goes on in the next */
    private static void end(StringBuilder line, double sure, boolean columns, StringBuilder paragraph, List<String> paragraphs) {
        if (!line.isEmpty() && sure / line.toString().replace(" ", "").length() >= SURE) {
            if (columns) {
                end(paragraph, paragraphs);
            }
            Letters.add(paragraph, line.toString());
            if (columns) {
                end(paragraph, paragraphs);
            }
        }
        line.setLength(0);
    }

    private static void end(StringBuilder paragraph, List<String> paragraphs) {
        if (!paragraph.isEmpty()) {
            paragraphs.add(paragraph.toString());
            paragraph.setLength(0);
        }
    }

    /** As a file of the simplest kind there is: a few words, and a byte for each dot. */
    private static void send(BufferedImage picture, Process reader) {
        try (OutputStream to = reader.getOutputStream()) {
            to.write(("P5 " + picture.getWidth() + " " + picture.getHeight() + " 255\n").getBytes(StandardCharsets.US_ASCII));
            to.write(dots(picture));
        } catch (IOException e) {
            // It has ended, and says so.
        }
    }

    private static byte[] dots(BufferedImage picture) {
        return ((DataBufferByte) picture.getRaster().getDataBuffer()).getData();
    }

    /** Rubs out the lines of tables, frames and underlines, next to which Tesseract misses half of the words. */
    static void withoutLines(BufferedImage picture) {
        byte[] dots = dots(picture);
        int width = picture.getWidth();
        int height = picture.getHeight();
        int[] counts = new int[256];
        for (byte dot : dots) {
            counts[dot & 255]++;
        }
        int ink = ink(counts, dots.length);
        int paper = 255;
        for (int shade = 255; shade > ink; shade--) {
            paper = counts[shade] > counts[paper] ? shade : paper;
        }
        boolean[] dark = new boolean[dots.length];
        for (int i = 0; i < dots.length; i++) {
            dark[i] = (dots[i] & 255) <= ink;
        }
        BitSet lines = new BitSet(dots.length);
        lines(dark, width, height, 1, width, lines);
        lines(dark, height, width, width, 1, lines);
        for (int i = lines.nextSetBit(0); i >= 0; i = lines.nextSetBit(i + 1)) {
            dots[i] = (byte) paper;
        }
    }

    /**
     * Finds the lines in one direction.
     *
     * @param along how many dots there are in this direction, and {@code across} in the other one
     * @param next how far it is to the next dot in this direction, and {@code beside} in the other one
     */
    private static void lines(boolean[] dark, int along, int across, int next, int beside, BitSet lines) {
        for (int y = 0; y < across; y++) {
            int start = -1;
            int gap = 0;
            for (int x = 0; x <= along; x++) {
                if (x < along && dark[y * beside + x * next]) {
                    start = start < 0 ? x : start;
                    gap = 0;
                } else if (start >= 0 && (++gap > GAP || x == along)) {
                    int end = x - gap + 1;
                    if (end - start >= LONG) {
                        mark(dark, y, across, start, end, next, beside, lines);
                    }
                    start = -1;
                    gap = 0;
                }
            }
        }
    }

    /**
     * Marks a line, and one more dot on either side of it. Where it is too thick, a letter stands on it, and that stays, unless it is
     * no wider than another line, which goes in its turn.
     *
     * @param y which one it is of those beside each other, and {@code start} and {@code end} where it is along
     */
    private static void mark(boolean[] dark, int y, int across, int start, int end, int next, int beside, BitSet lines) {
        int top = y;
        int bottom = y;
        int unmarked = start;
        for (int x = start; x <= end; x++) {
            if (x < end) {
                int from = y;
                while (from > 0 && y - from <= THIN && dark[(from - 1) * beside + x * next]) {
                    from--;
                }
                int to = y;
                while (to < across - 1 && to - y <= THIN && dark[(to + 1) * beside + x * next]) {
                    to++;
                }
                if (to - from >= THIN) {
                    continue;
                }
                top = Math.max(0, from - 1);
                bottom = Math.min(across - 1, to + 1);
            }
            for (int i = x - unmarked <= THIN + 2 ? unmarked : x; i < Math.min(x + 1, end); i++) {
                for (int line = top; line <= bottom; line++) {
                    lines.set(line * beside + i * next);
                }
            }
            unmarked = x + 1;
        }
    }

    /** The lightest shade that is ink and not paper: the one that parts them best, by Otsu's method. */
    private static int ink(int[] counts, int all) {
        double sum = 0;
        for (int shade = 0; shade < counts.length; shade++) {
            sum += (double) shade * counts[shade];
        }
        double best = -1;
        int ink = 0;
        double darkSum = 0;
        long dark = 0;
        for (int shade = 0; shade < counts.length; shade++) {
            dark += counts[shade];
            darkSum += (double) shade * counts[shade];
            if (dark == 0 || dark == all) {
                continue;
            }
            double apart = darkSum / dark - (sum - darkSum) / (all - dark);
            double parted = (double) dark * (all - dark) * apart * apart;
            if (parted > best) {
                best = parted;
                ink = shade;
            }
        }
        return ink;
    }
}
