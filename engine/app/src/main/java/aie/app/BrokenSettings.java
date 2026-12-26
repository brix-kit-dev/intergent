package aie.app;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.boot.context.config.ConfigDataNotFoundException;
import org.springframework.boot.context.config.InvalidConfigDataPropertyException;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.source.ConfigurationProperty;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.boot.diagnostics.FailureAnalyzer;
import org.springframework.boot.json.JsonParseException;
import org.springframework.boot.origin.Origin;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;

/**
 * S-6, point 116: tells of settings that cannot be read only what holds no value of theirs: the name of the setting, the
 * place in the file, the kind of the failure. The messages of Spring Boot and of the parsers repeat what was given, each in
 * a way of its own, and it may be a password. So none of them goes on, nor does the exception, which Spring Boot would log,
 * and this analyzer comes before Spring Boot's own, which repeat it as well.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
final class BrokenSettings implements FailureAnalyzer {

    private final Environment settings;

    /** @param settings the settings, or null for a start that failed while they were read: Spring Boot has none to give then */
    BrokenSettings(Environment settings) {
        this.settings = settings;
    }

    @Override
    public FailureAnalysis analyze(Throwable failure) {
        List<Throwable> causes = Stream.iterate(failure, Objects::nonNull, Throwable::getCause).toList();
        for (Throwable cause : causes) {
            switch (cause) {
                case BindException bind -> {
                    return setting(bind.getName() + " cannot be read as " + bind.getTarget().getType().toClass().getSimpleName()
                            + ": " + causes.getLast().getClass().getSimpleName(), bind.getProperty());
                }
                case InvalidConfigDataPropertyException misplaced -> {
                    return setting(misplaced.getProperty().getName() + " cannot be given there", misplaced.getProperty());
                }
                case YAMLException yaml -> {
                    return told("A file of settings in YAML, such as application.yaml, cannot be read" + place(yaml) + ".",
                            "Correct it there or just before. A value with signs that YAML reads itself, such as : or @, needs single"
                                    + " quotes. The file must be UTF-8 text, without control characters.");
                }
                case JsonParseException json -> {
                    return told("The settings given as JSON, such as in SPRING_APPLICATION_JSON, are no valid JSON object.",
                            "Correct them. Every name and every text needs double quotes.");
                }
                case ConfigDataNotFoundException missing -> {
                    return told("A file or an address that settings are to be read from cannot be found.",
                            "Correct it in spring.config.import, spring.config.location or spring.config.additional-location,"
                                    + " whichever was given, or put optional: before it if it may be missing.");
                }
                default -> {
                }
            }
        }
        return settings != null ? null : told("The settings cannot be read: "
                + causes.stream().map(BrokenSettings::kind).collect(Collectors.joining(", caused by ")) + ".",
                "Look at what was changed last. The message is left out, since it may repeat a password.");
    }

    private static FailureAnalysis setting(String wrong, ConfigurationProperty given) {
        Origin origin = Origin.from(given);
        return told("The setting " + wrong + ".", "Correct it" + (origin == null ? "" : " where it was given: " + RoleSettings.where(origin)) + ".");
    }

    private static FailureAnalysis told(String description, String action) {
        return new FailureAnalysis(description, action, null);
    }

    /** The line and the column, which the library tells for most mistakes, while nobody tells the name of the file. */
    private static String place(YAMLException yaml) {
        return yaml instanceof MarkedYAMLException marked
                ? place(": ", marked.getProblemMark()) + place(", in what begins at ", marked.getContextMark()) : "";
    }

    private static String place(String before, Mark mark) {
        return mark == null ? "" : before + "line " + (mark.getLine() + 1) + ", column " + (mark.getColumn() + 1);
    }

    /** An exception's class and where in the code it comes from, without its message, as a sensitive line has it (M3-7-2-2). */
    private static String kind(Throwable cause) {
        return cause.getClass().getName() + Stream.of(cause.getStackTrace()).limit(1).map(frame -> " at " + frame).collect(Collectors.joining());
    }
}
