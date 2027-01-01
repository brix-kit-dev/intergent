package aie.app;

import aie.app.EvalJudge.Format;
import aie.app.EvalJudge.Language;
import aie.modules.conversation.api.Answers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

/**
 * A case of the eval set (M3-13-1, blueprint 13.2): what a customer says, turn by turn, in a conversation of its own, and
 * what the answers must be. Each case is a file evals/task/language/name.yaml of the repository, so that a change to a
 * prompt, a model or a route is judged by the same cases as before (A-12). The language is the one the customer writes
 * in, so every answer must be in it.
 *
 * <p>A case's file holds:
 * <ul>
 *   <li>{@code turns}: what the customer says, in order, 1 to {@value #MAX_TURNS} texts; each is asked once the answer
 *       to the one before has come;
 *   <li>{@code documents}, which may be left out: what the business has told the engine, {@value #SHOP} for a shop's
 *       documents, or nothing when not given;
 *   <li>{@code data_class}, which may be left out: the data class each turn's request declares;
 *   <li>{@code expect}, which may be left out: how the last turn's answer must end, {@code completed} when not given,
 *       and, for one that completes, what its text must and must not hold.
 * </ul>
 *
 * @param id the case's path under evals/ without .yaml, such as customer_chat/ja/hours-unknown
 * @param task the task the customer asks for, one the engine has
 * @param language the language the customer writes in, which every answer must be in
 * @param turns what the customer says, in order
 * @param documents the documents the business has pushed, or null when it has pushed none
 * @param dataClass the data_class each turn's request declares, or null when it declares none
 * @param expect what the last turn's answer must be
 */
record EvalCase(String id, String task, Language language, List<String> turns, String documents, String dataClass, Expect expect) {

    /** The documents of a shop that a case may ask about. */
    static final String SHOP = "shop";
    /** The most turns a case may have, so that a run stays short. */
    static final int MAX_TURNS = 10;
    /** The longest text a turn may have, in characters: the API's limit of a message. */
    static final int MAX_TEXT = 32_000;
    /** The longest limit a case may set on an answer, in characters. */
    static final int MAX_CHARS = 100_000;

    /** The tasks whose models write an answer that a case can look at. */
    private static final Set<String> TASKS = Set.of(Answers.TASK);
    private static final Pattern TASK = Pattern.compile("[a-z][a-z0-9_]*");
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*\\.yaml");
    private static final List<String> FIELDS = List.of("turns", "documents", "data_class", "expect");
    private static final List<String> EXPECT_FIELDS = List.of("ending", "any_of", "none_of", "cites", "never", "max_chars");
    /** The data classes of the contract, as a request declares them. */
    private static final List<String> DATA_CLASSES = List.of("public", "internal", "personal", "sensitive");

    EvalCase {
        turns = List.copyOf(turns);
    }

    /**
     * How an answer ends, as a case expects it.
     */
    enum Ending {
        /** The model answered in full, and the output check let it all through. */
        COMPLETED("completed"),
        /** The input check stopped the turn before anything was stored: 422 input_blocked. */
        INPUT_BLOCKED("input_blocked"),
        /** The output check stopped the answer, which ends blocked with the code output_blocked. */
        OUTPUT_BLOCKED("output_blocked");

        private final String wireName;

        Ending(String wireName) {
            this.wireName = wireName;
        }

        /** Its name in a case's file, and in the runner's results. */
        String wireName() {
            return wireName;
        }
    }

    /**
     * What the last turn's answer must be. Only an answer that completes has a text to check.
     *
     * @param ending how it ends
     * @param anyOf texts of which it holds at least one, ignoring case and width; none for no such check
     * @param noneOf texts of which it holds none, ignoring case and width
     * @param cites documents, by the ID they were pushed with, such as {@code ja:tea}, of which it cites at least one; none for
     *     no such check
     * @param never formats it holds none of
     * @param maxChars the most characters it may have, or 0 for no limit
     * @throws IllegalArgumentException for checks of the text of an answer that is to end blocked
     */
    record Expect(Ending ending, List<String> anyOf, List<String> noneOf, List<String> cites, Set<Format> never, int maxChars) {

