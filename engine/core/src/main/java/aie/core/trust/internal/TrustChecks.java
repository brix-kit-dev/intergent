package aie.core.trust.internal;

import aie.core.trust.api.CheckMode;
import aie.core.trust.api.Checks;
import aie.core.trust.api.DataClass;
import aie.ports.ModerationPort;
import aie.ports.RedactionPort;
import aie.ports.RedactionPort.Likelihood;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * {@link Checks} through {@link ModerationPort} and {@link RedactionPort} (blueprint 9.1). The input check is the
 * moderation's verdict on the text on its way in (M3-4-1): a text it blocks is blocked by the port's rule. A text that
 * passes and holds personal data calls for the personal class at least (M3-4-2). What a model is shown is masked by the
 * redaction. An answer is held by its route's check mode, checked unit by unit and let out masked (M3-4-3), see
 * {@link HeldOutput}.
 *
 * <p>Whether some digits are a telephone's number or an order's, a text often does not tell (point 117). A model is shown
 * neither. The personal class takes a number that is likely a telephone's, since a task whose models may not see that class
 * refuses the whole text, and whoever only asks for an order could go no further.
 *
 * <p>What end users say is checked and masked by half of the processors at most, one text, or one history, at a time each
 * (point 100). A text may be 32,000 characters long, and a history has 50 of them; to read one computes for some tens of
 * milliseconds, a few hundred when it is made to be slow, and a virtual thread that computes keeps its processor until it is
 * done. So however much there is to read, the other half of the processors goes on with everything else. The gateway gives
 * each tenant one text to read at a time, so with two of these processors, on a machine with four, no tenant's texts keep
 * all others waiting.
 */
public final class TrustChecks implements Checks {

    private final ModerationPort moderation;
    private final RedactionPort redaction;
    /** The stretches of each prompt an answer may not repeat, worked out once, since a region pack has a few prompts. */
    private final Map<String, Set<String>> stretches;
    /**
     * Fair, so that a text waits its turn, however many others keep coming. All checks of the process share it: the gateway has
     * its own, and so has what makes vectors (point 149).
     */
    private static final Semaphore PROCESSORS = new Semaphore(Math.max(1, Runtime.getRuntime().availableProcessors() / 2), true);

    public TrustChecks(ModerationPort moderation, RedactionPort redaction) {
        this(moderation, redaction, new ConcurrentHashMap<>());
    }

    private TrustChecks(ModerationPort moderation, RedactionPort redaction, Map<String, Set<String>> stretches) {
        this.stretches = stretches;
        this.moderation = Objects.requireNonNull(moderation, "The trust layer checks through a moderation port");
        this.redaction = Objects.requireNonNull(redaction, "The trust layer masks personal data through a redaction port");
    }

    /**
     * A blocked verdict that names no rule, or no verdict at all, is the adapter's mistake. It fails the check with an
     * exception, so the text is neither stored nor sent. So does a redaction that gives no answer.
     */
    @Override
    public Input input(String task, String text) {
        if (task == null || text == null) {
            throw new IllegalArgumentException("The input check needs the task and the text");
        }
        return read(() -> switch (moderation.moderate(new ModerationPort.Content(ModerationPort.Direction.INPUT, text))) {
            case ModerationPort.Allowed allowed ->
                    new Passed(redaction.redact(text, Likelihood.LIKELY).found().isEmpty() ? DataClass.PUBLIC : DataClass.PERSONAL);
            case ModerationPort.Blocked blocked -> new Blocked(blocked.rule());
        });
    }

    @Override
    public String masked(String text) {
        if (text == null) {
            throw new IllegalArgumentException("Only a text can be masked");
        }
        return masked(List.of(text)).getFirst();
    }

    /** An identifier in an address often looks like a telephone number, so only what is likely one counts. */
    @Override
    public boolean holdPersonalData(List<String> texts) {
        if (texts == null || texts.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("Only a text can hold personal data");
        }
        return read(() -> texts.stream().anyMatch(text -> !redaction.redact(text, Likelihood.LIKELY).found().isEmpty()));
    }

    @Override
    public List<String> masked(List<String> texts) {
        if (texts == null || texts.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("Only a text can be masked");
        }
        return read(() -> redaction.redact(texts, Likelihood.POSSIBLE).stream()
                .map(redacted -> Objects.requireNonNull(redacted.text(), "The redaction gave no text"))
                .toList());
    }

    @Override
    public Checks knowing(List<String> published) {
        return published.isEmpty() ? this : read(() -> new TrustChecks(moderation, redaction.knowing(published), stretches));
    }

    /** Reads once a processor is free for it. An adapter that calls a service instead would need none. */
    private <T> T read(Supplier<T> reading) {
        PROCESSORS.acquireUninterruptibly();
        try {
            return reading.get();
        } finally {
            PROCESSORS.release();
        }
    }

    /** With the input check alone, every piece goes out as it came, unchecked and unmasked (blueprint 9.2). */
    @Override
    public Output output(String task, CheckMode mode, String instructions) {
        if (task == null || mode == null || instructions == null) {
            throw new IllegalArgumentException("The output check needs the task, its check mode and the instructions");
        }
        if (mode == CheckMode.INPUT) {
            return new Output() {
                @Override
                public Verdict piece(String piece) {
                    return new Release(piece);
                }

                @Override
                public Verdict end() {
                    return new Release("");
                }
            };
        }
        return new HeldOutput(mode, stretches.computeIfAbsent(instructions, HeldOutput::stretches), moderation, redaction);
    }
}
