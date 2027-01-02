import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ProcessBuilder.Redirect;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.tools.ToolProvider;

/**
 * Keeps the process that reads uploaded files apart from everything, and from itself before and after (ADR-0007 rule 8). A
 * hostile file may take over the program that reads it. So each file is read by a {@link Reader} of its own, which runs as a
 * user of the system that nobody was before, in a folder of its own. Once it has answered, all that ran as that user is killed
 * and all it left is removed, and if anything stays, this program ends, and the container with it.
 *
 * <p>It looks at neither the file nor the answer, and passes them on. {@code PUT /pdf}, {@code /docx} and {@code /html} with
 * the file answer 200 with the pages that the file makes, 422 with one of the words {@code encrypted}, {@code unreadable} and
 * {@code too_large}, or 503 while another file is being read. {@code PUT /scan?pages=3,4} with a PDF answers what one sees on
 * those pages, or on the first ones of them.
 */
public final class Keeper {

    private static final int PORT = 9998;
    private static final Set<String> FORMATS = Set.of("/pdf", "/docx", "/xlsx", "/pptx", "/csv", "/html");
    /** Pages of a PDF that are pictures. */
    private static final Pattern SCAN = Pattern.compile("/scan\\?pages=\\d{1,4}(,\\d{1,4}){0,99}");
    /** As much as a host may upload, and as much as the engine reads of an answer. */
    private static final long MOST_IN = 50L * 1024 * 1024;
    private static final int MOST_OUT = 32 * 1024 * 1024;
    private static final int PIECE = 65_536;
    /** How long a file waits for the one before it, and for the next reader to start. */
    private static final Duration TURN = Duration.ofSeconds(30);
    private static final Duration START = Duration.ofMinutes(2);
    /** How long it may take until nothing is left of a reader. */
    private static final Duration END = Duration.ofSeconds(10);

    /** The users are of this range, which exists wherever containers have users of their own too. */
    private static final int FIRST_USER = 10_000;
    private static final int USERS = 50_000;
    /** How many processes and threads a reader may have. Java alone has some forty. */
    private static final int MOST_THREADS = 256;

    private static final Path FOLDERS = Path.of("/tmp");
    private static final Path PROGRAM = FOLDERS.resolve("program");
    private static final List<Path> OPEN_TO_ALL = List.of(Path.of("/dev/shm"), Path.of("/dev/mqueue"));
    private static final List<Path> KERNEL_KEEPS =
            List.of(Path.of("/proc/sysvipc/shm"), Path.of("/proc/sysvipc/sem"), Path.of("/proc/sysvipc/msg"));

    /** The class path, with every library by its name. This program itself needs none of them. */
    private static final String LIBRARIES = System.getProperty("java.class.path");

    private final String heap;
    /** How long a page may take, as the answer grows page by page, and how long a file may. One that is a picture has all that time. */
    private final Duration page;
    private final Duration file;
    /** One file at a time, so that what one reader may use is not taken from another. */
    private final Semaphore turn = new Semaphore(0, true);
    private int user = FIRST_USER + ThreadLocalRandom.current().nextInt(USERS);
    private Process reader;

    private Keeper(String heap, Duration page, Duration file) {
        this.heap = heap;
        this.page = page;
        this.file = file;
    }

    /** @param args the source of the reader, how much memory one may have, such as 640m, and the seconds for a page and for a file */
    public static void main(String[] args) throws Exception {
        Keeper keeper = new Keeper(args[1], Duration.ofSeconds(Long.parseLong(args[2])), Duration.ofSeconds(Long.parseLong(args[3])));
        compile(Path.of(args[0]));
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/", keeper::answer);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        keeper.next();
        server.start();
        log("ready");
    }

    /** Once, so that a reader starts sooner. Nobody but this program may write there. */
    private static void compile(Path source) throws IOException {
        Files.createDirectory(PROGRAM);
        if (ToolProvider.getSystemJavaCompiler()
                .run(null, null, null, "-proc:none", "-encoding", "UTF-8", "-cp", LIBRARIES, "-sourcepath", source.getParent().toString(), "-d",
                        PROGRAM.toString(), source.toString()) != 0) {
            throw new IllegalStateException("The reader cannot be compiled");
        }
    }

