package aie.app;

import aie.adapters.blobs3.S3Blobs;
import aie.adapters.pagetext.PageText;
import aie.adapters.secretsenv.EnvironmentSecrets;
import aie.adapters.storepg.PgJobs;
import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.PgSearch;
import aie.adapters.storepg.PgVectors;
import aie.adapters.telemetryotel.OtelTelemetry;
import aie.core.gateway.api.Embeddings;
import aie.core.gateway.internal.RoutingGateway;
import aie.core.jobs.api.Jobs;
import aie.core.jobs.internal.DatabaseJobs;
import aie.core.metering.api.Budgets;
import aie.core.metering.api.Metering;
import aie.core.metering.api.UsageReports;
import aie.core.metering.internal.DatabaseBudgets;
import aie.core.metering.internal.DatabaseMetering;
import aie.core.metering.internal.DatabaseUsageReports;
import aie.core.telemetry.api.Tracing;
import aie.core.telemetry.internal.PortTracing;
import aie.core.tenancy.api.ApiKeyLookup;
import aie.core.tenancy.api.ApiKeyManagement;
import aie.core.tenancy.api.Applications;
import aie.core.tenancy.api.EndUsers;
import aie.core.tenancy.api.IdempotencyKeys;
import aie.core.tenancy.api.LowerTenants;
import aie.core.tenancy.api.ModelChoices;
import aie.core.tenancy.api.ModelKeyProviders;
import aie.core.tenancy.api.ModelKeys;
import aie.core.tenancy.api.ModelOffers;
import aie.core.tenancy.api.SessionGroups;
import aie.core.tenancy.api.SessionTokens;
import aie.core.tenancy.api.SiteKeyLookup;
import aie.core.tenancy.internal.DatabaseApiKeyLookup;
import aie.core.tenancy.internal.DatabaseApiKeyManagement;
import aie.core.tenancy.internal.DatabaseApplications;
import aie.core.tenancy.internal.DatabaseEndUsers;
import aie.core.tenancy.internal.DatabaseIdempotencyKeys;
import aie.core.tenancy.internal.DatabaseLowerTenants;
import aie.core.tenancy.internal.DatabaseModelChoices;
import aie.core.tenancy.internal.DatabaseModelKeys;
import aie.core.tenancy.internal.DatabaseSessionGroups;
import aie.core.tenancy.internal.DatabaseSiteKeyLookup;
import aie.core.trust.api.Audit;
import aie.core.trust.api.DataClass;
import aie.core.trust.api.TaskGate;
import aie.core.trust.internal.DatabaseAudit;
import aie.http.StreamLimit;
import aie.modules.conversation.api.Answers;
import aie.modules.conversation.api.Assistants;
import aie.modules.conversation.api.Conversations;
import aie.modules.conversation.api.EventSignals;
import aie.modules.conversation.api.Messages;
import aie.modules.conversation.internal.DatabaseAssistants;
import aie.modules.conversation.internal.DatabaseConversations;
import aie.modules.conversation.internal.DatabaseMessages;
import aie.modules.conversation.internal.GeneratingAnswers;
import aie.modules.conversation.internal.LocalEventSignals;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.modules.knowledge.api.PageReader;
import aie.modules.knowledge.api.Retrieval;
import aie.modules.knowledge.api.UploadedFiles;
import aie.modules.knowledge.internal.DatabaseDocuments;
import aie.modules.knowledge.internal.DatabaseFiles;
import aie.modules.knowledge.internal.DatabaseKnowledgeBases;
import aie.modules.knowledge.internal.IndexRetrieval;
import aie.ports.DatabaseException;
import aie.ports.SecretPort;
import aie.ports.TelemetryPort;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;

/** The api role: serves requests from the interface layer. */
@SpringBootApplication(scanBasePackages = "aie.http")
class ApiRole {

    private static final Logger LOG = LoggerFactory.getLogger(ApiRole.class);

    /** Requests run on virtual threads, so the pool, not the thread count, caps the database connections. */
    static final int POOL_SIZE = 10;
    /** How many model calls one tenant may have under way on an instance at once, without a setting (point 131). */
    static final int DEFAULT_TENANT_CALLS = 16;
    /** The words that Spring reads as off for a switch of its own. */
    private static final Set<String> OFF = Set.of("false", "off", "no", "0");

    static int run(String... args) {
        try {
            start(args);
            if (CarrierThreads.areKept(CarrierThreads.JAVA)) {
                LOG.warn("On Java {} each slow client keeps a thread and its memory, so run the api on Java 25", CarrierThreads.JAVA);
            }
            return 0;
        } catch (DatabaseException | IllegalArgumentException e) {
            return EngineApplication.failed("Startup refused: " + e.getMessage());
        }
    }

