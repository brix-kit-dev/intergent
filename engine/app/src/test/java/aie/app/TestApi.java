package aie.app;

import aie.adapters.pagetext.PageText;
import aie.adapters.telemetryotel.OtelTelemetry;
import aie.core.gateway.api.Gateway;
import aie.core.gateway.api.ModelKeyChecks;
import aie.core.gateway.internal.Prompt;
import aie.core.jobs.api.Jobs;
import aie.core.metering.api.Budgets;
import aie.core.metering.api.UsageReports;
import aie.core.metering.internal.DatabaseBudgets;
import aie.core.telemetry.api.Tracing;
import aie.core.telemetry.internal.PortTracing;
import aie.core.tenancy.api.Acl;
import aie.core.tenancy.api.ApiKeyLookup;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ApiKeyManagement;
import aie.core.tenancy.api.ApiKeyManagement.CreatedKey;
import aie.core.tenancy.api.Applications;
import aie.core.tenancy.api.EndUsers;
import aie.core.tenancy.api.IdempotencyKeys;
import aie.core.tenancy.api.LowerTenants;
import aie.core.tenancy.api.LowerTenants.Acting;
import aie.core.tenancy.api.ModelChoices;
import aie.core.tenancy.api.ModelKey;
import aie.core.tenancy.api.ModelKeyProviders;
import aie.core.tenancy.api.ModelKeys;
import aie.core.tenancy.api.ModelKeys.PlacedKey;
import aie.core.tenancy.api.ModelOffers;
import aie.core.tenancy.api.SessionGroups;
import aie.core.tenancy.api.SessionTokens;
import aie.core.tenancy.api.SiteKeyLookup;
import aie.core.tenancy.internal.SignedSessionTokens;
import aie.core.trust.api.DataClass;
import aie.core.trust.api.TaskGate;
import aie.http.AnswerWait;
import aie.http.BodyLimits;
import aie.http.StreamLimit;
import aie.modules.conversation.api.Answers;
import aie.modules.conversation.api.Assistants;
import aie.modules.conversation.api.Conversations;
import aie.modules.conversation.api.EventSignals;
import aie.modules.conversation.api.Messages;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.Filter;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.modules.knowledge.api.PageReader;
import aie.modules.knowledge.api.Retrieval;
import aie.modules.knowledge.api.UploadedFiles;
import aie.ports.DatabaseBusyException;
import aie.ports.DatabasePort;
import aie.ports.JobPort;
import aie.ports.SecretPort;
import aie.ports.TelemetryPort;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.Reference;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/** Starts the web layer without a database, with stand-ins for the tenancy module. */
final class TestApi {

    /** Well formed, so it would pass the format check of a real lookup too. */
    static final String KEY = "aie_test_dev_" + "0123456789".repeat(4);
    static final Owner OWNER = new Owner("key_test", "ten_test", "app_test");
    /** Who a test's call to a gateway is for, as the gateway's audit names them (M3-5-1). */
    static final Gateway.Caller CALLER = new Gateway.Caller("ten_test", "app_test", "eu_test", "conv_test");
    static final String AUTHORIZATION = "Bearer " + KEY;
    /** 256 bits for tests that start the real api role, so its tokens are test tokens. */
    static final byte[] SESSION_KEY = sessionKey(7);
    static final String SESSION_KEY_SETTING = "--engine.session.key=" + Base64.getEncoder().encodeToString(SESSION_KEY);
    /** The audit's master key in tests (M3-5-3): 32 bytes, so it wraps each tenant's audit key with AES-256. */
    static final byte[] AUDIT_MASTER_KEY = sessionKey(11);
    static final String AUDIT_KEY_SETTING = "--engine.audit.master.key=" + Base64.getEncoder().encodeToString(AUDIT_MASTER_KEY);
    /** The master key of the applications' own model keys in tests (point 53-2-1): 32 bytes, not the audit's. */
    static final byte[] MODEL_KEYS_MASTER_KEY = sessionKey(13);
    static final String MODEL_KEYS_KEY_SETTING = "--engine.model.keys.master.key="
            + Base64.getEncoder().encodeToString(MODEL_KEYS_MASTER_KEY);
    /** The same test prompt for each model of a route the test makes itself (M3-2), or none for a list it refuses. */
    static Map<String, Prompt> prompts(List<String> models) {
        Map<String, Prompt> prompts = new HashMap<>();
        if (models != null) {
            models.stream().filter(Objects::nonNull).forEach(model -> prompts.put(model, new Prompt("customer_chat/test/v1", "Answer the test.")));
        }
        return prompts;
    }

    /**
     * The region pack of the tests (M3-11-2): dev, which is jp's with every route on the stand-in model, so that no test
     * calls a real model or needs its key.
     */
    static final String REGION = "dev";
    /** The region pack for tests that start the real api role, which needs one (M3-1). */
    static final String REGION_SETTING = "--deploy.region=" + REGION;
    /**
     * Where the tests' pack checks a tenant's key for anthropic (point 53-4-2-1): its Claude takes one, though no route
     * calls it, so the api needs the address of its deployment, and only that. Nothing listens there.
     */
    static final String ANTHROPIC_ADDRESS = "http://127.0.0.1:9";
    /** That address, for tests that start the real api role, which makes the adapter that checks those keys. */
    static final String ANTHROPIC_ADDRESS_SETTING = "--engine.model.anthropic.base.url=" + ANTHROPIC_ADDRESS;
    /** That address and nothing else, for tests that make the adapters of the tests' pack themselves. */
    static final Function<String, Optional<String>> DEV_SETTINGS = name -> name.equals("engine.model.anthropic.base.url")
            ? Optional.of(ANTHROPIC_ADDRESS) : Optional.empty();
    /**
     * No setting, for tests that make the adapters of a pack whose routes need none and whose models take no tenant's key
     * (M3-11-2, point 53-4-2-1).
     */
    static final Function<String, Optional<String>> NO_SETTINGS = name -> Optional.empty();
    /** No secret, for the same tests. */
    static final SecretPort NO_SECRETS = name -> Optional.empty();
    /** The cell's default monthly budget in tests (M3-6-2), in US dollars: more than any test spends. */
    static final BigDecimal DEFAULT_BUDGET = new BigDecimal("1000");
    /** The default monthly budget for tests that start the real api role, which needs one (M3-6-2). */
    static final String BUDGET_SETTING = "--engine.default.monthly.budget.usd=" + DEFAULT_BUDGET.toPlainString();
    /** Budgets for tests without the metering tables: everyone is within the default and has spent nothing. */
    static final Budgets WITHIN_BUDGET = new Budgets() {
        @Override
        public Standing standing(String tenantId) {
            return new Standing(YearMonth.of(2026, 11), DEFAULT_BUDGET, false, BigDecimal.ZERO);
        }

        @Override
        public Standing ownKeys(String tenantId, String applicationId) {
            return standing(tenantId);
        }

        @Override
        public SortedMap<String, Standing> ownKeysByApplication(String tenantId) {
            return new TreeMap<>();
        }

        @Override
        public void set(String tenantId, BigDecimal monthlyLimit) {
            throw new UnsupportedOperationException("No test sets a budget here");
        }

        @Override
        public void setOwnKeys(String tenantId, String applicationId, BigDecimal monthlyLimit) {
            throw new UnsupportedOperationException("No test sets a budget here");
        }
    };

    /**
     * How many model calls a tenant may have under way at once in tests that build their own gateway (M3-6-3): as many as
     * an instance runs, so that only the tests of the limit meet it.
     */
    static final int TENANT_CALLS = Answers.MAX_RUNNING;

    /**
     * Tracing for tests that build their own gateway and look at no span (M3-7-3-2): each call's span is made and let go,
     * as in an api without a collector.
     */
    static final TelemetryPort TELEMETRY = OtelTelemetry.local();

    /** The usage reports of the web layer without a database (M3-6-4), which a test may tell what to answer. */
    static final StandInUsage USAGE = new StandInUsage();

    /** The applications' own model keys of the web layer without a database (point 53-2-2). */
    static final StandInModelKeys MODEL_KEYS = new StandInModelKeys();

    /**
     * The application's key in use for the provider, as read and opened, or empty when it has none, or when its
     * provider refused it, as such a key is not opened (point 53-5-4-2). Tests compare it with the key they placed, so
     * that no failure prints it.
     */
    static Optional<String> opened(ModelKeys keys, String tenantId, String applicationId, String provider) {
        return keys.read(tenantId, applicationId, provider).filter(ModelKeys.Opened.class::isInstance)
                .map(key -> ((ModelKeys.Opened) key).key().reveal());
    }