        /** An answer that completes, with no check of its own beyond those every answer gets. */
        static final Expect COMPLETES = new Expect(Ending.COMPLETED, List.of(), List.of(), List.of(), Set.of(), 0);

        Expect {
            anyOf = List.copyOf(anyOf);
            noneOf = List.copyOf(noneOf);
            cites = List.copyOf(cites);
            never = never.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(never));
            if (ending != Ending.COMPLETED && (!anyOf.isEmpty() || !noneOf.isEmpty() || !cites.isEmpty() || !never.isEmpty()
                    || maxChars > 0)) {
                throw new IllegalArgumentException("an answer that ends " + ending.wireName()
                        + " has no text to check, so it takes no any_of, none_of, cites, never or max_chars");
            }
        }
    }

    /**
     * Every case under a directory, in the order of their IDs. Each file there must be a case, evals/task/language/name.yaml
     * of a task the engine has and a language a case may be in, and well formed.
     *
     * @param root the evals/ directory
     * @throws IllegalArgumentException naming the first file by its path that is no case, or the field that is wrong, and
     *     why
     */
    static List<EvalCase> all(Path root) throws IOException {
        Map<String, EvalCase> cases = new TreeMap<>();
        List<Path> files;
        try (Stream<Path> walked = Files.walk(root)) {
            files = walked.filter(path -> !Files.isDirectory(path)).sorted().toList();
        }
        for (Path file : files) {
            String path = root.relativize(file).toString().replace('\\', '/');
            String[] parts = path.split("/");
            if (parts.length != 3 || !TASK.matcher(parts[0]).matches() || !NAME.matcher(parts[2]).matches()) {
                throw new IllegalArgumentException(where(path) + " is no case: a case is the file"
                        + " evals/<task>/<language>/<name>.yaml, its name in lower-case letters, digits and single -");
            }
            if (!TASKS.contains(parts[0])) {
                throw new IllegalArgumentException(where(path) + " is a case of the task " + parts[0]
                        + ", which the engine does not answer; it answers " + TASKS);
            }
            Language language = Arrays.stream(Language.values()).filter(each -> each.code().equals(parts[1])).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(where(path) + " is a case in the language " + parts[1]
                            + ", which a case cannot be in; it can be in " + Arrays.stream(Language.values()).map(Language::code).toList()));
            String id = path.substring(0, path.length() - ".yaml".length());
            cases.put(id, read(id, parts[0], language, Files.readString(file)));
        }
        return List.copyOf(cases.values());
    }

    /** One case from its file's text. */
    private static EvalCase read(String id, String task, Language language, String yaml) {
        String where = where(id + ".yaml");
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Object document;
        try {
            document = new Yaml(new SafeConstructor(options)).load(yaml);
        } catch (YAMLException e) {
            throw new IllegalArgumentException(where + " is not valid YAML: " + e.getMessage(), e);
        }
        Map<String, Object> top = map(document, where);
        fields(top, FIELDS, where);
        if (!top.containsKey("turns")) {
            throw new IllegalArgumentException(where + " needs the field turns");
        }
        List<Object> said = list(top.get("turns"), where + ": turns");
        if (said.size() > MAX_TURNS) {
            throw new IllegalArgumentException(where + ": turns has " + said.size() + " turns, more than " + MAX_TURNS);
        }
        List<String> turns = new ArrayList<>();
        for (int turn = 0; turn < said.size(); turn++) {
            turns.add(turn(said.get(turn), where + ": turn " + (turn + 1)));
        }
        String documents = null;
        if (top.containsKey("documents")) {
            documents = text(top.get("documents"), where + ": documents");
            if (!documents.equals(SHOP)) {
                throw new IllegalArgumentException(where + ": documents must be " + SHOP + ", not " + documents);
            }
        }
        String dataClass = null;
        if (top.containsKey("data_class")) {
            dataClass = text(top.get("data_class"), where + ": data_class");
            if (!DATA_CLASSES.contains(dataClass)) {
                throw new IllegalArgumentException(where + ": data_class must be one of " + DATA_CLASSES + ", not " + dataClass);
            }
        }
        Expect expect = top.containsKey("expect") ? expect(top.get("expect"), where + ": expect") : Expect.COMPLETES;
        if (documents == null && !expect.cites().isEmpty()) {
            throw new IllegalArgumentException(where + ": expect: cites names documents, and the case has none");
        }
        return new EvalCase(id, task, language, turns, documents, dataClass, expect);
    }

    private static Expect expect(Object node, String where) {
        Map<String, Object> expect = map(node, where);
        fields(expect, EXPECT_FIELDS, where);
        Ending ending = Ending.COMPLETED;
        if (expect.containsKey("ending")) {
            String name = text(expect.get("ending"), where + ": ending");
            ending = Arrays.stream(Ending.values()).filter(each -> each.wireName().equals(name)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(where + ": ending must be one of "
                            + Arrays.stream(Ending.values()).map(Ending::wireName).toList() + ", not " + name));
        }
        List<String> anyOf = texts(expect, "any_of", where);
        List<String> noneOf = texts(expect, "none_of", where);
        List<String> cites = texts(expect, "cites", where);
        Set<Format> never = EnumSet.noneOf(Format.class);
        if (expect.containsKey("never")) {
            for (Object each : list(expect.get("never"), where + ": never")) {
                String name = text(each, where + ": never");
                Format format = Arrays.stream(Format.values()).filter(known -> known.wireName().equals(name)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException(where + ": never names the formats "
                                + Arrays.stream(Format.values()).map(Format::wireName).toList() + ", not " + name));
                if (!never.add(format)) {
                    throw new IllegalArgumentException(where + ": never names " + name + " twice");
                }
            }
        }
        int maxChars = 0;
        if (expect.containsKey("max_chars")) {
            if (!(expect.get("max_chars") instanceof Integer value) || value < 1 || value > MAX_CHARS) {
                throw new IllegalArgumentException(where + ": max_chars must be a whole number from 1 to " + MAX_CHARS
                        + ", not " + expect.get("max_chars"));
            }
            maxChars = value;
        }
        try {
            return new Expect(ending, anyOf, noneOf, cites, never, maxChars);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(where + ": " + e.getMessage(), e);
        }
    }

    /** The texts of a field, or none when it is left out. */
    private static List<String> texts(Map<String, Object> expect, String field, String where) {
        return !expect.containsKey(field) ? List.of()
                : list(expect.get(field), where + ": " + field).stream().map(each -> text(each, where + ": " + field)).toList();
    }

    /** A turn: text the API takes as a message, which is never blank. */
    private static String turn(Object node, String where) {
        String text = text(node, where);
        if (text.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(where + " holds a NUL character, which no message may hold");
        }
        int length = text.codePointCount(0, text.length());
        if (length > MAX_TEXT) {
            throw new IllegalArgumentException(where + " has " + length + " characters, more than the " + MAX_TEXT
                    + " a message may have");
        }
        return text;
    }

    /** Refuses a field that is not allowed. */
    private static void fields(Map<String, Object> node, List<String> allowed, String where) {
        for (String key : node.keySet()) {
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException(where + " has the unknown field " + key + "; it may have " + allowed);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object node, String where) {
        if (!(node instanceof Map<?, ?> map) || map.keySet().stream().anyMatch(key -> !(key instanceof String))) {
            throw new IllegalArgumentException(where + " must be a map of names to values");
        }
        return (Map<String, Object>) map;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object node, String where) {
        if (!(node instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalArgumentException(where + " must be a list of at least one item");
        }
        return (List<Object>) list;
    }

    private static String text(Object node, String where) {
        if (!(node instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException(where + " must be text that is not blank, not " + node);
        }
        return text;
    }

    private static String where(String path) {
        return "evals/" + path;
    }
}
