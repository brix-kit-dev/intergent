package aie.guard.supply;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * S-8 for CI tools: every tool in a workflow is pinned to exact content and has waited seven days, and the workflow
 * holds no write access, no secrets and no way to skip a check.
 *
 * <p>The secrets CI holds are the eval keys, OpenAI's (M3-13-3, A-12) and Anthropic's (M3-9-5): eval.yml may name each
 * once, in its line of {@link #EVAL_KEY_LINES}, and then runs only on push and schedule. Pull requests from forks never
 * get them, and no workflow can read them any other way: a line that names {@code secrets} in any form fails, so
 * {@code toJSON(secrets)} and {@code secrets: inherit} do too.
 *
 * <p>The release date comes from the comment on the pin. Whoever bumps a pin writes it, so it is not checked online.
 *
 * <p>Every download also retries, so a brief outage of GitHub or Maven Central does not fail the run (code point 18).
 * Downloads use curl, whose {@code --retry} the check can see. A command continued with a backslash counts as one.
 */
public final class WorkflowPolicy {

    private static final Pattern USES = Pattern.compile("^\\s*(?:-\\s*)?uses:\\s*(\\S+)(.*)$");
    private static final Pattern IMAGE = Pattern.compile("^\\s*image:\\s*(\\S+)(.*)$");
    private static final Pattern FROM = Pattern.compile("^\\s*(?i:FROM)\\s+(\\S+)(.*)$");
    private static final Pattern PACKAGES = Pattern.compile("\\b(apt-get|apt|dpkg|apk|dnf|yum|npm|npx|pnpm|yarn|pip|pip3|gem|git|mvn|snap)\\s");
    private static final Pattern SNAPSHOT = Pattern.compile("^\\s*(?:RUN\\s+)?apt-get\\s.*--snapshot (\\d{8})T\\d{6}Z\\s");
    /** What takes something from elsewhere too: another image, one that reads the file itself, or a command that is not written as others. */
    private static final Pattern FROM_ELSEWHERE = Pattern.compile("(?i)^\\s*(ADD\\s|RUN\\s+\\[|[^#]*[-, ]from=|#\\s*syntax\\s*=)");
    private static final Pattern DOWNLOAD_HASH = Pattern.compile("^\\s*\\w+_SHA256:\\s*(\\S+)(.*)$");
    private static final Pattern COMMIT_PIN = Pattern.compile("[^@]+@[0-9a-f]{40}");
    private static final Pattern DIGEST_PIN = Pattern.compile("[^@]+@sha256:[0-9a-f]{64}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern RELEASED = Pattern.compile("#.*released (\\d{4}-\\d{2}-\\d{2})");
    private static final Pattern READ_ONLY = Pattern.compile("(?m)^permissions:\\s*\\n\\s+contents: read\\s*$");
    private static final Pattern DOWNLOAD = Pattern.compile("\\b(curl|wget)\\b");
    private static final Pattern LOCAL_PORT = Pattern.compile("- \"?127\\.0\\.0\\.1:\\d+:\\d+\"?");
    private static final Pattern CURL = Pattern.compile("\\bcurl\\b");
    private static final Pattern WGET = Pattern.compile("\\bwget\\b");
    private static final Pattern RETRIES = Pattern.compile("(^|\\s)--retry\\s+[1-9]\\d*(\\s|$)");
    private static final Pattern COMMAND_SEPARATOR = Pattern.compile("&&|\\|\\||[;|]");
    private static final Pattern SECRETS = Pattern.compile("(?i)\\bsecrets\\b");
    private static final Pattern TRIGGERS = Pattern.compile("^(on|\"on\"|'on'|true)\\s*:.*$");
    private static final Pattern KEY_TRIGGER = Pattern.compile("(push|schedule):");

    /** The workflow that may hold the eval keys. */
    public static final String EVAL_WORKFLOW = "eval.yml";
    /** The line that may name OpenAI's eval key, handed to one step as an environment variable (M3-13-3). */
    public static final String EVAL_OPENAI_KEY_LINE = "EVAL_OPENAI_API_KEY: ${{ secrets.EVAL_OPENAI_API_KEY }}";
    /** The line that may name Anthropic's eval key, handed to the same step (M3-9-5). */
    public static final String EVAL_ANTHROPIC_KEY_LINE = "EVAL_ANTHROPIC_API_KEY: ${{ secrets.EVAL_ANTHROPIC_API_KEY }}";
    /** The only lines that may name a secret, each once. */
    public static final List<String> EVAL_KEY_LINES = List.of(EVAL_OPENAI_KEY_LINE, EVAL_ANTHROPIC_KEY_LINE);

    private static final Map<Pattern, String> FORBIDDEN = Map.ofEntries(
            Map.entry(Pattern.compile("pull_request_target"), "pull_request_target runs with write access"),
            Map.entry(Pattern.compile(":\\s*write\\b|write-all"), "CI holds no write access"),
            Map.entry(Pattern.compile("continue-on-error"), "a failed step must fail the run"),
            Map.entry(Pattern.compile("\\|\\|\\s*true"), "a failed step must fail the run"),
            Map.entry(Pattern.compile("runs-on:.*-latest"), "runs-on must name a fixed version"),
            Map.entry(Pattern.compile("-Dskip|-Dmaven\\.test\\.|-Denforcer\\.skip|--fail-never|\\s-fn\\b"), "checks cannot be skipped"),
            Map.entry(Pattern.compile("\\|\\s*(ba|z)?sh\\b"), "a download is never piped into a shell"),
            Map.entry(Pattern.compile("^\\s*container:\\s*[^\\s#]"), "write container.image, so the digest rule sees it"),
            Map.entry(Pattern.compile("\\b(apt-get|apt|npm|npx|pip|pip3|brew|snap)\\s+(-\\S+\\s+)*(install|i|add)\\b"), "a package manager installs unpinned tools"),
            Map.entry(Pattern.compile("actions/cache|^\\s*cache:"), "a cache would hide what a clean build downloads"));

    private WorkflowPolicy() {
    }

    public static List<String> violations(String name, String text, LocalDate today) {
        List<String> problems = new ArrayList<>();
        String[] lines = text.split("\n");
        Map<String, Integer> evalKeys = new HashMap<>();
        for (int number = 0; number < lines.length; number++) {
            String line = lines[number];
            String where = name + ":" + (number + 1);
            if (line.strip().startsWith("#")) {
                continue;
            }
            if (SECRETS.matcher(line).find()) {
                if (name.equals(EVAL_WORKFLOW) && EVAL_KEY_LINES.contains(line.strip())) {
                    if (evalKeys.merge(line.strip(), 1, Integer::sum) > 1) {
                        problems.add("S-8: " + where + ": each eval key is named once, for the one step that asks the cases");
                    }
                } else {
                    problems.add("S-8: " + where + ": CI holds no secrets but the eval keys, named as eval.yml names them");
                }
            }
            checkPin(USES, COMMIT_PIN, "a commit", line, where, today, problems);
            checkPin(IMAGE, DIGEST_PIN, "a digest", line, where, today, problems);
            checkPin(DOWNLOAD_HASH, SHA256, "a sha256 hash", line, where, today, problems);
            FORBIDDEN.forEach((pattern, reason) -> {
                if (pattern.matcher(line).find()) {
                    problems.add("S-8: " + where + ": " + reason);
                }
            });
        }
        if (!READ_ONLY.matcher(text).find()) {
            problems.add("S-8: " + name + ": permissions must be exactly contents: read");
        }
        if (text.contains("actions/checkout") && !text.contains("persist-credentials: false")) {
            problems.add("S-8: " + name + ": checkout must set persist-credentials: false");
        }
        if (DOWNLOAD.matcher(text).find() && !text.contains("sha256sum -c")) {
            problems.add("S-8: " + name + ": a download must be checked with sha256sum -c");
        }
        checkRetries(name, lines, problems);
        if (!evalKeys.isEmpty()) {
            checkKeyTriggers(name, lines, problems);
        }
        return problems;
    }

    /**
     * A workflow that holds an eval key runs only on push and schedule: the events of those who can push, and of the
     * repository's own timer. Its {@code on:} is a block whose events are indented by two spaces, one per line, so that
     * this check sees each of them; what is indented further belongs to an event, like its paths or its cron.
     */
    private static void checkKeyTriggers(String name, String[] lines, List<String> problems) {
        boolean found = false;
        for (int number = 0; number < lines.length; number++) {
            String line = lines[number].stripTrailing();
            if (!TRIGGERS.matcher(line).matches()) {
                continue;
            }
            if (found || !line.equals("on:")) {
                String where = name + ":" + (number + 1);
                problems.add("S-8: " + where + ": write on: once, as a block, so its events are checked");
                continue;
            }
            found = true;
            boolean inEvent = false;
            for (int next = number + 1; next < lines.length; next++) {
                String event = lines[next].stripTrailing();
                int indent = event.length() - event.stripLeading().length();
                if (event.isEmpty() || event.strip().startsWith("#")) {
                    continue;
                }
                if (indent == 0) {
                    break;
                }
                String where = name + ":" + (next + 1);
                if (indent == 2 && !KEY_TRIGGER.matcher(event.strip()).matches()) {
                    problems.add("S-8: " + where + ": the eval keys run only on push and schedule: " + event.strip());
                } else if (indent != 2 && !(indent > 2 && inEvent)) {
                    problems.add("S-8: " + where + ": indent each event under on: by two spaces, so it is checked");
                }
                inEvent = indent == 2 || inEvent;
            }
        }
        if (!found) {
            problems.add("S-8: " + name + ": write on: as a block, so its events are checked");
        }
    }

    /** Each command that runs curl needs {@code --retry} with a count of at least 1; wget is not used. */
    private static void checkRetries(String name, String[] lines, List<String> problems) {
        for (int number = 0; number < lines.length; number++) {
            if (lines[number].strip().startsWith("#")) {
                continue; // a backslash at the end of a comment does not continue it
            }
            int first = number;
            StringBuilder command = new StringBuilder();
            String line = lines[number].stripTrailing();
            while (line.endsWith("\\") && number + 1 < lines.length) {
                command.append(line, 0, line.length() - 1).append(' ');
                line = lines[++number].stripTrailing();
            }
            command.append(line);
            String where = name + ":" + (first + 1);
            for (String part : COMMAND_SEPARATOR.split(command)) {
                if (WGET.matcher(part).find()) {
                    problems.add("CI: " + where + ": download with curl, so the retry rule sees it");
                } else if (CURL.matcher(part).find() && !RETRIES.matcher(part).find()) {
                    problems.add("CI: " + where + ": a download must retry, for example curl --retry 20 --retry-delay 30");
                }
            }
        }
    }

    /** A Compose file: images are pinned like a workflow's (S-8) and ports stay on localhost (blueprint 12.6). */
    public static List<String> composeViolations(String name, String text, LocalDate today) {
        List<String> problems = new ArrayList<>();
        String[] lines = text.split("\n");
        boolean inPorts = false;
        for (int number = 0; number < lines.length; number++) {
            String where = name + ":" + (number + 1);
            String line = lines[number].strip();
            checkPin(IMAGE, DIGEST_PIN, "a digest", lines[number], where, today, problems);
            if (line.startsWith("ports:") && !line.equals("ports:")) {
                problems.add("12.6: " + where + ": write ports as a list, so the address can be checked");
            }
            if (inPorts && line.startsWith("- ") && !LOCAL_PORT.matcher(line).matches()) {
                problems.add("12.6: " + where + ": a port must bind 127.0.0.1: " + line);
            }
            inPorts = line.equals("ports:") || inPorts && line.startsWith("- ");
        }
        return problems;
    }

    /**
     * A Dockerfile (S-8): it starts from an image that is pinned like a workflow's, with the comment in the line above, as it takes
     * none after a command. Its packages come from Ubuntu's archive as it was at a time, which is the pin of all of them at once.
     */
    public static List<String> dockerfileViolations(String name, String text, LocalDate today) {
        List<String> problems = new ArrayList<>();
        String[] lines = text.split("\n");
        for (int number = 0; number < lines.length; number++) {
            String where = name + ":" + (number + 1);
            String above = number == 0 || !lines[number - 1].startsWith("#") ? "" : " " + lines[number - 1];
            if (FROM_ELSEWHERE.matcher(lines[number]).find() || !lines[number].startsWith("#") && DOWNLOAD.matcher(lines[number]).find()) {
                problems.add("S-8: " + where + ": only packages are downloaded, so that their pin is checked");
            }
            if (lines[number].startsWith("#")) {
                continue;
            }
            checkPin(FROM, DIGEST_PIN, "a digest", lines[number] + above, where, today, problems);
            for (String part : COMMAND_SEPARATOR.split(lines[number])) {
                if (!PACKAGES.matcher(part).find()) {
                    continue;
                }
                Matcher snapshot = SNAPSHOT.matcher(part);
                if (!snapshot.find()) {
                    problems.add("S-8: " + where + ": packages are installed with apt-get --snapshot yyyyMMddTHHmmssZ alone");
                } else if (LocalDate.parse(snapshot.group(1), DateTimeFormatter.BASIC_ISO_DATE).plusDays(ReleaseAge.MINIMUM.toDays())
                        .isAfter(today)) {
                    problems.add("S-8: " + where + ": packages as they were less than 7 days ago");
                }
            }
        }
        return problems;
    }

    private static void checkPin(
            Pattern kind, Pattern pin, String needs, String line, String where, LocalDate today, List<String> problems) {
        Matcher matcher = kind.matcher(line);
        if (!matcher.matches() || matcher.group(1).startsWith("./")) {
            return;
        }
        if (!pin.matcher(matcher.group(1)).matches()) {
            problems.add("S-8: " + where + ": not pinned to " + needs + ": " + matcher.group(1));
        }
        Matcher released = RELEASED.matcher(matcher.group(2));
        if (!released.find()) {
            problems.add("S-8: " + where + ": the pin needs a comment with 'released YYYY-MM-DD'");
            return;
        }
        try {
            if (LocalDate.parse(released.group(1)).plusDays(ReleaseAge.MINIMUM.toDays()).isAfter(today)) {
                problems.add("S-8: " + where + ": released less than 7 days ago: " + matcher.group(1));
            }
        } catch (DateTimeParseException e) {
            problems.add("S-8: " + where + ": bad release date: " + released.group(1));
        }
    }
}
