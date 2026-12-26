package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.boot.env.OriginTrackedMapPropertySource;
import org.springframework.boot.origin.PropertySourceOrigin;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.OrderUtils;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.yaml.snakeyaml.error.YAMLException;

/**
 * S-6, point 116: a start that fails over a setting says which one, or where it stands, and never repeats the value, which
 * may be a password. The values here hold the words sakura and horse, which are in nothing else. There is no database at
 * the address, so every start ends at the latest where it would need one.
 */
@ExtendWith(OutputCaptureExtension.class)
class FailedStartsTest {

    private static final String NO_DATABASE = "--engine.database.url=jdbc:postgresql://127.0.0.1:1/engine";
    /** Spring Boot's report of a start that failed, which holds the exception itself at DEBUG. */
    private static final Logger REPORT = (Logger) LoggerFactory.getLogger("org.springframework.boot.diagnostics.LoggingFailureAnalysisReporter");

    /** The level of a process that has not set up its log yet, as it is when its settings are broken. A test before may have set it up. */
    @BeforeEach
    void withTheExceptionInTheReport() {
        REPORT.setLevel(Level.DEBUG);
    }

    @AfterEach
    void atTheLevelOfTheOthers() {
        REPORT.setLevel(null);
    }

    /** A password may hold what Spring takes for the name of another setting. It is that password all the same. */
    @ParameterizedTest
    @ValueSource(strings = {"sakura${x}horse", "sakura${engine.app.password}horse", "sakura${user.home}horse",
            "sakura${x:y}horse", "sakura\\${x}horse"})
    void aSettingIsTakenAsItIsWritten(String password) {
        assertThat(RoleSettings.read("--engine.app.password=" + password).required(RoleSettings.APP_PASSWORD)).isEqualTo(password);
    }

    /** As the name of a deployment's setting has one for the - of a deployment such as azure-jp (M3-11-2). */
    @Test
    void theNameOfASettingMayHoldAnUnderscore() {
        assertThat(RoleSettings.read("--engine.model.azure_jp.api.key=sakurahorse").optional("engine.model.azure_jp.api.key"))
                .contains("sakurahorse");
    }

    /** Given twice, a setting is the one that Spring Boot puts first: here the start argument, before the file. */
    @Test
    void ofTwoTheStrongerIsTaken(@TempDir Path folder) throws IOException {
        Path file = Files.writeString(folder.resolve("application.yaml"), "engine.app.password: horse");

        RoleSettings settings = RoleSettings.read("--spring.config.location=" + file.toUri(), "--engine.app.password=sakura");

        assertThat(settings.required(RoleSettings.APP_PASSWORD)).isEqualTo("sakura");
        assertThat(settings.origin(RoleSettings.APP_PASSWORD)).contains("commandLineArgs");
    }

    static Stream<Arguments> brokenSettings() {
        return Stream.of(
                arguments("a colon", "password: sakura: horse", "line 3, column 21"),
                arguments("a sign YAML keeps for itself", "password: @sakura-horse", "line 3, column 15"),
                arguments("an escape there is not", "password: \"sakura\\qhorse\"", "line 3, column 23"),
                arguments("a tab", "\tpassword: sakura-horse", "line 3, column 5"),
                arguments("a quote left open", "password: \"sakura-horse", "line 4, column 1, in what begins at line 3, column 15."),
                arguments("an alias of nothing", "password: *sakurahorse", "line 3, column 15"),
                arguments("a key given twice", "password: sakura-horse\n    password: sakura-horse", "line 4, column 5"),
                arguments("a tag there is not", "password: !!sakura/horse x", "line 3, column 15"),
                arguments("a list left open", "password: [sakura, horse", "line 4, column 1"),
                arguments("a sign no text may hold", "password: sakura\u0007horse", "without control characters."),
                arguments("a file that is not UTF-8", "password: sakura-\u00e9-horse", "must be UTF-8 text"),
                arguments("a tag that does not fit", "password: !!float sakurahorse", "cannot be read: java.lang.NumberFormatException at "),
                arguments("a name of old", "password: any\nspring.profiles: sakurahorse", "The setting spring.profiles cannot be given there."));
    }