    /**
     * Spring's switch that would put keys and tokens in the log is refused first (point 56).
     * The session keys, the audit's master key (M3-5-3), the default monthly budget (M3-6-2), the stream limit, the
     * tenant limit (M3-6-3) and the region pack are checked before the pool opens, so a missing or weak key, a budget or a
     * limit that is no number, or a pack that is missing or does not pass its checks (M3-1) never gets as far as the
     * database. The budget's month is that of the pack's time zone.
     * The adapters of the models the pack's routes use come next, each with its deployment's address and key (M3-11-2),
     * so a setting they need that is missing or wrong refuses startup by its variable before the database too.
     * The pool runs the self-check of blueprint 7.6 before its first connection, so a role that may not serve traffic
     * never opens a port. The gateway comes next, because it asks the pool whether a call comes from inside a
     * transaction (A-14) and adds its audit's entries and its metering there (M3-5-1, M3-6-1); a route to a model that
     * does not exist still refuses startup. The gate opens the tasks the pack's policy offers, and no other (M3-4-4).
     * Usage is read by the month of the pack's time zone, as budgets are (M3-6-4).
     * The context closes the pool as it closes, because the pool is AutoCloseable, and so are the generator of answers
     * and the model adapters. Beans close in the reverse order they were registered in, so the generator would end its
     * answers while the pool and the adapters are still open; it ends them even earlier, while Tomcat drains its
     * requests, through {@link AnswersShutdown} (point 39). A context that fails before it has made its beans would not
     * close the pool or the adapters, and neither would a gateway that refuses its routes, so the role closes them itself
     * then, and closes the adapters when the pool cannot open; an adapter that fails to close then does not hide why the
     * role could not start.
     */
    static ConfigurableApplicationContext start(String... args) {
        return startWith(pack -> pack, args);
    }

    /**
     * The api role as {@link #start(String...)} starts it, but with every route of its region pack that names the model
     * cut down to that model alone (M3-9-5). The eval run starts it so, to ask each model of a route the cases with no
     * fallback answering for it. Only code can ask for it: no setting an operator or a tenant gives reaches it, and it can
     * only leave models of the pack out, never add one (R-2).
     */
    static ConfigurableApplicationContext startWithOnly(String model, String... args) {
        return startWith(pack -> pack.withOnly(model), args);
    }

