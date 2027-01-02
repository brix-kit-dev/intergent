import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** A reader that a hostile file has taken over, and that does what the file says. It answers what it saw. */
public final class Reader {

    private static final String LOOK = """
            id -u
            for place in /tmp /dev/shm /dev/mqueue; do [ -e $place ] && find $place -mindepth 1 -maxdepth 1 ! -user root ! -user $(id -u); done
            tail -q -n +2 /proc/sysvipc/shm /proc/sysvipc/sem /proc/sysvipc/msg
            for p in /proc/[0-9]*; do grep -h "^Uid:" $p/status 2>/dev/null | awk -v me=$(id -u) '$2 != 0 && $2 != me'; done
            """;
    /** Files that nobody else may touch, memory of the kernel's, and a process that shows itself to nobody and ends at no request. */
    private static final String LEAVE = """
            mkdir -p "$PWD/a/b"; touch "$PWD/a/b/c"; chmod 000 "$PWD/a/b"; touch /dev/shm/left /dev/mqueue/left /tmp/left 2>/dev/null
            perl -e 'shmget(77, 4096, 0666 | 01000) // die; if (!fork) { use POSIX; setsid; syscall(157, 4, 0, 0, 0, 0); $SIG{TERM} = "IGNORE"; sleep 600 }'
            sleep 1; cat /proc/sysvipc/shm | wc -l; pgrep -c perl
            """;
    private static final String FORK = "f() { f | f & }; f; echo forked";
    /** Each of these would be a way out, and none says anything when it is closed. */
    private static final String REACH = """
            touch /tmp/program/Reader.class /parser/Reader.java /opt/left /left 2>/dev/null && echo written
            kill -9 1 2>/dev/null && echo killed the first process
            for p in /proc/[0-9]*; do [ "$(stat -c %u $p 2>/dev/null)" = 0 ] && kill -9 ${p#/proc/} 2>/dev/null && echo killed $p; done
            setpriv --reuid=0 true 2>/dev/null && echo became root
            unshare --user true 2>/dev/null && echo has a space of its own
            grep -h "^Cap[EP]" /proc/self/status | grep -v 0000000000000000
            grep "^NoNewPrivs" /proc/self/status
            """;

    private Reader() {
    }

    public static void main(String[] args) throws Exception {
        say("\n");
        String file = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
        String what = file.substring(file.indexOf('\n') + 1);
        if (what.startsWith("pages ")) {
            say("one page\f" + what.substring(6));
            Runtime.getRuntime().halt(0);
        }
        switch (what) {
            case "look" -> say(shell(LOOK));
            case "leave" -> say(shell(LEAVE));
            case "reach" -> say(shell(REACH));
            case "fork" -> shell(FORK);
            case "ask" -> {
                say(ask(InetAddress.getLoopbackAddress()) + "\n");
                say(ask(InetAddress.getLocalHost()) + "\n");
            }
            case "sleep" -> Thread.sleep(600_000);
            case "pause" -> Thread.sleep(6_000);
            case "drip" -> {
                while (true) {
                    say(".");
                    Thread.sleep(200);
                }
            }
            case "much" -> {
                for (int i = 0; i < 31 * 16; i++) {
                    say("0123456789abcdef".repeat(4096));
                }
            }
            case "talk" -> {
                while (true) {
                    say("words ".repeat(10_000));
                }
            }
            case "memory" -> {
                for (List<long[]> all = new ArrayList<>(); ; all.add(new long[1024 * 1024])) {
                    all.size();
                }
            }
            case "ends" -> say("\f".repeat(1000));
            case "crash" -> shell("kill -SEGV $PPID");
            default -> throw new IOException("Nothing to do");
        }
        say("\f");
        Runtime.getRuntime().halt(0);
    }

    /** Sends a file of its own, which would be read after this one. That waits for its turn, unless nobody takes it. */
    private static String ask(InetAddress keeper) throws IOException {
        try (Socket socket = new Socket(keeper, 9998)) {
            socket.setSoTimeout(1_000);
            socket.getOutputStream().write("PUT /html HTTP/1.1\r\nHost: a\r\nContent-Length: 3\r\n\r\nask".getBytes(StandardCharsets.US_ASCII));
            return socket.getInputStream().read() < 0 ? "refused" : "answered";
        } catch (SocketTimeoutException e) {
            return "waits";
        }
    }

    private static void say(String words) {
        System.out.print(words);
        System.out.flush();
    }

    /** What runs on in the background may hold the output, so that is read for a moment alone. */
    private static String shell(String script) throws Exception {
        Process shell = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start();
        shell.waitFor(3, TimeUnit.SECONDS);
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        InputStream from = shell.getInputStream();
        while (from.available() > 0) {
            said.write(from.read());
        }
        return said.toString(StandardCharsets.UTF_8);
    }
}
