package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import aie.adapters.storepg.TestDatabase;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Runs the packaged engine.jar as an operator does, with java -jar and environment variables. Maven runs this class
 * in the integration-test phase, after package has built the jar; the other tests run the classes on Maven's class
 * path, which says nothing about the jar. Inside it, Flyway must find each module's scripts in a nested jar, and
 * Spring Boot must start from the jar's own layout. The tag keeps the default test run, before package, off it.
 */
@Tag("packaged-jar")
@Testcontainers
class PackagedJarIT {

    private static final Path JAR = Path.of("target/engine.jar");
    private static final Path ENGINE = Path.of("..").toAbsolutePath().normalize();
    /** A module's scripts, wherever a module keeps them, as the migrate role finds them on its class path. */
    private static final Pattern SCRIPT = Pattern.compile(".*/src/main/resources/db/migration/([a-z0-9]+)/V\\d+__[^/]+\\.sql");
    private static final Pattern APPLIED = Pattern.compile("(?m)^([a-z0-9]+): (\\d+) applied$");
    private static final Duration ROLE_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration API_START_TIMEOUT = Duration.ofSeconds(60);
    private static final AtomicInteger RUNS = new AtomicInteger();

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    @TempDir
    static Path logs;

    private static Ran migrated;

    @BeforeAll
    static void migrateWithTheJar() throws IOException, InterruptedException {
        assertThat(JAR).as("mvn package builds the jar before this class runs").isRegularFile();
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        migrated = run(Map.of("ENGINE_OWNER_PASSWORD", TestDatabase.OWNER_PASSWORD), "--role=migrate");
    }

    /** The jar applies every script the source holds, module by module, and a second run applies none. */
    @Test
    void theJarAppliesEveryScriptOfEveryModule() throws IOException, InterruptedException {
        SortedMap<String, Long> scripts = scriptsPerModule();
        assertThat(scripts).as("the source has scripts to apply").containsKey("tenancy");

        assertThat(migrated.exitCode()).as(migrated::describe).isZero();
        assertThat(applied(migrated.out())).as(migrated::describe).isEqualTo(scripts);

        Ran again = run(Map.of("ENGINE_OWNER_PASSWORD", TestDatabase.OWNER_PASSWORD), "--role=migrate");
        assertThat(again.exitCode()).as(again::describe).isZero();
        assertThat(applied(again.out())).as(again::describe).containsOnlyKeys(scripts.keySet()).allSatisfy((module, count) -> assertThat(count).isZero());
    }

    /** The admin role prints the new ID and nothing else, so a script can take it. */
    @Test
    void theJarProvisionsATenant() throws IOException, InterruptedException {
        Ran created = run(Map.of("ENGINE_APP_PASSWORD", TestDatabase.APP_PASSWORD, "ENGINE_CELL_CODE", "ci"), "--role=admin", "create-tenant");

        assertThat(created.exitCode()).as(created::describe).isZero();
        assertThat(created.out()).as(created::describe).matches("ten_[0-9A-HJKMNP-TV-Z]{26}\\R");
    }

    /**
     * Point 56, S-6: Spring's switch that lets it write the headers of requests to the log, keys and tokens included,
     * refuses startup in every form the environment can give it: the variable as Spring Boot names it, the one with an
     * underscore for each dash, and SPRING_APPLICATION_JSON. The message names the variable that gave it.
     */
    @Test
    void theJarRefusesSpringsSwitchForRequestHeadersInTheLogFromTheEnvironment() throws IOException, InterruptedException {
        for (Map.Entry<String, String> given : Map.of("SPRING_MVC_LOGREQUESTDETAILS", "true", "SPRING_MVC_LOG_REQUEST_DETAILS", "true",
                "SPRING_APPLICATION_JSON", "{\"spring.mvc.log-request-details\":true}").entrySet()) {
            Ran refused = run(Map.ofEntries(given), "--role=api");

            assertThat(refused.exitCode()).as(refused::describe).isEqualTo(EngineApplication.EXIT_FAILED);
            assertThat(refused.started().err()).as(refused::describe).content(StandardCharsets.UTF_8)
                    .contains("Startup refused: spring.mvc.log-request-details must be off: ",
                            "It was given by System Environment Property \"" + given.getKey() + "\"");
        }
    }