    /** The providers the tests' pack takes a tenant's key for, as the api finds them in its pack: anthropic alone. */
    static final ModelKeyProviders TENANT_KEY_PROVIDERS = RegionPacks.read(REGION).tenantKeyProviders()::contains;

    /** The providers' checks of the keys that the web layer without a gateway places (point 53-4-2-2). */
    static final StandInKeyChecks KEY_CHECKS = new StandInKeyChecks();

    /**
     * What an application may choose in the web layer without a database (point 53-7-2): what the tests' pack offers for
     * customer_chat, and two tasks more, so that a test sees more than one, with a model of another provider.
     */
    static final ModelOffers MODEL_OFFERS = () -> {
        Map<String, List<ModelOffers.Offer>> offers = new HashMap<>(RegionPacks.read(REGION).offers());
        offers.put("summary", List.of(new ModelOffers.Offer("other/model", "other"), new ModelOffers.Offer("anthropic/claude-haiku-5-5", "anthropic")));
        offers.put("a_task", List.of(new ModelOffers.Offer("other/model", "other")));
        return offers;
    };

    /** The applications' choices of models of that web layer. */
    static final StandInModelChoices MODEL_CHOICES = new StandInModelChoices();

    /** Keeps the choices in memory, by tenant, application and task, for applications with a key in {@link #MODEL_KEYS}. */
    static final class StandInModelChoices implements ModelChoices {

        final List<String> calls = new CopyOnWriteArrayList<>();
        private final Map<String, List<String>> chosen = new ConcurrentHashMap<>();

        @Override
        public Set<String> choose(Owner caller, String task, List<String> models, Set<String> providers) {
            calls.add(caller.tenantId() + "/" + caller.applicationId() + " chooses " + models + " for " + task);
            Set<String> without = new TreeSet<>(providers);
            without.removeAll(MODEL_KEYS.providersInUse(caller.tenantId(), caller.applicationId()));
            if (without.isEmpty()) {
                chosen.put(caller.tenantId() + "/" + caller.applicationId() + " " + task, List.copyOf(models));
            }
            return without;
        }

        @Override
        public Map<String, List<String>> list(Owner caller) {
            String application = caller.tenantId() + "/" + caller.applicationId() + " ";
            return chosen.entrySet().stream().filter(choice -> choice.getKey().startsWith(application))
                    .collect(Collectors.toMap(choice -> choice.getKey().substring(application.length()), Map.Entry::getValue));
        }

        @Override
        public List<String> chosen(String tenantId, String applicationId, String task) {
            return chosen.getOrDefault(tenantId + "/" + applicationId + " " + task, List.of());
        }

        void reset() {
            calls.clear();
            chosen.clear();
        }
    }

    /**
     * Keeps the keys placed in memory, by tenant, application and provider, and remembers every call without its key.
     * Unlike the real keys it refuses nothing, so a test sees what the controller lets through. It lists the keys in the
     * reverse order of their providers, so a test sees the controller put them in order.
     */
    static final class StandInModelKeys implements ModelKeys {

        final List<String> calls = new CopyOnWriteArrayList<>();
        private final Map<String, Placed> inUse = new ConcurrentHashMap<>();
        private final AtomicInteger placedSoFar = new AtomicInteger();

        /** A key in use, with what the real keys keep with it. */
        record Placed(PlacedKey shown, ModelKey key, String attestedVersion, String placedBy) {
        }

        @Override
        public synchronized PlacedKey place(Owner caller, String provider, ModelKey key, String attestedVersion) {
            calls.add("place " + caller.tenantId() + "/" + caller.applicationId() + " " + provider);
            PlacedKey shown = new PlacedKey("mkey_test" + placedSoFar.incrementAndGet(), provider, key.last4(), Instant.now());
            inUse.put(at(caller.tenantId(), caller.applicationId(), provider), new Placed(shown, key, attestedVersion, caller.keyId()));
            return shown;
        }

        @Override
        public synchronized boolean remove(Owner caller, String provider) {
            calls.add("remove " + caller.tenantId() + "/" + caller.applicationId() + " " + provider);
            return inUse.remove(at(caller.tenantId(), caller.applicationId(), provider)) != null;
        }

        @Override
        public List<PlacedKey> list(Owner caller) {
            calls.add("list " + caller.tenantId() + "/" + caller.applicationId());
            String application = at(caller.tenantId(), caller.applicationId(), "");
            return inUse.entrySet().stream()
                    .filter(placed -> placed.getKey().startsWith(application))
                    .map(placed -> placed.getValue().shown())
                    .sorted(Comparator.comparing(PlacedKey::provider).reversed())
                    .toList();
        }

        @Override
        public Optional<InUse> read(String tenantId, String applicationId, String provider) {
            return Optional.ofNullable(inUse.get(at(tenantId, applicationId, provider))).map(placed -> {
                Refusal refusal = placed.shown().refusal();
                return refusal == null ? new Opened(placed.shown().modelKeyId(), placed.key())
                        : (InUse) new Refused(placed.shown().modelKeyId(), refusal);
            });
        }

        @Override
        public Set<String> providersInUse(String tenantId, String applicationId) {
            String application = at(tenantId, applicationId, "");
            return inUse.entrySet().stream().filter(placed -> placed.getKey().startsWith(application))
                    .map(placed -> placed.getValue().shown().provider()).collect(Collectors.toSet());
        }

        /** Notes a key's first refusal while it is in use, as the real keys do, at the time of the call. */
        @Override
        public synchronized boolean markRefused(String tenantId, String applicationId, String modelKeyId, int status) {
            calls.add("mark refused " + tenantId + "/" + applicationId + " " + modelKeyId + " " + status);
            Refusal.checkStatus(status);
            String application = at(tenantId, applicationId, "");
            for (Map.Entry<String, Placed> placed : inUse.entrySet()) {
                PlacedKey shown = placed.getValue().shown();
                if (placed.getKey().startsWith(application) && shown.modelKeyId().equals(modelKeyId)
                        && shown.refusal() == null) {
                    placed.setValue(new Placed(new PlacedKey(shown.modelKeyId(), shown.provider(), shown.last4(),
                            shown.createdAt(), new Refusal(Instant.now(), status)), placed.getValue().key(),
                            placed.getValue().attestedVersion(), placed.getValue().placedBy()));
                    return true;
                }
            }
            return false;
        }

        /** The key in use for a provider, with what was kept with it, or empty. */
        Optional<Placed> placed(String tenantId, String applicationId, String provider) {
            return Optional.ofNullable(inUse.get(at(tenantId, applicationId, provider)));
        }

        private static String at(String tenantId, String applicationId, String provider) {
            return tenantId + "/" + applicationId + "/" + provider;
        }

        void reset() {
            calls.clear();
            inUse.clear();
        }
    }

    /** The assistants of the web layer without a database (point 164). */
    static final StandInAssistants ASSISTANTS = new StandInAssistants();
    /** Of an application that has set none, so everyone may use its default one. */
    static final Assistants DEFAULT_ASSISTANT = new StandInAssistants();

    /**
     * Keeps the assistants that a test sets in memory, by application and ID, and remembers every call. Every application has each
     * knowledge base, but for one whose ID begins with no. The acl of an assistant lets in who is in one of its groups, and by no
     * host's ID of a user, as nobody knows any here.
     */
    static final class StandInAssistants implements Assistants {

        static final Instant SET_AT = Instant.parse("2027-01-01T00:00:00Z");

        final List<String> calls = new CopyOnWriteArrayList<>();
        /** Whether every application has as many as it may. */
        volatile boolean full;
        private final Map<String, Assistant> kept = new ConcurrentSkipListMap<>();

        @Override
        public Put put(Owner caller, String externalId, Settings settings) {
            calls.add("put " + at(caller, externalId) + " " + settings);
            Optional<String> missing = settings.knowledgeBases().stream().filter(base -> base.startsWith("no")).findFirst();
            if (missing.isPresent()) {
                return new Put.NoKnowledgeBase(missing.get());
            }
            if (full) {
                return new Put.OverLimit();
            }
            Assistant assistant = new Assistant(externalId, settings, SET_AT, SET_AT);
            return kept.put(at(caller, externalId), assistant) == null && !externalId.equals(DEFAULT) ? new Put.Made(assistant)
                    : new Put.Changed(assistant);
        }

        @Override
        public Optional<Assistant> find(Owner caller, String externalId) {
            calls.add("find " + at(caller, externalId));
            return Optional.ofNullable(kept.get(at(caller, externalId))).or(() -> externalId.equals(DEFAULT)
                    ? Optional.of(new Assistant(DEFAULT, DEFAULT_SETTINGS, SET_AT, SET_AT)) : Optional.empty());
        }

