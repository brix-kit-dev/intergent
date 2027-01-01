package aie.http;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.http.EventStream.Ended;
import aie.modules.conversation.api.EventSignals;
import aie.modules.conversation.api.Messages;
import aie.modules.conversation.api.Messages.ErrorCode;
import aie.modules.conversation.api.Messages.Event;
import aie.modules.conversation.api.Messages.EventType;
import aie.modules.conversation.internal.LocalEventSignals;
import aie.ports.DatabaseBusyException;
import aie.ports.DatabaseException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;

/**
 * The event stream with a log a test scripts and a clock that moves only when the stream waits, so that every rule of
 * time is checked exactly, without waiting for it. Each test takes a moment, so ten seconds mean a stream that never ends.
 */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class EventStreamTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Owner CALLER = new Owner("key_1", "ten_1", "app_1");
    private static final String CONVERSATION = "conv_1";
    private static final String ANSWER = "msg_1";
    private static final Instant T0 = Instant.parse("2026-11-14T00:00:00Z");
    private static final String HEARTBEAT = ": heartbeat\n\n";

    private final Time time = new Time();
    private final Log log = new Log(time);

    /** A clock that moves only when the stream sleeps, and remembers each sleep. */
    private static final class Time extends Clock {

        private Instant now = T0;
        private final List<Duration> sleeps = new ArrayList<>();

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void sleep(Duration span) {
            sleeps.add(span);
            now = now.plus(span);
        }
    }

    /**
     * An event log in which each event shows from its own moment on. It remembers each read, and the moment of each look
     * at the writer's lease. The writer renews its lease until the moment it is gone, if a test gives one; a look at this
     * answer from then on ends it as interrupted, as Messages does. Of any other answer, the log knows nothing.
     */
    private static final class Log {

        private final Time time;
        private final List<Event> events = new ArrayList<>();
        private final Map<Long, Instant> shownFrom = new HashMap<>();
        private final List<String> reads = new ArrayList<>();
        private final List<Duration> looks = new ArrayList<>();
        private Instant writerGone;
        private Instant removed = Instant.MAX;
        private RuntimeException failure;
        private Instant busyFrom = Instant.MAX;
        private Instant busyUntil = Instant.MAX;

        Log(Time time) {
            this.time = time;
        }

        Log at(Duration moment, Event event) {
            events.add(event);
            shownFrom.put(event.seq(), T0.plus(moment));
            return this;
        }

        /** The database is busy from the first moment until the second. */
        void busy(Duration from, Duration until) {
            busyFrom = T0.plus(from);
            busyUntil = T0.plus(until);
        }

        Log writerGoneAt(Duration moment) {
            writerGone = T0.plus(moment);
            return this;
        }

        /** The answer has ended, and from this moment its events are gone. */
        void removedAt(Duration moment) {
            removed = T0.plus(moment);
        }

        private Messages.Expiry lookAtTheLease(Object[] arguments) {
            looks.add(Duration.between(T0, time.now));
            if (!List.of(CALLER, CONVERSATION, ANSWER).equals(List.of(arguments))) {
                return new Messages.Expiry.NotFound();
            }
            if (removed != Instant.MAX) {
                return new Messages.Expiry.AlreadyEnded(Messages.Status.COMPLETED);
            }
            if (writerGone == null || time.now.isBefore(writerGone)) {
                return new Messages.Expiry.Running();
            }
            long next = events.stream().mapToLong(Event::seq).max().orElse(0) + 1;
            at(Duration.between(T0, time.now), event(next, EventType.ERROR, null, null, ErrorCode.STREAM_INTERRUPTED));
            writerGone = null;
            return new Messages.Expiry.Ended(EventType.ERROR);
        }

        Messages messages() {
            return (Messages) Proxy.newProxyInstance(Messages.class.getClassLoader(), new Class<?>[] {Messages.class},
                    (proxy, method, arguments) -> {
                        boolean busy = !time.now.isBefore(busyFrom) && time.now.isBefore(busyUntil);
                        if (method.getName().equals("endIfExpired")) {
                            // A look at a busy database tells nothing, as the contract of Messages says.
                            return busy ? new Messages.Expiry.Running() : lookAtTheLease(arguments);
                        }
                        if (!method.getName().equals("eventsAfter")) {
                            throw new UnsupportedOperationException(method.getName());
                        }
                        if (failure != null) {
                            throw failure;
                        }
                        if (busy) {
                            throw new DatabaseBusyException("No connection came free in time", null);
                        }
                        Owner caller = (Owner) arguments[0];
                        long after = (long) arguments[3];
                        int limit = (int) arguments[4];
                        reads.add(caller.tenantId() + "/" + caller.applicationId() + " " + arguments[1] + " " + arguments[2]
                                + " after " + after + " at most " + limit);
                        return events.stream().filter(event -> time.now.isBefore(removed))
                                .filter(event -> event.seq() > after && !shownFrom.get(event.seq()).isAfter(time.now))
                                .limit(limit).toList();
                    });
        }
    }

    /** Counts its flushes. */
    private static final class Flushes extends ByteArrayOutputStream {

        private int count;

        @Override
        public void flush() {
            count++;
        }
    }

    private EventStream stream() {
        return new EventStream(log.messages(), EventSignals.NONE, EventStream.POLL, EventStream.HEARTBEAT, EventStream.LIMIT, time,
                waitOnTheClock());
    }

    /** Waits on the clock alone, as if no signal ever rang. */
    private EventStream.Waiter waitOnTheClock() {
        return (signal, span) -> time.sleep(span);
    }

    private String send(long after) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream().send(CALLER, CONVERSATION, ANSWER, after, out);
        return out.toString(UTF_8);
    }

    private static Event event(long seq, EventType type, String text, Messages.Usage usage, ErrorCode code) {
        return new Event(ANSWER, seq, type, text, usage, code, T0);
    }

    private static Event started(long seq) {
        return event(seq, EventType.MESSAGE_STARTED, null, null, null);
    }

    private static Event delta(long seq, String text) {
        return event(seq, EventType.MESSAGE_DELTA, text, null, null);
    }

    private static Event completed(long seq) {
        return event(seq, EventType.MESSAGE_COMPLETED, null, new Messages.Usage(6, 2), null);
    }

    private static String sse(long seq, String type, String data) {
        return "id: " + seq + "\nevent: " + type + "\ndata: " + data + "\n\n";
    }

    private static Duration seconds(double seconds) {
        return Duration.ofMillis(Math.round(seconds * 1000));
    }

    @Test
    void eachEventGoesOutAsSseUntilTheEnding() {
        log.at(Duration.ZERO, started(1)).at(Duration.ZERO, delta(2, "Hel")).at(Duration.ZERO, delta(3, "lo"))
                .at(Duration.ZERO, completed(4));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        Ended ended = stream().send(CALLER, CONVERSATION, ANSWER, 0, out);

        assertThat(ended).isEqualTo(Ended.ENDING_SENT);
        assertThat(out.toString(UTF_8)).isEqualTo(sse(1, "message.started", "{\"message_id\":\"msg_1\"}")
                + sse(2, "message.delta", "{\"message_id\":\"msg_1\",\"text\":\"Hel\"}")
                + sse(3, "message.delta", "{\"message_id\":\"msg_1\",\"text\":\"lo\"}")
                + sse(4, "message.completed", "{\"message_id\":\"msg_1\",\"usage\":{\"input_tokens\":6,\"output_tokens\":2}}"));
        assertThat(log.reads).containsExactly("ten_1/app_1 conv_1 msg_1 after 0 at most 100");
        assertThat(time.sleeps).isEmpty();
    }

    @Test
    void aCancelCarriesWhatWasGeneratedAndItsUsage() {
        log.at(Duration.ZERO, started(1))
                .at(Duration.ZERO, event(2, EventType.MESSAGE_CANCELLED, "Hel", new Messages.Usage(6, 1), null));

        assertThat(send(0)).endsWith(sse(2, "message.cancelled",
                "{\"message_id\":\"msg_1\",\"text\":\"Hel\",\"usage\":{\"input_tokens\":6,\"output_tokens\":1}}"));
    }

    /**
     * M3-4-3: message.blocked is an ending that carries its code alone, never what was blocked, and the stream ends
     * there; the deltas it voided are gone from the log.
     */
    @Test
    void aBlockIsAnEndingWithItsCodeAlone() {
        log.at(Duration.ZERO, started(1))
                .at(Duration.ZERO, event(4, EventType.MESSAGE_BLOCKED, null, new Messages.Usage(6, 2), ErrorCode.OUTPUT_BLOCKED));

        String sent = send(0);

        assertThat(sent).startsWith(sse(1, "message.started", "{\"message_id\":\"msg_1\"}") + "id: 4\nevent: message.blocked\ndata: ");
        Map<?, ?> blocked = JSON.readValue(sent.lines().toList().get(6).substring("data: ".length()), Map.class);
        assertThat(blocked).isEqualTo(Map.of("message_id", "msg_1", "code", "output_blocked"));
        assertThat(EventStream.ending(EventType.MESSAGE_BLOCKED)).isTrue();
    }

    /** output_blocked comes with message.blocked; an error event never carries it, which the database holds to. */
    @Test
    void outputBlockedIsNoErrorEventsCode() {
        assertThatThrownBy(() -> EventStream.status(ErrorCode.OUTPUT_BLOCKED)).isInstanceOf(IllegalStateException.class)
                .hasMessage("output_blocked comes with message.blocked, not with error");
    }

    /** M2-7 decision 1: 502 when the model failed upstream, 503 when the writer went away. Callers read the code. */
    @Test
    void anErrorIsAProblemWithItsCode() {
        for (ErrorCode code : List.of(ErrorCode.MODEL_FAILED, ErrorCode.STREAM_INTERRUPTED)) {
            Log one = new Log(time).at(Duration.ZERO, event(1, EventType.ERROR, null, null, code));
            ByteArrayOutputStream out = new ByteArrayOutputStream();

            Ended ended = new EventStream(one.messages(), EventSignals.NONE, EventStream.POLL, EventStream.HEARTBEAT,
                    EventStream.LIMIT, time, waitOnTheClock()).send(CALLER, CONVERSATION, ANSWER, 0, out);

            assertThat(ended).isEqualTo(Ended.ENDING_SENT);
            String[] lines = out.toString(UTF_8).split("\n");
            assertThat(lines[0]).isEqualTo("id: 1");
            assertThat(lines[1]).isEqualTo("event: error");
            Map<?, ?> problem = JSON.readValue(lines[2].substring("data: ".length()), Map.class);
            int status = code == ErrorCode.MODEL_FAILED ? 502 : 503;
            assertThat(problem).isEqualTo(Map.of("type", "about:blank", "status", status, "code", code.wireName(),
                    "title", status == 502 ? "Bad Gateway" : "Service Unavailable"));
        }
    }

    @Test
    void theStreamGoesOnAfterTheNumberItWasGiven() {
        log.at(Duration.ZERO, started(1)).at(Duration.ZERO, delta(2, "Hel")).at(Duration.ZERO, delta(3, "lo"))
                .at(Duration.ZERO, completed(4));

        assertThat(send(2)).startsWith("id: 3\n");
        assertThat(log.reads).containsExactly("ten_1/app_1 conv_1 msg_1 after 2 at most 100");
    }

    @Test
    void theLogIsReadEvery200MillisecondsUntilTheEnding() {
        log.at(Duration.ZERO, started(1)).at(seconds(1), delta(2, "Hel")).at(seconds(1.5), completed(3));

        String sent = send(0);

        assertThat(sent).contains("id: 1\n", "id: 2\n", "id: 3\n").doesNotContain(HEARTBEAT);
        assertThat(time.sleeps).hasSize(8).containsOnly(Duration.ofMillis(200));
        assertThat(log.reads).hasSize(9).last().asString().endsWith("after 2 at most 100");
    }

    @Test
    void aHeartbeatGoesOutWhenNoEventHasGoneOutFor15Seconds() {
        log.at(Duration.ZERO, started(1)).at(seconds(20), completed(2));

        assertThat(send(0)).isEqualTo(sse(1, "message.started", "{\"message_id\":\"msg_1\"}") + HEARTBEAT
                + sse(2, "message.completed", "{\"message_id\":\"msg_1\",\"usage\":{\"input_tokens\":6,\"output_tokens\":2}}"));
    }

    @Test
    void eventsThatKeepComingNeedNoHeartbeat() {
        log.at(Duration.ZERO, started(1));
        for (int i = 1; i <= 6; i++) {
            log.at(seconds(10 * i), delta(i + 1, "p" + i));
        }
        log.at(seconds(70), completed(8));

        assertThat(send(0)).doesNotContain(HEARTBEAT).contains("id: 8\n");
    }

    /**
     * A writer that renews its lease and writes nothing leaves its answer going, so after 5 minutes the stream closes
     * without an ending, and the client resumes.
     */
    @Test
    void theStreamClosesAtItsLimitWithoutAnEnding() {
        log.at(Duration.ZERO, started(1));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        Ended ended = stream().send(CALLER, CONVERSATION, ANSWER, 0, out);

        assertThat(ended).isEqualTo(Ended.TIMED_OUT);
        assertThat(time.now).isEqualTo(T0.plus(Duration.ofMinutes(5)));
        String sent = out.toString(UTF_8);
        assertThat(sent.split(HEARTBEAT, -1)).hasSize(20);
        assertThat(sent).doesNotContain("event: message.completed", "event: error");
    }

    /**
     * Point 155: the events of an answer that ended days ago are removed while they are sent again. Nothing will come, so the
     * stream closes at its next look, and a client that resumes learns that they are gone.
     */
    @Test
    void aStreamWhoseEventsAreRemovedMeanwhileCloses() {
        log.at(Duration.ZERO, started(1));
        log.removedAt(seconds(1));

        assertThat(stream().send(CALLER, CONVERSATION, ANSWER, 0, new ByteArrayOutputStream())).isEqualTo(Ended.LOG_GONE);

        assertThat(Duration.between(T0, time.now)).isBetween(seconds(5), seconds(6));
    }

    /** Point 156: so it does when the whole conversation is removed meanwhile. */
    @Test
    void aStreamWhoseConversationIsRemovedMeanwhileCloses() {
        assertThat(stream().send(CALLER, "conv_gone", ANSWER, 0, new ByteArrayOutputStream())).isEqualTo(Ended.LOG_GONE);

        assertThat(Duration.between(T0, time.now)).isBetween(seconds(5), seconds(6));
    }

    /** Point 155: a busy database shows no events either, and says nothing of whether they are gone. */
    @Test
    void aBusyDatabaseIsNoLogThatIsGone() {
        log.at(Duration.ZERO, started(1)).at(seconds(20), completed(2));
        Messages busyAfterTheLook = (Messages) Proxy.newProxyInstance(Messages.class.getClassLoader(), new Class<?>[] {Messages.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("endIfExpired")) {
                        log.busy(Duration.between(T0, time.now), seconds(20));
                        return new Messages.Expiry.AlreadyEnded(Messages.Status.COMPLETED);
                    }
                    try {
                        return method.invoke(log.messages(), arguments);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });

        assertThat(new EventStream(busyAfterTheLook, EventSignals.NONE, EventStream.POLL, EventStream.HEARTBEAT, EventStream.LIMIT, time,
                waitOnTheClock()).send(CALLER, CONVERSATION, ANSWER, 0, new ByteArrayOutputStream())).isEqualTo(Ended.ENDING_SENT);
    }

    /**
     * The limit holds for a caller that reads too slowly too, so that it cannot keep its stream's slot (point 86): each
     * write waits for it 2 seconds here, and the stream closes within one write of its limit, in the middle of a batch.
     */
    @Test
    void aCallerThatReadsTooSlowlyIsLeftAtTheLimit() {
        log.at(Duration.ZERO, started(1));
        for (int seq = 2; seq <= 250; seq++) {
            log.at(Duration.ZERO, delta(seq, "p"));
        }
        log.at(Duration.ZERO, completed(251));
        ByteArrayOutputStream read = new ByteArrayOutputStream();
        OutputStream slow = new OutputStream() {

            @Override
            public void write(int b) {
                throw new IllegalStateException("only whole events are written");
            }

            @Override
            public void write(byte[] b, int offset, int length) {
                time.now = time.now.plusSeconds(2);
                read.write(b, offset, length);
            }
        };

        Ended ended = stream().send(CALLER, CONVERSATION, ANSWER, 0, slow);

        assertThat(ended).isEqualTo(Ended.TIMED_OUT);
        assertThat(time.now).isEqualTo(T0.plus(Duration.ofMinutes(5)));
        assertThat(read.toString(UTF_8)).endsWith("\n\n").contains("id: 150\n").doesNotContain("id: 151\n");
    }

    /** M2-11-3: a stream that sees no new event looks at the writer's lease every 5 seconds, until it closes. */
    @Test
    void aQuietStreamLooksAtTheLeaseEvery5Seconds() {
        log.at(Duration.ZERO, started(1));

        send(0);

        assertThat(log.looks).startsWith(seconds(5), seconds(10), seconds(15)).hasSize(60);
        assertThat(log.looks.getLast()).isEqualTo(Duration.ofMinutes(5));
    }

    /** New events show the writer is there, so each one puts the next look off by 5 seconds. */
    @Test
    void newEventsPutTheLookOff() {
        log.at(Duration.ZERO, started(1)).at(seconds(3), delta(2, "Hel")).at(seconds(7), delta(3, "lo"))
                .at(seconds(13), completed(4));

        send(0);

        assertThat(log.looks).containsExactly(seconds(12));
    }

    /** A stream that starts with nothing new to send has seen no event yet, so its first look comes 5 seconds on. */
    @Test
    void aStreamThatStartsCaughtUpLooksFirstAfter5Seconds() {
        log.at(Duration.ZERO, started(1)).at(seconds(7), completed(2));

        assertThat(send(1)).startsWith("id: 2\n");
        assertThat(log.looks).containsExactly(seconds(5));
    }

    /**
     * The writer has gone: at the first look after its lease ran out, the stream ends the answer for it, reads again at
     * once, and sends that ending like any other.
     */
    @Test
    void aStreamEndsTheAnswerOfAWriterThatHasGone() {
        log.at(Duration.ZERO, started(1)).at(seconds(1), delta(2, "Hel")).writerGoneAt(seconds(8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        Ended ended = stream().send(CALLER, CONVERSATION, ANSWER, 0, out);

        assertThat(ended).isEqualTo(Ended.ENDING_SENT);
        assertThat(log.looks).containsExactly(seconds(6), seconds(11));
        assertThat(time.now).isEqualTo(T0.plus(seconds(11)));
        String[] sent = out.toString(UTF_8).split("\n\n");
        assertThat(sent).hasSize(3);
        String[] lines = sent[2].split("\n");
        assertThat(lines[0]).isEqualTo("id: 3");
        assertThat(lines[1]).isEqualTo("event: error");
        Map<?, ?> problem = JSON.readValue(lines[2].substring("data: ".length()), Map.class);
        assertThat(problem.get("code")).isEqualTo("stream_interrupted");
    }

    @Test
    void aCallerThatGoesAwayStopsTheStream() {
        log.at(Duration.ZERO, started(1)).at(seconds(1), delta(2, "Hel")).at(seconds(2), completed(3));
        OutputStream gone = new OutputStream() {

            private int writes;

            @Override
            public void write(int b) {
                throw new IllegalStateException("only whole events are written");
            }

            @Override
            public void write(byte[] b, int offset, int length) throws IOException {
                if (++writes > 1) {
                    throw new IOException("Broken pipe");
                }
            }
        };

        Ended ended = stream().send(CALLER, CONVERSATION, ANSWER, 0, gone);

        assertThat(ended).isEqualTo(Ended.CALLER_GONE);
        assertThat(log.reads.getLast()).endsWith("after 1 at most 100");
    }

    @Test
    void aLongAnswerIsReadInBatchesWithoutWaiting() {
        log.at(Duration.ZERO, started(1));
        for (int seq = 2; seq <= 250; seq++) {
            log.at(Duration.ZERO, delta(seq, "p"));
        }
        log.at(Duration.ZERO, completed(251));

        String sent = send(0);

        assertThat(sent).contains("id: 251\nevent: message.completed\n");
        assertThat(sent.split("\n\n")).hasSize(251);
        assertThat(log.reads).containsExactly("ten_1/app_1 conv_1 msg_1 after 0 at most 100",
                "ten_1/app_1 conv_1 msg_1 after 100 at most 100", "ten_1/app_1 conv_1 msg_1 after 200 at most 100");
        assertThat(time.sleeps).isEmpty();
    }

    @Test
    void eachReadWithEventsAndEachHeartbeatIsFlushedAtOnce() {
        log.at(Duration.ZERO, started(1)).at(Duration.ZERO, delta(2, "Hel")).at(seconds(1), delta(3, "lo"))
                .at(seconds(17), completed(4));
        Flushes out = new Flushes();

        stream().send(CALLER, CONVERSATION, ANSWER, 0, out);

        assertThat(out.count).isEqualTo(4);
    }

    @Test
    void aLineBreakInATextStaysWithinOneDataLine() {
        log.at(Duration.ZERO, delta(2, "a\nb")).at(Duration.ZERO, completed(3));

        assertThat(send(1)).startsWith(sse(2, "message.delta", "{\"message_id\":\"msg_1\",\"text\":\"a\\nb\"}"));
    }

    @Test
    void anInterruptStopsTheStream() {
        log.at(Duration.ZERO, started(1));
        EventStream interrupted = new EventStream(log.messages(), EventSignals.NONE, EventStream.POLL, EventStream.HEARTBEAT,
                EventStream.LIMIT, time, (signal, span) -> {
                    throw new InterruptedException("stopping");
                });

        Ended ended = interrupted.send(CALLER, CONVERSATION, ANSWER, 0, new ByteArrayOutputStream());

        assertThat(ended).isEqualTo(Ended.INTERRUPTED);
        assertThat(Thread.interrupted()).isTrue();
    }

    /** By then the response has started, so the caller of the stream decides what becomes of it (M2-7-2). */
    @Test
    void aFailureToReadTheLogIsThrownOn() {
        log.failure = new DatabaseException("The transaction failed", new IllegalStateException("down"));

        assertThatThrownBy(() -> send(0)).isSameAs(log.failure);
    }

    /**
     * Point 82: while the database is busy a look finds nothing, neither at the log nor at the writer's lease, and the stream
     * goes on, with its heartbeats, until the log can be read again. Its caller misses nothing.
     */
    @Test
    void aStreamOutlastsABusyDatabase() {
        log.at(Duration.ZERO, started(1)).at(seconds(5), delta(2, "Hel")).at(seconds(22), completed(3));
        log.busy(seconds(1), seconds(20));

        String sent = send(0);

        assertThat(sent).contains("id: 1\n", "id: 2\n", "id: 3\nevent: message.completed\n").contains(HEARTBEAT);
    }

    /** A database that stays busy for 30 seconds ends the stream as any failure to read the log does. */
    @Test
    void aStreamGivesUpADatabaseThatStaysBusy() {
        log.at(Duration.ZERO, started(1));
        log.busy(seconds(1), Duration.ofHours(1));

        assertThatThrownBy(() -> send(0)).isInstanceOf(DatabaseBusyException.class);
        assertThat(Duration.between(T0, time.now)).isBetween(seconds(31), seconds(32));
    }

    /** A log that a test writes into while the stream reads it, on the real clock. */
    private static Messages liveLog(List<Event> events) {
        return (Messages) Proxy.newProxyInstance(Messages.class.getClassLoader(), new Class<?>[] {Messages.class},
                (proxy, method, arguments) -> {
                    if (!method.getName().equals("eventsAfter")) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    long after = (long) arguments[3];
                    return events.stream().filter(event -> event.seq() > after).limit((int) arguments[4]).toList();
                });
    }

    /**
     * M2-7-4: with a look at the log only every 10 seconds, the ending still goes out at once, because its writer rang
     * the answer's signal.
     */
    @Test
    void aRingWakesTheStreamAtOnce() throws Exception {
        List<Event> events = new java.util.concurrent.CopyOnWriteArrayList<>(List.of(started(1)));
        LocalEventSignals signals = new LocalEventSignals();
        EventStream slow = new EventStream(liveLog(events), signals, Duration.ofSeconds(10), EventStream.HEARTBEAT,
                EventStream.LIMIT, Clock.systemUTC(), EventStream.SIGNALS);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        java.util.concurrent.CompletableFuture<Ended> sending = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> slow.send(CALLER, CONVERSATION, ANSWER, 0, out));
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (signals.waiting() == 0 && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        Thread.sleep(100);

        long start = System.nanoTime();
        events.add(completed(2));
        signals.ring(ANSWER);
        Ended ended = sending.get(5, java.util.concurrent.TimeUnit.SECONDS);

        assertThat(ended).isEqualTo(Ended.ENDING_SENT);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        assertThat(out.toString(UTF_8)).contains("id: 2\nevent: message.completed\n");
    }

    /** The signal is taken before each look, so an event written after the look rings the signal the stream waits on. */
    @Test
    void theSignalIsTakenBeforeEachLook() {
        LocalEventSignals signals = new LocalEventSignals();
        List<Integer> waitingAtEachLook = new ArrayList<>();
        Messages watched = (Messages) Proxy.newProxyInstance(Messages.class.getClassLoader(), new Class<?>[] {Messages.class},
                (proxy, method, arguments) -> {
                    waitingAtEachLook.add(signals.waiting());
                    return method.invoke(log.messages(), arguments);
                });
        log.at(Duration.ZERO, started(1)).at(seconds(1), completed(2));

        new EventStream(watched, signals, EventStream.POLL, EventStream.HEARTBEAT, EventStream.LIMIT, time, waitOnTheClock())
                .send(CALLER, CONVERSATION, ANSWER, 0, new ByteArrayOutputStream());

        assertThat(waitingAtEachLook).hasSize(6).containsOnly(1);
    }

    /** However the stream ends, it gives its signal back, so no signal is left behind for an answer no one rings. */
    @Test
    void theStreamGivesItsSignalBack() {
        LocalEventSignals signals = new LocalEventSignals();
        log.at(Duration.ZERO, started(1)).at(seconds(1), completed(2));
        new EventStream(log.messages(), signals, EventStream.POLL, EventStream.HEARTBEAT, EventStream.LIMIT, time, waitOnTheClock())
                .send(CALLER, CONVERSATION, ANSWER, 0, new ByteArrayOutputStream());
        assertThat(signals.waiting()).isZero();

        Log never = new Log(time).at(Duration.ZERO, started(1));
        Ended timedOut = new EventStream(never.messages(), signals, EventStream.POLL, EventStream.HEARTBEAT, EventStream.LIMIT,
                time, waitOnTheClock()).send(CALLER, CONVERSATION, ANSWER, 0, new ByteArrayOutputStream());
        assertThat(timedOut).isEqualTo(Ended.TIMED_OUT);
        assertThat(signals.waiting()).isZero();

        OutputStream gone = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("Broken pipe");
            }
        };
        Ended callerGone = new EventStream(never.messages(), signals, EventStream.POLL, EventStream.HEARTBEAT, EventStream.LIMIT,
                time, waitOnTheClock()).send(CALLER, CONVERSATION, ANSWER, 0, gone);
        assertThat(callerGone).isEqualTo(Ended.CALLER_GONE);
        assertThat(signals.waiting()).isZero();
    }

    @Test
    void theTimesAreTheApprovedOnes() {
        assertThat(EventStream.POLL).isEqualTo(Duration.ofMillis(200));
        assertThat(EventStream.HEARTBEAT).isEqualTo(Duration.ofSeconds(15));
        assertThat(EventStream.LIMIT).isEqualTo(Duration.ofMinutes(5));
        assertThat(EventStream.LEASE_LOOK).isEqualTo(Duration.ofSeconds(5));
        assertThat(EventStream.BATCH).isEqualTo(100);
        for (Duration wrong : new Duration[] {Duration.ZERO, Duration.ofMillis(-1), null}) {
            assertThatThrownBy(() -> new EventStream(log.messages(), EventSignals.NONE, wrong, EventStream.HEARTBEAT,
                    EventStream.LIMIT, time, waitOnTheClock())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new EventStream(log.messages(), EventSignals.NONE, EventStream.POLL, EventStream.HEARTBEAT,
                    EventStream.LIMIT, wrong, time, waitOnTheClock())).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
