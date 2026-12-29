package aie.app;

import aie.adapters.modeltokens.TokenCount;
import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.PgScheduler;
import aie.adapters.storepg.PgSearch;
import aie.adapters.storepg.PgScheduler.Recurring;
import aie.core.jobs.internal.JobRunner;
import aie.core.tenancy.internal.DatabaseIdempotencyKeys;
import aie.modules.knowledge.internal.DocumentIngestion;
import aie.ports.DatabaseException;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;

/**
 * The worker role: does what no request waits for (blueprint 11.3, point 20). It opens no port. Any number of workers may
 * run, and one of them does each task; two may be at the same one after the first went silent ({@link PgScheduler}).
 */
@SpringBootConfiguration(proxyBeanMethods = false)
class WorkerRole {

    private static final Logger LOG = LoggerFactory.getLogger(WorkerRole.class);

    /** How many jobs run at once. Each works with one connection at a time, and so do the worker's own tasks. */
    private static final int JOBS_AT_ONCE = 4;
    /** An expired key counts no longer, so nobody waits for it to go; what is left of an hour is little. */
    private static final Duration KEYS_EVERY = Duration.ofHours(1);

    static int run(String... args) {
        try {
            start(args);
            return 0;
        } catch (DatabaseException | IllegalArgumentException e) {
            return EngineApplication.failed("Startup refused: " + e.getMessage());
        }
    }

    /**
     * The database is checked first, so that a role that may not serve, or one that migrate has not run on, refuses the
     * start. The scheduler starts once the context has set up the log. The context keeps the process alive, and closes its
     * beans in the reverse order when it stops, so the scheduler ends before the pool that its tasks use.
     */
    static ConfigurableApplicationContext start(String... args) {
        RoleSettings settings = RoleSettings.read(args);
        String address = settings.required(RoleSettings.DATABASE_URL);
        String password = settings.required(RoleSettings.APP_PASSWORD);
        PgPool database = PgRuntime.pool(address, password, JOBS_AT_ONCE + 1);
        PgScheduler scheduler;
        try {
            DatabaseIdempotencyKeys keys = new DatabaseIdempotencyKeys(database);
            JobRunner jobs = new JobRunner(database, List.of(new DocumentIngestion(database, new PgSearch(database), TokenCount::of)));
            scheduler = PgScheduler.of(address, password, List.of(
                    new Recurring("remove-expired-idempotency-keys", KEYS_EVERY, () -> removed(keys.removeExpired()))),
                    JOBS_AT_ONCE, jobs);
        } catch (RuntimeException e) {
            database.close();
            throw e;
        }
        ConfigurableApplicationContext worker;
        try {
            worker = new SpringApplicationBuilder(WorkerRole.class)
                    .web(WebApplicationType.NONE)
                    .properties("spring.main.keep-alive=true")
                    .initializers(context -> {
                        GenericApplicationContext beans = (GenericApplicationContext) context;
                        beans.registerBean(PgPool.class, () -> database);
                        beans.registerBean(PgScheduler.class, () -> scheduler);
                    })
                    .run(args);
        } catch (RuntimeException e) {
            scheduler.close();
            database.close();
            throw e;
        }
        try {
            scheduler.start();
            return worker;
        } catch (RuntimeException e) {
            worker.close();
            throw e;
        }
    }

    private static void removed(int keys) {
        if (keys > 0) {
            LOG.info("Removed {} expired idempotency keys", keys);
        }
    }
}