    /** Spring Boot logs what the YAML library says, which quotes the line, and a role told what Spring Boot threw as well. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("brokenSettings")
    void aBrokenFileOfSettingsIsToldByItsPlaceAlone(String kind, String line, String told, CapturedOutput output,
            @TempDir Path folder) throws IOException {
        Path settings = Files.writeString(folder.resolve("application.yaml"), "engine:\n  app:\n    " + line + "\n",
                StandardCharsets.ISO_8859_1);

        assertThat(EngineApplication.launch(new String[] {"--role=migrate", NO_DATABASE, "--spring.config.location=" + settings.toUri()}))
                .isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getAll()).doesNotContain("sakura", "horse").contains("APPLICATION FAILED TO START", told);
        assertThat(output.getErr()).matches("Migration failed: the settings cannot be read: \\w+Exception\\. The log says more\\.\\R");
    }

    /** A password without its quotes is a word that JSON does not have, and the parser's message holds that word. */
    @Test
    void brokenJsonOfSettingsIsNotRepeated(CapturedOutput output) {
        assertThat(EngineApplication.launch(new String[] {"--role=migrate",
                "--spring.application.json={\"engine\":{\"app\":{\"password\":sakurahorse}}}"})).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getAll()).doesNotContain("sakura", "horse")
                .contains("APPLICATION FAILED TO START", "SPRING_APPLICATION_JSON");
    }

    static Stream<Arguments> settingsOfSpringBoot() {
        return Stream.of(
                arguments("spring.config.import=http://ops:sakurahorse@127.0.0.1:1/app.yaml", "Correct it in spring.config.import, "),
                arguments("spring.config.import=http://ops:sakura#horse@127.0.0.1:1/app.yaml", "Correct it in spring.config.import, "),
                arguments("spring.config.import=http://127.0.0.1:1/app.yaml?token=sakurahorse",
                        "The settings cannot be read: java.lang.IllegalStateException at org.springframework.boot.context.config."),
                arguments("spring.config.import=file:/nowhere/x--engine.session.key=sakurahorse/", "Correct it in spring.config.import, "),
                arguments("logging.file.name=sakura${x}horse", "cannot be read: org.springframework.util.PlaceholderResolutionException at "),
                arguments("spring.main.banner-mode=sakurahorse", "The setting spring.main.banner-mode cannot be read as Mode: "),
                arguments("logging.level.root=INFO--engine.session.key=sakurahorse",
                        "The setting logging.level.root cannot be read as LogLevel: IllegalArgumentException."));
    }

    /** Spring Boot repeats a value of its own settings that it cannot read, such as an address with a password in it. */
    @ParameterizedTest
    @MethodSource("settingsOfSpringBoot")
    void aSettingOfSpringBootsIsNotRepeated(String setting, String told, CapturedOutput output) {
        assertThat(EngineApplication.launch(new String[] {"--role=migrate", NO_DATABASE, "--" + setting}))
                .isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getAll()).doesNotContain("sakura", "horse").contains("APPLICATION FAILED TO START", told);
    }

    /** The api reads the port only when the rest is there. What else goes wrong by then is Spring Boot's to tell. */
    @Test
    void neitherIsOneThatIsReadLater(CapturedOutput output) {
        assertThatThrownBy(() -> new SpringApplicationBuilder(Server.class).web(WebApplicationType.NONE).run("--server.port=sakurahorse"));

        assertThat(output.getAll()).doesNotContain("sakura", "horse").contains(
                "The setting server.port cannot be read as Integer: NumberFormatException.", "Correct it where it was given: \"server.port\"");
    }

    /** Spring Boot does not always know where a setting was given. What fails once they are read is Spring Boot's to tell. */
    @Test
    void neitherIsOneThatNobodyKnowsThePlaceOf() {
        BrokenSettings settings = new BrokenSettings(new StandardEnvironment());

        assertThatThrownBy(() -> new Binder(new MapConfigurationPropertySource()).bindOrCreate("plum", Unreadable.class)).satisfies(failure -> {
            FailureAnalysis told = settings.analyze(failure);

            assertThat(told.getDescription()).isEqualTo("The setting plum cannot be read as Unreadable: IllegalStateException.");
            assertThat(told.getAction()).isEqualTo("Correct it.");
            assertThat(told.getCause()).isNull();
        });
        assertThat(settings.analyze(new IllegalStateException("any"))).isNull();
        assertThat(OrderUtils.getOrder(BrokenSettings.class)).as("before Spring Boot's own").isEqualTo(Ordered.HIGHEST_PRECEDENCE);
    }

    static class Unreadable {

        Unreadable() {
            throw new IllegalStateException("sakurahorse");
        }
    }

    /** A file of settings may be at an address with a token in it, so a place tells only where in the file. */
    @ParameterizedTest
    @CsvSource({"spring.main.banner-mode: plum, Correct it where it was given: an address or a variable - 1:26.",
            "logging.config: plum, It was given by an address or a variable - 1:17"})
    void theAddressOfAFileOfSettingsIsNotRepeated(String line, String told, CapturedOutput output) throws IOException {
        HttpServer files = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        files.createContext("/", exchange -> {
            boolean asked = exchange.getRequestMethod().equals("GET");
            exchange.sendResponseHeaders(200, asked ? line.length() : -1);
            if (asked) {
                exchange.getResponseBody().write(line.getBytes(StandardCharsets.UTF_8));
            }
            exchange.close();
        });
        files.start();
        try {
            assertThat(EngineApplication.launch(new String[] {"--role=migrate", NO_DATABASE,
                    "--spring.config.import=http://127.0.0.1:" + files.getAddress().getPort() + "/sakurahorse?token=sakurahorse[.yaml]"}))
                    .isEqualTo(EngineApplication.EXIT_FAILED);
        } finally {
            files.stop(0);
        }

        assertThat(output.getAll()).doesNotContain("sakura", "horse").contains(told);
    }

    @EnableConfigurationProperties(ServerProperties.class)
    static class Server {
    }

    /** The path of a file on the disk helps to find it, so it is told. Of settings in Java's XML, Spring Boot knows no line. */
    @Test
    void aFileOnTheDiskIsToldByItsPath() {
        TextResourceOrigin.Location place = new TextResourceOrigin.Location(2, 17);

        assertThat(RoleSettings.where(new TextResourceOrigin(new FileSystemResource("/etc/engine/app.yaml"), place)))
                .isEqualTo("file [/etc/engine/app.yaml] - 3:18");
        assertThat(RoleSettings.where(new TextResourceOrigin(new ByteArrayResource(new byte[0], "any"), place)))
                .isEqualTo("an address or a variable - 3:18");
        assertThat(RoleSettings.where(PropertySourceOrigin.get(new OriginTrackedMapPropertySource("URL [http://any/token/app.xml]",
                Map.of("plum", "any")), "plum"))).isEqualTo("a file or an address that tells no lines");
    }

    /** A role says on standard error where a setting was given, which may be an address or a path with a password in it. */
    @Test
    void aPasswordInWhatARoleSaysItselfIsMasked(CapturedOutput output, @TempDir Path folder) throws IOException {
        Path settings = Files.writeString(Files.createDirectory(folder.resolve("password=sakurahorse")).resolve("application.yaml"),
                "logging.config: any");

        assertThat(EngineApplication.launch(new String[] {"--role=migrate", "--spring.config.location=" + settings.toUri()}))
                .isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("Migration failed: logging.config must not be given: ", "password=<masked>");
        assertThat(output.getAll()).doesNotContain("sakura", "horse");
    }

    /** What the other roles leave out, the admin role told as the reason of the reason: the host, as the address gives it. */
    @Test
    void anAddressWithAPasswordInItIsNotRepeated(CapturedOutput output) {
        assertThat(EngineApplication.launch(new String[] {"--role=admin", "create-tenant", "--engine.cell.code=jp1",
                "--engine.app.password=any", "--engine.database.url=jdbc:postgresql://engine_app:sakurahorse@127.0.0.1:1/engine"}))
                .isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getAll()).doesNotContain("sakura", "horse")
                .contains("Admin failed: The database role could not be checked: The connection attempt failed.: UnknownHostException");
    }

    static Stream<Arguments> mistypedCommandLines() {
        return Stream.of(
                arguments("admin create-tenant --engine.app.password sakurahorse", "Give one command, not 2."),
                arguments("admin --engine.app.password sakurahorse", "Unknown command."),
                arguments("admin create-tenant --engine.app.password:sakurahorse", "create-tenant does not take one of the options it was given."),
                arguments("admin create-tenant --sakurahorse", "create-tenant does not take one of the options it was given."),
                arguments("admin audit --tenant=ten_x --from=2026-12-26--engine.app.password=sakurahorse", "--from must be an RFC 3339 time"),
                arguments("migrate--engine.owner.password=sakurahorse", "Unknown role."),
                arguments("admin create-tenant --=sakurahorse", "An option is written --name=value"),
                arguments("migrate --=sakurahorse", "An option is written --name=value"),
                arguments("api --=sakurahorse", "An option is written --name=value"));
    }

    /**
     * With another sign where the = belongs, the password is a word of its own, or a part of an option's name; without the
     * space before its option, as after a line that ends with \\, a part of another option's value.
     */
    @ParameterizedTest
    @MethodSource("mistypedCommandLines")
    void noWordOfACommandLineIsRepeated(String line, String told, CapturedOutput output) {
        assertThat(EngineApplication.launch(("--role=" + line).split(" "))).isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(output.getAll()).doesNotContain("sakura", "horse").contains(told);
    }

    /** A secret can be in the wrong variable, so no value is repeated, whatever it is. */
    @Test
    void aSecretInTheWrongSettingIsNotRepeated(CapturedOutput output) {
        for (String wrong : List.of("--deploy.region=sakurahorse", "--engine.default.monthly.budget.usd=sakurahorse")) {
            assertThat(EngineApplication.launch(new String[] {"--role=admin", "budget", "--tenant=ten_x", "--deploy.region=jp", wrong}))
                    .isEqualTo(EngineApplication.EXIT_FAILED);
        }

        assertThat(output.getAll()).doesNotContain("sakura", "horse")
                .contains("Admin failed: DEPLOY_REGION must name a region", "Admin failed: ENGINE_DEFAULT_MONTHLY_BUDGET_USD must be ");
    }
}
