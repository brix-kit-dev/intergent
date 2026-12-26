package aie.adapters.modelanthropic;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.modelanthropic.AnthropicModel.Options;
import aie.adapters.modelanthropic.FakeAnthropic.Script;
import aie.ports.ModelPort.Completed;
import aie.ports.ModelPort.Request;
import aie.ports.ModelPort.Role;
import aie.ports.ModelPort.Turn;
import aie.ports.ModelPort.Usage;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A new adapter has read its first events already, so the first answer does not wait for the library's cold start: its
 * first event loads Kotlin's reflection, which takes seconds (V-4). It runs in a JVM of its own, as Surefire gives each
 * test class here, since the library is only cold once per JVM. The vocabulary that an estimate counts by takes nearly a
 * second to load (point 122), and the gateway estimates before every call.
 */
class WarmUpTest {

    @Test
    void theFirstCallTakesFarLessThanBuildingTheAdapter() throws Exception {
        try (FakeAnthropic api = new FakeAnthropic()) {
            api.then(Script.stream("ok").usage(1, 1, 1));
            Request request = new Request("local/claude-test", "Be brief.", List.of(new Turn(Role.USER, "Hi")),
                    Duration.ofSeconds(30), () -> false, null);

            long started = System.nanoTime();
            try (AnthropicModel model = new AnthropicModel("local/claude-test", api.baseUrl(), "test-key",
                    new Options(16L, null))) {
                Duration build = Duration.ofNanos(System.nanoTime() - started);
                long estimated = System.nanoTime();
                assertThat(model.estimatedInput(request.instructions(), request.turns())).isPositive();
                Duration firstEstimate = Duration.ofNanos(System.nanoTime() - estimated);
                long asked = System.nanoTime();
                assertThat(model.generate(request, piece -> { })).isEqualTo(new Completed(new Usage(1, 1)));
                Duration firstCall = Duration.ofNanos(System.nanoTime() - asked);

                assertThat(firstEstimate.multipliedBy(20)).as("the first estimate against building, %s", build)
                        .isLessThan(build);
                assertThat(firstCall.multipliedBy(2)).as("the first call against building, %s", build).isLessThan(build);
            }
        }
    }
}
