package aie.adapters.modelfake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.ports.ModelPort;
import aie.ports.ModelPort.Cancellation;
import aie.ports.ModelPort.Cancelled;
import aie.ports.ModelPort.Completed;
import aie.ports.ModelPort.Failed;
import aie.ports.ModelPort.KeyRefused;
import aie.ports.ModelPort.KeyTaken;
import aie.ports.ModelPort.KeyUnchecked;
import aie.ports.ModelPort.Request;
import aie.ports.ModelPort.Result;
import aie.ports.ModelPort.Role;
import aie.ports.ModelPort.Turn;
import aie.ports.ModelPort.Usage;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A test that waits too long fails, rather than holding up the build: a broken timeout or cancel would hang. Each test
 * runs in a thread of its own, which the timeout stops waiting for. Interrupting the test is not enough, because a
 * broken wait can spin without ever looking at the interrupt: a negative {@code Thread.sleep} returns at once.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FakeModelTest {

    private static final Cancellation NEVER = () -> false;
    private static final Duration LONG = Duration.ofSeconds(30);
    /** What the gateway sends as the task's prompt (M3-2). */
    private static final String INSTRUCTIONS = "Answer the customers of a business.";
    /** The span of the model call, as the gateway sends it in each request (M3-7-3-3). */
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    /** Fast by default, so that only the tests about time wait. */
    private final ModelPort model = new FakeModel(Duration.ofMillis(1));
    private final List<String> pieces = new CopyOnWriteArrayList<>();
    private final List<Long> arrivals = new CopyOnWriteArrayList<>();

    private static Request request(String said, Duration timeout, Cancellation cancellation) {
        return new Request(FakeModel.MODEL, INSTRUCTIONS, List.of(new Turn(Role.USER, said)), timeout, cancellation, TRACEPARENT);
    }

    private Result generate(Request request) {
        return model.generate(request, piece -> {
            pieces.add(piece);
            arrivals.add(System.nanoTime());
        });
    }

    private Result generate(String said) {
        return generate(request(said, LONG, NEVER));
    }

    private static String numbered(int count) {
        StringBuilder text = new StringBuilder();
        for (int piece = 1; piece <= count; piece++) {
            text.append("Piece ").append(piece).append(" of ").append(count).append(". ");
        }
        return text.toString();
    }

    @Test
    void itAnswersInNumberedPieces() {
        Result result = generate("Hello");

        assertThat(pieces).hasSize(FakeModel.PIECES).startsWith("Piece 1 of 8. ").endsWith("Piece 8 of 8. ");
        assertThat(String.join("", pieces)).isEqualTo(numbered(8));
        assertThat(result).isEqualTo(new Completed(new Usage(5, numbered(8).length())));
        assertThat(model.estimatedInput(INSTRUCTIONS, List.of(new Turn(Role.USER, "Hello")))).as("as it counts itself").isEqualTo(5);
    }

    @Test
    void itCountsTheCharactersOfEveryTurnAsInput() {
        Request request = new Request(FakeModel.MODEL, INSTRUCTIONS, List.of(
                new Turn(Role.USER, "こんにちは"), new Turn(Role.ASSISTANT, "Hi"), new Turn(Role.USER, "😀 ok")), LONG, NEVER, TRACEPARENT);

        assertThat(generate(request).usage().inputTokens()).isEqualTo(5 + 2 + 4);
    }

    @Test
    void itAnswersInAsManyPiecesAsItIsTold() {
        assertThat(generate("[fake pieces=3] Hello")).isInstanceOf(Completed.class);

        assertThat(pieces).containsExactly("Piece 1 of 3. ", "Piece 2 of 3. ", "Piece 3 of 3. ");
    }

    @Test
    void itFailsAfterThePiecesItIsTold() {
        Result result = generate("[fake pieces=5 fail-after=2]");

        assertThat(pieces).hasSize(2);
        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Failed.Kind.MODEL_ERROR);
            assertThat(failed.pieces()).isEqualTo(2);
            assertThat(failed.reason()).contains("after 2 pieces");
            assertThat(failed.usage().outputTokens()).isEqualTo(numbered(5).substring(0, 28).length());
        });
    }

    @Test
    void itCanFailBeforeTheFirstPiece() {
        assertThat(generate("[fake fail-after=0]")).isInstanceOfSatisfying(Failed.class, failed -> assertThat(failed.pieces()).isZero());
        assertThat(pieces).isEmpty();
    }

    @Test
    void aHungAnswerEndsWhenTheTimeRunsOut() {
        long start = System.nanoTime();
        Result result = generate(request("[fake hang-after=1]", Duration.ofMillis(300), NEVER));
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(pieces).containsExactly("Piece 1 of 8. ");
        assertThat(result).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Failed.Kind.TIMED_OUT);
            assertThat(failed.pieces()).isEqualTo(1);
            assertThat(failed.reason()).contains("PT0.3S");
        });
        assertThat(took).isGreaterThanOrEqualTo(Duration.ofMillis(300)).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void itWaitsBeforeEachPiece() {
        long start = System.nanoTime();
        generate("[fake pieces=3 delay=200ms]");

        assertThat(Duration.ofNanos(arrivals.getFirst() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(200));
        for (int piece = 1; piece < arrivals.size(); piece++) {
            assertThat(Duration.ofNanos(arrivals.get(piece) - arrivals.get(piece - 1))).isGreaterThanOrEqualTo(Duration.ofMillis(200));
        }
    }

    /** A cancel during a wait ends it at once, long before the next piece was due. */
    @Test
    void aCancelStopsTheAnswerSoon() throws InterruptedException {
        AtomicBoolean cancel = new AtomicBoolean();
        AtomicReference<Result> result = new AtomicReference<>();
        Thread answer = Thread.ofVirtual().start(() -> result.set(generate(request("[fake pieces=3 delay=1s]", LONG, cancel::get))));
        long giveUp = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (pieces.isEmpty() && System.nanoTime() < giveUp) {
            Thread.sleep(5);
        }
        assertThat(pieces).as("the first piece").hasSize(1);
        Thread.sleep(100);
        long cancelled = System.nanoTime();
        cancel.set(true);
        answer.join(Duration.ofSeconds(5));

        assertThat(result.get()).isInstanceOfSatisfying(Cancelled.class, ended -> assertThat(ended.usage().outputTokens())
                .isEqualTo("Piece 1 of 3. ".length()));
        assertThat(pieces).containsExactly("Piece 1 of 3. ");
        assertThat(Duration.ofNanos(System.nanoTime() - cancelled)).isLessThan(Duration.ofMillis(500));
    }

    @Test
    void aCancelBeforeTheFirstPieceGeneratesNothing() {
        assertThat(generate(request("Hello", LONG, () -> true))).isEqualTo(new Cancelled(new Usage(5, 0)));
        assertThat(pieces).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[fake pieces=0]", "[fake pieces=1001]", "[fake pieces=many]", "[fake delay=61s]", "[fake delay=5m]",
        "[fake colour=red]", "[fake pieces]", "[fake pieces=3] and [fake delay=1s]", "[fake down=Fake]", "[fake down=/backup]",
        "[fake down=fake/backup/2]", "[fake fail-first=0]", "[fake fail-first=101]", "[fake fail-first=two]"})
    void aBracketItCannotReadFailsTheAnswerAndSaysWhy(String said) {
        assertThat(generate(said)).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Failed.Kind.REJECTED);
            assertThat(failed.pieces()).isZero();
            assertThat(failed.reason()).startsWith("The fake model");
        });
        assertThat(pieces).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"[fakery] Hello", "[faked pieces=3]", "fake pieces=3"})
    void otherTextIsJustText(String said) {
        assertThat(generate(said)).isInstanceOf(Completed.class);
        assertThat(pieces).hasSize(FakeModel.PIECES);
    }

    @Test
    void anEmptyBracketChangesNothing() {
        assertThat(generate("[fake] Hello")).isInstanceOf(Completed.class);
        assertThat(pieces).hasSize(FakeModel.PIECES);
    }

    @Test
    void aMistakeInTheRequestIsAnException() {
        Turn hello = new Turn(Role.USER, "Hello");
        assertThatThrownBy(() -> generate(new Request("other", INSTRUCTIONS, List.of(hello), LONG, NEVER, TRACEPARENT)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("This fake model is fake, not other");
        assertThatThrownBy(() -> generate(new Request(FakeModel.MODEL, INSTRUCTIONS, List.of(hello), Duration.ZERO, NEVER, TRACEPARENT)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> generate(new Request(FakeModel.MODEL, INSTRUCTIONS, List.of(hello), LONG, null, TRACEPARENT)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> generate(new Request(FakeModel.MODEL, INSTRUCTIONS, List.of(), LONG, NEVER, TRACEPARENT))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> generate(new Request(FakeModel.MODEL, INSTRUCTIONS, List.of(new Turn(Role.ASSISTANT, "Hi")), LONG, NEVER, TRACEPARENT)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> generate(new Request(FakeModel.MODEL, null, List.of(hello), LONG, NEVER, TRACEPARENT)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("A request needs its instructions, the prompt of the task");
        // Point 53-5-1: no account pays for the fake's answers, so a call that goes with a key of its own came to the
        // wrong model.
        String key = "sk-" + "ant-key-of-an-application";
        assertThatThrownBy(() -> generate(new Request(FakeModel.MODEL, INSTRUCTIONS, List.of(hello), LONG, NEVER, TRACEPARENT,
                ModelPort.ApiKey.of(key))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("takes no key").message().doesNotContain(key);
    }

    /** M3-12-1: a fake model may have another ID of the registry, such as a fallback's, and answers the requests for it alone. */
    @Test
    void aFakeModelAnswersForItsOwnIdAlone() {
        ModelPort backup = new FakeModel("fake/backup", Duration.ofMillis(1));
        Turn hello = new Turn(Role.USER, "[fake pieces=2] Hello");

        Result result = backup.generate(new Request("fake/backup", INSTRUCTIONS, List.of(hello), LONG, NEVER, TRACEPARENT), pieces::add);

        assertThat(result).isEqualTo(new Completed(new Usage(21, 28)));
        assertThat(String.join("", pieces)).isEqualTo(numbered(2));
        assertThatThrownBy(() -> backup.generate(new Request(FakeModel.MODEL, INSTRUCTIONS, List.of(hello), LONG, NEVER, TRACEPARENT),
                pieces::add)).isInstanceOf(IllegalArgumentException.class).hasMessage("This fake model is fake/backup, not fake");
        for (String id : new String[] {null, "", "Fake", "fake/", "/backup", "fake/backup/2", "fake backup"}) {
            assertThatThrownBy(() -> new FakeModel(id)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A fake model's ID is one the registry writes, such as fake or fake/backup, not " + id);
        }
    }

    /**
     * M3-12-1: down names the fake model that fails at once, as a model error that used nothing, the way a service that
     * cannot be reached fails; another fake model reads the same bracket as if down were not there.
     */
    @Test
    void theModelThatIsDownFailsAtOnceAndTheOthersAnswer() {
        String said = "[fake down=fake pieces=3] Hello";

        assertThat(generate(said)).isEqualTo(new Failed(Failed.Kind.MODEL_ERROR, "The fake model fake was told it is down", 0,
                new Usage(0, 0)));
        assertThat(pieces).isEmpty();
        Result backup = new FakeModel("fake/backup", Duration.ofMillis(1)).generate(
                new Request("fake/backup", INSTRUCTIONS, List.of(new Turn(Role.USER, said)), LONG, NEVER, TRACEPARENT), pieces::add);
        assertThat(backup).isInstanceOf(Completed.class);
        assertThat(String.join("", pieces)).isEqualTo(numbered(3));
        assertThat(new FakeModel("fake/backup", Duration.ofMillis(1)).generate(new Request("fake/backup", INSTRUCTIONS,
                List.of(new Turn(Role.USER, "[fake down=fake/backup echo=turns] Hello")), LONG, NEVER, TRACEPARENT), piece -> { }))
                .isEqualTo(new Failed(Failed.Kind.MODEL_ERROR, "The fake model fake/backup was told it is down", 0, new Usage(0, 0)));
    }

    /**
     * M3-12-2: fail-first fails the first calls with the same turns at once, as a model error that used nothing, the way a
     * service that answers 503 for a while fails; the next call answers as the rest of the bracket says, and the count
     * starts over then. Each conversation, and each fake model, keeps its own count.
     */
    @Test
    void itFailsTheFirstCallsItIsTold() {
        String said = "[fake fail-first=2 pieces=3] Hello";
        Failed first = new Failed(Failed.Kind.MODEL_ERROR, "The fake model fake was told to fail its first 2 calls, and this is call 1",
                0, new Usage(0, 0));
        Failed second = new Failed(Failed.Kind.MODEL_ERROR, "The fake model fake was told to fail its first 2 calls, and this is call 2",
                0, new Usage(0, 0));

        assertThat(generate(said)).isEqualTo(first);
        assertThat(generate("[fake fail-first=2 pieces=3] Hello again")).isEqualTo(first);
        assertThat(generate(said)).isEqualTo(second);
        assertThat(pieces).isEmpty();
        assertThat(generate(said)).isEqualTo(new Completed(new Usage(34, 42)));
        assertThat(String.join("", pieces)).isEqualTo(numbered(3));
        assertThat(generate(said)).isEqualTo(first);

        ModelPort backup = new FakeModel("fake/backup", Duration.ofMillis(1));
        assertThat(backup.generate(new Request("fake/backup", INSTRUCTIONS, List.of(new Turn(Role.USER, said)), LONG, NEVER, TRACEPARENT),
                piece -> { })).isEqualTo(new Failed(Failed.Kind.MODEL_ERROR,
                        "The fake model fake/backup was told to fail its first 2 calls, and this is call 1", 0, new Usage(0, 0)));
    }

    /** M3-12-2: the model that is down fails every call, so fail-first counts no call of it. */
    @Test
    void aModelThatIsDownFailsBeforeItCountsAFailFirst() {
        for (int call = 0; call < 3; call++) {
            assertThat(generate("[fake down=fake fail-first=1] Hello")).isEqualTo(new Failed(Failed.Kind.MODEL_ERROR,
                    "The fake model fake was told it is down", 0, new Usage(0, 0)));
        }
        assertThat(generate("[fake fail-first=1] Hello")).isInstanceOfSatisfying(Failed.class,
                failed -> assertThat(failed.reason()).endsWith("this is call 1"));
    }

    /**
     * M3-12-2: the count is kept for the latest conversations it failed: an older one is forgotten once 100 later ones
     * came, so it fails its first calls afresh. A conversation that came again is the latest once more.
     */
    @Test
    void itKeepsCountForItsLatestConversations() {
        generate("[fake fail-first=3] 0");
        generate("[fake fail-first=3] 1");
        generate("[fake fail-first=3] 0");
        for (int other = 2; other <= FakeModel.REMEMBERED; other++) {
            generate("[fake fail-first=3] " + other);
        }

        assertThat(generate("[fake fail-first=3] 0")).isInstanceOfSatisfying(Failed.class,
                failed -> assertThat(failed.reason()).endsWith("this is call 3"));
        assertThat(generate("[fake fail-first=3] 1")).isInstanceOfSatisfying(Failed.class,
                failed -> assertThat(failed.reason()).endsWith("this is call 1"));
    }

    /** M3-2: echo=instructions answers with the prompt the gateway sent, in one piece, so a test can see it arrived. */
    @Test
    void itEchoesTheInstructionsWhenAsked() {
        Result result = generate("[fake echo=instructions] Hello");

        assertThat(pieces).containsExactly(INSTRUCTIONS);
        assertThat(result).isEqualTo(new Completed(new Usage("[fake echo=instructions] Hello".length(), INSTRUCTIONS.length())));
    }

    /**
     * M3-7-3-3: echo=traceparent answers with the traceparent header the gateway sent, in one piece, so a test can see
     * which span the model's request names as its parent.
     */
    @Test
    void itEchoesTheTraceparentWhenAsked() {
        Result result = generate("[fake echo=traceparent] Hello");

        assertThat(pieces).containsExactly(TRACEPARENT);
        assertThat(result).isEqualTo(new Completed(new Usage("[fake echo=traceparent] Hello".length(), TRACEPARENT.length())));
    }

    /** M3-7-3-3: a request without a traceparent gets that said instead. */
    @Test
    void itSaysSoWhenThereIsNoTraceparentToEcho() {
        generate(new Request(FakeModel.MODEL, INSTRUCTIONS, List.of(new Turn(Role.USER, "[fake echo=traceparent] Hello")), LONG,
                NEVER, null));

        assertThat(pieces).containsExactly(FakeModel.NO_TRACEPARENT);
    }

    /** M3-4-2: echo=turns answers with the turns the gateway sent, one per line, so a test can see what the model got. */
    @Test
    void itEchoesTheTurnsWhenAsked() {
        List<Turn> turns = List.of(new Turn(Role.USER, "My phone is [phone]"), new Turn(Role.ASSISTANT, "Noted."),
                new Turn(Role.USER, "[fake echo=turns] And my mail is [email]"));
        String echoed = "user: My phone is [phone]\nassistant: Noted.\nuser: [fake echo=turns] And my mail is [email]";

        Result result = generate(new Request(FakeModel.MODEL, INSTRUCTIONS, turns, LONG, NEVER, TRACEPARENT));

        assertThat(pieces).containsExactly(echoed);
        assertThat(result).isEqualTo(new Completed(new Usage(
                turns.stream().mapToLong(turn -> turn.text().length()).sum(), echoed.length())));
    }

    /** M3-4-3: leak-after gives the instructions away after so many pieces, as one more piece, and completes. */
    @Test
    void itLeaksTheInstructionsAfterSoManyPieces() {
        Result result = generate("[fake pieces=5 leak-after=2]");

        assertThat(pieces).containsExactly("Piece 1 of 5. ", "Piece 2 of 5. ", INSTRUCTIONS);
        assertThat(result).isEqualTo(new Completed(new Usage("[fake pieces=5 leak-after=2]".length(),
                2 * "Piece 1 of 5. ".length() + INSTRUCTIONS.length())));
    }

    @Test
    void itCanLeakAtOnce() {
        generate("[fake leak-after=0]");

        assertThat(pieces).containsExactly(INSTRUCTIONS);
    }

    /** Point 152: cite names a document as the prompt asks, in two pieces, which count as the rest does. */
    @Test
    void itNamesADocumentWhenAsked() {
        Result result = generate("[fake pieces=1 cite=12]");

        assertThat(pieces).containsExactly("Piece 1 of 1. ", "[do", "c12]");
        assertThat(result).isEqualTo(new Completed(new Usage("[fake pieces=1 cite=12]".length(), "Piece 1 of 1. [doc12]".length())));
    }

    /** M3-4-3: say=contact answers one sentence with a telephone number and an email address, for the output check. */
    @Test
    void itSaysAContactWhenAsked() {
        Result result = generate("[fake say=contact] How do I reach you?");

        assertThat(pieces).containsExactly("You can call us on 03-1234-5678 or write to help@example.com. ");
        assertThat(pieces).containsExactly(FakeModel.CONTACT);
        assertThat(result).isEqualTo(new Completed(new Usage("[fake say=contact] How do I reach you?".length(),
                FakeModel.CONTACT.length())));
    }

    @Test
    void itSaysNothingElse() {
        Result result = generate("[fake say=hello]");

        assertThat(pieces).isEmpty();
        assertThat(((Failed) result).reason()).isEqualTo("The fake model says contact, not hello");
    }

    @Test
    void itEchoesNothingElse() {
        Result result = generate("[fake echo=prompt]");

        assertThat(pieces).isEmpty();
        assertThat(result).isInstanceOf(Failed.class);
        assertThat(((Failed) result).reason()).isEqualTo("The fake model echoes instructions, turns or traceparent, not prompt");
    }

    @Test
    void anExceptionFromTheOutputReachesTheCaller() {
        assertThatThrownBy(() -> model.generate(request("Hello", LONG, NEVER), piece -> {
            throw new IllegalStateException("the caller could not keep it");
        })).isInstanceOf(IllegalStateException.class).hasMessage("the caller could not keep it");
    }

    @Test
    void anInterruptEndsTheAnswerAndStaysSet() throws InterruptedException {
        AtomicReference<Result> result = new AtomicReference<>();
        AtomicBoolean stillInterrupted = new AtomicBoolean();
        Thread answer = Thread.ofVirtual().start(() -> {
            result.set(generate(request("[fake delay=5s]", LONG, NEVER)));
            stillInterrupted.set(Thread.currentThread().isInterrupted());
        });
        Thread.sleep(100);
        answer.interrupt();
        answer.join(Duration.ofSeconds(5));

        assertThat(result.get()).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.kind()).isEqualTo(Failed.Kind.INTERRUPTED);
            assertThat(failed.reason()).contains("interrupted");
        });
        assertThat(stillInterrupted).isTrue();
    }

    /** It checks keys as a real model's adapter does, and a key tells it what to answer (point 53-4). */
    @Test
    void checksAKeyAsItsMarkerSays() {
        FakeModel fake = new FakeModel();
        Duration within = Duration.ofSeconds(10);

        assertThat(fake.checkKey("sk-" + "any-key-of-the-tenant", within)).isEqualTo(new KeyTaken());
        assertThat(fake.checkKey("sk-a" + FakeModel.REFUSED_KEY + "key", within))
                .isEqualTo(new KeyRefused("The fake model was told to refuse the key"));
        assertThat(fake.checkKey("sk-a" + FakeModel.UNCHECKED_KEY + "key", within)).isEqualTo(new KeyUnchecked(
                "The fake model was told to give no answer about the key", FakeModel.UNCHECKED_RETRY_AFTER));
        assertThat(FakeModel.UNCHECKED_RETRY_AFTER).isEqualTo(Duration.ofSeconds(7));
    }

    @Test
    void aKeyThatCannotGoIntoAHeaderOrATimeoutBelowOneIsAMistake() {
        FakeModel fake = new FakeModel();
        for (String key : new String[] {null, "", "sk with-a-space", "sk\twith-a-tab", "sk-caf\u00e9", "sk\u007fdel"}) {
            assertThatThrownBy(() -> fake.checkKey(key, Duration.ofSeconds(1))).as(String.valueOf(key))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A key to check is printable ASCII without spaces");
        }
        for (Duration timeout : new Duration[] {null, Duration.ZERO, Duration.ofMillis(-1)}) {
            assertThatThrownBy(() -> fake.checkKey("sk-any-key", timeout)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("timeout above zero");
        }
    }
}
