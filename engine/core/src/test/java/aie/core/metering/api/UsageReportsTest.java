package aie.core.metering.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class UsageReportsTest {

    private static final Instant FROM = Instant.parse("2026-11-01T00:00:00Z");
    private static final Instant TO = Instant.parse("2026-12-01T00:00:00Z");

    /** M3-6-4, point 53-6-2: a report has its window, its cost, its models and its payers, and keeps its own lists of them. */
    @Test
    void aReportHasItsWindowItsCostItsModelsAndItsPayers() {
        List<UsageReports.ModelUse> models = new ArrayList<>(List.of(new UsageReports.ModelUse("m", 1, 2, BigDecimal.ONE)));
        List<UsageReports.PayerUse> payers = new ArrayList<>(List.of(
                new UsageReports.PayerUse(Metering.Payer.TENANT, 1, 2, BigDecimal.ONE)));
        UsageReports.Report report = new UsageReports.Report(FROM, TO, 1, 2, BigDecimal.ONE, models, payers);
        models.clear();
        payers.clear();

        assertThat(report.byModel()).hasSize(1);
        assertThat(report.byPayer()).hasSize(1);
        for (Runnable missing : List.<Runnable>of(() -> new UsageReports.Report(null, TO, 0, 0, BigDecimal.ZERO, List.of(), List.of()),
                () -> new UsageReports.Report(FROM, null, 0, 0, BigDecimal.ZERO, List.of(), List.of()),
                () -> new UsageReports.Report(FROM, TO, 0, 0, null, List.of(), List.of()),
                () -> new UsageReports.Report(FROM, TO, 0, 0, BigDecimal.ZERO, null, List.of()),
                () -> new UsageReports.Report(FROM, TO, 0, 0, BigDecimal.ZERO, List.of(), null))) {
            assertThatThrownBy(missing::run).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A report has its window, its cost, its models and its payers");
        }
    }

    /** M3-6-4, point 53-6-2: a model's use names the model and its cost, and a payer's use the payer and its cost. */
    @Test
    void aUseNamesWhoseItIsAndItsCost() {
        assertThatThrownBy(() -> new UsageReports.ModelUse(null, 0, 0, BigDecimal.ZERO)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A model's use names the model and its cost");
        assertThatThrownBy(() -> new UsageReports.ModelUse("m", 0, 0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new UsageReports.PayerUse(null, 0, 0, BigDecimal.ZERO)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A payer's use names the payer and its cost");
        assertThatThrownBy(() -> new UsageReports.PayerUse(Metering.Payer.PLATFORM, 0, 0, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
