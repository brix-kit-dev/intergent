package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.core.tenancy.api.ApiKeys;
import aie.core.tenancy.api.SiteKeys;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.LayoutBase;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * M3-7-1: a redacting encoder writes what the appender's own encoder wrote, with the personal data masked, wherever in
 * the line it is: the message, every exception's text with its causes and suppressed ones, a header. Everything else of
 * the line stays as it was written, in its charset.
 */
class RedactingEncoderTest {

    private static final LoggerContext LOGGERS = loggers();

    /** A context of its own, with the log context that SLF4J gives the real one, which an encoder reads (M3-7-2-2). */
    private static LoggerContext loggers() {
        LoggerContext loggers = new LoggerContext();
        loggers.setMDCAdapter(new LogbackMDCAdapter());
        return loggers;
    }

    private static PatternLayoutEncoder pattern(String pattern, Charset charset) {
        PatternLayoutEncoder encoder = new PatternLayoutEncoder();
        encoder.setContext(LOGGERS);
        encoder.setPattern(pattern);
        encoder.setCharset(charset);
        encoder.start();
        return encoder;
    }

    private static LoggingEvent event(String message, Throwable thrown, Object... arguments) {
        LoggingEvent event = new LoggingEvent(RedactingEncoderTest.class.getName(), LOGGERS.getLogger("aie.test"), Level.ERROR,
                message, thrown, arguments);
        event.setThreadName("answer-0");
        return event;
    }

    private static String written(RedactingEncoder encoder, LoggingEvent event) {
        return new String(encoder.encode(event), encoder.charset());
    }

    /**
     * The message and every exception's text are masked, the causes' and the suppressed ones' too; the engine's IDs,
     * times and amounts, the thread and the logger are written as they were.
     */
    @Test
    void personalDataIsMaskedWhereverInTheLineItIs() {
        RedactingEncoder encoder = new RedactingEncoder(pattern("%d{yyyy} [%thread] %level %logger - %m%n%ex", StandardCharsets.UTF_8),
                StandardCharsets.UTF_8);
        IllegalStateException failure = new IllegalStateException("The card " + PlantedData.CARD + " was refused",
                new RuntimeException("Mail " + PlantedData.EMAIL + " bounced"));
        failure.addSuppressed(new IllegalArgumentException("Call " + PlantedData.PHONE + " later"));

        String line = written(encoder, event("Tenant {} asked from {} by {} for 0.012207375 dollars at 2026-12-01T09:51:02.123+09:00",
                failure, "ten_01M7YY1PBACFPRW1AVJ5VG4S9M", PlantedData.PHONE, PlantedData.EMAIL));

        assertThat(line).contains("Tenant ten_01M7YY1PBACFPRW1AVJ5VG4S9M asked from [phone] by [email] for 0.012207375 dollars at"
                        + " 2026-12-01T09:51:02.123+09:00", "The card [card] was refused", "Mail [email] bounced", "Call [phone] later",
                "[answer-0] ERROR aie.test", "java.lang.IllegalStateException", "Caused by: java.lang.RuntimeException",
                "Suppressed: java.lang.IllegalArgumentException")
                .doesNotContain(PlantedData.PHONE, PlantedData.EMAIL, PlantedData.CARD);
    }

    /** Text in another script keeps its form, in the charset the line was written in, whatever that is. */
    @Test
    void theLineIsReadAndWrittenInItsOwnCharset() {
        for (Charset charset : new Charset[] {StandardCharsets.UTF_8, Charset.forName("Shift_JIS"), Charset.forName("GB18030")}) {
            RedactingEncoder encoder = new RedactingEncoder(pattern("%m%n", charset), charset);

            assertThat(written(encoder, event("お問い合わせは {} まで、メールは {} へ", null, PlantedData.PHONE, PlantedData.EMAIL)))
                    .as(charset.name()).isEqualTo("お問い合わせは [phone] まで、メールは [email] へ" + System.lineSeparator());
        }
    }

