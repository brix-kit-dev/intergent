package aie.adapters.storepg;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.storepg.PgScheduler.Recurring;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** What the worker's tests cannot show of the scheduler, as the worker's tasks end on their own (point 20). */
@Testcontainers
class PgSchedulerTest {

    private static final Path TABLE = Path.of("engine/core/src/main/resources/db/migration/jobs/V1__create_scheduled_tasks.sql");

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    @BeforeAll
    static void createTheTable() throws IOException, InterruptedException, SQLException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        TestDatabase.asAdmin(DATABASE, "SET search_path = engine; " + Files.readString(TestDatabase.repository().resolve(TABLE)));
    }

    /** The scheduler gets 10 seconds for the task under way, and then interrupts it. Its own default is half an hour. */
    @Test
    void aTaskThatHangsIsInterruptedWhenTheSchedulerStops() throws Exception {
        CountDownLatch under = new CountDownLatch(1);
        CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
        PgScheduler scheduler = PgScheduler.of(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD,
                List.of(new Recurring("hangs", Duration.ofHours(1), () -> {
                    under.countDown();
                    try {
                        Thread.sleep(Duration.ofSeconds(60));
                        interrupted.complete(false);
                    } catch (InterruptedException e) {
                        interrupted.complete(true);
                    }
                })), 1, 1, (tenantId, jobId) -> Optional.empty());
        scheduler.start();
        assertThat(under.await(15, TimeUnit.SECONDS)).isTrue();

        long asked = System.nanoTime();
        scheduler.close();

        assertThat(Duration.ofNanos(System.nanoTime() - asked)).isBetween(Duration.ofSeconds(9), Duration.ofSeconds(20));
        assertThat(interrupted).isCompletedWithValue(true);
    }
}
