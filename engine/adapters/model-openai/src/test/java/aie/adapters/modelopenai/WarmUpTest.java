package aie.adapters.modelopenai;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.modelopenai.FakeOpenAi.Script;
import aie.adapters.modelopenai.OpenAiModel.Options;
import aie.ports.ModelPort.Completed;
import aie.ports.ModelPort.Request;
import aie.ports.ModelPort.Role;
import aie.ports.ModelPort.Turn;
import aie.ports.ModelPort.Usage;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A new adapter has read its first chunk already, so the first answer does not wait for the library's cold start: its
 * first chunk loads Kotlin's reflection, which takes seconds (V-4). It runs in a JVM of its own, as Surefire gives each
 * test class here, since the library is only cold once per JVM. On this machine the build took 4 to 7 seconds and the
 * first call under one; without the warm-up, the build took 1 to 4 seconds and the first call 4 to 6. The vocabulary that
 * an estimate counts by takes nearly a second to load (point 122), and the gateway estimates before every call.
 */
class WarmUpTest {

    @Test
    void theFirstCallTakesFarLessThanBuildingTheAdapter() throws Exception {
        try (FakeOpenAi api = new FakeOpenAi()) {
            api.then(Script.stream("ok").usage(1, 1));
            Request request = new Request("local/gpt-test", "Be brief.", List.of(new Turn(Role.USER, "Hi")),
                    Duration.ofSeconds(30), () -> false, null);

            long started = System.nanoTime();
            try (OpenAiModel model = new OpenAiModel("local/gpt-test", api.baseUrl(), "test-key", Options.NONE)) {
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