    /**
     * Point 114, S-6: with a log that something else than the engine sets up, given by the environment, no role starts, and the
     * message names what gave it: a configuration of the operator's own; or the java.util.logging that a Tomcat of its own
     * starts with, whose class is in the jar, and a class for Spring's log that is not, which reading a command line would load.
     */
    @Test
    void theJarRefusesALogThatSomethingElseSetsUp() throws IOException, InterruptedException {
        Map<Map<String, String>, String> refusals = Map.of(
                Map.of("LOGGING_CONFIG", "file:/nowhere/logback.xml"), "It was given by System Environment Property \"LOGGING_CONFIG\"",
                Map.of("JAVA_TOOL_OPTIONS", "-Djava.util.logging.manager=org.apache.juli.ClassLoaderLogManager"
                        + " -Dorg.apache.commons.logging.LogFactory=none.Such"),
                ": -Dorg.apache.commons.logging.LogFactory, -Djava.util.logging.manager must not be given: ");
        for (Map.Entry<Map<String, String>, String> given : refusals.entrySet()) {
            for (String role : List.of("--role=api", "--role=migrate", "--role=admin create-tenant")) {
                Ran refused = run(given.getKey(), role.split(" "));

                assertThat(refused.exitCode()).as(refused::describe).isEqualTo(EngineApplication.EXIT_FAILED);
                assertThat(refused.started().err()).as(refused::describe).content(StandardCharsets.UTF_8)
                        .contains(" must not be given: lines could reach a log with the keys and the personal data in them.", given.getValue())
                        .doesNotContain("Exception");
            }
        }
    }

    /**
     * Point 116, S-6: a file of settings that is broken where a password stands ends the process, whose main thread the
     * exception leaves, and neither Spring Boot nor the JVM writes the password.
     */
    @Test
    void theJarToldABrokenPasswordTellsItNowhere(@TempDir Path folder) throws IOException, InterruptedException {
        Path settings = Files.writeString(folder.resolve("application.yaml"), "engine.owner.password: sakura: horse\n");

        Ran failed = run(Map.of("SPRING_CONFIG_LOCATION", settings.toUri().toString()), "--role=migrate");

        assertThat(failed.exitCode()).as(failed::describe).isEqualTo(EngineApplication.EXIT_FAILED);
        assertThat(failed.out()).as(failed::describe).contains("cannot be read: line 1, column 30").doesNotContain("sakura", "horse");
        assertThat(failed.started().err()).as(failed::describe).content(StandardCharsets.UTF_8).doesNotContain("sakura", "horse");
    }

    /** Point 170: whoever sets the engine up reads which variable of Amazon's library is missing, and no stack of its classes. */
    @Test
    void theJarRefusesToStartWithoutWhatItsStorageOfFilesNeeds() throws IOException, InterruptedException {
        Ran refused = run(Map.of("ENGINE_APP_PASSWORD", TestDatabase.APP_PASSWORD, "DEPLOY_REGION", "dev",
                "ENGINE_DEFAULT_MONTHLY_BUDGET_USD", "100", "AWS_REGION", ""), "--role=worker");

        assertThat(refused.exitCode()).as(refused::describe).isEqualTo(EngineApplication.EXIT_FAILED);
        assertThat(refused.started().err()).as(refused::describe).content(StandardCharsets.UTF_8)
                .contains("Startup refused: the storage of files cannot be used: ", "AWS_REGION").doesNotContain("\tat ");
    }

