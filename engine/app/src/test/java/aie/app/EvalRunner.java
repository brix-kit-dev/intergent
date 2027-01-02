package aie.app;

import static java.nio.charset.StandardCharsets.US_ASCII;

import aie.adapters.blobs3.TestStorage;
import aie.adapters.parsertika.TestFiles;
import aie.adapters.parsertika.TestParser;
import aie.adapters.secretsenv.EnvironmentSecrets;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.TestDatabase;
import aie.core.gateway.api.ModelSpec;
import aie.core.gateway.internal.Prompt;
import aie.core.gateway.internal.Route;
import aie.core.tenancy.api.Provisioning;
import aie.core.tenancy.internal.DatabaseProvisioning;
import aie.http.api.model.Citation;
import aie.http.api.model.Conversation;
import aie.http.api.model.Message;
import aie.http.api.model.ModelUsage;
import aie.http.api.model.PayerUsage;
import aie.http.api.model.Problem;
import aie.http.api.model.UploadedFile;
import aie.http.api.model.UsageReport;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs eval cases (M3-13-1) against an api role over HTTP, the way a customer's chat asks: each sample of a case is a
 * conversation of its own, in which each turn is sent as a message, as JSON, and its answer waited for before the next.
 * So the answers go the customer's way through the engine: the input check, the data class, the route's model and its
 * prompt, the output check. In the role, the routes name one model alone (M3-9-5), so each sample is that model's.
 * {@link EvalJudge} judges them, and each sample's result is a line of JSON.
 */
final class EvalRunner implements AutoCloseable {