    private static ConfigurableApplicationContext startWith(UnaryOperator<RegionPack> routes, String... args) {
        RoleSettings settings = RoleSettings.read(args);
        refuseRequestHeadersInTheLog(settings);
        String address = settings.required(RoleSettings.DATABASE_URL);
        String password = settings.required(RoleSettings.APP_PASSWORD);
        SessionTokens sessionTokens = SessionKeys.tokens(settings, Clock.systemUTC());
        SecretPort secrets = new EnvironmentSecrets(settings::optional);
        byte[] auditMasterKey = AuditKeys.masterKey(secrets);
        byte[] modelKeysMasterKey = ModelKeysMaster.masterKey(secrets, auditMasterKey);
        byte[] previousModelKeysMasterKey = ModelKeysMaster.previousMasterKey(secrets, modelKeysMasterKey, auditMasterKey);
        byte[] previousAuditMasterKey = AuditKeys.previousMasterKey(secrets, auditMasterKey, modelKeysMasterKey);
        // For whoever changes it: admin rewrap-audit-keys must tell the same IDs, or it wraps the keys for another master key.
        LOG.info("The audit's master key is {}{}", DatabaseAudit.masterKeyId(auditMasterKey), previousAuditMasterKey == null ? ""
                : ", and the one before it " + DatabaseAudit.masterKeyId(previousAuditMasterKey));
        BigDecimal defaultBudget = MonthlyBudgets.defaultLimit(settings);
        StreamLimit streamLimit = streamLimit(settings);
        int tenantCalls = tenantCalls(settings);
        S3Blobs.Settings storage = FileStorage.settings(settings, secrets);
        RegionPack pack = routes.apply(RegionPacks.read(settings.required(RegionPacks.SETTING)));
        OtelTelemetry telemetry = telemetry(settings);
        Models.Adapters adapters;
        try {
            adapters = Models.adapters(pack, settings::optional, secrets);
        } catch (RuntimeException e) {
            telemetry.close();
            throw e;
        }
        PgPool database;
        try {
            database = PgRuntime.pool(address, password, POOL_SIZE);
        } catch (RuntimeException e) {
            adapters.closeAfter(e);
            telemetry.close();
            throw e;
        }
        try {
            // The keys that applications place are those the gateway reads before their answers (point 53-5-3-3), and
            // whose refusals it notes (point 53-5-4-3).
            ModelKeys modelKeys = new DatabaseModelKeys(database, modelKeysMasterKey, previousModelKeysMasterKey);
            ModelChoices modelChoices = new DatabaseModelChoices(database);
            Audit audit = new DatabaseAudit(database, auditMasterKey, previousAuditMasterKey);
            Metering metering = new DatabaseMetering(database);
            Budgets budgets = new DatabaseBudgets(database, pack.policy().timeZone(), defaultBudget, Clock.systemUTC());
            RoutingGateway gateway = Models.gateway(pack, adapters, RoutingGateway.Keys.of(modelKeys, modelChoices), audit, metering,
                    budgets, telemetry, tenantCalls, database::insideTx);
            Optional<Embeddings> embeddings = adapters.vectors().map(adapter -> Models.embeddings(pack, adapter, audit, metering,
                    budgets, telemetry, tenantCalls, database::insideTx));
            return serve(context -> {
                context.registerBean(TelemetryPort.class, () -> telemetry);
                context.registerBean(Tracing.class, () -> new PortTracing(telemetry));
                context.registerBean(PgPool.class, () -> database);
                context.registerBean(Models.Adapters.class, () -> adapters);
                context.registerBean(ApiKeyLookup.class, () -> new DatabaseApiKeyLookup(database));
                context.registerBean(ApiKeyManagement.class, () -> new DatabaseApiKeyManagement(database));
                context.registerBean(ModelKeys.class, () -> modelKeys);
                context.registerBean(ModelKeyProviders.class, () -> pack.tenantKeyProviders()::contains);
                context.registerBean(ModelChoices.class, () -> modelChoices);
                context.registerBean(ModelOffers.class, () -> pack::offers);
                context.registerBean(IdempotencyKeys.class, () -> new DatabaseIdempotencyKeys(database));
                context.registerBean(LowerTenants.class, () -> new DatabaseLowerTenants(database));
                EndUsers endUsers = new DatabaseEndUsers(database);
                context.registerBean(EndUsers.class, () -> endUsers);
                context.registerBean(SessionGroups.class, () -> new DatabaseSessionGroups(database));
                Applications applications = new DatabaseApplications(database);
                context.registerBean(Applications.class, () -> applications);
                context.registerBean(SiteKeyLookup.class, () -> new DatabaseSiteKeyLookup(database));
                context.registerBean(SessionTokens.class, () -> sessionTokens);
                context.registerBean(StreamLimit.class, () -> streamLimit);
                // One bean for both of the gateway's interfaces: Gateway, which answers, and ModelKeyChecks, which
                // checks a key that is placed (point 53-4-2-2). Spring matches a bean by its object once it is made,
                // so the same object under two beans would give each interface two of them, and the api would not
                // start; under Gateway alone, ModelKeyChecks would find it only because it is made before the
                // controllers. Under its own class, both find it, made or not.
                context.registerBean(RoutingGateway.class, () -> gateway);
                context.registerBean(TaskGate.class, () -> pack.policy().tasks()::contains);
                context.registerBean(UsageReports.class, () -> new DatabaseUsageReports(database, pack.policy().timeZone(),
                        Clock.systemUTC()));
                Conversations conversations = new DatabaseConversations(database);
                context.registerBean(Conversations.class, () -> conversations);
                Jobs jobs = new DatabaseJobs(database, new PgJobs(database));
                context.registerBean(Jobs.class, () -> jobs);
                // A document that no model which answers may read could never be used, so it is refused as it comes.
                DataClass ceiling = gateway.ceiling(Answers.TASK);
                KnowledgeBases knowledgeBases = new DatabaseKnowledgeBases(database);
                context.registerBean(KnowledgeBases.class, () -> knowledgeBases);
                Assistants assistants = new DatabaseAssistants(database, endUsers, knowledgeBases);
                context.registerBean(Assistants.class, () -> assistants);
                context.registerBean(Documents.class, () -> new DatabaseDocuments(database, jobs, applications, ceiling));
                context.registerBean(PageReader.class, () -> PageText::of);
                S3Blobs blobs = new S3Blobs(storage, database::insideTx);
                context.registerBean(S3Blobs.class, () -> blobs);
                context.registerBean(UploadedFiles.class, () -> new DatabaseFiles(database, blobs));
                Retrieval retrieval = new IndexRetrieval(database, applications, endUsers, new PgSearch(database),
                        new PgVectors(database), embeddings, ceiling);
                context.registerBean(Retrieval.class, () -> retrieval);
                EventSignals signals = new LocalEventSignals();
                Messages messages = new DatabaseMessages(database, signals);
                context.registerBean(EventSignals.class, () -> signals);
                context.registerBean(Messages.class, () -> messages);
                context.registerBean(GeneratingAnswers.class, () -> new GeneratingAnswers(
                        messages, conversations, assistants, retrieval, gateway));
                // Once the answers left after the drain are stopped, the database waits no longer than it must, so that
                // writes that hang end and what their models used is metered before the instance goes (point 106).
                context.registerBean(AnswersShutdown.class, () -> new AnswersShutdown(
                        () -> context.getBean(GeneratingAnswers.class).close(database::stopWaiting)));
            }, args);
        } catch (RuntimeException e) {
            database.close();
            adapters.closeAfter(e);
            telemetry.close();
            throw e;
        }
    }