    /** Point 117: a number that may as well be an order's is hidden in the log as well, since hiding it there costs little. */
    @Test
    void aNumberThatMayBeATelephonesIsHidden() {
        assertThat(RedactingEncoder.redacted("Asked for 0312345678 by order 4155550134")).isEqualTo("Asked for [number] by order [number]");
    }

    /** A line without personal data comes out as the very bytes the encoder wrote. */
    @Test
    void aLineWithoutPersonalDataIsWrittenAsItWas() {
        PatternLayoutEncoder pattern = pattern("%m%n", StandardCharsets.UTF_8);
        LoggingEvent event = event("Answer msg_01M7YY1PBACFPRW1AVJ5VG4S9M ended after 0.5 s", null);
        RedactingEncoder encoder = new RedactingEncoder(pattern, StandardCharsets.UTF_8);

        assertThat(encoder.encode(event)).isEqualTo(pattern.encode(event));
    }

    /**
     * M3-7-3-1: the engine's IDs stay as they are, though a run of digits in them looks like a telephone number, or
     * they would no longer lead to their request: a trace ID, and an ID with its prefix. The personal data beside them
     * is masked, a card number without spaces too.
     */
    @Test
    void theEnginesIdsStayAsTheyAre() {
        String trace = "1d09012345678f9e248762283872934b";
        String message = "msg_01M8S13912345678" + "90ABCDEFGH";
        LoggingEvent event = event("Trace {} of {}, call {}, card {}", null, trace, message, PlantedData.PHONE, "4539148803436467");

        String written = written(new RedactingEncoder(pattern("[%X{trace_id:-}] %m%n", StandardCharsets.UTF_8),
                StandardCharsets.UTF_8), event);

        assertThat(written).isEqualTo("[] Trace " + trace + " of " + message + ", call [phone], card [card]\n");
        assertThat(RedactingEncoder.redacted("[" + trace + "] [" + message + "]")).isEqualTo("[" + trace + "] [" + message + "]");
    }

    /**
     * Point 53-2-2: a model provider's key is masked after its kind, wherever in the line it is, in a message as in JSON,
     * and the rest of the line stays as it was. No failure here prints a key.
     */
    @Test
    void aModelProvidersKeyIsMaskedAfterItsKind() {
        for (String key : List.of(FakeModelKeys.anthropic(1), FakeModelKeys.openAi("proj", 2), FakeModelKeys.openAiLegacy(3))) {
            String line = RedactingEncoder.redacted("Placed " + key + " for ten_01M7YY1PBACFPRW1AVJ5VG4S9M: {\"api_key\":\""
                    + key + "\"}");

            assertThat(line.contains(key)).as("the key is in the line").isFalse();
            assertThat(line).startsWith("Placed sk-").endsWith("-<masked>\"}").contains(" for ten_01M7YY1PBACFPRW1AVJ5VG4S9M: ");
        }
        // As Spring Boot's JSON writes a line break or a control character, whose last letter stands right before the key.
        for (String escaped : List.of("\\n", "\\t", "\\u000B")) {
            String line = RedactingEncoder.redacted("{\"message\":\"Placed" + escaped + FakeModelKeys.anthropic(6) + "\"}");

            assertThat(line.equals("{\"message\":\"Placed" + escaped + "sk-ant-api03-<masked>\"}")).as("masked behind %s", escaped).isTrue();
        }
        assertThat(RedactingEncoder.redacted("Placed " + FakeModelKeys.anthropic(4) + ".")).isEqualTo("Placed sk-ant-api03-<masked>.");
        assertThat(RedactingEncoder.redacted("Placed " + FakeModelKeys.openAiLegacy(5) + ".")).isEqualTo("Placed sk-<masked>.");
    }

    /** Words that hold sk- but are no key stay as they are. */
    @Test
    void whatOnlyLooksLikeAModelKeyStays() {
        for (String text : List.of("task-scheduler-thread-pool-executor-1", "disk-space-health-indicator-auto-configuration",
                "sk-ant-api03-<masked>", "sk-proj-short")) {
            assertThat(RedactingEncoder.redacted(text)).isEqualTo(text);
        }
    }

