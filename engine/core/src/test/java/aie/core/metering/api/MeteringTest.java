package aie.core.metering.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class MeteringTest {

    private static Metering.Use use(String tenant, String application, String message, String task, String model, long in, long out,
            BigDecimal cost) {
        return use(tenant, application, message, task, model, in, out, cost, Metering.Payer.PLATFORM);
    }

    private static Metering.Use use(String tenant, String application, String message, String task, String model, long in, long out,
            BigDecimal cost, Metering.Payer paidBy) {
        return new Metering.Use("req_1", tenant, application, message, task, model, in, out, cost, paidBy);
    }

    /**
     * M3-6-1: a use names what was called, for which tenant, and who pays for it (point 53-5-3-1); a call no request made
     * has no request ID, and one that wrote no message names none (point 148).
     */
    @Test
    void aUseNamesWhatWasCalledAndWhoPays() {
        Metering.Use use = new Metering.Use(null, "ten_a", "app_a", "msg_a", "chat", "m", 5, 2, new BigDecimal("0.000045"),
                Metering.Payer.TENANT);

        assertThat(use.requestId()).isNull();
        assertThat(use("ten_a", "app_a", null, "vectors", "m", 5, 0, BigDecimal.ZERO).messageId()).isNull();
        assertThat(use.cost()).isEqualByComparingTo("0.000045");
        assertThat(use.paidBy()).isEqualTo(Metering.Payer.TENANT);
        for (Runnable missing : List.<Runnable>of(() -> use(null, "app_a", "msg_a", "chat", "m", 0, 0, BigDecimal.ZERO),
                () -> use("ten_a", null, "msg_a", "chat", "m", 0, 0, BigDecimal.ZERO),
                () -> use("ten_a", "app_a", "msg_a", null, "m", 0, 0, BigDecimal.ZERO),
                () -> use("ten_a", "app_a", "msg_a", "chat", null, 0, 0, BigDecimal.ZERO),
                () -> use("ten_a", "app_a", "msg_a", "chat", "m", 0, 0, null),
                () -> use("ten_a", "app_a", "msg_a", "chat", "m", 0, 0, BigDecimal.ZERO, null))) {
            assertThatThrownBy(missing::run).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A use names its tenant, application, task and model, its cost and who pays");
        }
    }

    /** Point 53-5-3-1: who pays goes to the database by the name its table takes. */
    @Test
    void whoPaysHasTheNameTheTableTakes() {
        assertThat(Metering.Payer.values()).extracting(Metering.Payer::wireName).containsExactly("platform", "tenant");
    }

    /** M3-6-1: a use counts no fewer than 0 tokens and costs no less than nothing. */
    @Test
    void aUseCountsAndCostsZeroOrMore() {
        assertThatThrownBy(() -> use("ten_a", "app_a", "msg_a", "chat", "m", -1, 0, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A use counts 0 tokens or more and costs 0 or more, not -1 and 0 tokens for 0");
        assertThatThrownBy(() -> use("ten_a", "app_a", "msg_a", "chat", "m", 0, -1, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> use("ten_a", "app_a", "msg_a", "chat", "m", 0, 0, new BigDecimal("-0.000001")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