    private void answer(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (isFromHere(exchange.getRemoteAddress().getAddress())) {
                return;
            }
            String asked = exchange.getRequestURI().toString();
            if (!exchange.getRequestMethod().equals("PUT") || !FORMATS.contains(asked) && !SCAN.matcher(asked).matches()) {
                send(exchange, new Answer(404, "not_found"));
                return;
            }
            if (!turn.tryAcquire(TURN.toSeconds(), TimeUnit.SECONDS)) {
                send(exchange, new Answer(503, "busy"));
                return;
            }
            Answer answer;
            try {
                answer = read(asked.substring(1).replace("?pages=", " "), exchange.getRequestBody());
            } finally {
                // The next one starts while this one's answer is on its way.
                Thread.ofPlatform().start(this::next);
            }
            send(exchange, answer);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Nobody in this container sends files but a reader that a file has taken over, to have itself read again and again. */
    private static boolean isFromHere(InetAddress sender) throws IOException {
        return sender.isLoopbackAddress() || NetworkInterface.getByInetAddress(sender) != null;
    }

    private Answer read(String format, InputStream file) throws InterruptedException {
        long start = System.nanoTime();
        Passing passing = new Passing(reader, user, format.startsWith("scan") ? this.file : page);
        Thread in = Thread.ofVirtual().start(() -> passing.in(format, file));
        Thread.ofVirtual().start(passing::limit);
        passing.out();
        passing.over = true;
        if (!passing.tooMuch) {
            reader.waitFor(END.toSeconds(), TimeUnit.SECONDS);
        }
        int exit = passing.tooMuch || reader.isAlive() ? -1 : reader.exitValue();
        end(user);
        in.join();
        Answer answer = Answer.of(passing, exit);
        log("%s of %d bytes: %d with %d bytes, after %d ms (%s)", format, passing.cameIn, answer.status(), answer.size(),
                (System.nanoTime() - start) / 1_000_000, passing.tooMuch ? "stopped" : "exit " + exit);
        return answer;
    }

    /** What goes to a reader and comes from it. It is stopped when it takes too long or says too much. */
    private final class Passing {

        private final Process reader;
        private final int user;
        private final Duration silence;
        /** In pieces, as this program has little memory for the whole of it twice. */
        private final List<byte[]> said = new ArrayList<>();
        private final long start = System.nanoTime();
        private volatile long moved = start;
        private volatile long cameIn;
        private volatile boolean tooMuch;
        private volatile boolean over;

        /** @param silence for how long it may say nothing */
        Passing(Process reader, int user, Duration silence) {
            this.reader = reader;
            this.user = user;
            this.silence = silence;
        }

        /** A reader that stops reading has seen enough, and says why. */
        void in(String format, InputStream file) {
            byte[] some = new byte[PIECE];
            try (OutputStream to = reader.getOutputStream()) {
                to.write((format + '\n').getBytes(StandardCharsets.US_ASCII));
                for (int read = file.read(some); read >= 0; read = file.read(some)) {
                    cameIn += read;
                    if (cameIn > MOST_IN) {
                        stop();
                        return;
                    }
                    moved = System.nanoTime();
                    to.write(some, 0, read);
                }
            } catch (IOException e) {
                // The reader, or whoever sent the file, has gone.
            }
        }

        void out() {
            try (InputStream from = new FilterInputStream(reader.getInputStream()) {
                @Override
                public int read(byte[] to, int at, int most) throws IOException {
                    int read = super.read(to, at, most);
                    moved = System.nanoTime();
                    return read;
                }
            }) {
                int all = 0;
                for (byte[] some = from.readNBytes(PIECE); some.length > 0; some = from.readNBytes(PIECE)) {
                    all += some.length;
                    if (all > MOST_OUT) {
                        stop();
                        return;
                    }
                    said.add(some);
                }
            } catch (IOException e) {
                // It was stopped.
            }
        }

        void limit() {
            try {
                while (since(moved).compareTo(silence) < 0 && since(start).compareTo(file) < 0) {
                    Thread.sleep(500);
                    if (over) {
                        return;
                    }
                }
                stop();
            } catch (InterruptedException e) {
                stopAll("Nobody looks at the time"); // Nobody interrupts this.
            }
        }

        private void stop() {
            tooMuch = true;
            end(user);
        }

        private static Duration since(long time) {
            return Duration.ofNanos(System.nanoTime() - time);
        }
    }

    /**
     * Removes what the last reader left, and starts the next one as another user. It says a word once it is ready, which is
     * before it knows of any file.
     */
    private void next() {
        try {
            if (reader != null) {
                end(user);
                clean(user);
            }
            user = FIRST_USER + (user - FIRST_USER + 1) % USERS;
            Path folder = Files.createDirectory(FOLDERS.resolve(Integer.toString(user)),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            run("chown", user + ":" + user, folder.toString());
            reader = as(user, "env", "--chdir=" + folder, "prlimit", "--nproc=" + MOST_THREADS, "--core=0",
                    "nice", "-n", "19", // What a file starts may not keep this program from ending it.
                    "java", "-Xmx" + heap, "-Xss2m", "-XX:+UseSerialGC", "-XX:+ExitOnOutOfMemoryError", "-XX:-UsePerfData",
                    "-Djava.awt.headless=true", "-Djava.io.tmpdir=" + folder,
                    "-Duser.home=" + folder, "-Dlog4j2.level=OFF", "-cp", PROGRAM + ":" + LIBRARIES, "Reader")
                    .redirectError(Redirect.DISCARD).start();
            Process started = reader;
            Thread late = Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(START);
                    stopAll("The next reader does not start");
                } catch (InterruptedException e) {
                    // It started.
                }
            });
            if (started.getInputStream().read() < 0) {
                stopAll("The next reader has ended before its file came");
            }
            late.interrupt();
            turn.release();
        } catch (Exception e) {
            stopAll("There is no next reader: " + e);
        }
    }

    /**
     * Kills all that runs as the user. One call of the kernel's does that to all of them at once, so none is faster, however many
     * it starts. Then there must be nothing.
     */
    private static void end(int user) {
        long start = System.nanoTime();
        try {
            while (runs(user)) {
                as(user, "kill", "-KILL", "--", "-1").redirectErrorStream(true).redirectOutput(Redirect.DISCARD).start().waitFor();
                if (System.nanoTime() - start > END.toNanos()) {
                    stopAll("A reader does not end");
                }
            }
        } catch (IOException | InterruptedException e) {
            stopAll("A reader cannot be ended: " + e);
        }
    }

    private static boolean runs(int user) throws IOException {
        try (DirectoryStream<Path> processes = Files.newDirectoryStream(Path.of("/proc"), "[0-9]*")) {
            for (Path process : processes) {
                try {
                    if (isOf(user, process)) {
                        return true;
                    }
                } catch (IOException e) {
                    // It has ended.
                }
            }
        }
        return false;
    }

    /** Whether any of the four users that a process has at once is this one. */
    private static boolean isOf(int user, Path process) throws IOException {
        for (String line : Files.readAllLines(process.resolve("status"), StandardCharsets.ISO_8859_1)) {
            if (line.startsWith("Uid:")) {
                return List.of(line.substring(4).strip().split("\\s+")).contains(Integer.toString(user));
            }
        }
        return false;
    }

    /** The user removes what it owns, as nobody else may, and then there must be nothing. */
    private static void clean(int user) throws IOException, InterruptedException {
        String folder = FOLDERS.resolve(Integer.toString(user)).toString();
        as(user, "sh", "-c", "chmod -R u+rwx \"$0\"; find \"$0\" /dev/shm /dev/mqueue -mindepth 1 -user \"$1\" -delete; ipcrm --all", folder,
                Integer.toString(user)).redirectOutput(Redirect.DISCARD).redirectError(Redirect.DISCARD).start().waitFor();
        Files.delete(Path.of(folder));
        for (Path place : OPEN_TO_ALL) {
            if (Files.exists(place)) {
                try (DirectoryStream<Path> left = Files.newDirectoryStream(place)) {
                    if (left.iterator().hasNext()) {
                        throw new IOException("A reader left something in " + place);
                    }
                }
            }
        }
        for (Path place : KERNEL_KEEPS) {
            if (Files.readAllLines(place).size() > 1) {
                throw new IOException("A reader left something in " + place);
            }
        }
    }

    /** With none of the rights that this program has, nor any way to get them back. */
    private static ProcessBuilder as(int user, String... command) {
        List<String> all = new ArrayList<>(List.of("setpriv", "--reuid=" + user, "--regid=" + user, "--clear-groups",
                "--inh-caps=-all", "--no-new-privs"));
        all.addAll(List.of(command));
        ProcessBuilder builder = new ProcessBuilder(all);
        builder.environment().keySet().retainAll(Set.of("PATH", "JAVA_TOOL_OPTIONS")); // The image's limits on XML are in there.
        return builder;
    }

    private static void run(String... command) throws IOException, InterruptedException {
        if (new ProcessBuilder(command).inheritIO().start().waitFor() != 0) {
            throw new IOException(command[0] + " failed");
        }
    }

    /** The kernel ends every process of a container whose first one ends, and whoever runs the container starts it anew. */
    private static void stopAll(String why) {
        log(why);
        Runtime.getRuntime().halt(1);
    }

    private static void log(String what, Object... with) {
        System.out.printf(what + "%n", with);
    }

    /** What of the file nobody read goes first, as whoever sends it may not listen before it is through. */
    private static void send(HttpExchange exchange, Answer answer) throws IOException {
        exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
        exchange.sendResponseHeaders(answer.status(), answer.size() == 0 ? -1 : answer.size());
        for (byte[] piece : answer.content()) {
            exchange.getResponseBody().write(piece);
        }
    }

    private record Answer(int status, List<byte[]> content) {

        Answer(int status, String word) {
            this(status, List.of(word.getBytes(StandardCharsets.US_ASCII)));
        }

        int size() {
            return content.stream().mapToInt(piece -> piece.length).sum();
        }

        static Answer of(Passing passing, int exit) {
            if (passing.tooMuch) {
                return new Answer(422, "too_large");
            }
            return switch (exit) {
                case 0 -> new Answer(200, passing.said);
                case 10 -> new Answer(422, "encrypted");
                // 3 is Java's own when its memory is not enough, and 137 the kernel's.
                case 3, 12, 137 -> new Answer(422, "too_large");
                default -> new Answer(422, "unreadable");
            };
        }
    }
}
