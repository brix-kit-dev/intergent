package aie.app;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.origin.Origin;
import org.springframework.boot.origin.OriginLookup;
import org.springframework.boot.origin.PropertySourceOrigin;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.Resource;

/** A role's settings, found where Spring Boot finds them, before the role starts anything. */
final class RoleSettings {

    static final String DATABASE_URL = "engine.database.url";
    static final String APP_PASSWORD = "engine.app.password";
    /** Signs every new session token. */
    static final String SESSION_KEY = "engine.session.key";
    /** Only checks session tokens. It keeps the tokens already out working while the key changes. */
    static final String SESSION_PREVIOUS_KEY = "engine.session.previous.key";
    /** How many slots an api instance has for event streams that follow an answer again (points 40, 86); 256 without one. */
    static final String STREAMS_MAX = "engine.streams.max";
    /** How many model calls one tenant may have under way on an api instance at once (M3-6-3); 8 without one. */
    static final String TENANT_CALLS_MAX = "engine.tenant.calls.max";
    /**
     * The collector an api sends its spans to (M3-7-3-1), set as OpenTelemetry's own OTEL_EXPORTER_OTLP_ENDPOINT; none
     * without one.
     */
    static final String OTLP_ENDPOINT = "otel.exporter.otlp.endpoint";
    /** Spring's own switch that lets it write the headers of requests to its log (point 56); an api refuses it. */
    static final String LOG_REQUEST_DETAILS = "spring.mvc.log-request-details";

    /** Spring Boot's setting for a log configuration of the operator's own (point 114); every role refuses it. */
    private static final String LOG_CONFIG = "logging.config";
    /** The JVM's options that set up another log, for Spring Boot or for a library that logs; every role refuses them too. */
    private static final List<String> LOG_OPTIONS = List.of(LoggingSystem.SYSTEM_PROPERTY, "logback.configurationFile", "slf4j.provider",
            "org.apache.commons.logging.Log", "org.apache.commons.logging.LogFactory", "java.util.logging.config.class",
            "java.util.logging.config.file", "java.util.logging.manager");
    private static final String NO_OTHER_LOG = " must not be given: lines could reach a log with the keys and the personal data in"
            + " them. LOGGING_LEVEL_..., LOGGING_FILE_NAME and LOGGING_STRUCTURED_FORMAT_CONSOLE set up the log.";

    private final ConfigurableEnvironment environment;

    private RoleSettings(ConfigurableEnvironment environment) {
        this.environment = environment;
    }

    /**
     * Refuses the JVM's options that set up another log than {@link RedactingLoggingSystem}, by name: its lines go round the
     * masking, and nobody is told (S-6, point 114). It comes first of all, before anything can log or read such an option.
     */
    static void refuseAnotherLog() {
        List<String> options = LOG_OPTIONS.stream().filter(option -> System.getProperty(option) != null).map("-D"::concat).toList();
        if (!options.isEmpty()) {
            throw new IllegalArgumentException(String.join(", ", options) + NO_OTHER_LOG);
        }
    }

    /**
     * Refuses a log configuration of the operator's own too, by where it was given (point 114). When Spring Boot cannot read
     * the settings, it has told the log by then ({@link BrokenSettings}), and what it throws ends here: its message can repeat
     * a password, and a role tells the message of what it catches (point 116).
     */
    static RoleSettings read(String... args) {
        RoleSettings settings;
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(Empty.class)
                .web(WebApplicationType.NONE)
                .logStartupInfo(false)
                .run(args)) {
            settings = new RoleSettings(context.getEnvironment());
        } catch (RuntimeException told) {
            throw new IllegalArgumentException("the settings cannot be read: "
                    + NestedExceptionUtils.getMostSpecificCause(told).getClass().getSimpleName() + ". The log says more.");
        }
        if (settings.optional(LOG_CONFIG).isPresent()) {
            throw new IllegalArgumentException(LOG_CONFIG + NO_OTHER_LOG + " It was given by " + settings.origin(LOG_CONFIG));
        }
        return settings;
    }

    /** Fails with the name of the environment variable, because that is where an operator sets it. */
    String required(String name) {
        return optional(name).orElseThrow(() -> new IllegalArgumentException(variable(name) + " is required"));
    }

    /**
     * The setting as it was given, or empty when it is missing or blank. A password may hold ${...}, which Spring would
     * take for the name of another setting: it would put that one in its place, or fail with the whole password in the
     * message (point 116).
     */
    Optional<String> optional(String name) {
        return source(name).map(source -> String.valueOf(source.getProperty(name))).filter(value -> !value.isBlank());
    }

    /** The environment variable an operator sets for a setting, such as ENGINE_SESSION_KEY for engine.session.key. */
    static String variable(String name) {
        return name.toUpperCase(Locale.ROOT).replace('.', '_');
    }

    /**
     * Where a setting that is not missing was given, as Spring Boot tells it: the variable, the start argument, or the file
     * and the line. Of several, it is the one that counts.
     */
    String origin(String name) {
        return source(name).map(source -> where(OriginLookup.getOrigin(source, name))).orElseThrow();
    }

    /** As Spring Boot tells it, but of what is no file on the disk only the place in it: any part of an address may be a token. */
    static String where(Origin origin) {
        return switch (origin) {
            case PropertySourceOrigin given when given.getPropertySource() instanceof OriginLookup -> where(given.getOrigin());
            case TextResourceOrigin text when text.getResource() instanceof Resource source && !source.isFile() ->
                    "an address or a variable - " + text.getLocation();
            case null -> "a file or an address that tells no lines";
            default -> origin.toString();
        };
    }

    /** The first of Spring's sources that holds the setting, which is the one that Spring takes too. */
    private Optional<PropertySource<?>> source(String name) {
        return environment.getPropertySources().stream().filter(source -> source.getProperty(name) != null).findFirst();
    }

    @SpringBootConfiguration(proxyBeanMethods = false)
    static final class Empty {
    }
}
