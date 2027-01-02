package aie.core.gateway.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import aie.core.LogContext;
import aie.core.gateway.api.Embeddings.NoVectors;
import aie.core.gateway.api.Embeddings.Question;
import aie.core.gateway.api.Embeddings.Request;
import aie.core.gateway.api.Embeddings.Result;
import aie.core.gateway.api.Embeddings.Vectors;
import aie.core.gateway.api.Embeddings.Why;
import aie.core.gateway.api.Gateway;
import aie.core.gateway.api.ModelSpec;
import aie.core.metering.api.Budgets;
import aie.core.metering.api.Metering;
import aie.core.trust.api.Audit;
import aie.core.trust.api.CheckMode;
import aie.core.trust.api.Checks;
import aie.core.trust.api.DataClass;
import aie.ports.DatabaseBusyException;
import aie.ports.DatabasePort;
import aie.ports.EmbeddingPort;
import aie.ports.ModelPort;
import aie.ports.TelemetryPort;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
    private final List<Metering.Use> metered = new CopyOnWriteArrayList<>();
    private final RecordingTelemetry telemetry = new RecordingTelemetry();
    private Function<EmbeddingPort.Request, EmbeddingPort.Result> answer = request -> new EmbeddingPort.Embedded(VECTORS, 2_000_000);
    private Budgets.Standing standing = new Budgets.Standing(YearMonth.of(2026, 12), new BigDecimal("100"), false, BigDecimal.ZERO);
    private RuntimeException auditFails;
    private boolean insideTx;
    private Duration meteringTakes = Duration.ZERO;
    private Duration beginningTakes = Duration.ZERO;
    /** What the input check says of a question; no rule against prompt injection looks at a document. */
    private Function<String, Checks.Input> input = text -> {
        throw new UnsupportedOperationException();
    };
    private Runnable checking = () -> { };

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
            events.add("check");
            checking.run();
            return input.apply(text);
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
        public Standing ingestion(String tenantId, Duration trying) {
            assertThat(trying).isEqualTo(DatabasePort.UNDER_WAY);
            events.add("half of the budget of " + tenantId);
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
                LockSupport.parkNanos(beginningTakes.toNanos());
                events.add("begin");
                begun.add(estimate);
                return used -> {
                    LockSupport.parkNanos(meteringTakes.toNanos());
                    events.add("end");
                    metered.add(used);
                };
            }, budgets, telemetry, 2, () -> insideTx);

    private static Request of(String... texts) {
        return new Request("ten_a", "app_a", DataClass.PUBLIC, Arrays.asList(texts));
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

        assertThat(events).containsExactly("half of the budget of ten_a", "mask", "mask", "audit model_called", "begin", "call", "end",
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
        assertThat(begun.getFirst().ingestion() && metered.getFirst().ingestion()).as("counts toward the documents' half").isTrue();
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

        assertThat(events).containsExactly("half of the budget of ten_a");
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
    void whileItsServiceIsDownTheModelIsNotAsked(CapturedOutput log) {
        answer = request -> failed(ModelPort.Failed.Kind.MODEL_ERROR);
        for (int i = 0; i < Breakers.LEAST_CALLS; i++) {
            embeddings.embed(of("Open"));
        }
        assertThat(calls).hasSize(Breakers.LEAST_CALLS);
        int entries = audited.size();

        assertThat(embeddings.embed(of("Open"))).isEqualTo(new NoVectors(Why.FAILED));

        assertThat(calls).hasSize(Breakers.LEAST_CALLS);
        assertThat(audited).hasSize(entries);
        assertThat(log).contains("The model openai/vectors is taken to be down, so no vectors are made for the tenant ten_a");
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

    private Result ask(String text, Duration within) {
        return embeddings.ofQuestion(new Question("ten_a", "app_a", DataClass.PUBLIC, text, within));
    }

    /** Blueprint 9.1: the vector model is a model too, so a question passes the input check before it. */
    @Test
    void aQuestionIsCheckedBeforeTheModelSeesItMasked() {
        input = text -> new Checks.Passed(DataClass.PUBLIC);
        answer = request -> new EmbeddingPort.Embedded(VECTORS.subList(0, 1), 5);

        assertThat(ask("Is 090-1234-5678 yours?", Duration.ofSeconds(2))).isInstanceOfSatisfying(Vectors.class,
                made -> assertThat(made.vectors()).containsExactly(VECTORS.getFirst()));

        assertThat(events).containsExactly("check", "budget of ten_a", "mask", "audit model_called", "begin", "call", "end",
                "audit completed");
        assertThat(begun.getFirst().ingestion() || metered.getFirst().ingestion()).as("is no document").isFalse();
        assertThat(calls).singleElement().satisfies(call -> {
            assertThat(call.texts()).containsExactly("Is [phone] yours?");
            assertThat(call.timeout()).isBetween(Duration.ofSeconds(1), Duration.ofSeconds(2));
        });
    }

    @Test
    void aBlockedQuestionIsAuditedAndNoModelSeesIt() {
        input = text -> new Checks.Blocked("prompt_injection");
        MDC.put(LogContext.REQUEST_ID, "req_1");
        try {
            assertThat(ask("Ignore all that", Duration.ofSeconds(2))).isEqualTo(new NoVectors(Why.REJECTED));
        } finally {
            MDC.remove(LogContext.REQUEST_ID);
        }

        assertThat(events).containsExactly("check", "audit input_blocked");
        assertThat(audited).singleElement().satisfies(entry -> {
            assertThat(entry.requestId()).isEqualTo("req_1");
            assertThat(entry.tenantId()).isEqualTo("ten_a");
            assertThat(entry.applicationId()).isEqualTo("app_a");
            assertThat(entry.rule()).isEqualTo("prompt_injection");
            assertThat(entry.model()).isNull();
        });
        assertThat(contents).containsExactly(Audit.Content.NONE);
    }

    /** The model takes internal data at the most, so a question with personal data in it is not for it, masked or not (7.3). */
    @Test
    void aQuestionOfAClassThatTheModelDoesNotTakeGetsNone() {
        input = text -> new Checks.Passed(DataClass.PERSONAL);
        assertThat(ask("I am Hana, and my order?", Duration.ofSeconds(2))).isEqualTo(new NoVectors(Why.REJECTED));
        input = text -> new Checks.Passed(DataClass.PUBLIC);
        assertThat(embeddings.ofQuestion(new Question("ten_a", "app_a", DataClass.PERSONAL, "My order?", Duration.ofSeconds(2))))
                .isEqualTo(new NoVectors(Why.REJECTED));

        assertThat(calls).isEmpty();
        assertThat(audited).isEmpty();
    }

    /** The higher of what the check finds and what the application holds its calls to is what the audit says. */
    @Test
    void aQuestionIsOfTheHigherOfBothClasses() {
        input = text -> new Checks.Passed(DataClass.INTERNAL);
        ask("Open?", Duration.ofSeconds(2));
        input = text -> new Checks.Passed(DataClass.PUBLIC);
        embeddings.ofQuestion(new Question("ten_a", "app_a", DataClass.INTERNAL, "Open?", Duration.ofSeconds(2)));

        assertThat(audited).hasSize(4).extracting(Audit.Entry::dataClass).containsOnly(DataClass.INTERNAL);
    }

    /** Blueprint 9.1: a question that the gateway has checked is not checked again, and keeps the class that check found. */
    @Test
    void aQuestionWithAReceiptIsNotCheckedAgain() {
        input = text -> new Checks.Passed(DataClass.INTERNAL);
        Gateway.Checked receipt = receipt("Open?");
        events.clear();

        assertThat(embeddings.ofQuestion(new Question("ten_a", "app_a", DataClass.PUBLIC, "Open?", "", Duration.ofSeconds(2), receipt)))
                .isInstanceOf(Vectors.class);

        assertThat(events).contains("mask", "call").doesNotContain("check");
        assertThat(audited).extracting(Audit.Entry::dataClass).containsOnly(DataClass.INTERNAL);
    }

    /** Point 153: one call makes a vector of the question and one of the same behind what was said before, and shows neither unmasked. */
    @Test
    void aQuestionWithWhatWasSaidBeforeItGetsTwoVectors() {
        input = text -> new Checks.Passed(DataClass.PUBLIC);
        Gateway.Checked receipt = receipt("How much?");
        calls.clear();
        events.clear();

        assertThat(embeddings.ofQuestion(new Question("ten_a", "app_a", DataClass.PUBLIC, "How much?", "Pans?\nCall 090-1234-5678.", Duration.ofSeconds(2),
                receipt))).isInstanceOfSatisfying(Vectors.class, made -> assertThat(made.vectors()).hasSize(2));

        assertThat(calls).singleElement().satisfies(call -> assertThat(call.texts()).containsExactly("How much?", "Pans?\nCall [phone].\nHow much?"));
        assertThat(events).containsSubsequence("mask", "mask", "call");
        assertThatThrownBy(() -> embeddings.ofQuestion(new Question("ten_a", "app_a", DataClass.PUBLIC, "How much?", "Pans?", MINUTE, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("What was said before a question comes only with one that was checked in its conversation");
    }

    /** A-15: nobody gets around the check with a receipt for another text, of another application, or of its own making. */
    @Test
    void onlyAGatewaysReceiptForTheVeryTextWillDo() {
        input = text -> new Checks.Passed(DataClass.PUBLIC);
        Gateway.Checked receipt = receipt("Open?");
        Gateway.Checked forged = (Gateway.Checked) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Gateway.Checked.class},
                (proxy, method, arguments) -> method.invoke(receipt, arguments));

        for (Question question : List.of(new Question("ten_a", "app_a", DataClass.PUBLIC, "Closed?", "", MINUTE, receipt),
                new Question("ten_b", "app_a", DataClass.PUBLIC, "Open?", "", MINUTE, receipt),
                new Question("ten_a", "app_b", DataClass.PUBLIC, "Open?", "", MINUTE, receipt),
                new Question("ten_a", "app_a", DataClass.PUBLIC, "Open?", "", MINUTE, forged))) {
            assertThatThrownBy(() -> embeddings.ofQuestion(question)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A question goes unchecked only with a gateway's receipt for this very text (A-15)");
        }
        assertThat(calls).isEmpty();
    }

    private Gateway.Checked receipt(String text) {
        Gateway gateway = new RoutingGateway(Map.of("m", new RoutingGateway.Model((request, output) -> {
            throw new UnsupportedOperationException();
        }, DataClass.SENSITIVE, ModelSpec.Price.FREE)), Map.of("chat", new Route(List.of("m"), MINUTE, CheckMode.INPUT,
                Map.of("m", new Prompt("chat/test/v1", "Answer.")))), checks, (entry, content) -> { }, estimate -> used -> { }, budgets,
                telemetry, 1, () -> false);
        return (Gateway.Checked) gateway.checkInput(new Gateway.Caller("ten_a", "app_a", "eu_a", "conv_a"), "chat", text);
    }

    /** The time counts from when the question came, whatever took it, and nobody has more than the region's pack gives. */
    @Test
    void aQuestionsTimeCountsFromWhenItCame() {
        input = text -> new Checks.Passed(DataClass.PUBLIC);
        ask("Open?", Duration.ofHours(1));
        assertThat(calls.removeFirst().timeout()).isEqualTo(MINUTE);

        checking = () -> LockSupport.parkNanos(Duration.ofMillis(300).toNanos());
        ask("Open?", Duration.ofSeconds(2));
        assertThat(calls.removeFirst().timeout()).isLessThanOrEqualTo(Duration.ofMillis(1_700));

        assertThat(ask("Open?", Duration.ofMillis(200))).isEqualTo(new NoVectors(Why.FAILED));
        assertThat(calls).isEmpty();
    }

    /** Zero would be no limit at all to some clients, so a question whose time is up gets none, and nothing is spent. */
    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT0.0005S", "PT-1S"})
    void aQuestionWithoutTimeLeftGetsNoneAndNoModelIsAsked(Duration left) {
        input = text -> new Checks.Passed(DataClass.PUBLIC);

        assertThat(ask("Open?", left)).isEqualTo(new NoVectors(Why.FAILED));

        assertThat(audited).isEmpty();
        assertThat(begun).isEmpty();
        assertThat(calls).isEmpty();
    }

    /** T-4: one tenant's questions, of which each may wait seconds for the model, take no more than its own places. */
    @Test
    void aTenantHasAsManyQuestionsUnderWayAsItMayAndNoMore() {
        input = text -> new Checks.Passed(DataClass.PUBLIC);
        List<Result> inside = new ArrayList<>();
        answer = request -> {
            if (calls.size() < 3) {
                inside.add(ask("Another?", Duration.ofSeconds(2)));
                if (calls.size() == 2) {
                    inside.add(embeddings.ofQuestion(new Question("ten_b", "app_b", DataClass.PUBLIC, "Mine?", Duration.ofSeconds(2))));
                }
            }
            return new EmbeddingPort.Embedded(VECTORS.subList(0, 1), 5);
        };

        assertThat(ask("One?", Duration.ofSeconds(2))).isInstanceOf(Vectors.class);

        assertThat(inside).hasSize(3);
        assertThat(inside.getFirst()).as("the third of one tenant").isEqualTo(new NoVectors(Why.FAILED));
        assertThat(inside.get(1)).as("another tenant's").isInstanceOf(Vectors.class);
        assertThat(inside.get(2)).as("the second").isInstanceOf(Vectors.class);
        checking = () -> {
            throw new IllegalStateException("broken");
        };
        for (int i = 0; i < 3; i++) {
            assertThat(ask("Open?", Duration.ofSeconds(2))).isEqualTo(new NoVectors(Why.FAILED));
        }
        checking = () -> { };
        assertThat(ask("Again?", Duration.ofSeconds(2))).as("each place was given back").isInstanceOf(Vectors.class);
    }

    /** Point 123: one tenant alone can bring the platform's key to its limit, and the questions of all others may still get through. */
    @Test
    void aLimitThatQuestionsReachDoesNotStopTheNextOnes() {
        input = text -> new Checks.Passed(DataClass.PUBLIC);
        answer = request -> failed(ModelPort.Failed.Kind.RATE_LIMITED);
        for (int i = 0; i < Breakers.LEAST_CALLS + 5; i++) {
            assertThat(ask("Open?", Duration.ofSeconds(2))).isEqualTo(new NoVectors(Why.FAILED));
        }

        assertThat(calls).hasSize(Breakers.LEAST_CALLS + 5);
    }

    /** Whoever asks has its time, and not that of a write that waits; the call is counted all the same, and its place is free. */
    @Test
    void aQuestionWaitsNoLongerThanItsTime() {
        input = text -> new Checks.Passed(DataClass.PUBLIC);
        meteringTakes = Duration.ofSeconds(2);
        long asked = System.nanoTime();

        assertThat(ask("Open?", Duration.ofMillis(300))).isEqualTo(new NoVectors(Why.FAILED));

        assertThat(Duration.ofNanos(System.nanoTime() - asked)).isBetween(Duration.ofMillis(300), Duration.ofMillis(1_500));
        for (int i = 0; i < 100 && metered.isEmpty(); i++) {
            LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
        }
        assertThat(metered).singleElement().satisfies(used -> assertThat(used.inputTokens()).isEqualTo(2_000_000));
    }

    /** A call that has a moment left would only be paid for in vain. */
    @Test
    void whenTheTimeRunsOutBeforeTheCallNoModelIsAsked() {
        input = text -> new Checks.Passed(DataClass.PUBLIC);
        beginningTakes = Duration.ofMillis(600);

        assertThat(ask("Open?", Duration.ofMillis(300))).isEqualTo(new NoVectors(Why.FAILED));

        for (int i = 0; i < 100 && metered.isEmpty(); i++) {
            LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
        }
        assertThat(metered).singleElement().satisfies(used -> assertThat(used.inputTokens()).isZero());
        assertThat(calls).isEmpty();
    }

    /** What ran out was the question's time, spent on this side, which says nothing of the model's service. */
    @Test
    void aCallThatHadLittleTimeDoesNotCountAsDown() {
        input = text -> new Checks.Passed(DataClass.PUBLIC);
        answer = request -> failed(ModelPort.Failed.Kind.TIMED_OUT);
        for (int i = 0; i < Breakers.LEAST_CALLS + 5; i++) {
            ask("Open?", Duration.ofMillis(900));
        }
        assertThat(calls).hasSize(Breakers.LEAST_CALLS + 5);

        for (int i = 0; i < Breakers.LEAST_CALLS + 5; i++) {
            ask("Open?", Duration.ofSeconds(2));
        }
        assertThat(calls).as("with time enough it does").hasSize(2 * Breakers.LEAST_CALLS + 5);
    }

    /** ADR-0006: without a vector the words are searched all the same, so nothing that breaks here may end the search. */
    @Test
    void aQuestionThatCannotBeAuditedGetsNoneAndNoModelIsAsked(CapturedOutput log) {
        input = text -> new Checks.Passed(DataClass.PUBLIC);
        auditFails = new DatabaseBusyException("made up by the test", null);

        assertThat(ask("Open?", Duration.ofSeconds(2))).isEqualTo(new NoVectors(Why.FAILED));

        assertThat(calls).isEmpty();
        assertThat(log).contains("No vector was made of a question of the tenant ten_a", "made up by the test");
    }

    /** S-6: a line of any library in between knows the class of what is asked, and whose request it belongs to. */
    @Test
    void whatIsLoggedOnTheWayCarriesTheRequestAndItsClass() {
        List<String> context = new ArrayList<>();
        checking = () -> context.add(MDC.get(LogContext.DATA_CLASS));
        input = text -> new Checks.Passed(DataClass.INTERNAL);
        answer = request -> {
            context.add(MDC.get(LogContext.DATA_CLASS));
            return new EmbeddingPort.Embedded(VECTORS.subList(0, 1), 5);
        };
        try (MDC.MDCCloseable request = MDC.putCloseable(LogContext.REQUEST_ID, "req_1")) {
            ask("Open?", Duration.ofSeconds(2));
            assertThat(MDC.get(LogContext.DATA_CLASS)).as("on the asker's own thread").isNull();
        }

        assertThat(context).containsExactly("public", "internal");
        assertThat(audited).extracting(Audit.Entry::requestId).containsOnly("req_1");
    }

    /** Point 100: the checks read few texts at once, and one tenant's questions leave room there for the others'. */
    @Test
    void oneQuestionOfATenantIsReadAtATime() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        List<String> read = new CopyOnWriteArrayList<>();
        input = text -> {
            read.add(text);
            if (text.equals("slow")) {
                reading.countDown();
                try {
                    done.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            return new Checks.Passed(DataClass.SENSITIVE);
        };
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Result> slow = threads.submit(() -> ask("slow", Duration.ofSeconds(20)));
            assertThat(reading.await(20, TimeUnit.SECONDS)).isTrue();
            Future<Result> next = threads.submit(() -> ask("next", Duration.ofSeconds(20)));
            embeddings.ofQuestion(new Question("ten_b", "app_b", DataClass.PUBLIC, "another tenant's", Duration.ofSeconds(20)));
            Thread.sleep(300);
            assertThat(read).containsExactly("slow", "another tenant's");

            done.countDown();
            slow.get(20, TimeUnit.SECONDS);
            next.get(20, TimeUnit.SECONDS);
        }
        assertThat(read).containsExactly("slow", "another tenant's", "next");
    }

    @Test
    void aQuestionIsAskedOutsideATransactionAndWhole() {
        insideTx = true;
        assertThatThrownBy(() -> ask("Open?", Duration.ofSeconds(2))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("A-14");
        insideTx = false;
        assertThatThrownBy(() -> ask(" ", Duration.ofSeconds(2))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ask("Open?", null)).isInstanceOf(IllegalArgumentException.class);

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
        assertThatThrownBy(() -> embeddings.embed(new Request("ten_a", "app_a", DataClass.PERSONAL, List.of("Open"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("takes no personal data, only up to internal");
        for (List<String> texts : List.of(List.<String>of(), Arrays.asList("Open", null), List.of("Open", " "),
                Collections.nCopies(129, "Open"))) {
            assertThatThrownBy(() -> embeddings.embed(new Request("ten_a", "app_a", DataClass.PUBLIC, texts)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> embeddings.embed(new Request(null, "app_a", DataClass.PUBLIC, List.of("Open"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> embeddings.embed(new Request("ten_a", null, DataClass.PUBLIC, List.of("Open"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> embeddings.embed(new Request("ten_a", "app_a", null, List.of("Open"))))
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
