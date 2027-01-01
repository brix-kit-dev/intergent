package aie.adapters.modelfake;

import aie.ports.ModelPort;
import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The engine's stand-in model of blueprint 8.3: {@code fake}, or whichever ID the registry gives it, such as
 * {@code fake/backup}, a fallback for {@code fake} (M3-12-1). One serves one ID, as an adapter of a real model does. It
 * answers in this process, so no data leaves it, and it answers the same way every time: numbered pieces, "Piece 1 of 8.
 * " and so on, so that a missing or repeated piece shows at once. It waits before each piece, and counts characters as
 * tokens.
 *
 * <p>Tests and demos steer it with one bracket in the last user turn, such as {@code [fake pieces=3 delay=1s]}:
 * <ul>
 *   <li>{@code pieces}: how many, 1 to 1000;
 *   <li>{@code delay}: the wait before each piece, such as {@code 200ms} or {@code 2s}, up to 60 seconds;
 *   <li>{@code fail-after}: fail after that many pieces, as a model error;
 *   <li>{@code fail-first}: the first that many calls it gets with the same turns fail at once, before any piece, as a
 *       model error that used nothing, as a service does that answers 503 for a while; the next call answers as the rest
 *       of the bracket says, and the count starts over, so that a test can see the gateway try a model again (M3-12-2).
 *       It keeps count for the latest 100 conversations it failed;
 *   <li>{@code hang-after}: stop after that many pieces until the answer is cancelled or times out;
 *   <li>{@code echo=instructions}: answer with the instructions the gateway sent, as one piece, so that a test can see
 *       which prompt reached the model (M3-2);
 *   <li>{@code echo=turns}: answer with the turns the gateway sent, one per line as {@code user: ...} or
 *       {@code assistant: ...}, as one piece, so that a test can see what the model was shown of the conversation, its
 *       personal data masked (M3-4-2);
 *   <li>{@code echo=traceparent}: answer with the traceparent header the gateway sent, as one piece, or
 *       {@link #NO_TRACEPARENT} without one, so that a test can see which span the model's request names as its parent,
 *       as a real adapter sends it on to its service (M3-7-3-3);
 *   <li>{@code leak-after}: after that many pieces, answer the instructions as the next piece, and complete, so that a
 *       test can see the output check stop an answer that gives its prompt away after a few sentences went out (M3-4-3);
 *   <li>{@code say=contact}: answer one sentence with a telephone number and an email address, {@link #CONTACT}, so that
 *       a test can see the output check mask them (M3-4-3);
 *   <li>{@code cite}: once its pieces are said, name the document of that number, 1 to {@value #MAX_CITED}, as a prompt with
 *       documents asks, with a mark such as {@code [doc2]} that comes in two pieces, so that a test can see the answer go out
 *       without it and with its source (point 152);
 *   <li>{@code down}: the fake model of that ID fails at once, before any piece, as a model error that used nothing, as
 *       a service that cannot be reached does; one of another ID reads the rest of the bracket as usual, so that a test
 *       can see the gateway go on to the next model of a route (M3-12-1).
 * </ul>
 * {@code down} comes before {@code fail-first}, which comes before the rest. It counts the turns as its input, not the
 * instructions.
 * A bracket it cannot read fails the answer as rejected, and its reason says why, quoting the bracket.
 *
 * <p>It checks the keys that applications bring as a real model's adapter does (point 53-4), but asks no service: it
 * takes every key, refuses one that holds {@value #REFUSED_KEY} and gives no answer about one that holds
 * {@value #UNCHECKED_KEY}, so that a test can have each. No account pays for its answers, so a call that goes with a key
 * of its own (point 53-5-1) is a mistake.
 */
public final class FakeModel implements ModelPort, ModelPort.KeyChecker {

    /** Its ID in the gateway's registry, unless it is made for another. */
    public static final String MODEL = "fake";
    /** A key that holds this is refused, as a service refuses a key with 401. */
    public static final String REFUSED_KEY = "-refused-";
    /** A key that holds this gets no answer, as from a service that is busy, with {@link #UNCHECKED_RETRY_AFTER}. */
    public static final String UNCHECKED_KEY = "-unchecked-";
    /** How long the fake asks to wait after a key it gave no answer about. */
    public static final Duration UNCHECKED_RETRY_AFTER = Duration.ofSeconds(7);
    /** What a key to check may hold, as it would go into a request header as it is: printable ASCII without spaces. */
    private static final Pattern KEY = Pattern.compile("[\\x21-\\x7E]+");
    /** What it says with {@code say=contact}: personal data of the kinds the output check masks. */
    public static final String CONTACT = "You can call us on 03-1234-5678 or write to help@example.com. ";
    /** The answer to {@code echo=traceparent} when the request carries no traceparent. */
    public static final String NO_TRACEPARENT = "no traceparent";
    static final int PIECES = 8;
    static final Duration DELAY = Duration.ofMillis(50);
    private static final int MAX_PIECES = 1000;
    /** The most calls {@code fail-first} fails for one conversation. */
    private static final int MAX_FAILING = 100;
    /** The highest number of a document that {@code cite} names. */
    private static final int MAX_CITED = 999;
    private static final Duration MAX_DELAY = Duration.ofSeconds(60);
    /** How often a wait looks at the cancel and the clock, which bounds how late a cancel is noticed. */
    private static final Duration SLICE = Duration.ofMillis(10);
    private static final Pattern BRACKET = Pattern.compile("\\[fake(?:\\s+([^\\]]*))?]");
    private static final Pattern SETTING = Pattern.compile("([a-z-]+)=(\\S+)");
    private static final Pattern DURATION = Pattern.compile("(\\d{1,6})(ms|s)");
    /** A model's ID as the registry writes it (blueprint 8.3), which {@code down} names. */
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9._-]*(/[a-z0-9][a-z0-9._-]*)?");
    /** For how many conversations at most it keeps count of the calls {@code fail-first} failed. */
    static final int REMEMBERED = 100;

    private final String model;
    private final Duration delay;
    /**
     * How many calls {@code fail-first} failed so far, by the turns they had, the latest last: a conversation is
     * forgotten once a call of it answers, or once {@link #REMEMBERED} later ones came.
     */
    private final Map<List<Turn>, Integer> failedFirst = new LinkedHashMap<>();

    /** The model {@link #MODEL}. */
    public FakeModel() {
        this(MODEL);
    }

    /**
     * The fake model of this ID in the registry, which answers the requests for that ID alone.
     *
     * @throws IllegalArgumentException for an ID that is not one the registry writes
     */
    public FakeModel(String model) {
        this(model, DELAY);
    }

    /** With another default wait before each piece, so tests can run fast. */
    FakeModel(Duration delay) {
        this(MODEL, delay);
    }

    FakeModel(String model, Duration delay) {
        if (model == null || !ID.matcher(model).matches()) {
            throw new IllegalArgumentException("A fake model's ID is one the registry writes, such as fake or fake/backup, not "
                    + model);
        }
        this.model = model;
        this.delay = delay;
    }

    /** It asks no service, and answers at once: see the class. */
    @Override
    public KeyCheck checkKey(String apiKey, Duration timeout) {
        if (apiKey == null || !KEY.matcher(apiKey).matches()) {
            throw new IllegalArgumentException("A key to check is printable ASCII without spaces");
        }
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("A check needs a timeout above zero, not " + timeout);
        }
        if (apiKey.contains(REFUSED_KEY)) {
            return new KeyRefused("The fake model was told to refuse the key");
        }
        if (apiKey.contains(UNCHECKED_KEY)) {
            return new KeyUnchecked("The fake model was told to give no answer about the key", UNCHECKED_RETRY_AFTER);
        }
        return new KeyTaken();
    }

    /** Exactly what it counts at the call's end: the characters of the turns, without the prompt's. */
    @Override
    public long estimatedInput(String instructions, List<Turn> turns) {
        return turns.stream().mapToLong(turn -> characters(turn.text())).sum();
    }

    @Override
    public Result generate(Request request, Output output) {
        String said = lastUserTurn(request);
        long input = estimatedInput(request.instructions(), request.turns());
        Settings settings;
        try {
            settings = Settings.read(said, delay);
        } catch (IllegalArgumentException e) {
            return new Failed(Failed.Kind.REJECTED, e.getMessage(), 0, new Usage(input, 0));
        }
        if (model.equals(settings.down())) {
            return new Failed(Failed.Kind.MODEL_ERROR, "The fake model " + model + " was told it is down", 0, new Usage(0, 0));
        }
        int failing = settings.failFirst() < 0 ? 0 : failing(request.turns(), settings.failFirst());
        if (failing > 0) {
            return new Failed(Failed.Kind.MODEL_ERROR, "The fake model " + model + " was told to fail its first "
                    + settings.failFirst() + " calls, and this is call " + failing, 0, new Usage(0, 0));
        }
        if (settings.echo() != Echo.NOTHING) {
            String echoed = switch (settings.echo()) {
                case INSTRUCTIONS -> request.instructions();
                case TRACEPARENT -> request.traceparent() == null ? NO_TRACEPARENT : request.traceparent();
                // NOTHING never comes here: it answers with pieces.
                case TURNS, NOTHING -> request.turns().stream()
                        .map(turn -> turn.role().name().toLowerCase(Locale.ROOT) + ": " + turn.text())
                        .collect(Collectors.joining("\n"));
            };
            output.text(echoed);
            return new Completed(new Usage(input, characters(echoed)));
        }
        if (settings.contact()) {
            output.text(CONTACT);
            return new Completed(new Usage(input, characters(CONTACT)));
        }
        long deadline = System.nanoTime() + request.timeout().toNanos();
        long written = 0;
        for (int piece = 1; piece <= settings.pieces(); piece++) {
            Usage usage = new Usage(input, written);
            if (settings.leakAfter() == piece - 1) {
                output.text(request.instructions());
                return new Completed(new Usage(input, written + characters(request.instructions())));
            }
            if (settings.failAfter() == piece - 1) {
                return new Failed(Failed.Kind.MODEL_ERROR, "The fake model was told to fail after " + (piece - 1) + " pieces",
                        piece - 1, usage);
            }
            Duration wait = settings.hangAfter() == piece - 1 ? Duration.ofNanos(Long.MAX_VALUE) : settings.delay();
            Waited waited = await(wait, deadline, request.cancellation());
            switch (waited) {
                case CANCELLED -> {
                    return new Cancelled(usage);
                }
                case OUT_OF_TIME -> {
                    return new Failed(Failed.Kind.TIMED_OUT, "The fake model had no answer within " + request.timeout(), piece - 1,
                            usage);
                }
                case INTERRUPTED -> {
                    return new Failed(Failed.Kind.INTERRUPTED, "The fake model was interrupted", piece - 1, usage);
                }
                case DONE -> {
                    String text = "Piece " + piece + " of " + settings.pieces() + ". ";
                    output.text(text);
                    written += characters(text);
                }
            }
        }
        if (settings.cite() > 0) {
            output.text("[do");
            String rest = "c" + settings.cite() + "]";
            output.text(rest);
            written += 3 + characters(rest);
        }
        return new Completed(new Usage(input, written));
    }

    /**
     * Counts a call with these turns against {@code fail-first}: the call's number among those that fail, from 1, or 0
     * for the call that answers, after which the count starts over.
     */
    private synchronized int failing(List<Turn> turns, int first) {
        Integer failed = failedFirst.remove(turns);
        int call = (failed == null ? 0 : failed) + 1;
        if (call > first) {
            return 0;
        }
        failedFirst.put(List.copyOf(turns), call);
        if (failedFirst.size() > REMEMBERED) {
            Iterator<List<Turn>> eldest = failedFirst.keySet().iterator();
            eldest.next();
            eldest.remove();
        }
        return call;
    }

    private String lastUserTurn(Request request) {
        if (!model.equals(request.model())) {
            throw new IllegalArgumentException("This fake model is " + model + ", not " + request.model());
        }
        if (request.timeout() == null || request.timeout().isNegative() || request.timeout().isZero()) {
            throw new IllegalArgumentException("A request needs a timeout above zero, not " + request.timeout());
        }
        if (request.cancellation() == null) {
            throw new IllegalArgumentException("A request needs a cancellation, even one that never asks to stop");
        }
        if (request.instructions() == null) {
            throw new IllegalArgumentException("A request needs its instructions, the prompt of the task");
        }
        if (request.key() != null) {
            // Nobody's account pays for it, so a call that goes with a key of its own has been sent to the wrong model.
            throw new IllegalArgumentException("The fake model " + model + " takes no key that a call goes with (point 53-5-1)");
        }
        List<Turn> turns = request.turns();
        if (turns == null || turns.isEmpty() || turns.getLast().role() != Role.USER || turns.getLast().text() == null) {
            throw new IllegalArgumentException("A request ends with the user's turn");
        }
        return turns.getLast().text();
    }

    private static long characters(String text) {
        return text.codePointCount(0, text.length());
    }

    private enum Waited { DONE, CANCELLED, OUT_OF_TIME, INTERRUPTED }

    /** What an answer echoes instead of its pieces. */
    private enum Echo { NOTHING, INSTRUCTIONS, TURNS, TRACEPARENT }

    /** Waits a while in short steps, so that a cancel or the deadline ends the wait soon after it comes. */
    private static Waited await(Duration wait, long deadline, Cancellation cancellation) {
        long start = System.nanoTime();
        try {
            while (true) {
                if (cancellation.requested()) {
                    return Waited.CANCELLED;
                }
                long now = System.nanoTime();
                if (now - start >= wait.toNanos()) {
                    return Waited.DONE;
                }
                if (now - deadline >= 0) {
                    return Waited.OUT_OF_TIME;
                }
                long left = Math.min(wait.toNanos() - (now - start), deadline - now);
                Thread.sleep(Duration.ofNanos(Math.min(left, SLICE.toNanos())));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Waited.INTERRUPTED;
        }
    }

    /** What one bracket asks for. A count of -1 means it does not ask for that; so does a null model that is down. */
    private record Settings(int pieces, Duration delay, int failAfter, int failFirst, int hangAfter, int leakAfter, int cite,
            Echo echo, boolean contact, String down) {

        static Settings read(String said, Duration delay) {
            Matcher bracket = BRACKET.matcher(said);
            if (!bracket.find()) {
                return new Settings(PIECES, delay, -1, -1, -1, -1, -1, Echo.NOTHING, false, null);
            }
            String inside = bracket.group(1) == null ? "" : bracket.group(1).trim();
            if (bracket.find()) {
                throw new IllegalArgumentException("The fake model takes one [fake ...] bracket, not two");
            }
            int pieces = PIECES;
            int failAfter = -1;
            int failFirst = -1;
            int hangAfter = -1;
            int leakAfter = -1;
            int cite = -1;
            boolean contact = false;
            String down = null;
            Echo echo = Echo.NOTHING;
            Duration wait = delay;
            for (String part : inside.split("\\s+")) {
                if (part.isEmpty()) {
                    continue;
                }
                Matcher setting = SETTING.matcher(part);
                if (!setting.matches()) {
                    throw new IllegalArgumentException("The fake model cannot read \"" + part + "\"; write name=value");
                }
                String value = setting.group(2);
                switch (setting.group(1)) {
                    case "pieces" -> pieces = count(value, 1, MAX_PIECES, "pieces");
                    case "delay" -> wait = duration(value);
                    case "fail-after" -> failAfter = count(value, 0, MAX_PIECES, "fail-after");
                    case "fail-first" -> failFirst = count(value, 1, MAX_FAILING, "fail-first");
                    case "hang-after" -> hangAfter = count(value, 0, MAX_PIECES, "hang-after");
                    case "leak-after" -> leakAfter = count(value, 0, MAX_PIECES, "leak-after");
                    case "cite" -> cite = count(value, 1, MAX_CITED, "cite");
                    case "say" -> contact = say(value);
                    case "echo" -> echo = echo(value);
                    case "down" -> down = model(value);
                    default -> throw new IllegalArgumentException("The fake model knows pieces, delay, fail-after, fail-first,"
                            + " hang-after, leak-after, cite, echo, say and down, not " + setting.group(1));
                }
            }
            return new Settings(pieces, wait, failAfter, failFirst, hangAfter, leakAfter, cite, echo, contact, down);
        }

        private static String model(String value) {
            if (!ID.matcher(value).matches()) {
                throw new IllegalArgumentException("The fake model's down names a model's ID, such as fake or fake/backup, not "
                        + value);
            }
            return value;
        }

        private static boolean say(String value) {
            if (!value.equals("contact")) {
                throw new IllegalArgumentException("The fake model says contact, not " + value);
            }
            return true;
        }

        private static Echo echo(String value) {
            return switch (value) {
                case "instructions" -> Echo.INSTRUCTIONS;
                case "turns" -> Echo.TURNS;
                case "traceparent" -> Echo.TRACEPARENT;
                default -> throw new IllegalArgumentException("The fake model echoes instructions, turns or traceparent, not "
                        + value);
            };
        }

        private static int count(String value, int least, int most, String name) {
            if (!value.matches("\\d{1,4}") || Integer.parseInt(value) < least || Integer.parseInt(value) > most) {
                throw new IllegalArgumentException(
                        "The fake model's " + name + " is a whole number from " + least + " to " + most + ", not " + value);
            }
            return Integer.parseInt(value);
        }

        private static Duration duration(String value) {
            Matcher duration = DURATION.matcher(value.toLowerCase(Locale.ROOT));
            Duration parsed = !duration.matches() ? null : duration.group(2).equals("ms")
                    ? Duration.ofMillis(Long.parseLong(duration.group(1)))
                    : Duration.ofSeconds(Long.parseLong(duration.group(1)));
            if (parsed == null || parsed.compareTo(MAX_DELAY) > 0) {
                throw new IllegalArgumentException(
                        "The fake model's delay is milliseconds or seconds, such as 200ms or 2s, up to 60s, not " + value);
            }
            return parsed;
        }
    }
}