    /**
     * With spring.mvc.log-request-details on, Spring's own lines at TRACE hold every header of a request, so the key or
     * the token in Authorization would be in the log as it came (S-6, point 56). Unless it is missing or one of Spring's
     * words for off, startup is refused; a blank one is left to Spring, which refuses it too.
     */
    private static void refuseRequestHeadersInTheLog(RoleSettings settings) {
        String given = settings.optional(RoleSettings.LOG_REQUEST_DETAILS).orElse("false");
        if (!OFF.contains(given.strip().toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException(RoleSettings.LOG_REQUEST_DETAILS + " must be off: it lets Spring write the headers"
                    + " of requests to the log, with the API keys and session tokens in them. Remove it, or set it to false without"
                    + " quotes. It was given by " + settings.origin(RoleSettings.LOG_REQUEST_DETAILS));
        }
    }

    /**
     * The api's tracing (M3-7-3-1): spans go to the collector that OTEL_EXPORTER_OTLP_ENDPOINT names, and nowhere without
     * one. A value that is no http or https URL with a host refuses startup, by the variable an operator sets.
     */
    static OtelTelemetry telemetry(RoleSettings settings) {
        return settings.optional(RoleSettings.OTLP_ENDPOINT).map(endpoint -> {
            try {
                return OtelTelemetry.exportingTo(endpoint);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(RoleSettings.variable(RoleSettings.OTLP_ENDPOINT) + " " + e.getMessage(), e);
            }
        }).orElseGet(OtelTelemetry::local);
    }

    /**
     * How many slots the instance has for streams that follow an answer again (points 40 and 86): engine.streams.max, a
     * whole number from {@link StreamLimit#LEAST} to {@link StreamLimit#MOST}, or 256 without one. Anything else refuses
     * startup, by the variable an operator sets.
     */
    static StreamLimit streamLimit(RoleSettings settings) {
        return settings.optional(RoleSettings.STREAMS_MAX).map(value -> {
            try {
                int max = Integer.parseInt(value.strip());
                if (max >= StreamLimit.LEAST && max <= StreamLimit.MOST) {
                    return new StreamLimit(max);
                }
            } catch (NumberFormatException notAWholeNumber) {
                // Refused below, with the rule.
            }
            throw new IllegalArgumentException(RoleSettings.variable(RoleSettings.STREAMS_MAX)
                    + " must be a whole number from " + StreamLimit.LEAST + " to " + StreamLimit.MOST);
        }).orElse(StreamLimit.DEFAULT);
    }

    /**
     * How many model calls one tenant may have under way on the instance at once (M3-6-3): engine.tenant.calls.max, a
     * whole number from 1 to {@link Answers#MAX_RUNNING}, since an instance never has more under way, half of which one
     * tenant's answers get at most (point 119), or 16 without one. Anything else refuses startup, by the variable an
     * operator sets.
     */
    static int tenantCalls(RoleSettings settings) {
        return settings.optional(RoleSettings.TENANT_CALLS_MAX).map(value -> {
            try {
                int max = Integer.parseInt(value.strip());
                if (max >= 1 && max <= Answers.MAX_RUNNING) {
                    return max;
                }
            } catch (NumberFormatException notAWholeNumber) {
                // Refused below, with the rule.
            }
            throw new IllegalArgumentException(RoleSettings.variable(RoleSettings.TENANT_CALLS_MAX)
                    + " must be a whole number from 1 to " + Answers.MAX_RUNNING);
        }).orElse(DEFAULT_TENANT_CALLS);
    }

    /** The web layer, with the beans that connect it to the rest of the engine. Tests pass stand-ins for them. */
    static ConfigurableApplicationContext serve(Consumer<GenericApplicationContext> beans, String... args) {
        return new SpringApplicationBuilder(ApiRole.class)
                .web(WebApplicationType.SERVLET)
                .initializers(context -> beans.accept((GenericApplicationContext) context))
                .run(args);
    }
}