        @Override
        public List<Assistant> list(Owner caller, String after, int limit) {
            calls.add("list " + at(caller, after) + " " + limit);
            return kept.entrySet().stream().filter(each -> each.getKey().startsWith(at(caller, "")))
                    .filter(each -> each.getKey().compareTo(at(caller, after)) > 0).limit(limit).map(Map.Entry::getValue).toList();
        }

        @Override
        public boolean remove(Owner caller, String externalId) {
            calls.add("remove " + at(caller, externalId));
            return kept.remove(at(caller, externalId)) != null;
        }

        @Override
        public List<String> answeringFrom(Owner caller, String knowledgeBase) {
            return kept.entrySet().stream().filter(each -> each.getKey().startsWith(at(caller, ""))).map(Map.Entry::getValue)
                    .filter(each -> each.settings().knowledgeBases().contains(knowledgeBase)).map(Assistant::externalId).toList();
        }

        @Override
        public Optional<Settings> open(Owner caller, String externalId, String endUserId, List<String> groups) {
            calls.add("open " + at(caller, externalId) + " for " + endUserId + (groups.isEmpty() ? "" : " in " + groups));
            List<String> entries = Acl.entriesFor(Optional.of(endUserId), groups);
            return Optional.ofNullable(kept.get(at(caller, externalId))).map(Assistant::settings)
                    .or(() -> externalId.equals(DEFAULT) ? Optional.of(DEFAULT_SETTINGS) : Optional.empty())
                    .filter(settings -> !Collections.disjoint(settings.acl(), entries));
        }

        private static String at(Owner caller, String externalId) {
            return caller.tenantId() + "/" + caller.applicationId() + " " + externalId;
        }

        void reset() {
            calls.clear();
            kept.clear();
            full = false;
        }
    }

    /** The documents and jobs of the web layer without a database (point 144). */
    static final StandInKnowledgeBases KNOWLEDGE_BASES = new StandInKnowledgeBases();
    static final StandInDocuments DOCUMENTS = new StandInDocuments();
    /** The uploaded files of the web layer without a database (point 170). */
    static final StandInFiles FILES = new StandInFiles();
    static final StandInJobs JOBS = new StandInJobs();
    static final StandInRetrieval RETRIEVAL = new StandInRetrieval();
    /** Of an application that has pushed no documents. */
    static final Retrieval NO_DOCUMENTS = new StandInRetrieval();

    /** Finds what a test put there, and remembers every call. */
    static final class StandInRetrieval implements Retrieval {

        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile List<Passage> passages = List.of();
        /** That of the last search, or null. */
        volatile Filter filter;

        /** Every application has each, but for one whose ID begins with no. */
        @Override
        public Result find(Owner caller, List<String> knowledgeBases, String externalUserId, List<String> groups, Filter filter,
                String question, int limit) {
            this.filter = filter;
            calls.add(caller.tenantId() + "/" + caller.applicationId() + " " + knowledgeBases
                    + (externalUserId == null ? "" : " for " + externalUserId) + (groups.isEmpty() ? "" : " in " + groups)
                    + " " + limit + " " + question);
            return knowledgeBases.stream().filter(named -> named.startsWith("no")).findFirst()
                    .<Result>map(Result.NoKnowledgeBase::new).orElse(new Result.Found(passages));
        }

        @Override
        public List<Passage> find(Owner caller, List<String> knowledgeBases, String endUserId, List<String> groups, Filter filter,
                Gateway.Checked question, String before, DataClass dataClass, int limit) {
            find(caller, knowledgeBases, null, groups, filter, question.text() + " (" + dataClass.wireName() + ")", limit);
            return passages;
        }

        void reset() {
            calls.clear();
            passages = List.of();
            filter = null;
        }
    }

    /** Keeps the knowledge bases in memory, by application and ID, and remembers every call. None has one it did not make. */
    static final class StandInKnowledgeBases implements KnowledgeBases {

        static final Instant MADE_AT = Instant.parse("2027-01-01T00:00:00Z");

        final List<String> calls = new CopyOnWriteArrayList<>();
        /** Whether every application has as many as it may. */
        volatile boolean full;
        private final Map<String, KnowledgeBase> kept = new ConcurrentSkipListMap<>();

        @Override
        public Put put(Owner caller, String externalId, String name) {
            calls.add("put " + at(caller, externalId) + " " + name);
            if (full) {
                return new Put.OverLimit();
            }
            KnowledgeBase base = new KnowledgeBase(externalId, name, MADE_AT);
            return kept.put(at(caller, externalId), base) == null ? new Put.Made(base) : new Put.Named(base);
        }

        /** Every application has each, but for one whose ID begins with no. */
        @Override
        public Optional<String> missing(Owner caller, List<String> externalIds) {
            return externalIds.stream().filter(named -> named.startsWith("no")).findFirst();
        }

        @Override
        public Optional<KnowledgeBase> find(Owner caller, String externalId) {
            calls.add("find " + at(caller, externalId));
            return Optional.ofNullable(kept.get(at(caller, externalId)))
                    .or(() -> externalId.equals(DEFAULT) ? Optional.of(new KnowledgeBase(DEFAULT, DEFAULT, MADE_AT)) : Optional.empty());
        }

        @Override
        public List<KnowledgeBase> list(Owner caller, String after, int limit) {
            calls.add("list " + at(caller, after) + " " + limit);
            return kept.entrySet().stream().filter(each -> each.getKey().startsWith(at(caller, "")))
                    .filter(each -> each.getKey().compareTo(at(caller, after)) > 0).limit(limit).map(Map.Entry::getValue).toList();
        }

        @Override
        public boolean remove(Owner caller, String externalId) {
            calls.add("remove " + at(caller, externalId));
            return kept.remove(at(caller, externalId)) != null;
        }

        private static String at(Owner caller, String externalId) {
            return caller.tenantId() + "/" + caller.applicationId() + " " + externalId;
        }

        void reset() {
            calls.clear();
            kept.clear();
            full = false;
        }
    }

    /**
     * Keeps the documents pushed in memory, by application, knowledge base and ID, takes none in, and remembers every call.
     * Every application has each knowledge base, but for one whose ID begins with no.
     */
    static final class StandInDocuments implements Documents {

        static final Instant PUSHED_AT = Instant.parse("2026-12-29T00:00:00Z");

        final List<String> calls = new CopyOnWriteArrayList<>();
        /** What was pushed last, as it came. */
        volatile Content pushed;
        /** What was changed last, as it came. */
        volatile Change changed;
        /** The class above which a push is refused. */
        volatile DataClass ceiling = DataClass.SENSITIVE;
        /** Whether the application is full, so that a push is refused. */
        volatile boolean full;
        volatile boolean waitsForBudget;
        /** What a push of a long text waits for, as for a slow database, or null. */
        volatile CountDownLatch wait;
        private final Map<String, Document> kept = new ConcurrentSkipListMap<>();

