package aie.core.gateway.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import aie.core.LogContext;
import aie.core.gateway.api.Embeddings.NoVectors;
import aie.core.gateway.api.Embeddings.Request;
import aie.core.gateway.api.Embeddings.Vectors;
import aie.core.gateway.api.Embeddings.Why;
import aie.core.gateway.api.ModelSpec;
import aie.core.metering.api.Budgets;
import aie.core.metering.api.Metering;
import aie.core.trust.api.Audit;
import aie.core.trust.api.CheckMode;
import aie.core.trust.api.Checks;
import aie.core.trust.api.DataClass;
import aie.ports.EmbeddingPort;
import aie.ports.ModelPort;
import aie.ports.TelemetryPort;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * Point 148: what makes vectors goes through what the gateway's other calls do, budget, masking, audit, metering and span,
 * with no message, end user or prompt.
 */
@ExtendWith(OutputCaptureExtension.class)
class RoutedEmbeddingsTest {

    private static final String MODEL = "openai/vectors";
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final List<float[]> VECTORS = List.of(new float[] {1, 0}, new float[] {0, 1});

    /** What happened, in order. */
    private final List<String> events = new ArrayList<>();
    private final List<EmbeddingPort.Request> calls = new ArrayList<>();
    private final List<List<String>> masked = new ArrayList<>();
    private final List<Audit.Entry> audited = new ArrayList<>();
    private final List<Audit.Content> contents = new ArrayList<>();
    private final List<Metering.Use> begun = new ArrayList<>();
    private final List<Metering.Use> metered = new ArrayList<>();
    private final RecordingTelemetry telemetry = new RecordingTelemetry();
    private Function<EmbeddingPort.Request, EmbeddingPort.Result> answer = request -> new EmbeddingPort.Embedded(VECTORS, 2_000_000);
    private Budgets.Standing standing = new Budgets.Standing(YearMonth.of(2026, 12), new BigDecimal("100"), false, BigDecimal.ZERO);
    private RuntimeException auditFails;
    private boolean insideTx;
    private Duration meteringTakes = Duration.ZERO;