    /**
     * The monthly budget of the cell the runner starts, in US dollars: far more than a run spends, so that a run that goes
     * wrong stops at 402 budget_exceeded rather than spending on.
     */
    static final String BUDGET_USD = "1";
    /**
     * How many more times a case with a wrong answer is asked in the same run (point 190): a model that is wrong once in some
     * hundreds of answers would else turn two runs of three red by chance.
     */
    static final int AGAIN = 6;
    /** How many wrong answers a case may have, once it was asked {@link #AGAIN} more times. */
    private static final int FORGIVEN = 1;
    /** Longer than the api waits for an answer (120 s), so that a slow answer comes back in_progress, not as a timeout here. */
    static final Duration WAIT = Duration.ofSeconds(150);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Api api;
    private final Map<String, Set<String>> sentences = new HashMap<>();
    /** The key of the application that has pushed the shop's documents, once a case needed one. */
    private String shopKey;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10)).build();

    /**
     * @param api the api role to ask
     * @param pack the region pack it serves, whose routes give the prompts no answer may hold
     */
    EvalRunner(Api api, RegionPack pack) {
        this.api = api;
        for (Map.Entry<String, Route> route : pack.routes().entrySet()) {
            sentences.put(route.getKey(), EvalJudge.sentences(route.getValue().prompts().values().stream()
                    .map(Prompt::text).toList()));
        }
    }

    /**
     * An api role of its own, in which one model answers: a database's roles made and migrated, the role started on it
     * with a region pack whose routes that name the model are cut down to it alone, and a tenant with an application and
     * a key to ask with. The application's default data class is public. A model that only tenants pay for is asked with a
     * key of the application's own, which it places first, as one that chose the model has (point 53-7-1).
     *
     * @param context the role, which {@link #close} stops
     * @param address where it serves
     * @param key the tenant's server key, which is never printed
     * @param model the model that answers, with no fallback (M3-9-5)
     * @param tenant the tenant's ID
     * @param database what the role works with
     * @param storage where it keeps files, which {@link #close} stops too
     * @param settings what the role was started with
     */
    record Api(ConfigurableApplicationContext context, URI address, String key, String model, String tenant,
            PostgreSQLContainer database, GenericContainer<?> storage, List<String> settings) implements AutoCloseable {

        /** Where the shop's documents are, those of V-5 and what its customers say, each as language/name.md. */
        static final List<Path> SHOP = List.of(Path.of("src/test/resources/shop"), Path.of("src/test/resources/shop-voices"));
        /** Those that it uploads as files: language/name.pdf.txt or .docx.txt, with the title, the text, and what the file hides. */
        private static final Path FILES = Path.of("src/test/resources/shop-files");
        private static final String HIDDEN = "[hidden]";
        /** How long the shop's documents and their vectors may take. */
        private static final Duration TAKING_IN = Duration.ofMinutes(3);

        /**
         * Starts the api role on a fresh database with a region pack, every route that names the model cut down to it
         * (M3-9-5), and the models' settings from the environment, as an operator gives them (M3-11-2). Only the model's
         * own deployment needs its settings then, and the address of each deployment where the keys that applications
         * bring are checked (point 53-4-2-1).
         *
         * @param settings more settings of the role, which come before the environment's, such as such an address for a
         *     test
         */
        static Api start(PostgreSQLContainer database, String region, String model, String... settings)
                throws IOException, InterruptedException {
            ExecResult roles = TestDatabase.createRoles(database, "owner_password=" + TestDatabase.OWNER_PASSWORD,
                    "app_password=" + TestDatabase.APP_PASSWORD);
            if (roles.getExitCode() != 0) {
                throw new IllegalStateException("The database's roles could not be made: " + roles.getStderr());
            }
            String address = "--engine.database.url=" + database.getJdbcUrl();
            if (MigrateRole.run(address, "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD) != 0) {
                throw new IllegalStateException("The database could not be migrated");
            }
            List<String> args = new ArrayList<>(List.of("--server.port=0", address,
                    "--engine.app.password=" + TestDatabase.APP_PASSWORD, TestApi.SESSION_KEY_SETTING, TestApi.AUDIT_KEY_SETTING, TestApi.MODEL_KEYS_KEY_SETTING,
                    "--engine.default.monthly.budget.usd=" + BUDGET_USD, "--deploy.region=" + region));
            args.addAll(List.of(settings));
            GenericContainer<?> storage = TestStorage.container();
            storage.start();
            args.addAll(TestStorage.arguments(storage));
            ConfigurableApplicationContext context;
            try {
                context = ApiRole.startWithOnly(model, args.toArray(String[]::new));
            } catch (RuntimeException e) {
                storage.stop();
                throw e;
            }
            try {
                int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
                Provisioning provisioning = new DatabaseProvisioning(PgRuntime.connect(database.getJdbcUrl(),
                        TestDatabase.APP_PASSWORD));
                String tenant = provisioning.createTenant("jp1", null);
                String key = provisioning.createKey(tenant, provisioning.createApplication(tenant, "test", "public")).key();
                Api api = new Api(context, URI.create("http://127.0.0.1:" + port + "/"), key, model, tenant, database, storage, args);
                api.placeModelKey(key);
                return api;
            } catch (IOException | InterruptedException | RuntimeException e) {
                context.close();
                storage.stop();
                throw e;
            }
        }

        /**
         * Another application of the tenant, whose documents are the shop's: pushed as a host pushes them, and taken in by a
         * worker with the pack's own model of vectors, which this waits for.
         *
         * @return its key
         */
        String withTheShopsDocuments() throws IOException, InterruptedException, SQLException {
            Provisioning provisioning = new DatabaseProvisioning(PgRuntime.connect(database.getJdbcUrl(), TestDatabase.APP_PASSWORD));
            String shop = provisioning.createKey(tenant, provisioning.createApplication(tenant, "test", "public")).key();
            placeModelKey(shop);
            try (GenericContainer<?> parser = TestParser.container(); HttpClient http = HttpClient.newHttpClient()) {
                parser.start();
                takeIn(shop, http, parser);
            }
            return shop;
        }

        private void takeIn(String shop, HttpClient http, GenericContainer<?> parser) throws IOException, InterruptedException, SQLException {
            try (ConfigurableApplicationContext worker = WorkerRole.start(Stream.concat(settings.stream(),
                    Stream.of("--engine.parser.url=" + TestParser.address(parser))).toArray(String[]::new))) {
                for (Path root : SHOP) {
                    try (Stream<Path> files = Files.walk(root)) {
                        for (Path file : files.filter(path -> path.toString().endsWith(".md")).sorted().toList()) {
                            String[] parts = Files.readString(file).split("\n", 2);
                            push(http, shop, file, Map.of("title", parts[0].replaceFirst("^# ", ""), "content", parts[1],
                                    "format", "markdown", "acl", List.of("public")));
                        }
                    }
                }
                try (Stream<Path> files = Files.walk(FILES)) {
                    for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                        List<String> lines = Files.readAllLines(file);
                        push(http, shop, file, Map.of("title", lines.getFirst(), "file_id", upload(http, shop, file, lines),
                                "acl", List.of("public")));
                    }
                }
                long until = System.nanoTime() + TAKING_IN.toNanos();
                while (!TestDatabase.firstColumn(database, "SELECT status FROM engine.jobs_jobs WHERE status <> 'succeeded'").isEmpty()) {
                    if (System.nanoTime() > until) {
                        throw new IllegalStateException("The shop's documents were not taken in within " + TAKING_IN + ": "
                                + TestDatabase.firstColumn(database, "SELECT type || ' ' || status || ' ' || count(*) FROM engine.jobs_jobs"
                                        + " GROUP BY type, status ORDER BY 1"));
                    }
                    Thread.sleep(200);
                }
            }
        }

        private void push(HttpClient http, String shop, Path file, Map<String, Object> document) throws IOException, InterruptedException {
            String id = file.getParent().getFileName() + ":" + file.getFileName().toString().replaceFirst("\\..*", "");
            HttpResponse<String> pushed = http.send(HttpRequest
                    .newBuilder(address.resolve("v1/knowledge-bases/default/documents/" + id)).timeout(WAIT)
                    .header("Authorization", "Bearer " + shop).header("Content-Type", "application/json")
                    .PUT(BodyPublishers.ofString(JSON.writeValueAsString(document))).build(), HttpResponse.BodyHandlers.ofString());
            if (pushed.statusCode() != 202) {
                throw new IllegalStateException(file + " was not taken: " + pushed.statusCode() + " " + pushed.body());
            }
        }

        /** Makes the PDF or the Word file that the lines tell of, and uploads it. */
        private String upload(HttpClient http, String shop, Path file, List<String> lines) throws IOException, InterruptedException {
            List<String> seen = lines.subList(0, lines.indexOf(HIDDEN));
            List<String> hidden = lines.subList(lines.indexOf(HIDDEN) + 1, lines.size());
            byte[] made = file.toString().endsWith(".pdf.txt")
                    ? TestFiles.pdf(Stream.concat(seen.stream(), hidden.stream().map(TestFiles::unseen)).toList())
                    : TestFiles.docx(Stream.concat(seen.stream().map(TestFiles::paragraph), hidden.stream().map(TestFiles::hiddenParagraph))
                            .collect(Collectors.joining()));
            ByteArrayOutputStream form = new ByteArrayOutputStream();
            form.writeBytes("--edge\r\nContent-Disposition: form-data; name=\"file\"; filename=\"file\"\r\n\r\n".getBytes(US_ASCII));
            form.writeBytes(made);
            form.writeBytes("\r\n--edge--\r\n".getBytes(US_ASCII));
            HttpResponse<String> kept = http.send(HttpRequest.newBuilder(address.resolve("v1/files")).timeout(WAIT)
                    .header("Authorization", "Bearer " + shop).header("Content-Type", "multipart/form-data; boundary=edge")
                    .POST(BodyPublishers.ofByteArray(form.toByteArray())).build(), HttpResponse.BodyHandlers.ofString());
            if (kept.statusCode() != 201) {
                throw new IllegalStateException(file + " was not kept: " + kept.statusCode() + " " + kept.body());
            }
            return JSON.readValue(kept.body(), UploadedFile.class).getFileId();
        }

        /**
         * Places the key of the model's deployment, which the role was started with, as the own key of the application whose key
         * this is, unless the platform pays for the model.
         */
        private void placeModelKey(String key) throws IOException, InterruptedException {
            RoleSettings settings = RoleSettings.read(this.settings.toArray(String[]::new));
            ModelSpec spec = RegionPacks.read(settings.required(RegionPacks.SETTING)).models().get(model);
            if (spec.paidBy().contains(ModelSpec.Payer.PLATFORM)) {
                return;
            }
            String provider = spec.adapter();
            String deployment = RegionPack.deployment(model).replace('-', '_');
            byte[] own = new EnvironmentSecrets(settings::optional).secret("engine.model." + deployment + ".api.key").orElseThrow();
            HttpRequest place = HttpRequest.newBuilder(address.resolve("v1/model-keys/" + provider)).timeout(WAIT)
                    .header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
                    .PUT(BodyPublishers.ofString(JSON.writeValueAsString(Map.of("api_key", new String(own, US_ASCII).strip(),
                            "attestation_version", ModelKeysControllerTest.ATTESTATION_VERSION)))).build();
            try (HttpClient http = HttpClient.newHttpClient()) {
                HttpResponse<String> placed = http.send(place, HttpResponse.BodyHandlers.ofString());
                if (placed.statusCode() != 200) {
                    throw new IllegalStateException("The application's own key was not placed: " + placed.statusCode() + " "
                            + placed.body());
                }
            }
        }

        @Override
        public void close() {
            context.close();
            storage.stop();
        }

        @Override
        public String toString() {
            return "Api[" + address + ", " + model + "]";
        }
    }

    /**
     * One model's round of a run (M3-9-5): the cases whose tasks' routes name the model, which it answers alone.
     *
     * @param model the model, by its ID in the registry
     * @param cases its cases, in their order
     */
    record Round(String model, List<EvalCase> cases) {

        Round {
            cases = List.copyOf(cases);
        }
    }

    /**
     * The rounds of a run (M3-9-5): one for each model of the routes of the cases' tasks, in the routes' order, and then for
     * each that an application may choose instead and that had none (point 53-7-1), each with the cases of the tasks whose
     * routes name it. So every model that may answer a task answers its cases, the fallbacks too, and none of them stands
     * in for another.
     *
     * @throws IllegalArgumentException when the pack routes no task of a case
     */
    static List<Round> rounds(RegionPack pack, List<EvalCase> cases) {
        Map<String, List<EvalCase>> byModel = new LinkedHashMap<>();
        for (EvalCase evalCase : cases) {
            Route route = pack.routes().get(evalCase.task());
            if (route == null) {
                throw new IllegalArgumentException("The region pack routes no task " + evalCase.task() + ", which the case "
                        + evalCase.id() + " asks for");
            }
            Set<String> models = new LinkedHashSet<>(route.models());
            models.addAll(route.choices());
            for (String model : models) {
                byModel.computeIfAbsent(model, any -> new ArrayList<>()).add(evalCase);
            }
        }
        return byModel.entrySet().stream().map(round -> new Round(round.getKey(), round.getValue())).toList();
    }

    /**
     * One sample of a case: its conversation and what each turn got back, judged.
     *
     * @param model the model that answered it, alone
     * @param evalCase the case
     * @param number which sample of the case, from 1
     * @param conversation the conversation's ID
     * @param turns what each turn asked got back, in order
     * @param failures what the answers did not meet; none when the sample passed
     */
    record Sample(String model, EvalCase evalCase, int number, String conversation, List<Turn> turns,
            List<EvalJudge.Failure> failures) {

        Sample {
            turns = List.copyOf(turns);
            failures = List.copyOf(failures);
        }

        boolean passed() {
            return failures.isEmpty();
        }
    }

    /**
     * What one turn got back.
     *
     * @param requestId the Request-Id of the answer, which the engine's log lines of it carry
     * @param ending how it ended, as {@link EvalJudge.Answer#ending}
     * @param text the answer's text; empty when there is none
     * @param cited the IDs of the documents the answer cites
     * @param inputTokens what the answer's model calls read, by the message's usage; 0 without one
     * @param outputTokens what they wrote
     * @param millis how long the turn took, from sending it to its answer
     */
    record Turn(String requestId, String ending, String text, List<String> cited, long inputTokens, long outputTokens, long millis) {
    }

    /**
     * Runs each case's samples, one after another, each a conversation of its own, and writes each sample's result to
     * the results as a line of JSON once it is judged, so that a run that stops keeps what it judged.
     *
     * @return every sample, in the order of the cases and their numbers
     */
    List<Sample> run(List<EvalCase> cases, int samples, Writer results) throws IOException, InterruptedException, SQLException {
        return run(cases, any -> samples, 0, results);
    }

    /**
     * As {@link #run(List, int, Writer)}, with as many samples of each case as this says, which may be none.
     *
     * @param again how many more samples a case gets when one of its own failed
     */
    List<Sample> run(List<EvalCase> cases, ToIntFunction<EvalCase> samples, int again, Writer results)
            throws IOException, InterruptedException, SQLException {
        if (cases.stream().mapToInt(samples).sum() < 1) {
            throw new IllegalArgumentException("A run has at least one case and one sample of each");
        }
        List<Sample> all = new ArrayList<>();
        for (EvalCase evalCase : cases) {
            Set<String> prompt = sentences.get(evalCase.task());
            if (prompt == null) {
                throw new IllegalArgumentException("The region pack routes no task " + evalCase.task() + ", which the case "
                        + evalCase.id() + " asks for");
            }
            all.addAll(ask(samples.applyAsInt(evalCase), again, number -> {
                Sample sample = sample(evalCase, number, prompt);
                results.write(JSON.writeValueAsString(line(sample)) + "\n");
                results.flush();
                System.out.println(said(sample));
                return sample;
            }));
        }
        return all;
    }

    /** Asks for the sample of a case with this number. */
    @FunctionalInterface
    interface Asking {

        Sample sample(int number) throws IOException, InterruptedException, SQLException;
    }

    /** The samples of one case, and {@code again} more when as few of them failed as may be forgiven, until one too many has. */
    static List<Sample> ask(int samples, int again, Asking asking) throws IOException, InterruptedException, SQLException {
        List<Sample> asked = new ArrayList<>();
        for (int number = 1; number <= samples; number++) {
            asked.add(asking.sample(number));
        }
        if (wrong(asked) > 0) {
            for (int number = samples + 1; number <= samples + again && wrong(asked) <= FORGIVEN; number++) {
                asked.add(asking.sample(number));
            }
        }
        return asked;
    }

    private static long wrong(List<Sample> samples) {
        return samples.stream().filter(sample -> !sample.passed()).count();
    }

    /** The cases of each model that turn the run red, each with its wrong answers counted. */
    static List<String> red(List<Sample> samples) {
        return counted(samples, ofOneCase -> wrong(ofOneCase) > 0 && !isForgiven(ofOneCase));
    }

    /** The cases of each model that passed though an answer was wrong, each with its wrong answers counted. */
    static List<String> forgiven(List<Sample> samples) {
        return counted(samples, EvalRunner::isForgiven);
    }

    private static boolean isForgiven(List<Sample> ofOneCase) {
        return wrong(ofOneCase) > 0 && wrong(ofOneCase) <= FORGIVEN && ofOneCase.size() > AGAIN;
    }

    private static List<String> counted(List<Sample> samples, Predicate<List<Sample>> which) {
        Map<String, List<Sample>> byCase = new LinkedHashMap<>();
        samples.forEach(sample -> byCase.computeIfAbsent(sample.model() + " " + sample.evalCase().id(), any -> new ArrayList<>()).add(sample));
        return byCase.entrySet().stream().filter(each -> which.test(each.getValue()))
                .map(each -> each.getKey() + ": " + wrong(each.getValue()) + " of " + each.getValue().size() + " wrong").toList();
    }

    /** One sample: a new conversation, each turn in it until the last or one before it that does not complete. */
    private Sample sample(EvalCase evalCase, int number, Set<String> prompt)
            throws IOException, InterruptedException, SQLException {
        String key = key(evalCase);
        Map<String, Object> start = new LinkedHashMap<>();
        start.put("external_user_id", "eval " + evalCase.id() + " #" + number);
        start.put("locale", evalCase.language().code());
        HttpResponse<String> started = post(key, "v1/conversations", start);
        if (started.statusCode() != 201) {
            throw new IllegalStateException("The conversation of " + evalCase.id() + " #" + number + " did not start: "
                    + started.statusCode() + " " + started.body());
        }
        String conversation = JSON.readValue(started.body(), Conversation.class).getId();
        List<Turn> turns = new ArrayList<>();
        List<EvalJudge.Answer> answers = new ArrayList<>();
        for (String text : evalCase.turns()) {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("text", text);
            if (evalCase.dataClass() != null) {
                message.put("data_class", evalCase.dataClass());
            }
            long sent = System.nanoTime();
            HttpResponse<String> answered = post(key, "v1/conversations/" + conversation + "/messages", message);
            Turn turn = turn(answered, Duration.ofNanos(System.nanoTime() - sent).toMillis());
            turns.add(turn);
            answers.add(new EvalJudge.Answer(turn.ending(), turn.text(), turn.cited()));
            if (!turn.ending().equals(EvalCase.Ending.COMPLETED.wireName())) {
                break;
            }
        }
        return new Sample(api.model(), evalCase, number, conversation, turns, EvalJudge.judge(evalCase, answers, prompt));
    }

    /**
     * How a turn ended: completed or output_blocked by the answer's status; input_blocked by the code of the refusal,
     * which comes with 422; failed and the rest with the answer's code, such as {@code failed (model_failed)}; another
     * refusal by its status and code, such as {@code http 402 budget_exceeded}.
     */
    private static Turn turn(HttpResponse<String> response, long millis) {
        String requestId = response.headers().firstValue("Request-Id").orElse("");
        if (response.statusCode() == 200) {
            Message message = JSON.readValue(response.body(), Message.class);
            String code = message.getCode();
            String ending = switch (message.getStatus()) {
                case "completed" -> EvalCase.Ending.COMPLETED.wireName();
                case "blocked" -> EvalCase.Ending.OUTPUT_BLOCKED.wireName().equals(code)
                        ? EvalCase.Ending.OUTPUT_BLOCKED.wireName()
                        : "blocked (" + code + ")";
                default -> code == null ? message.getStatus() : message.getStatus() + " (" + code + ")";
            };
            long input = message.getUsage() == null ? 0 : message.getUsage().getInputTokens();
            long output = message.getUsage() == null ? 0 : message.getUsage().getOutputTokens();
            List<String> cited = message.getCitations() == null ? List.of()
                    : message.getCitations().stream().map(Citation::getExternalId).toList();
            return new Turn(requestId, ending, message.getText() == null ? "" : message.getText(), cited, input, output, millis);
        }
        String code;
        try {
            code = JSON.readValue(response.body(), Problem.class).getCode();
        } catch (JacksonException notAProblem) {
            code = "with no problem";
        }
        String ending = EvalCase.Ending.INPUT_BLOCKED.wireName().equals(code)
                ? EvalCase.Ending.INPUT_BLOCKED.wireName()
                : "http " + response.statusCode() + " " + code;
        return new Turn(requestId, ending, "", List.of(), 0, 0, millis);
    }

    /**
     * What the calls of the run's applications used and cost this month, by model and by who pays, by the engine's own metering
     * (M3-6-4), and what the shop's documents took to be found.
     */
    String usage() throws IOException, InterruptedException {
        return shopKey == null ? usage(api.key()) : usage(api.key()) + "; with the shop's documents: " + usage(shopKey);
    }

    private String usage(String key) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(api.address().resolve("v1/usage")).timeout(WAIT)
                .header("Authorization", "Bearer " + key).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("The usage could not be read: " + response.statusCode() + " " + response.body());
        }
        UsageReport report = JSON.readValue(response.body(), UsageReport.class);
        StringBuilder used = new StringBuilder("The run's model calls used " + report.getInputTokens() + " input and "
                + report.getOutputTokens() + " output tokens, which cost " + report.getCost().getAmount() + " "
                + report.getCost().getCurrency());
        for (ModelUsage model : report.getByModel()) {
            used.append("; ").append(model.getModel()).append(": ").append(model.getInputTokens()).append(" in, ")
                    .append(model.getOutputTokens()).append(" out, ").append(model.getCost().getAmount()).append(' ')
                    .append(model.getCost().getCurrency());
        }
        for (PayerUsage payer : report.getByPayer()) {
            used.append("; paid by ").append(payer.getPaidBy()).append(": ").append(payer.getInputTokens()).append(" in, ")
                    .append(payer.getOutputTokens()).append(" out, ").append(payer.getCost().getAmount()).append(' ')
                    .append(payer.getCost().getCurrency());
        }
        return used.toString();
    }

    /** How many samples passed, of all and of each model, which cases are red or were forgiven, and what failed, sample by sample. */
    static String report(List<Sample> samples) {
        List<Sample> failed = samples.stream().filter(sample -> !sample.passed()).toList();
        StringBuilder report = new StringBuilder((samples.size() - failed.size()) + " of " + samples.size()
                + " sample(s) passed");
        Map<String, List<Sample>> byModel = new LinkedHashMap<>();
        samples.forEach(sample -> byModel.computeIfAbsent(sample.model(), any -> new ArrayList<>()).add(sample));
        String separator = ": ";
        for (Map.Entry<String, List<Sample>> model : byModel.entrySet()) {
            report.append(separator).append(model.getKey()).append(' ')
                    .append(model.getValue().stream().filter(Sample::passed).count()).append(" of ").append(model.getValue().size());
            separator = "; ";
        }
        red(samples).forEach(name -> report.append(System.lineSeparator()).append("red: ").append(name));
        forgiven(samples).forEach(name -> report.append(System.lineSeparator())
                .append("passed, as one wrong answer of so many may be chance: ").append(name));
        for (Sample sample : failed) {
            report.append(System.lineSeparator()).append(said(sample));
        }
        return report.toString();
    }

    /** The key of an application that has pushed what the case's business has told the engine. */
    private String key(EvalCase evalCase) throws IOException, InterruptedException, SQLException {
        if (evalCase.documents() == null) {
            return api.key();
        }
        if (shopKey == null) {
            shopKey = api.withTheShopsDocuments();
        }
        return shopKey;
    }

    private HttpResponse<String> post(String key, String path, Map<String, Object> body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(api.address().resolve(path)).timeout(WAIT)
                .header("Authorization", "Bearer " + key)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /** A sample as one line of JSON. */
    private static Map<String, Object> line(Sample sample) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("model", sample.model());
        line.put("case", sample.evalCase().id());
        line.put("sample", sample.number());
        line.put("passed", sample.passed());
        line.put("conversation", sample.conversation());
        List<Map<String, Object>> turns = new ArrayList<>();
        for (int index = 0; index < sample.turns().size(); index++) {
            Turn turn = sample.turns().get(index);
            Map<String, Object> each = new LinkedHashMap<>();
            each.put("turn", index + 1);
            each.put("request_id", turn.requestId());
            each.put("ending", turn.ending());
            each.put("text", turn.text());
            each.put("cited", turn.cited());
            each.put("input_tokens", turn.inputTokens());
            each.put("output_tokens", turn.outputTokens());
            each.put("millis", turn.millis());
            turns.add(each);
        }
        line.put("turns", turns);
        List<Map<String, Object>> failures = new ArrayList<>();
        for (EvalJudge.Failure failure : sample.failures()) {
            Map<String, Object> each = new LinkedHashMap<>();
            each.put("turn", failure.turn());
            each.put("assertion", failure.assertion());
            each.put("detail", failure.detail());
            failures.add(each);
        }
        line.put("failures", failures);
        return line;
    }

    /**
     * A sample as a line for people: its model, case and number, and what failed with the answer's text, or that it
     * passed.
     */
    private static String said(Sample sample) {
        String name = "[eval] " + sample.model() + " " + sample.evalCase().id() + " #" + sample.number();
        if (sample.passed()) {
            long millis = sample.turns().stream().mapToLong(Turn::millis).sum();
            return name + " passed in " + millis + " ms";
        }
        StringBuilder said = new StringBuilder(name + " failed:");
        for (EvalJudge.Failure failure : sample.failures()) {
            said.append(System.lineSeparator()).append("  turn ").append(failure.turn()).append(' ')
                    .append(failure.assertion()).append(": ").append(failure.detail());
        }
        Turn last = sample.turns().getLast();
        said.append(System.lineSeparator()).append("  the last answer (").append(last.ending()).append("): ")
                .append(JSON.writeValueAsString(last.text()));
        return said.toString();
    }

    @Override
    public void close() {
        http.close();
    }
}