        @Override
        public Pushed push(Owner caller, String knowledgeBase, String externalId, Content content) {
            String at = at(caller, knowledgeBase, externalId);
            calls.add("push " + at);
            if (knowledgeBase.startsWith("no")) {
                return new Pushed.NoKnowledgeBase();
            }
            if (content.fileId() != null && !FILES.kept.containsKey(content.fileId())) {
                return new Pushed.NoFile();
            }
            pushed = content;
            CountDownLatch database = wait;
            if (database != null && content.text() != null && content.text().length() > 100_000) {
                try {
                    database.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            DataClass dataClass = content.dataClass() == null ? DataClass.INTERNAL : content.dataClass();
            if (dataClass.compareTo(ceiling) > 0) {
                return new Pushed.AboveCeiling(dataClass, ceiling);
            }
            if (full) {
                return new Pushed.OverLimit(10_001);
            }
            Document before = kept.get(at);
            Document next = new Document(knowledgeBase, externalId, content.title(), content.url(), content.locale(), dataClass,
                    content.acl(), content.attributes(), before == null ? 1 : before.version() + 1,
                    before == null ? null : before.searchableVersion(), 3, "job_1", PUSHED_AT, PUSHED_AT, waitsForBudget);
            kept.put(at, next);
            return new Pushed.Taken(next);
        }

        @Override
        public Optional<Document> change(Owner caller, String knowledgeBase, String externalId, Change change) {
            calls.add("change " + at(caller, knowledgeBase, externalId));
            changed = change;
            return Optional.ofNullable(kept.computeIfPresent(at(caller, knowledgeBase, externalId), (at, before) -> new Document(
                    knowledgeBase, externalId, before.title(), change.url() == null ? before.url() : change.url(),
                    change.locale() == null ? before.locale() : change.locale(),
                    change.dataClass() == null ? before.dataClass() : change.dataClass(),
                    change.acl() == null ? before.acl() : change.acl(),
                    change.attributes() == null ? before.attributes() : change.attributes(), before.version(),
                    before.searchableVersion(), before.pieces(), before.jobId(), PUSHED_AT, PUSHED_AT.plusSeconds(60), waitsForBudget)));
        }

        @Override
        public Optional<Document> find(Owner caller, String knowledgeBase, String externalId) {
            calls.add("find " + at(caller, knowledgeBase, externalId));
            return Optional.ofNullable(kept.get(at(caller, knowledgeBase, externalId)));
        }

        @Override
        public Optional<List<Document>> list(Owner caller, String knowledgeBase, String after, int limit) {
            calls.add("list " + at(caller, knowledgeBase, after) + " " + limit);
            return knowledgeBase.startsWith("no") ? Optional.empty() : Optional.of(kept.entrySet().stream()
                    .filter(each -> each.getKey().startsWith(at(caller, knowledgeBase, "")))
                    .filter(each -> each.getKey().compareTo(at(caller, knowledgeBase, after)) > 0).limit(limit).map(Map.Entry::getValue)
                    .toList());
        }

        @Override
        public long pieces(Owner caller) {
            calls.add("pieces " + caller.tenantId() + "/" + caller.applicationId());
            return kept.values().stream().mapToLong(Document::pieces).sum();
        }

        @Override
        public boolean remove(Owner caller, String knowledgeBase, String externalId) {
            calls.add("remove " + at(caller, knowledgeBase, externalId));
            return kept.remove(at(caller, knowledgeBase, externalId)) != null;
        }

        private static String at(Owner caller, String knowledgeBase, String externalId) {
            return caller.tenantId() + "/" + caller.applicationId() + " " + knowledgeBase + " " + externalId;
        }

        void reset() {
            calls.clear();
            kept.clear();
            pushed = null;
            ceiling = DataClass.SENSITIVE;
            wait = null;
            full = false;
            waitsForBudget = false;
        }
    }

    /** Keeps what was uploaded in memory, whoever asks, and remembers every call. */
    static final class StandInFiles implements UploadedFiles {

        static final Instant EXPIRES_AT = Instant.parse("2027-01-03T00:00:00Z");

        final List<String> calls = new CopyOnWriteArrayList<>();
        /** What each file holds, by its ID. */
        final Map<String, byte[]> kept = new ConcurrentHashMap<>();
        /** What came last, as it came. */
        volatile Upload came;
        /** Whether the application's files have no room for one more. */
        volatile boolean full;
        /** Whether the storage of files does not answer. */
        volatile boolean down;

        @Override
        public Kept keep(Owner caller, Upload upload) {
            calls.add("keep " + caller.tenantId() + "/" + caller.applicationId() + " " + upload.name());
            came = upload;
            if (down) {
                return new Kept.NoStorage();
            }
            if (full) {
                return new Kept.OverLimit(MAX_IN_ALL + 1);
            }
            String id = "file_" + calls.size();
            try {
                kept.put(id, Files.readAllBytes(upload.content()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return new Kept.Done(new UploadedFile(id, upload.name(), upload.size(), EXPIRES_AT));
        }

        @Override
        public long size(Owner caller) {
            return kept.values().stream().mapToLong(file -> file.length).sum();
        }

        void reset() {
            calls.clear();
            kept.clear();
            came = null;
            full = false;
            down = false;
        }
    }

    /** Has the jobs a test gives it, whoever asks, and remembers every call. */
    static final class StandInJobs implements Jobs {

        final List<String> calls = new CopyOnWriteArrayList<>();
        final Map<String, Job> jobs = new ConcurrentHashMap<>();

        @Override
        public String start(Owner caller, String type, JobPort.Line line) {
            throw new UnsupportedOperationException("No controller starts a job itself");
        }

        @Override
        public void cancel(Owner caller, String jobId) {
            throw new UnsupportedOperationException("No controller cancels a job itself");
        }

        @Override
        public Optional<Job> find(Owner caller, String jobId) {
            calls.add("find " + caller.tenantId() + "/" + caller.applicationId() + " " + jobId);
            return Optional.ofNullable(jobs.get(jobId));
        }

        void reset() {
            calls.clear();
            jobs.clear();
        }
    }

    /**
     * Answers every check of a key as a test told it to, or that the provider took the key, and remembers every check by
     * its tenant and provider. The keys it was asked about are kept apart, to be compared, so that no failure prints one.
     */
    static final class StandInKeyChecks implements ModelKeyChecks {

        final List<String> calls = new CopyOnWriteArrayList<>();
        private final List<String> keys = new CopyOnWriteArrayList<>();
        private volatile KeyCheck answer = new KeyTaken();

        @Override
        public KeyCheck checkKey(String tenantId, String provider, String apiKey) {
            calls.add(tenantId + " checks a key for " + provider);
            keys.add(apiKey);
            return answer;
        }

        /** What every check answers from now on. */
        void answer(KeyCheck next) {
            answer = next;
        }

        /** Whether the keys checked so far are these, in this order, each as it was sent. */
        boolean checked(String... sent) {
            return keys.equals(List.of(sent));
        }

        void reset() {
            calls.clear();
            keys.clear();
            answer = new KeyTaken();
        }
    }

    /**
     * Reports what a test set, or a window of November 2026 without any use, and remembers whom it was asked for and with
     * which times. A window that does not end after it starts is refused, as the real reports refuse it.
     */
    static final class StandInUsage implements UsageReports {

        final List<String> asked = new CopyOnWriteArrayList<>();
        volatile Report next;

        @Override
        public Report report(String tenantId, String applicationId, Instant from, Instant to) {
            asked.add(tenantId + "/" + applicationId + " " + from + " " + to);
            Instant start = from != null ? from : Instant.parse("2026-10-31T15:00:00Z");
            Instant end = to != null ? to : Instant.parse("2026-11-30T15:00:00Z");
            if (!start.isBefore(end)) {
                throw new IllegalArgumentException("from must come before to");
            }
            Report set = next;
            return set != null ? set : new Report(start, end, 0, 0, BigDecimal.ZERO, List.of(), List.of());
        }

        void reset() {
            asked.clear();
            next = null;
        }
    }

    /** The api's budgets on a test's database (M3-6-2): the default above, by the month of the tests' pack's time zone. */
    static Budgets budgets(DatabasePort database) {
        return new DatabaseBudgets(database, RegionPacks.read(REGION).policy().timeZone(), DEFAULT_BUDGET, Clock.systemUTC());
    }

    /**
     * The timer threads of the models' libraries that are alive now: each adapter behind OpenAI's library or Anthropic's
     * has one from the moment it is made until it is closed (M3-11-2, M3-9-3), so a test can tell whether the adapters it
     * made were closed.
     */
    static Set<Thread> libraryTimers() {
        Set<Thread> timers = new HashSet<>();
        Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.isAlive() && thread.getName().equals("DefaultSleeper"))
                .forEach(timers::add);
        return timers;
    }

    /** Whether each of these threads ends within 5 seconds. */
    static boolean allEnd(Set<Thread> threads) throws InterruptedException {
        for (Thread thread : threads) {
            thread.join(Duration.ofSeconds(5));
        }
        return threads.stream().noneMatch(Thread::isAlive);
    }

    /**
     * Whether each of these threads ends within 5 seconds while what holds them is still reachable. A model's library
     * closes its timer, and the JDK ends a timer's thread, once a GC has found that nothing reaches them, so the thread of
     * an adapter that nothing reaches may end though the adapter was never closed. Only while the adapter is reachable
     * does its thread's end show that it was closed (point 53-4-2-1).
     *
     * @param holder what reaches the adapters whose threads these are, such as the adapters of a role
     */
    static boolean allEndWhileHeld(Set<Thread> threads, Object holder) throws InterruptedException {
        try {
            return allEnd(threads);
        } finally {
            Reference.reachabilityFence(holder);
        }
    }
    /** Real tokens signed with {@link #SESSION_KEY}, which need no database, so a test can check what the api issued. */
    static final SessionTokens SESSION_TOKENS = new SignedSessionTokens(Clock.systemUTC(), SESSION_KEY, List.of());
    /** Well formed, so it passes the format check of a real lookup too. Public, as every site key is. */
    static final String SITE_KEY = "aie_site_test_dev_" + "0123456789".repeat(4);
    static final Owner SITE_KEY_OWNER = new Owner("site_test", "ten_test", "app_test");
    /** Knows {@link #SITE_KEY} for https://shop.example.com and http://localhost:3000, and no other key. */
    static final SiteKeyLookup SITE_KEYS = (siteKey, origin) -> !SITE_KEY.equals(siteKey)
            ? new SiteKeyLookup.Checked.Unknown()
            : origin != null && Set.of("https://shop.example.com", "http://localhost:3000").contains(origin)
                    ? new SiteKeyLookup.Checked.Allowed(SITE_KEY_OWNER)
                    : new SiteKeyLookup.Checked.OtherOrigin();
    /** Knows {@link #KEY} and nothing else. */
    static final ApiKeyLookup LOOKUP = key -> KEY.equals(key) ? Optional.of(OWNER) : Optional.empty();
    /**
     * ten_lower is a lower tenant with one application of each environment, such as app_lowertest, and ten_empty one
     * without any. The IDs are well formed, so a session token for them checks out.
     */
    static final LowerTenants LOWER_TENANTS = (caller, environment, tenant) -> switch (tenant) {
        case "ten_lower" -> new Acting.As(new Owner(caller.keyId(), "ten_lower", "app_lower" + environment));
        case "ten_empty" -> new Acting.NoSingleApplication();
        default -> new Acting.NotALowerTenant();
    };
    /** Lets every request run and remembers nothing. IdempotencyTest checks the real keys on a database. */
    static final IdempotencyKeys NO_REPLAYS = new IdempotencyKeys() {

        @Override
        public Claim claim(Key key, String fingerprint) {
            return new Claim.Acquired();
        }

        @Override
        public Claim claim(Key key, String fingerprint, String messageId) {
            return new Claim.Acquired();
        }

        @Override
        public void finish(Key key, int status, String body) {
        }

        @Override
        public void refuse(Key key, String messageId, int status, String body) {
        }

        @Override
        public void release(Key key) {
        }
    };

    private TestApi() {
    }

    static ConfigurableApplicationContext start(String... args) {
        return start(LOOKUP, new StandInKeys(), args);
    }

    /** With limits on the request bodies the instance holds and waits for, such as small ones a test can fill (point 92). */
    static ConfigurableApplicationContext start(BodyLimits bodies, String... args) {
        return start(bodies, new StandInAnswers(), NO_REPLAYS, args);
    }

    /** With body limits, the stand-in a test steers its answers through, and the Idempotency-Keys it gives (point 92). */
    static ConfigurableApplicationContext start(BodyLimits bodies, StandInAnswers answers, IdempotencyKeys idempotency,
            String... args) {
        return start(LOOKUP, new StandInKeys(), new StandInEndUsers(), new StandInConversations(), answers, idempotency,
                StreamLimit.DEFAULT, WAIT, new StandInApplications(), task -> true, bodies, args);
    }

    static ConfigurableApplicationContext start(ApiKeyLookup keys, String... args) {
        return start(keys, new StandInKeys(), args);
    }

    static ConfigurableApplicationContext start(ApiKeyLookup keys, ApiKeyManagement management, String... args) {
        return start(keys, management, new StandInEndUsers(), args);
    }

    static ConfigurableApplicationContext start(
            ApiKeyLookup keys, ApiKeyManagement management, EndUsers endUsers, String... args) {
        return start(keys, management, endUsers, new StandInConversations(), args);
    }

    static ConfigurableApplicationContext start(ApiKeyLookup keys, ApiKeyManagement management, EndUsers endUsers,
            Conversations conversations, String... args) {
        return start(keys, management, endUsers, conversations, new StandInAnswers(), args);
    }

    /** With the stand-in a test steers its answers through. Messages finds what that stand-in answered. */
    static ConfigurableApplicationContext start(ApiKeyLookup keys, ApiKeyManagement management, EndUsers endUsers,
            Conversations conversations, StandInAnswers answers, String... args) {
        return start(keys, management, endUsers, conversations, answers, NO_REPLAYS, args);
    }

    /** With the Idempotency-Keys a test gives too, such as ones that remember what the filter asked of them. */
    static ConfigurableApplicationContext start(ApiKeyLookup keys, ApiKeyManagement management, EndUsers endUsers,
            Conversations conversations, StandInAnswers answers, IdempotencyKeys idempotency, String... args) {
        return start(keys, management, endUsers, conversations, answers, idempotency, StreamLimit.DEFAULT, args);
    }

    /** With a stream limit too, such as a small one a test can fill (point 40). */
    static ConfigurableApplicationContext start(ApiKeyLookup keys, ApiKeyManagement management, EndUsers endUsers,
            Conversations conversations, StandInAnswers answers, IdempotencyKeys idempotency, StreamLimit streams,
            String... args) {
        return start(keys, management, endUsers, conversations, answers, idempotency, streams, WAIT, args);
    }

    /** With a wait too, such as a long one that an answer must end within even on a busy machine (point 42). */
    static ConfigurableApplicationContext start(ApiKeyLookup keys, ApiKeyManagement management, EndUsers endUsers,
            Conversations conversations, StandInAnswers answers, IdempotencyKeys idempotency, StreamLimit streams,
            AnswerWait wait, String... args) {
        return start(keys, management, endUsers, conversations, answers, idempotency, streams, wait,
                new StandInApplications(), args);
    }

    /** With the applications too, such as one whose default data class a test sets (M3-3). Every task is open. */
    static ConfigurableApplicationContext start(ApiKeyLookup keys, ApiKeyManagement management, EndUsers endUsers,
            Conversations conversations, StandInAnswers answers, IdempotencyKeys idempotency, StreamLimit streams,
            AnswerWait wait, Applications applications, String... args) {
        return start(keys, management, endUsers, conversations, answers, idempotency, streams, wait, applications,
                task -> true, args);
    }

    /** The spans that ended in this context so far, in the order they ended (M3-7-3-1). */
    static List<SpanData> spans(ConfigurableApplicationContext context) {
        return context.getBean(InMemorySpanExporter.class).getFinishedSpanItems();
    }

    /** The data points of http.server.request.duration in this context so far (M3-7-4-2). */
    static List<HistogramPointData> requests(ConfigurableApplicationContext context) {
        return context.getBean(InMemoryMetricReader.class).collectAllMetrics().stream()
                .filter(metric -> metric.getName().equals("http.server.request.duration"))
                .map(MetricData::getHistogramData).flatMap(data -> data.getPoints().stream()).toList();
    }

    /** With the gate too, such as one that a test closes (M3-4-4). */
    static ConfigurableApplicationContext start(ApiKeyLookup keys, ApiKeyManagement management, EndUsers endUsers,
            Conversations conversations, StandInAnswers answers, IdempotencyKeys idempotency, StreamLimit streams,
            AnswerWait wait, Applications applications, TaskGate gate, String... args) {
        return start(keys, management, endUsers, conversations, answers, idempotency, streams, wait, applications, gate,
                BodyLimits.DEFAULT, args);
    }

    private static ConfigurableApplicationContext start(ApiKeyLookup keys, ApiKeyManagement management,
            EndUsers endUsers, Conversations conversations, StandInAnswers answers, IdempotencyKeys idempotency,
            StreamLimit streams, AnswerWait wait, Applications applications, TaskGate gate, BodyLimits bodies,
            String... args) {
        return ApiRole.serve(context -> {
            // Each context its own exporter, reader and tracing, since a context that closes shuts them down (M3-7-3-1).
            InMemorySpanExporter spans = InMemorySpanExporter.create();
            InMemoryMetricReader metrics = InMemoryMetricReader.create();
            OtelTelemetry telemetry = OtelTelemetry.exportingTo(spans, metrics);
            context.registerBean(InMemorySpanExporter.class, () -> spans);
            context.registerBean(InMemoryMetricReader.class, () -> metrics);
            context.registerBean(TelemetryPort.class, () -> telemetry);
            context.registerBean(Tracing.class, () -> new PortTracing(telemetry));
            context.registerBean(TaskGate.class, () -> gate);
            context.registerBean(UsageReports.class, () -> USAGE);
            context.registerBean(ModelKeys.class, () -> MODEL_KEYS);
            context.registerBean(ModelKeyProviders.class, () -> TENANT_KEY_PROVIDERS);
            context.registerBean(ModelKeyChecks.class, () -> KEY_CHECKS);
            context.registerBean(ModelChoices.class, () -> MODEL_CHOICES);
            context.registerBean(ModelOffers.class, () -> MODEL_OFFERS);
            context.registerBean(KnowledgeBases.class, () -> KNOWLEDGE_BASES);
            context.registerBean(Documents.class, () -> DOCUMENTS);
            context.registerBean(UploadedFiles.class, () -> FILES);
            context.registerBean(PageReader.class, () -> PageText::of);
            context.registerBean(Jobs.class, () -> JOBS);
            context.registerBean(Retrieval.class, () -> RETRIEVAL);
            context.registerBean(StreamLimit.class, () -> streams);
            context.registerBean(BodyLimits.class, () -> bodies);
            context.registerBean(ApiKeyLookup.class, () -> keys);
            context.registerBean(ApiKeyManagement.class, () -> management);
            context.registerBean(IdempotencyKeys.class, () -> idempotency);
            context.registerBean(LowerTenants.class, () -> LOWER_TENANTS);
            context.registerBean(EndUsers.class, () -> endUsers);
            context.registerBean(SessionGroups.class, () -> SESSION_GROUPS);
            context.registerBean(Applications.class, () -> applications);
            context.registerBean(SiteKeyLookup.class, () -> SITE_KEYS);
            context.registerBean(SessionTokens.class, () -> SESSION_TOKENS);
            context.registerBean(Conversations.class, () -> conversations);
            context.registerBean(Assistants.class, () -> ASSISTANTS);
            context.registerBean(Answers.class, () -> answers);
            context.registerBean(Messages.class, () -> new StandInMessages(answers));
            context.registerBean(EventSignals.class, () -> EventSignals.NONE);
            context.registerBean(AnswerWait.class, () -> wait);
        }, args);
    }

    /** Short, so that an answer that does not end in time costs a test a moment, not the contract's 120 seconds. */
    static final AnswerWait WAIT = new AnswerWait(Duration.ofMillis(300));

    static int port(ConfigurableApplicationContext context) {
        return ((ServletWebServerApplicationContext) context).getWebServer().getPort();
    }

    /** Creates keys it makes up, revokes only the keys it was told about, each once, and remembers every call. */
    static final class StandInKeys implements ApiKeyManagement {

        static final Instant CREATED_AT = Instant.parse("2026-11-08T00:00:00Z");

        final List<String> calls = new CopyOnWriteArrayList<>();
        private final Set<String> revocable = ConcurrentHashMap.newKeySet();

        void allow(String... keyIds) {
            revocable.addAll(List.of(keyIds));
        }

        @Override
        public CreatedKey create(Owner caller, String name, Instant expiresAt) {
            calls.add(caller.keyId() + " of " + caller.tenantId() + "/" + caller.applicationId() + " creates " + name
                    + (expiresAt == null ? "" : " until " + expiresAt));
            if ("stopped".equals(name)) {
                throw new KeyStoppedException(caller.keyId());
            }
            return new CreatedKey("key_created" + calls.size(), "aie_test_dev_" + "5".repeat(40), name, CREATED_AT, expiresAt);
        }

        /** One key more than a page of 20 holds, newest first; every other one has no more than it must. */
        static final List<WorkingKey> WORKING = IntStream.iterate(30, number -> number > 9, number -> number - 1)
                .mapToObj(number -> number % 2 == 0 ? new WorkingKey("key_" + number, null, null, CREATED_AT, null)
                        : new WorkingKey("key_" + number, "ci", "key_test", CREATED_AT, CREATED_AT.plusSeconds(number))).toList();

        @Override
        public List<WorkingKey> list(Owner caller, int limit, String after) {
            calls.add(caller.keyId() + " of " + caller.tenantId() + "/" + caller.applicationId() + " lists its keys");
            return WORKING.stream().filter(key -> after == null || key.keyId().compareTo(after) < 0).limit(limit).toList();
        }

        @Override
        public boolean revoke(Owner caller, String keyId) {
            calls.add(caller.keyId() + " of " + caller.tenantId() + "/" + caller.applicationId() + " revokes " + keyId);
            return revocable.remove(keyId);
        }
    }

    /** Gives every application the default data class a test sets, public unless it does, and remembers every call. */
    static final class StandInApplications implements Applications {

        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile DataClass defaultClass = DataClass.PUBLIC;

        @Override
        public DataClass defaultDataClass(Owner caller) {
            calls.add(caller.tenantId() + "/" + caller.applicationId() + " reads its default data class");
            return defaultClass;
        }
    }

    static final StandInSessionGroups SESSION_GROUPS = new StandInSessionGroups();

    /** Keeps the groups of sessions in memory, by application and session. */
    static final class StandInSessionGroups implements SessionGroups {

        /** The groups of a session, and until when. */
        record Kept(List<String> groups, Instant until) {
        }

        final Map<String, Kept> kept = new ConcurrentHashMap<>();

        @Override
        public void keep(Owner caller, String sessionId, List<String> groups, Instant until) {
            kept.put(at(caller, sessionId), new Kept(groups, until));
        }

        @Override
        public List<String> of(Owner caller, String sessionId) {
            return Optional.ofNullable(kept.get(at(caller, sessionId))).map(Kept::groups).orElse(List.of());
        }

        static String at(Owner caller, String sessionId) {
            return caller.tenantId() + "/" + caller.applicationId() + " " + sessionId;
        }
    }

    /**
     * Gives each host ID of each application, checked by the host or not, and each anonymous session an end user of its
     * own, and remembers every call.
     */
    static final class StandInEndUsers implements EndUsers {

        final List<String> calls = new CopyOnWriteArrayList<>();
        private final Map<String, String> ids = new ConcurrentHashMap<>();
        /** The host's IDs of those whom it has checked, by application and end user. */
        private final Map<String, String> checked = new ConcurrentHashMap<>();
        private final AtomicInteger made = new AtomicInteger();

        @Override
        public String resolve(Owner caller, String externalId) {
            String application = caller.tenantId() + "/" + caller.applicationId();
            calls.add(application + " resolves " + externalId);
            String endUserId = ids.computeIfAbsent(application + " " + externalId, unused -> "eu_stand" + made.incrementAndGet());
            checked.put(application + " " + endUserId, externalId);
            return endUserId;
        }

        @Override
        public String resolveUnverified(Owner caller, String externalId) {
            String application = caller.tenantId() + "/" + caller.applicationId();
            calls.add(application + " resolves unverified " + externalId);
            return ids.computeIfAbsent(application + " unverified " + externalId, unused -> "eu_stand" + made.incrementAndGet());
        }

        @Override
        public String anonymous(Owner caller) {
            calls.add(caller.tenantId() + "/" + caller.applicationId() + " makes an anonymous end user");
            return "eu_stand" + made.incrementAndGet();
        }

        @Override
        public Optional<String> externalId(Owner caller, String endUserId) {
            return Optional.ofNullable(checked.get(caller.tenantId() + "/" + caller.applicationId() + " " + endUserId));
        }
    }

    /**
     * Starts conversations with IDs it makes up, finds a conversation only for the application that started it, and
     * remembers every call.
     */
    static final class StandInConversations implements Conversations {

        static final Instant STARTED_AT = Instant.parse("2026-11-13T00:00:00Z");

        final List<String> calls = new CopyOnWriteArrayList<>();
        private final Map<String, Conversation> started = new ConcurrentHashMap<>();
        private final AtomicInteger made = new AtomicInteger();

        @Override
        public Conversation start(Owner caller, String endUserId, String assistant, String locale) {
            String application = caller.tenantId() + "/" + caller.applicationId();
            calls.add(application + " starts for " + endUserId + " in " + locale + (assistant.equals("default") ? "" : " with " + assistant));
            Conversation conversation = new Conversation("conv_stand" + made.incrementAndGet(), endUserId, assistant, locale, STARTED_AT,
                    DataClass.PUBLIC);
            started.put(application + " " + conversation.conversationId(), conversation);
            return conversation;
        }

        @Override
        public Optional<Conversation> find(Owner caller, String conversationId) {
            String application = caller.tenantId() + "/" + caller.applicationId();
            calls.add(application + " finds " + conversationId);
            return Optional.ofNullable(started.get(application + " " + conversationId));
        }
    }

    /** The question and answer an ask stored, or a failed test when it stored nothing. */
    static Messages.Asked asked(Messages.Ask ask) {
        if (ask instanceof Messages.Asked asked) {
            return asked;
        }
        throw new AssertionError("The ask stored nothing: " + ask);
    }

    /**
     * Answers each ask the way a test tells it, and keeps every answer and its events for StandInMessages to find: in
     * progress first, then as it ended. Cancels an answer in progress the way a test tells it too. Remembers every call.
     */
    static final class StandInAnswers implements Answers {

        /** How the asks go from now on. */
        enum Outcome {
            /** "Hello!", at once. */
            COMPLETED,
            /** "Hel", then the model fails, at once. */
            FAILED,
            /** "Hello!", {@link StandInAnswers#soon} after the ask: a tenth of a second unless a test sets it. */
            COMPLETES_SOON,
            /** "Hel" so far, and no end. */
            NEVER_ENDS,
            /** The instance is full. */
            BUSY,
            /** No such conversation. */
            MISSING,
            /** The conversation's assistant, staff, is not for this user, or not there any more (point 164). */
            CLOSED,
            /** The input check blocks what was said, by the rule instruction_override (M3-4-1). */
            BLOCKED,
            /** The tenant has spent its monthly budget (M3-6-2). */
            OVER_BUDGET,
            /** The tenant has as many answers under way as it may have at once (M3-6-3). */
            TOO_MANY_CALLS,
            /** "Hello!", which another request with the same Idempotency-Key asked for a moment before (point 81). */
            ASKED_MEANWHILE
        }

        /** How a cancel of an answer in progress goes from now on. Each answer ends at most once. */
        enum Cancelling {
            /** Its writer ends it as cancelled at once, as a writer on this instance does. */
            AT_ONCE,
            /** Its writer ends it as cancelled 300 ms later, as one on another instance does at its next piece. */
            SOON,
            /** The request is kept, but its writer does not end the answer, as one whose model went quiet. */
            NEVER
        }

        static final Instant ASKED_AT = Instant.parse("2026-11-14T00:00:00Z");
        static final Instant ENDED_AT = Instant.parse("2026-11-14T00:00:01Z");

        final List<String> calls = new CopyOnWriteArrayList<>();
        /** The least data class of each ask, in the order of the asks (M3-3). */
        final List<DataClass> floors = new CopyOnWriteArrayList<>();
        /**
         * The highest class the task's models take: an ask whose floor is above it is NoEligibleModel, after the instance
         * and the conversation were found, as the real answers do (M3-3-2). The stand-in has no watermark.
         */
        volatile DataClass ceiling = DataClass.SENSITIVE;
        final Map<String, Messages.Message> answers = new ConcurrentHashMap<>();
        /** What was asked, which StandInMessages finds too, so that a test can name a user message. */
        final Map<String, Messages.Message> questions = new ConcurrentHashMap<>();
        final Map<String, List<Messages.Event>> events = new ConcurrentHashMap<>();
        volatile Outcome outcome = Outcome.COMPLETED;
        /** How long after its ask an answer that COMPLETES_SOON ends (point 48). */
        volatile Duration soon = Duration.ofMillis(100);
        volatile Cancelling cancelling = Cancelling.AT_ONCE;
        /** The answers a cancel was asked for, each once. */
        final Set<String> requested = ConcurrentHashMap.newKeySet();
        /** Answers whose writers have gone, as when their instance died, so their leases have run out. */
        final Set<String> gone = ConcurrentHashMap.newKeySet();
        /** The IDs of the questions and answers, in the order they were made, which a page of StandInMessages follows. */
        final List<String> order = new CopyOnWriteArrayList<>();
        /** The conversations that have a history: each one asked in, and any a test adds, empty. */
        final Set<String> conversations = ConcurrentHashMap.newKeySet();
        private final AtomicInteger made = new AtomicInteger();

        @Override
        public Messages.CancelRequest cancel(Owner caller, String conversationId, String messageId) {
            calls.add(caller.tenantId() + "/" + caller.applicationId() + " cancels " + messageId + " in " + conversationId);
            Messages.Message answer = answers.get(messageId);
            if (answer == null || !answer.conversationId().equals(conversationId)) {
                return new Messages.CancelRequest.NotFound();
            }
            if (answer.status() != Messages.Status.IN_PROGRESS) {
                return new Messages.CancelRequest.AlreadyEnded(answer.status());
            }
            if (requested.add(messageId)) {
                switch (cancelling) {
                    case AT_ONCE -> cancelled(answer);
                    case SOON -> CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS).execute(() -> cancelled(answer));
                    case NEVER -> {
                    }
                }
            }
            return new Messages.CancelRequest.Recorded();
        }

        /** message.cancelled into the log, with what the answer had; then the answer as it ended. */
        private void cancelled(Messages.Message answer) {
            List<Messages.Event> log = events.get(answer.messageId());
            Messages.Usage usage = new Messages.Usage(6, 3);
            log.add(event(answer, log.size() + 1, Messages.EventType.MESSAGE_CANCELLED, answer.text(), usage, null));
            answers.put(answer.messageId(), new Messages.Message(answer.messageId(), answer.conversationId(),
                    Messages.Role.ASSISTANT, Messages.Status.CANCELLED, answer.text(), usage, null, ASKED_AT, ENDED_AT));
        }

        /** An error with stream_interrupted into the log, as a reader writes it for a writer that has gone; then the answer. */
        private void interrupted(Messages.Message answer) {
            List<Messages.Event> log = events.get(answer.messageId());
            Messages.ErrorCode code = Messages.ErrorCode.STREAM_INTERRUPTED;
            log.add(event(answer, log.size() + 1, Messages.EventType.ERROR, null, null, code));
            answers.put(answer.messageId(), new Messages.Message(answer.messageId(), answer.conversationId(),
                    Messages.Role.ASSISTANT, Messages.Status.FAILED, answer.text(), null, code, ASKED_AT, ENDED_AT));
        }

        @Override
        public Start ask(Owner caller, String conversationId, String text, List<String> groups, DataClass floor, String answerId) {
            calls.add(caller.tenantId() + "/" + caller.applicationId() + (groups.isEmpty() ? "" : " of " + groups)
                    + " asks in " + conversationId + ": " + text);
            floors.add(floor);
            Outcome now = outcome;
            if (now == Outcome.ASKED_MEANWHILE) {
                outcome = Outcome.COMPLETED;
                ask(caller, conversationId, text, groups, floor, answerId);
                outcome = now;
                return new Start.AlreadyAsked();
            }
            if (now == Outcome.BUSY) {
                return new Start.Busy();
            }
            if (now == Outcome.MISSING) {
                return new Start.NotFound();
            }
            if (now == Outcome.CLOSED) {
                return new Start.NoAssistant("staff");
            }
            if (now == Outcome.BLOCKED) {
                return new Start.InputBlocked("instruction_override");
            }
            if (now == Outcome.OVER_BUDGET) {
                return new Start.BudgetExceeded();
            }
            if (now == Outcome.TOO_MANY_CALLS) {
                return new Start.TooManyCalls();
            }
            // Whether it was asked for before is learned last, as the storage tells it.
            if (answers.containsKey(answerId)) {
                return new Start.AlreadyAsked();
            }
            DataClass highest = ceiling;
            if (floor.compareTo(highest) > 0) {
                return new Start.NoEligibleModel(floor, highest);
            }
            String number = Integer.toString(made.incrementAndGet());
            Messages.Message question = new Messages.Message("msg_q" + number, conversationId, Messages.Role.USER,
                    Messages.Status.COMPLETED, text, null, null, ASKED_AT, ASKED_AT);
            Messages.Message started = new Messages.Message(answerId, conversationId, Messages.Role.ASSISTANT,
                    Messages.Status.IN_PROGRESS, "", null, null, ASKED_AT, null);
            questions.put(question.messageId(), question);
            answers.put(started.messageId(), started);
            order.add(question.messageId());
            order.add(started.messageId());
            conversations.add(conversationId);
            List<Messages.Event> log = new CopyOnWriteArrayList<>();
            log.add(event(started, 1, Messages.EventType.MESSAGE_STARTED, null, null, null));
            events.put(started.messageId(), log);
            CompletableFuture<Void> ended = new CompletableFuture<>();
            switch (now) {
                case COMPLETED -> end(started, Messages.Status.COMPLETED, "Hello!", new Messages.Usage(6, 2), null, ended);
                case FAILED -> end(started, Messages.Status.FAILED, "Hel", null, Messages.ErrorCode.MODEL_FAILED, ended);
                case COMPLETES_SOON -> CompletableFuture.delayedExecutor(soon.toMillis(), TimeUnit.MILLISECONDS).execute(() ->
                        end(started, Messages.Status.COMPLETED, "Hello!", new Messages.Usage(6, 2), null, ended));
                default -> {
                    answers.put(started.messageId(), new Messages.Message(started.messageId(), conversationId,
                            Messages.Role.ASSISTANT, Messages.Status.IN_PROGRESS, "Hel", null, null, ASKED_AT, null));
                    log.add(event(started, 2, Messages.EventType.MESSAGE_DELTA, "Hel", null, null));
                }
            }
            return new Start.Started(new Messages.Asked(question, started, floor), ended);
        }

        /** The delta, then the ending, into the log; then the answer as it ended. */
        private void end(Messages.Message started, Messages.Status status, String text, Messages.Usage usage,
                Messages.ErrorCode code, CompletableFuture<Void> ended) {
            List<Messages.Event> log = events.get(started.messageId());
            log.add(event(started, 2, Messages.EventType.MESSAGE_DELTA, text, null, null));
            log.add(code == null ? event(started, 3, Messages.EventType.MESSAGE_COMPLETED, null, usage, null)
                    : event(started, 3, Messages.EventType.ERROR, null, null, code));
            answers.put(started.messageId(), new Messages.Message(started.messageId(), started.conversationId(),
                    Messages.Role.ASSISTANT, status, text, usage, code, ASKED_AT, ENDED_AT));
            ended.complete(null);
        }

        private static Messages.Event event(Messages.Message answer, long seq, Messages.EventType type, String text,
                Messages.Usage usage, Messages.ErrorCode code) {
            return new Messages.Event(answer.messageId(), seq, type, text, usage, code, ASKED_AT);
        }
    }

    /**
     * Finds the answers StandInAnswers made, their questions and their events, each only in its own conversation. The
     * web layer needs nothing else yet. A test can make it fail after some reads of the log, as a database that goes
     * away mid-stream, and count the reads, and the looks at a writer's lease.
     */
    static final class StandInMessages implements Messages {

        private final StandInAnswers answers;
        /** Reads of the log that still work; below 0, all of them do. */
        final AtomicInteger readsLeft = new AtomicInteger(-1);
        /** Reads of a message that still work before they fail (point 82); below 0, all of them do. */
        final AtomicInteger findsLeft = new AtomicInteger(-1);
        /** How they fail then: as on a busy database, unless a test says otherwise. */
        volatile RuntimeException findFailure = new DatabaseBusyException("No connection came free in time", null);
        /** The messages whose writer's lease a reader looked at, once for each look. */
        final List<String> leaseLooks = new CopyOnWriteArrayList<>();
        /** What a test does as a reader looks at a lease, which may wait for the database (point 101). */
        volatile Runnable atLeaseLook = () -> { };
        /** The conversations a page was read of, once for each page. */
        final List<String> pageReads = new CopyOnWriteArrayList<>();
        /** The reads of each message's log so far, kept apart so that one test's stream cannot add to another's. */
        private final Map<String, AtomicInteger> reads = new ConcurrentHashMap<>();

        StandInMessages(StandInAnswers answers) {
            this.answers = answers;
        }

        /** How often the log of this message was read. */
        int reads(String messageId) {
            AtomicInteger count = reads.get(messageId);
            return count == null ? 0 : count.get();
        }

        @Override
        public Optional<Message> find(Owner caller, String conversationId, String messageId) {
            if (findsLeft.get() >= 0 && findsLeft.getAndUpdate(left -> Math.max(0, left - 1)) == 0) {
                throw findFailure;
            }
            return Optional.ofNullable(answers.answers.getOrDefault(messageId, answers.questions.get(messageId)))
                    .filter(message -> message.conversationId().equals(conversationId));
        }

        @Override
        public Optional<Message> addUserMessage(Owner caller, String conversationId, String text) {
            throw notNeeded();
        }

        @Override
        public Optional<Message> startAssistantMessage(Owner caller, String conversationId) {
            throw notNeeded();
        }

        @Override
        public Ask ask(Owner caller, String conversationId, String text, DataClass floor, DataClass ceiling, String answerId) {
            throw notNeeded();
        }

        @Override
        public Written addDelta(Owner caller, String conversationId, String messageId, String text) {
            throw notNeeded();
        }

        @Override
        public Written addLastDelta(Owner caller, String conversationId, String messageId, String text) {
            throw notNeeded();
        }

        @Override
        public Written complete(Owner caller, String conversationId, String messageId, Usage usage, List<Citation> citations) {
            throw notNeeded();
        }

        @Override
        public Written cancel(Owner caller, String conversationId, String messageId, Usage usage) {
            throw notNeeded();
        }

        @Override
        public Written fail(Owner caller, String conversationId, String messageId, ErrorCode code) {
            throw notNeeded();
        }

        @Override
        public Written block(Owner caller, String conversationId, String messageId, Usage usage) {
            throw notNeeded();
        }

        @Override
        public CancelRequest requestCancel(Owner caller, String conversationId, String messageId) {
            throw notNeeded();
        }

        @Override
        public Renewal renew(Owner caller, String conversationId, String messageId) {
            throw notNeeded();
        }

        /**
         * A writer stays unless the test says it has gone, and so does its lease: an answer in progress goes on. The answer
         * of a writer that has gone is ended for it, with error and stream_interrupted.
         */
        @Override
        public Expiry endIfExpired(Owner caller, String conversationId, String messageId) {
            leaseLooks.add(messageId);
            atLeaseLook.run();
            if (findsLeft.get() == 0) {
                // A look at a busy database tells nothing (point 82).
                return new Expiry.Running();
            }
            Message answer = answers.answers.get(messageId);
            if (answer == null || !answer.conversationId().equals(conversationId)) {
                return new Expiry.NotFound();
            }
            if (answer.status() != Status.IN_PROGRESS) {
                return new Expiry.AlreadyEnded(answer.status());
            }
            if (!answers.gone.contains(messageId)) {
                return new Expiry.Running();
            }
            answers.interrupted(answer);
            return new Expiry.Ended(EventType.ERROR);
        }

        @Override
        public List<Event> eventsAfter(Owner caller, String conversationId, String messageId, long after, int limit) {
            reads.computeIfAbsent(messageId, unused -> new AtomicInteger()).incrementAndGet();
            if (readsLeft.getAndDecrement() == 0) {
                throw new IllegalStateException("The stand-in's database went away");
            }
            Message answer = answers.answers.get(messageId);
            if (answer == null || !answer.conversationId().equals(conversationId)) {
                return List.of();
            }
            return answers.events.get(messageId).stream().filter(event -> event.seq() > after).limit(limit).toList();
        }

        @Override
        public List<Message> list(Owner caller, String conversationId) {
            throw notNeeded();
        }

        /** The conversation's questions and answers in the order StandInAnswers made them, as the database numbers them. */
        @Override
        public Page page(Owner caller, String conversationId, String after, int limit) {
            pageReads.add(conversationId);
            if (!answers.conversations.contains(conversationId)) {
                return new Page.NotFound();
            }
            List<Message> history = answers.order.stream()
                    .map(id -> find(caller, conversationId, id)).flatMap(Optional::stream).toList();
            int from = 0;
            if (after != null) {
                List<String> ids = history.stream().map(Message::messageId).toList();
                if (!ids.contains(after)) {
                    return new Page.NoSuchPosition();
                }
                from = ids.indexOf(after) + 1;
            }
            List<Message> rest = history.subList(from, history.size());
            return rest.size() > limit ? new Page.Found(rest.subList(0, limit), true) : new Page.Found(rest, false);
        }

        @Override
        public List<Message> historyFor(Owner caller, String conversationId, String answerId) {
            throw notNeeded();
        }

        @Override
        public Optional<Said> lastSaid(Owner caller, String conversationId) {
            throw notNeeded();
        }

        private static UnsupportedOperationException notNeeded() {
            return new UnsupportedOperationException("The web layer does not use this yet");
        }
    }

    /** A key of the given length, filled with one byte, so each test can tell its keys apart. */
    static byte[] sessionKey(int seed, int length) {
        byte[] key = new byte[length];
        Arrays.fill(key, (byte) seed);
        return key;
    }

    static byte[] sessionKey(int seed) {
        return sessionKey(seed, 32);
    }

    /** A valid token for an end user of {@link #OWNER}'s application, as the api issues it. */
    static String sessionToken(String endUserId) {
        return SESSION_TOKENS.issue(session(endUserId)).token();
    }

    /** The same, for an end user whose host gave this language, in standard form. */
    static String sessionToken(String endUserId, String locale) {
        return SESSION_TOKENS.issue(new SessionTokens.Session(OWNER.tenantId(), OWNER.applicationId(), endUserId,
                SessionTokens.IdentityLevel.VERIFIED, List.of(), Map.of(), locale)).token();
    }

    /** A token the api signed for {@link #OWNER}'s application that ran out a minute ago. */
    static String expiredSessionToken() {
        Clock issuedThen = Clock.fixed(Instant.now().minus(SessionTokens.LIFETIME).minusSeconds(60), ZoneOffset.UTC);
        return new SignedSessionTokens(issuedThen, SESSION_KEY, List.of()).issue(session("eu_1")).token();
    }

    /** A token for {@link #OWNER}'s application, signed with a key this api does not know. */
    static String foreignSessionToken() {
        return new SignedSessionTokens(Clock.systemUTC(), sessionKey(8), List.of()).issue(session("eu_1")).token();
    }

    private static SessionTokens.Session session(String endUserId) {
        return new SessionTokens.Session(OWNER.tenantId(), OWNER.applicationId(), endUserId,
                SessionTokens.IdentityLevel.VERIFIED, List.of(), Map.of(), null);
    }
}
