package aie.adapters.storepg;

import aie.ports.DatabaseException;
import aie.ports.JobPort;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.CompletionHandler;
import com.github.kagkarlsson.scheduler.task.FailureHandler;
import com.github.kagkarlsson.scheduler.task.helper.CustomTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.FixedDelay;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * What the worker runs: its own tasks again and again (point 20), and the jobs that {@link PgJobs} hands over (point 144).
 * db-scheduler keeps in the database when each task runs next, so of
 * several workers one runs it, and another takes over from one that died.
 *
 * <p>A worker that went silent may still be at work when another takes over, so a task must bear being run twice at once.
 */
public final class PgScheduler implements AutoCloseable {

    static final String TABLE = "jobs_scheduled_tasks";
    /** The task of each line, whose instances are its jobs, each named after its tenant and itself. */
    private static final String JOB = "job";
    private static final String JOB_OF_A_FILE = "file_job";
    static final char AFTER_TENANT = '/';

    /** The scheduler's own statements are few and short: it looks for what is due, and says that it is alive. */
    private static final int CONNECTIONS = 2;
    /** How often a worker says that it is alive, and how many times it may miss that before another takes its task over. */
    private static final Duration HEARTBEAT = Duration.ofSeconds(30);
    private static final int MISSED_HEARTBEATS = 4;
    /** How often a worker looks for what is due, so how long a new job waits for it at the most. */
    private static final Duration LOOKING = Duration.ofSeconds(1);
    /** When a job runs again whose run could not even note how it went, as while the database is down. */
    private static final Duration AFTER_A_FAILURE = Duration.ofMinutes(1);
    /** How long a task under way may go on once the worker stops. Then its thread is interrupted. */
    private static final Duration STOPPING = Duration.ofSeconds(10);
    /**
     * The scheduler of one line does not know the task of the other, and by default it would delete the jobs of a task that it
     * has not known for two weeks.
     */
    private static final Duration KEEPS_UNKNOWN = Duration.ofDays(36_500);
    /** Below this share of its threads at work, a worker looks for more before its time. */
    private static final double RUNNING_LOW = 0.5;

    private static final String STEP_BACK = "UPDATE " + TABLE + " SET priority = priority - 1 WHERE task_name = ? AND task_instance = ?";

    private final HikariDataSource connections;
    private final Scheduler scheduler;
    private final Scheduler files;
    private final List<RecurringTask<Void>> tasks;

    /**
     * A task that runs at once on a database that never saw it, and then each time so long after it last ended, before all
     * jobs that are due, as the library gives it a priority above theirs. One that fails is logged, and runs again at its
     * next time.
     */
    public record Recurring(String name, Duration every, Runnable work) {
    }

    private PgScheduler(HikariDataSource connections, Scheduler scheduler, Scheduler files, List<RecurringTask<Void>> tasks) {
        this.connections = connections;
        this.scheduler = scheduler;
        this.files = files;
        this.tasks = tasks;
    }

    /**
     * For these tasks and the jobs, as engine_app, once it has passed the self-check of blueprint 7.6 and found the
     * scheduler's table.
     *
     * @param atOnce how many of these tasks and of the ordinary jobs run at once here, in all
     * @param filesAtOnce how many jobs of the line for files run at once here, beside those
     */
    public static PgScheduler of(String url, String appPassword, List<Recurring> recurring, int atOnce, int filesAtOnce,
            JobPort.Runner jobs) {
        List<RecurringTask<Void>> tasks = recurring.stream().map(PgScheduler::task).toList();
        HikariDataSource connections = PgRuntime.connections(url, appPassword, CONNECTIONS, "scheduler", PgTimes.RUNTIME);
        try {
            check(connections);
            return new PgScheduler(connections, scheduler(connections, JobPort.Line.ORDINARY, tasks, atOnce, jobs),
                    scheduler(connections, JobPort.Line.FILES, List.of(), filesAtOnce, jobs), tasks);
        } catch (RuntimeException e) {
            connections.close();
            throw e;
        }
    }