    /**
     * Point 113, S-6: a server key, a site key and a session token are masked wherever in the line they are, whatever
     * stands around them, such as the 0x09 that Tomcat writes for a tab, and with a character missing too. What tells the
     * kind of key stays, with its environment and its cell. No failure here prints one.
     */
    @Test
    void theEnginesKeysAndTokensAreMasked() {
        Map<String, String> masked = Map.of(ApiKeys.issue("live", "jp1"), "aie_live_jp1_<masked>",
                ApiKeys.issue("test", "cell0001"), "aie_test_cell0001_<masked>", SiteKeys.issue("live", "a"), "aie_site_live_a_<masked>",
                TestApi.sessionToken("eu_1"), "eyJ<masked>");
        masked.forEach((secret, shown) -> {
            for (String written : List.of(secret, secret.substring(0, secret.length() - 1))) {
                for (String around : List.of("Bearer %s", "[Authorization:Bearer0x09%s]", "{\"token\":\"%s\"}", "%s, then %s", "key=%s&more")) {
                    String line = RedactingEncoder.redacted(around.replace("%s", written));

                    assertThat(line.equals(around.replace("%s", shown))).as("%s in %s, of %d characters", shown, around, written.length())
                            .isTrue();
                }
            }
        });
    }

    /** What looks like a key or a token of the engine's and is none stays as it is. */
    @Test
    void whatOnlyLooksLikeAKeyOfTheEnginesStays() {
        for (String text : List.of("aie.app.ApiRole", "aie_postgres", "aie_live_jp1_<masked>", "eyJ<masked>", "eyJ",
                "key_01M7YY1PBACFPRW1AVJ5VG4S9M")) {
            assertThat(RedactingEncoder.redacted(text)).isEqualTo(text);
        }
    }

    /**
     * Point 116, S-6: the password in an address is masked, as the user's before the host and as a parameter, whoever logs
     * the address, such as the database's driver at DEBUG.
     */
    @Test
    void thePasswordInAnAddressIsMasked() {
        Map.of("Check 'http://ops:sakura@config:8888/app.yaml'", "Check 'http://ops:<masked>@config:8888/app.yaml'",
                "URL [https://:sakura%40horse@config/app.yaml]", "URL [https://:<masked>@config/app.yaml]",
                "{\"message\":\"postgres://engine_app:sakura${x}horse@db:5432/engine\"}", "{\"message\":\"postgres://engine_app:<masked>@db:5432/engine\"}",
                "jdbc:postgresql://db/engine?sslpassword=sakura&ssl=true", "jdbc:postgresql://db/engine?sslpassword=<masked>&ssl=true",
                "{\"message\":\"jdbc:postgresql://db/engine?ssl=true&password=sakura\"}", "{\"message\":\"jdbc:postgresql://db/engine?ssl=true&password=<masked>\"}",
                "{\"message\":\"ENGINE_APP_PASSWORD=sakura\\n\"}", "{\"message\":\"ENGINE_APP_PASSWORD=<masked>\\n\"}")
                .forEach((written, masked) -> assertThat(RedactingEncoder.redacted(written)).isEqualTo(masked));
    }

    /** What looks like a password in an address and is none stays as it is. */
    @Test
    void whatOnlyLooksLikeAPasswordInAnAddressStays() {
        for (String text : List.of("GET http://127.0.0.1:8080/v1/models?at=@home", "{\"url\":\"http://collector:4318\",\"to\":\"@everyone\"}",
                "http://ops@config:8888/app.yaml", "FATAL: password authentication failed for user \"engine_app\"")) {
            assertThat(RedactingEncoder.redacted(text)).isEqualTo(text);
        }
    }

    /** A header the encoder writes first is masked as well. */
    @Test
    void theHeaderIsMaskedToo() {
        PatternLayoutEncoder pattern = pattern("%m%n", StandardCharsets.UTF_8);
        ((LayoutBase<ILoggingEvent>) pattern.getLayout()).setFileHeader("Support: " + PlantedData.PHONE);

        assertThat(new String(new RedactingEncoder(pattern, StandardCharsets.UTF_8).headerBytes(), StandardCharsets.UTF_8))
                .contains("Support: [phone]").doesNotContain(PlantedData.PHONE);
    }
}