    /**
     * The api role passes its self-check, answers on its port, refuses a call without a key, and stops on SIGTERM. It runs
     * the jp pack, so the jar makes the adapters of OpenAI's models and of Claude, each with its library and what that
     * brings, Kotlin among them (M3-11-2, M3-9-3); nothing listens at the models' addresses, and nothing calls them.
     */
    @Test
    void theJarServesTheApiAndStopsOnSigterm() throws IOException, InterruptedException {
        int port = freePort();
        Started api = startApi(port);
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        try {
            assertThat(healthy(client, api, port)).as(() -> api.describe()).isTrue();
            HttpResponse<String> refused = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/sessions"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"external_user_id\":\"u-1\"}"))
                    .timeout(Duration.ofSeconds(10))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(refused.statusCode()).as(refused::body).isEqualTo(401);
            assertThat(refused.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
        } finally {
            api.process().destroy();
        }
        assertThat(api.process().waitFor(30, TimeUnit.SECONDS)).as(() -> api.describe()).isTrue();
        assertThat(api.process().exitValue()).as(() -> api.describe()).isEqualTo(143);
    }

    /**
     * Point 20: the worker role removes an idempotency key that has expired, with no request that asks for it, and keeps the
     * others. Points 144 and 148: it takes in a document that was pushed, and makes its vectors with the dev pack's stand-in for
     * a model. It stops on SIGTERM.
     */
    @Test
    void theJarWorksAsAWorkerAndStopsOnSigterm() throws IOException, InterruptedException, SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_tenants (tenant_id, cell_id) VALUES ('ten_worker', 'ci');
                INSERT INTO engine.tenancy_applications (application_id, tenant_id, environment, api_version, default_data_class)
                VALUES ('app_worker', 'ten_worker', 'test', '2026-11-05', 'internal');
                INSERT INTO engine.tenancy_idempotency_keys (tenant_id, application_id, idempotency_key, fingerprint, expires_at)
                VALUES ('ten_worker', 'app_worker', 'old', 'f', now() - interval '1 second'),
                       ('ten_worker', 'app_worker', 'new', 'f', now() + interval '1 hour');
                INSERT INTO engine.jobs_jobs (job_id, tenant_id, application_id, type)
                VALUES ('job_1', 'ten_worker', 'app_worker', 'document_ingestion');
                INSERT INTO engine.jobs_scheduled_tasks (task_name, task_instance, execution_time, picked, version)
                VALUES ('job', 'ten_worker/job_1', now(), false, 1);
                INSERT INTO engine.knowledge_bases (knowledge_base_id, tenant_id, application_id, external_id, name)
                VALUES ('kb_1', 'ten_worker', 'app_worker', 'default', 'default');
                INSERT INTO engine.knowledge_documents (document_id, tenant_id, application_id, knowledge_base_id, external_id, version)
                VALUES ('doc_1', 'ten_worker', 'app_worker', 'kb_1', 'faq', 1);
                INSERT INTO engine.knowledge_document_versions
                    (tenant_id, application_id, document_id, version, job_id, title, data_class, acl, content, content_hash)
                VALUES ('ten_worker', 'app_worker', 'doc_1', 1, 'job_1', 'FAQ', 'public', '{public}', '10時から19時です。', repeat('a', 64));
                """);
        Started worker = start(Map.of("ENGINE_APP_PASSWORD", TestDatabase.APP_PASSWORD, "DEPLOY_REGION", "dev",
                "ENGINE_DEFAULT_MONTHLY_BUDGET_USD", "100"), "--role=worker");
        try {
            await().atMost(API_START_TIMEOUT).failFast("the worker ended", () -> !worker.process().isAlive()).untilAsserted(() ->
                    assertThat(TestDatabase.firstColumn(DATABASE, "SELECT idempotency_key FROM engine.tenancy_idempotency_keys"))
                            .containsExactly("new"));
            await().atMost(API_START_TIMEOUT).failFast("the worker ended", () -> !worker.process().isAlive()).untilAsserted(() ->
                    assertThat(TestDatabase.firstColumn(DATABASE, "SELECT type || ' ' || status FROM engine.jobs_jobs"))
                            .containsExactlyInAnyOrder("document_ingestion succeeded", "document_vectors succeeded"));
            assertThat(TestDatabase.firstColumn(DATABASE, "SELECT content FROM engine.knowledge_chunks")).containsExactly("10時から19時です。");
            assertThat(TestDatabase.firstColumn(DATABASE, "SELECT document_id || ' ' || position FROM engine.knowledge_vectors"))
                    .containsExactly("doc_1 1");
        } finally {
            worker.process().destroy();
        }
        assertThat(worker.process().waitFor(30, TimeUnit.SECONDS)).as(worker::describe).isTrue();
        assertThat(worker.process().exitValue()).as(worker::describe).isEqualTo(143);
    }

    /**
     * Clients that send a part of a body and then nothing wait for a refusal, and hold up no one else: while 600 of them
     * wait, without any credential, the next request is answered at once (point 96). Each waits on a virtual thread; were
     * its platform thread held with it, 256 of them would stop every other request until the first gave up, seconds later.
     */
    @Test
    void slowClientsDoNotHoldUpTheOthers() throws IOException, InterruptedException {
        int port = freePort();
        Started api = startApi(port);
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        List<Socket> slow = new ArrayList<>();
        try {
            assertThat(healthy(client, api, port)).as(() -> api.describe()).isTrue();
            for (int i = 0; i < 600; i++) {
                Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
                slow.add(socket);
                socket.getOutputStream().write(("POST /v1/anonymous-sessions HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: https://shop.example.com"
                        + "\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n{\"site_key\"").getBytes(StandardCharsets.US_ASCII));
            }

            long asked = System.nanoTime();
            HttpResponse<String> answered = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                    + "/v1/conversations/conv_1")).timeout(Duration.ofSeconds(60)).build(), HttpResponse.BodyHandlers.ofString());
            Duration took = Duration.ofNanos(System.nanoTime() - asked);

            assertThat(answered.statusCode()).as(answered::body).isEqualTo(401);
            assertThat(took).as("the time a request waits while 600 slow clients do").isLessThan(Duration.ofSeconds(4));
            Socket last = slow.getLast();
            assertThat(last.getInputStream().available()).as("the slow clients were waiting then").isZero();
            last.setSoTimeout(30_000);
            assertThat(new String(last.getInputStream().readNBytes(12), StandardCharsets.US_ASCII)).isEqualTo("HTTP/1.1 408");
        } finally {
            for (Socket socket : slow) {
                socket.close();
            }
            api.process().destroyForcibly().waitFor();
        }
    }

    /** The api role on this port, with the jp pack and keys made up for this run. */
    private static Started startApi(int port) throws IOException {
        byte[] sessionKey = new byte[32];
        new SecureRandom().nextBytes(sessionKey);
        byte[] auditMasterKey = new byte[32];
        new SecureRandom().nextBytes(auditMasterKey);
        byte[] modelKeysMasterKey = new byte[32];
        new SecureRandom().nextBytes(modelKeysMasterKey);
        return start(Map.ofEntries(
                Map.entry("ENGINE_APP_PASSWORD", TestDatabase.APP_PASSWORD),
                Map.entry("ENGINE_SESSION_KEY", Base64.getEncoder().encodeToString(sessionKey)),
                Map.entry("ENGINE_AUDIT_MASTER_KEY", Base64.getEncoder().encodeToString(auditMasterKey)),
                Map.entry("ENGINE_MODEL_KEYS_MASTER_KEY", Base64.getEncoder().encodeToString(modelKeysMasterKey)),
                Map.entry("ENGINE_DEFAULT_MONTHLY_BUDGET_USD", "100"),
                Map.entry("DEPLOY_REGION", "jp"),
                Map.entry("ENGINE_MODEL_OPENAI_BASE_URL", "http://127.0.0.1:9/v1"),
                Map.entry("ENGINE_MODEL_OPENAI_API_KEY", Base64.getEncoder().encodeToString("sk-test-key".getBytes(StandardCharsets.UTF_8))),
                Map.entry("ENGINE_MODEL_ANTHROPIC_BASE_URL", "http://127.0.0.1:9"),
                Map.entry("ENGINE_MODEL_ANTHROPIC_API_KEY",
                        Base64.getEncoder().encodeToString("sk-ant-test-key".getBytes(StandardCharsets.UTF_8))),
                Map.entry("SERVER_PORT", Integer.toString(port))), "--role=api");
    }

    /** How many scripts each module has in the source. Built copies under target are not the source. */
    private static SortedMap<String, Long> scriptsPerModule() throws IOException {
        try (Stream<Path> files = Files.walk(ENGINE)) {
            return files.map(file -> ENGINE.relativize(file).toString().replace('\\', '/'))
                    .filter(path -> !path.contains("/target/") && !path.contains("/node_modules/"))
                    .map(SCRIPT::matcher)
                    .filter(Matcher::matches)
                    .collect(Collectors.groupingBy(matcher -> matcher.group(1), TreeMap::new, Collectors.counting()));
        }
    }

    /** What the migrate role reports, module by module. The jar's log lines around it do not count. */
    private static SortedMap<String, Long> applied(String out) {
        SortedMap<String, Long> applied = new TreeMap<>();
        Matcher line = APPLIED.matcher(out);
        while (line.find()) {
            applied.put(line.group(1), Long.parseLong(line.group(2)));
        }
        return applied;
    }

    private static boolean healthy(HttpClient client, Started api, int port) throws InterruptedException {
        Instant deadline = Instant.now().plus(API_START_TIMEOUT);
        HttpRequest health = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/healthz")).timeout(Duration.ofSeconds(2)).build();
        while (Instant.now().isBefore(deadline) && api.process().isAlive()) {
            try {
                if (client.send(health, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return true;
                }
            } catch (IOException notYet) {
                // The server is not listening yet.
            }
            Thread.sleep(500);
        }
        return false;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    /** Runs the jar until it exits. */
    private static Ran run(Map<String, String> settings, String... args) throws IOException, InterruptedException {
        Started started = start(settings, args);
        if (!started.process().waitFor(ROLE_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
            started.process().destroyForcibly().waitFor();
            throw new AssertionError("engine.jar " + String.join(" ", args) + " did not finish in " + ROLE_TIMEOUT + "\n" + started.describe());
        }
        return new Ran(started.process().exitValue(), Files.readString(started.out()), started);
    }

    /** Where the api and the worker find the storage of files (point 170). These runs keep none, so nothing listens there. */
    private static final Map<String, String> FILES = Map.of("ENGINE_FILES_ENDPOINT", "http://127.0.0.1:9", "ENGINE_FILES_BUCKET", "engine-files",
            "ENGINE_FILES_ACCESS_KEY", "engine", "ENGINE_FILES_SECRET_KEY", "bm8ta2V5", "AWS_REGION", "us-east-1", "ENGINE_PARSER_URL", "http://127.0.0.1:9");

    /**
     * Starts the jar with the database's address and these settings, and nothing else of the engine's from this
     * machine's environment. Its output goes to files, so nothing it prints reaches the CI log unless a test fails.
     */
    private static Started start(Map<String, String> settings, String... args) throws IOException {
        int run = RUNS.incrementAndGet();
        Path out = logs.resolve(run + ".out");
        Path err = logs.resolve(run + ".err");
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar", JAR.toString()));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile());
        builder.environment().keySet().removeIf(name -> name.startsWith("ENGINE_") || name.equals("SERVER_PORT"));
        builder.environment().put("ENGINE_DATABASE_URL", DATABASE.getJdbcUrl());
        builder.environment().putAll(FILES);
        builder.environment().putAll(settings);
        builder.environment().values().removeIf(String::isEmpty); // A test leaves one of them out this way.
        return new Started(builder.start(), String.join(" ", args), out, err);
    }

    /** A run of the jar and where its output went. */
    private record Started(Process process, String args, Path out, Path err) {

        /** The end of what the run printed, for a failing assertion. */
        String describe() {
            return "engine.jar " + args + "\n--- stdout ---\n" + tail(out) + "\n--- stderr ---\n" + tail(err);
        }

        private static String tail(Path file) {
            try {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                return text.length() <= 4000 ? text : text.substring(text.length() - 4000);
            } catch (IOException e) {
                return "(unreadable: " + e.getMessage() + ")";
            }
        }
    }

    /** A finished run: its exit code and standard output. */
    private record Ran(int exitCode, String out, Started started) {

        String describe() {
            return "exit " + exitCode + ", " + started.describe();
        }
    }
}