    private final EmbeddingPort port = new EmbeddingPort() {
        @Override
        public int dimensions() {
            return 2;
        }

        @Override
        public Result embed(EmbeddingPort.Request request) {
            events.add("call");
            calls.add(request);
            return answer.apply(request);
        }
    };
    private final Checks checks = new Checks() {
        @Override
        public Input input(String task, String text) {
            throw new UnsupportedOperationException("No rule against prompt injection looks at a document");
        }

        @Override
        public String masked(String text) {
            events.add("mask");
            masked.add(List.of(text));
            return text.replace("090-1234-5678", "[phone]");
        }

        @Override
        public List<String> masked(List<String> texts) {
            masked.add(texts);
            return texts;
        }

        @Override
        public Output output(String task, CheckMode mode, String instructions) {
            throw new UnsupportedOperationException("The model writes nothing");
        }
    };
    private final Budgets budgets = new Budgets() {
        @Override
        public Standing standing(String tenantId) {
            events.add("budget of " + tenantId);
            return standing;
        }

        @Override
        public void set(String tenantId, BigDecimal monthlyLimit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Standing ownKeys(String tenantId, String applicationId) {
            throw new UnsupportedOperationException("The platform pays for all vectors (ADR-0006)");
        }

        @Override
        public SortedMap<String, Standing> ownKeysByApplication(String tenantId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setOwnKeys(String tenantId, String applicationId, BigDecimal monthlyLimit) {
            throw new UnsupportedOperationException();
        }
    };

    private final RoutedEmbeddings embeddings = new RoutedEmbeddings(new ModelSpec(MODEL, "openai", "vectors", "global", 30, false,
            DataClass.INTERNAL, Set.of(ModelSpec.Capability.EMBEDDING), new ModelSpec.Price(new BigDecimal("0.13"), BigDecimal.ZERO)),
            port, MINUTE, checks, (entry, content) -> {
                if (auditFails != null) {
                    throw auditFails;
                }
                events.add("audit " + entry.event().wireName());
                audited.add(entry);
                contents.add(content);
            }, estimate -> {
                events.add("begin");
                begun.add(estimate);
                return used -> {
                    LockSupport.parkNanos(meteringTakes.toNanos());
                    events.add("end");
                    metered.add(used);
                };
            }, budgets, telemetry, () -> insideTx);

    private static Request of(String... texts) {
        return new Request("ten_a", "app_a", DataClass.PUBLIC, Arrays.asList(texts), null);
    }

    private static EmbeddingPort.Failed failed(ModelPort.Failed.Kind kind) {
        return new EmbeddingPort.Failed(kind, "The service answered 500", 0);
    }

    @Test
    void theModelIsShownTheTextsMaskedOnceTheBudgetAllowsItAndTheAuditHasTheCall() {
        MDC.put(LogContext.REQUEST_ID, "job_1");
        try {
            assertThat(embeddings.embed(of("Open from nine", "Call 090-1234-5678"))).isInstanceOfSatisfying(Vectors.class,
                    made -> assertThat(made.vectors()).isEqualTo(VECTORS));
        } finally {
            MDC.remove(LogContext.REQUEST_ID);
        }

        assertThat(events).containsExactly("budget of ten_a", "mask", "mask", "audit model_called", "begin", "call", "end",
                "audit completed");
        assertThat(calls).singleElement().satisfies(call -> {
            assertThat(call.texts()).containsExactly("Open from nine", "Call [phone]");
            assertThat(call.timeout()).isEqualTo(MINUTE);
            assertThat(call.traceparent()).isEqualTo(telemetry.spans.getFirst().traceparent());
        });
        assertThat(audited).extracting(Audit.Entry::requestId, Audit.Entry::tenantId, Audit.Entry::applicationId,
                Audit.Entry::endUserId, Audit.Entry::conversationId, Audit.Entry::messageId, Audit.Entry::task, Audit.Entry::dataClass,
                Audit.Entry::model, Audit.Entry::prompt).containsOnly(tuple("job_1", "ten_a", "app_a", null, null, null,
                        "text_embedding", DataClass.PUBLIC, MODEL, null));
        assertThat(contents).containsOnly(Audit.Content.NONE);
        assertThat(begun).extracting(Metering.Use::inputTokens).containsExactly((long) "Open from nineCall [phone]".length());
        assertThat(metered).singleElement().satisfies(use -> {
            assertThat(use.messageId()).isNull();
            assertThat(use.requestId()).isEqualTo("job_1");
            assertThat(use.inputTokens()).isEqualTo(2_000_000);
            assertThat(use.outputTokens()).isZero();
            assertThat(use.cost()).isEqualByComparingTo("0.26");
            assertThat(use.paidBy()).isEqualTo(Metering.Payer.PLATFORM);
        });
        assertThat(telemetry.spans).singleElement().satisfies(span -> {
            assertThat(span.model).isEqualTo(MODEL);
            assertThat(span.ended).isTrue();
        });
        assertThat(telemetry.counted).singleElement().satisfies(call -> assertThat(call.task()).isEqualTo("text_embedding"));
    }

    @Test
    void theirSpaceIsTheModelAndTheLengthOfItsVectors() {
        assertThat(embeddings.space()).isEqualTo("openai/vectors/2");
        assertThat(embeddings.ceiling()).isEqualTo(DataClass.INTERNAL);
    }

    @Test
    void aTenantThatSpentItsBudgetGetsNoneAndNoModelIsAsked() {
        standing = new Budgets.Standing(YearMonth.of(2026, 12), BigDecimal.ONE, true, BigDecimal.ONE);

        assertThat(embeddings.embed(of("Open"))).isEqualTo(new NoVectors(Why.OVER_BUDGET));

        assertThat(events).containsExactly("budget of ten_a");
    }

    @Test
    void aFailedCallIsAuditedAndMeteredAndItsReasonIsLoggedWithoutTheTexts(CapturedOutput log) {
        answer = request -> new EmbeddingPort.Failed(ModelPort.Failed.Kind.TIMED_OUT, "No answer within a minute", 7);
        assertThat(embeddings.embed(of("Secret opening hours"))).isEqualTo(new NoVectors(Why.FAILED));
        answer = request -> failed(ModelPort.Failed.Kind.REJECTED);
        assertThat(embeddings.embed(of("Secret opening hours"))).isEqualTo(new NoVectors(Why.REJECTED));

        assertThat(audited).extracting(Audit.Entry::event).containsExactly(Audit.Event.MODEL_CALLED, Audit.Event.FAILED,
                Audit.Event.MODEL_CALLED, Audit.Event.FAILED);
        assertThat(metered).extracting(Metering.Use::inputTokens).containsExactly(7L, 0L);
        assertThat(telemetry.spans).allSatisfy(span -> assertThat(span.ended).isTrue());
        assertThat(log.getAll()).contains("TIMED_OUT (No answer within a minute)").doesNotContain("Secret");
    }

    /** Blueprint 9.4: what the audit does not have is not done. */
    @Test
    void withoutItsAuditEntryNoCallIsMade() {
        auditFails = new IllegalStateException("The database is gone");

        assertThatThrownBy(() -> embeddings.embed(of("Open"))).isSameAs(auditFails);

        assertThat(calls).isEmpty();
        assertThat(begun).isEmpty();
    }

    @Test
    void whileItsServiceIsDownTheModelIsNotAsked() {
        answer = request -> failed(ModelPort.Failed.Kind.MODEL_ERROR);
        for (int i = 0; i < Breakers.LEAST_CALLS; i++) {
            embeddings.embed(of("Open"));
        }
        assertThat(calls).hasSize(Breakers.LEAST_CALLS);
        int entries = audited.size();

        assertThat(embeddings.embed(of("Open"))).isEqualTo(new NoVectors(Why.FAILED));

        assertThat(calls).hasSize(Breakers.LEAST_CALLS);
        assertThat(audited).hasSize(entries);
    }

    /** Texts that the model will not take tell nothing of whether it is down. */
    @Test
    void textsItWouldNotTakeDoNotCountAsDown() {
        answer = request -> failed(ModelPort.Failed.Kind.REJECTED);
        for (int i = 0; i < Breakers.LEAST_CALLS + 5; i++) {
            embeddings.embed(of("Open"));
        }

        assertThat(calls).hasSize(Breakers.LEAST_CALLS + 5);
    }

    /**
     * All calls go with one key, and there is no other model to go to. So a limit that was reached or a key that is refused
     * ends every call, and the thousands of documents that may wait do not each ask, and leave their entries, for that.
     */
    @ParameterizedTest
    @EnumSource(value = ModelPort.Failed.Kind.class, names = {"RATE_LIMITED", "KEY_REFUSED"})
    void whileItsServiceTakesNoCallsTheModelIsNotAsked(ModelPort.Failed.Kind kind) {
        answer = request -> failed(kind);
        for (int i = 0; i < Breakers.LEAST_CALLS + 5; i++) {
            assertThat(embeddings.embed(of("Open"))).isEqualTo(new NoVectors(Why.FAILED));
        }

        assertThat(calls).hasSize(Breakers.LEAST_CALLS);
    }

    /** A search has less time than a document that is taken in, and nobody has more than the region's pack gives. */
    @Test
    void aCallerMayGiveLessTimeThanThePackButNotMore() {
        embeddings.embed(new Request("ten_a", "app_a", DataClass.PUBLIC, List.of("Open"), Duration.ofSeconds(2)));
        embeddings.embed(new Request("ten_a", "app_a", DataClass.PUBLIC, List.of("Open"), Duration.ofHours(1)));

        assertThat(calls).extracting(EmbeddingPort.Request::timeout).containsExactly(Duration.ofSeconds(2), MINUTE);
    }

    /** Zero would be no limit at all to some clients, so a caller whose time is up gets none, and nothing is spent. */
    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT0.0005S", "PT-1S"})
    void aCallerWithoutTimeLeftGetsNoneAndNoModelIsAsked(Duration left) {
        assertThat(embeddings.embed(new Request("ten_a", "app_a", DataClass.PUBLIC, List.of("Open"), left)))
                .isEqualTo(new NoVectors(Why.FAILED));

        assertThat(events).isEmpty();
    }

    /** A text's vector would otherwise depend on the texts it came with: the masking looks at so many numbers at once. */
    @Test
    void eachTextIsMaskedByItself() {
        embeddings.embed(of("Open", "Closed"));

        assertThat(masked).containsExactly(List.of("Open"), List.of("Closed"));
    }

    /** The time that the metering's database takes is no model's. */
    @Test
    void theTimeCountedIsTheModelsAlone() {
        meteringTakes = Duration.ofMillis(400);

        embeddings.embed(of("Open"));

        assertThat(telemetry.counted).singleElement().satisfies(call -> {
            assertThat(call.duration()).isLessThan(Duration.ofMillis(400));
            assertThat(call.operation()).isEqualTo(TelemetryPort.Operation.EMBEDDINGS);
        });
        assertThat(telemetry.spans).singleElement()
                .satisfies(span -> assertThat(span.operation).isEqualTo(TelemetryPort.Operation.EMBEDDINGS));
    }

    @Test
    void noModelIsCalledInsideATransaction() {
        insideTx = true;

        assertThatThrownBy(() -> embeddings.embed(of("Open"))).isInstanceOf(IllegalStateException.class).hasMessageContaining("A-14");

        assertThat(events).isEmpty();
    }

    @Test
    void aRequestThatDoesNotFitIsRefusedBeforeAnythingIsDone() {
        assertThatThrownBy(() -> embeddings.embed(new Request("ten_a", "app_a", DataClass.PERSONAL, List.of("Open"), null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("takes no personal data, only up to internal");
        for (List<String> texts : List.of(List.<String>of(), Arrays.asList("Open", null), List.of("Open", " "),
                Collections.nCopies(129, "Open"))) {
            assertThatThrownBy(() -> embeddings.embed(new Request("ten_a", "app_a", DataClass.PUBLIC, texts, null)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> embeddings.embed(new Request(null, "app_a", DataClass.PUBLIC, List.of("Open"), null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> embeddings.embed(new Request("ten_a", null, DataClass.PUBLIC, List.of("Open"), null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> embeddings.embed(new Request("ten_a", "app_a", null, List.of("Open"), null)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(events).isEmpty();
    }

    @Test
    void anAdapterThatThrowsEndsTheSpanAndTheFailureGoesOn() {
        IllegalStateException broken = new IllegalStateException("A mistake of the adapter");
        answer = request -> {
            throw broken;
        };

        assertThatThrownBy(() -> embeddings.embed(of("Open"))).isSameAs(broken);

        assertThat(telemetry.spans).singleElement().satisfies(span -> assertThat(span.ended).isTrue());
        assertThat(metered).as("its use stays open, as nobody knows what it came to").isEmpty();
    }
}