    private static Scheduler scheduler(HikariDataSource connections, JobPort.Line line, List<RecurringTask<Void>> tasks, int atOnce,
            JobPort.Runner jobs) {
        return Scheduler.create(connections, job(connections, line, jobs))
                .startTasks(tasks)
                .tableName(TABLE)
                .threads(atOnce)
                .pollingInterval(LOOKING)
                // It takes no more than it can run at once. By default it would take three times as many, and they would
                // be before all that comes after, whatever its priority.
                .pollUsingLockAndFetch(RUNNING_LOW, 1.0)
                .enablePriority()
                .heartbeatInterval(HEARTBEAT)
                .missedHeartbeatsLimit(MISSED_HEARTBEATS)
                .deleteUnresolvedAfter(KEEPS_UNKNOWN)
                .shutdownMaxWait(STOPPING)
                .build();
    }

    static String task(JobPort.Line line) {
        return switch (line) {
            case ORDINARY -> JOB;
            case FILES -> JOB_OF_A_FILE;
        };
    }

    /**
     * Runs the tasks from now on. A database that did not take one of them is refused: the scheduler itself only logs that
     * and goes on, and the task would never run.
     */
    public void start() {
        scheduler.start();
        files.start();
        for (RecurringTask<Void> task : tasks) {
            if (!kept(task)) {
                throw new DatabaseException("The task " + task.getName() + " is not in the table " + TABLE, null);
            }
        }
    }

    private boolean kept(RecurringTask<Void> task) {
        try {
            return scheduler.getScheduledExecution(task.getDefaultTaskInstance()).isPresent();
        } catch (RuntimeException e) {
            throw new DatabaseException("The scheduled tasks cannot be read: " + e.getMessage(), e);
        }
    }

    private static RecurringTask<Void> task(Recurring task) {
        return Tasks.recurring(task.name(), FixedDelay.of(task.every())).execute((instance, context) -> task.work().run());
    }

    private static CustomTask<Void> job(HikariDataSource connections, JobPort.Line line, JobPort.Runner jobs) {
        return Tasks.custom(task(line), Void.class)
                .onFailure(new FailureHandler.OnFailureRetryLater<>(AFTER_A_FAILURE))
                .onDeadExecutionRevive()
                .execute((instance, context) -> {
                    String id = instance.getId();
                    int tenantEnds = id.indexOf(AFTER_TENANT);
                    return jobs.run(id.substring(0, tenantEnds), id.substring(tenantEnds + 1))
                            .<CompletionHandler<Void>>map(wait -> (done, operations) -> {
                                if (wait.isZero()) {
                                    stepBack(connections, line, id);
                                }
                                operations.reschedule(done, Instant.now().plus(wait));
                            })
                            .orElseGet(CompletionHandler.OnCompleteRemove::new);
                });
    }

    /** Or a job of many parts would be done before all those that came with a lower priority, as the library leaves it its own. */
    private static void stepBack(HikariDataSource connections, JobPort.Line line, String id) {
        try (Connection connection = connections.getConnection(); PreparedStatement update = connection.prepareStatement(STEP_BACK)) {
            update.setString(1, task(line));
            update.setString(2, id);
            update.executeUpdate();
        } catch (SQLException e) {
            throw new DatabaseException("A job cannot be put behind others: " + e.getMessage(), e);
        }
    }

    private static void check(HikariDataSource connections) {
        try (Connection connection = connections.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeQuery("SELECT FROM " + TABLE + " LIMIT 1");
        } catch (SQLException e) {
            throw new DatabaseException("The scheduled tasks cannot be read, has migrate run? " + e.getMessage(), e);
        }
    }

    /** Runs nothing more, and waits a while for what is under way. */
    @Override
    public void close() {
        try (ExecutorService both = Executors.newVirtualThreadPerTaskExecutor()) {
            both.execute(scheduler::stop);
            both.execute(files::stop);
        }
        connections.close();
    }
}
