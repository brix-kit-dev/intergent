package aie.app;

import aie.adapters.blobs3.S3Blobs;
import aie.adapters.modeltokens.TokenCount;
import aie.adapters.pagetext.PageText;
import aie.adapters.parsertika.TikaParser;
import aie.adapters.secretsenv.EnvironmentSecrets;
import aie.adapters.storepg.PgJobs;
import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.PgScheduler;
import aie.adapters.storepg.PgScheduler.Recurring;
import aie.adapters.storepg.PgSearch;
import aie.adapters.storepg.PgVectors;
import aie.adapters.telemetryotel.OtelTelemetry;
import aie.core.gateway.api.Embeddings;
import aie.core.jobs.api.JobHandler;
import aie.core.jobs.internal.DatabaseJobs;
import aie.core.jobs.internal.JobRunner;
import aie.core.metering.internal.DatabaseBudgets;
import aie.core.metering.internal.DatabaseMetering;
import aie.core.tenancy.api.EveryTenant;
import aie.core.tenancy.internal.DatabaseEndUsers;
import aie.core.tenancy.internal.DatabaseEveryTenant;
import aie.core.tenancy.internal.DatabaseIdempotencyKeys;
import aie.core.tenancy.internal.DatabaseSessionGroups;
import aie.core.trust.internal.DatabaseAudit;
import aie.modules.conversation.internal.ConversationRetention;
import aie.modules.conversation.internal.DatabaseMessages;
import aie.modules.knowledge.internal.DatabaseFiles;
import aie.modules.knowledge.internal.DocumentIngestion;
import aie.modules.knowledge.internal.DocumentVectors;
import aie.modules.knowledge.internal.FileTexts;
import aie.modules.knowledge.internal.RemovedKnowledgeBases;
import aie.ports.DatabaseException;
import aie.ports.EmbeddingPort;
import aie.ports.SearchPort;
import aie.ports.SecretPort;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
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

    /** How many jobs and tasks of the worker's own run at once, in all. Each works with one connection at a time. */
    private static final int AT_ONCE = 6;
    /** How many files the parser reads at once for this worker, beside those. One container reads one at a time. */
    private static final int FILES_AT_ONCE = 1;
    /** An expired key counts no longer, so nobody waits for it to go; what is left of an hour is little. */
    private static final Duration KEYS_EVERY = Duration.ofHours(1);
    /** A log that is due goes within the hour. */
    private static final Duration EVENTS_EVERY = Duration.ofHours(1);
    /** An anonymous end user is of no use to anyone any more long before they are removed. */
    private static final Duration VISITORS_EVERY = Duration.ofHours(1);
    /** Nothing asks for the groups of a session whose token has ended. */
    private static final Duration GROUPS_EVERY = Duration.ofHours(1);
    /** A conversation is kept for days, so an hour more is little. */
    private static final Duration CONVERSATIONS_EVERY = Duration.ofHours(1);
    /** What a removed one held must be gone soon, and until it is, searches go through it for nothing. */
    private static final Duration KNOWLEDGE_BASES_EVERY = Duration.ofMinutes(1);
    /** What a removed document was made of must be gone soon. */
    private static final Duration FILES_EVERY = Duration.ofMinutes(1);
    /** Until the words of new documents are counted, searches find them, in an order that is not as good. */
    private static final Duration WORDS_EVERY = Duration.ofMinutes(1);
    /** Whoever reads an answer ends it as soon as its writer has gone, so this is for the others alone. */
    private static final Duration ANSWERS_EVERY = Duration.ofMinutes(1);

    static int run(String... args) {
        try {
            start(args);
            return 0;
        } catch (DatabaseException | IllegalArgumentException e) {
            return EngineApplication.failed("Startup refused: " + e.getMessage());
        }
    }

    /**
     * The settings are read and the database is checked first, so that a role that may not serve, or one that migrate has not
     * run on, refuses the start. The scheduler starts once the context has set up the log. The context keeps the process
     * alive, and closes its beans in the reverse order when it stops, so the scheduler ends before the pool that its tasks
     * use, and the pool before the model.
     */
    static ConfigurableApplicationContext start(String... args) {
        RoleSettings settings = RoleSettings.read(args);
        String address = settings.required(RoleSettings.DATABASE_URL);
        String password = settings.required(RoleSettings.APP_PASSWORD);
        SecretPort secrets = new EnvironmentSecrets(settings::optional);
        BigDecimal defaultBudget = MonthlyBudgets.defaultLimit(settings);
        S3Blobs.Settings storage = FileStorage.settings(settings, secrets);
        URI parserAddress = FileStorage.parser(settings);
        RegionPack pack = RegionPacks.read(settings.required(RegionPacks.SETTING));
        Deque<AutoCloseable> opened = new ArrayDeque<>();
        try {
            OtelTelemetry telemetry = ApiRole.telemetry(settings);
            opened.push(telemetry);
            Optional<EmbeddingPort> model = Models.vectorAdapter(pack, settings::optional, secrets);
            if (model.orElse(null) instanceof AutoCloseable closeable) {
                opened.push(closeable);
            }
            PgPool database = PgRuntime.pool(address, password, AT_ONCE + FILES_AT_ONCE);
            opened.push(database);
            S3Blobs blobs = new S3Blobs(storage, database::insideTx);
            opened.push(blobs);
            TikaParser parser = new TikaParser(parserAddress);
            opened.push(parser);
            Optional<Embeddings> embeddings = model.map(adapter -> Models.embeddings(pack, adapter,
                    new DatabaseAudit(database), new DatabaseMetering(database),
                    new DatabaseBudgets(database, pack.policy().timeZone(), defaultBudget, Clock.systemUTC()), telemetry,
                    ApiRole.DEFAULT_TENANT_CALLS, database::insideTx));
            DatabaseIdempotencyKeys keys = new DatabaseIdempotencyKeys(database);
            EveryTenant tenants = new DatabaseEveryTenant(database);
            DatabaseMessages messages = new DatabaseMessages(database);
            DatabaseEndUsers endUsers = new DatabaseEndUsers(database);
            DatabaseSessionGroups sessionGroups = new DatabaseSessionGroups(database);
            ConversationRetention retention = new ConversationRetention(database, keys);
            RemovedKnowledgeBases removedBases = new RemovedKnowledgeBases(database);
            DatabaseFiles files = new DatabaseFiles(database, blobs);
            SearchPort index = new PgSearch(database);
            PgScheduler scheduler = PgScheduler.of(address, password, List.of(
                    new Recurring("remove-expired-idempotency-keys", KEYS_EVERY, () -> removed(keys.removeExpired())),
                    new Recurring("end-unattended-answers", ANSWERS_EVERY,
                            () -> ended(tenants.sum("unattended answers", messages::endUnattended))),
                    new Recurring("remove-old-events", EVENTS_EVERY,
                            () -> eventsRemoved(tenants.sum("old events", messages::removeOldEvents))),
                    new Recurring("remove-anonymous-end-users", VISITORS_EVERY,
                            () -> visitorsRemoved(tenants.sum("anonymous end users", endUsers::removeAnonymous))),
                    new Recurring("remove-groups-of-ended-sessions", GROUPS_EVERY,
                            () -> groupsRemoved(tenants.sum("groups of ended sessions", sessionGroups::removeEnded))),
                    new Recurring("remove-old-conversations", CONVERSATIONS_EVERY,
                            () -> conversationsRemoved(tenants.sum("old conversations", retention::removeOld))),
                    new Recurring("delete-removed-knowledge-bases", KNOWLEDGE_BASES_EVERY,
                            () -> documentsDeleted(tenants.sum("removed knowledge bases", removedBases::delete))),
                    new Recurring("remove-unused-files", FILES_EVERY,
                            () -> filesRemoved(tenants.sum("unused files", files::removeUnused))),
                    new Recurring("count-words", WORDS_EVERY, () -> wordsCounted(tenants.sum("words to count", index::count)))),
                    AT_ONCE, FILES_AT_ONCE,
                    new JobRunner(database, handlers(database, index, embeddings, new FileTexts(blobs, parser, PageText::of))));
            opened.push(scheduler);
            ConfigurableApplicationContext worker = new SpringApplicationBuilder(WorkerRole.class)
                    .web(WebApplicationType.NONE)
                    .properties("spring.main.keep-alive=true")
                    .initializers(context -> {
                        GenericApplicationContext beans = (GenericApplicationContext) context;
                        beans.registerBean(OtelTelemetry.class, () -> telemetry);
                        model.ifPresent(adapter -> beans.registerBean(EmbeddingPort.class, () -> adapter));
                        beans.registerBean(PgPool.class, () -> database);
                        beans.registerBean(S3Blobs.class, () -> blobs);
                        beans.registerBean(TikaParser.class, () -> parser);
                        beans.registerBean(PgScheduler.class, () -> scheduler);
                    })
                    .run(args);
            opened.push(worker);
            scheduler.start();
            return worker;
        } catch (RuntimeException e) {
            opened.forEach(each -> close(each, e));
            throw e;
        }
    }

    /** What does each type of job. Without vectors in the region, documents are found by their words alone. */
    private static List<JobHandler> handlers(PgPool database, SearchPort index, Optional<Embeddings> embeddings, FileTexts files) {
        Optional<DocumentVectors> vectors = embeddings.map(made -> new DocumentVectors(database,
                new DatabaseJobs(database, new PgJobs(database)), made, new PgVectors(database)));
        List<JobHandler> handlers = new ArrayList<>(List.of(
                new DocumentIngestion(database, index, TokenCount::of, vectors, files)));
        vectors.ifPresent(handlers::add);
        return handlers;
    }

    /** Closing twice does nothing, so it does not matter that the context may have closed some. */
    private static void close(AutoCloseable opened, RuntimeException why) {
        try {
            opened.close();
        } catch (Exception e) {
            why.addSuppressed(e);
        }
    }

    private static void ended(int answers) {
        if (answers > 0) {
            LOG.info("Ended {} answers whose writers had gone away", answers);
        }
    }

    private static void eventsRemoved(int answers) {
        if (answers > 0) {
            LOG.info("Removed the events of {} answers that ended {} days ago or more", answers, DatabaseMessages.EVENTS_KEPT.toDays());
        }
    }

    private static void visitorsRemoved(int endUsers) {
        if (endUsers > 0) {
            LOG.info("Removed {} anonymous end users who came {} days ago or more", endUsers, DatabaseEndUsers.ANONYMOUS_KEPT.toDays());
        }
    }

    private static void groupsRemoved(int sessions) {
        if (sessions > 0) {
            LOG.info("Removed the groups of {} sessions that have ended", sessions);
        }
    }

    private static void conversationsRemoved(int conversations) {
        if (conversations > 0) {
            LOG.info("Removed {} conversations that were kept long enough", conversations);
        }
    }

    private static void documentsDeleted(int documents) {
        if (documents > 0) {
            LOG.info("Deleted {} documents of removed knowledge bases", documents);
        }
    }

    private static void filesRemoved(int files) {
        if (files > 0) {
            LOG.info("Removed {} files that no document has", files);
        }
    }

    private static void wordsCounted(int applications) {
        if (applications > 0) {
            LOG.info("Counted the words in the documents of {} applications", applications);
        }
    }

    private static void removed(int keys) {
        if (keys > 0) {
            LOG.info("Removed {} expired idempotency keys", keys);
        }
    }
}
