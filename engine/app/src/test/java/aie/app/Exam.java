package aie.app;

import aie.core.tenancy.api.Acl;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * An exam for the knowledge base (point 165): the documents of one kind of host, and what people ask of them. It is a folder
 * with a Markdown file for each document, whose first line is its title, and questions.yaml, which has
 * <ul>
 *   <li>{@code acl}: who may see which document, by its ID, its path without .md. {@code "*"} stands for all others, which are
 *       public when it is not there;
 *   <li>{@code questions}: each as {@link Question} has it.
 * </ul>
 *
 * @param name the folder's
 */
record Exam(String name, List<Document> documents, List<Question> questions) {

    /** Those of the repository. */
    static final Path OURS = Path.of("src/test/resources/exam");
    private static final Path SHOP = Path.of("src/test/resources/shop");
    private static final String QUESTIONS = "questions.yaml";
    /** Of a page, a passage has to have this share to count as of it. Less is what pages have in common, or the end of another. */
    private static final double SHARE_OF_A_PAGE = 0.2;
    private static final int WINDOW = 20;

    record Document(String id, String title, String text, List<String> acl) {
    }

    /** Who may be told how a question went. */
    enum Part {
        /** For trying things out, as often as anyone likes. */
        PRACTICE,
        /** Asked at the end of a batch and to compare two ways, and counted alone: nothing is changed for the sake of one of them. */
        FINAL
    }

    /** What is hard about a question. The last three are of exams that others made: where on its page the answer is. */
    enum Kind {
        /** Asked in other words than the document's. */
        PARAPHRASE,
        /** For a number, a model or a code. */
        VALUE,
        /** The answer is in a table. */
        TABLE,
        /** The answer takes two places. */
        TWO_PLACES,
        /** It says little without what was said before it. */
        FOLLOW_UP,
        /** No document has the answer. */
        UNKNOWN,
        /** The answer is in a document that whoever asks may not see. */
        FORBIDDEN,
        /** In running text, and for the shop, asked in the document's own words. */
        TEXT, TABLE_ON_PAGE, PICTURE;

        private static Kind of(String name) {
            return valueOf(name.toUpperCase(Locale.ROOT).replace('-', '_'));
        }
    }

    /**
     * @param before the question before it and its answer, or empty
     * @param groups which the one who asks is in, whom the host has checked, or none for a visitor
     * @param evidence what of the documents the answer rests on, all of it, or none when they have no answer
     * @param answer what a good answer says
     */
    record Question(String id, Part part, Kind kind, String text, String before, List<String> groups, List<Evidence> evidence, String answer) {

        /** Whether the documents have an answer that whoever asks may be given. */
        boolean isAnswerable() {
            return kind != Kind.UNKNOWN && kind != Kind.FORBIDDEN;
        }

        /** How many of the best passages it takes until all the evidence is there, or empty when it is not. */
        Optional<Integer> foundAfter(List<Shown> passages) {
            return evidence.stream().map(one -> IntStream.range(0, passages.size()).filter(place -> one.isIn(passages.get(place)))
                    .mapToObj(place -> place + 1).findFirst()).reduce((one, other) -> one.flatMap(first -> other.map(
                    second -> Math.max(first, second)))).flatMap(found -> found);
        }
    }

    /** A passage, as far as an exam is about it. */
    record Shown(String document, String text) {
    }

    /**
     * @param document its ID, or null where any will do that has these words
     * @param text words of the document, or a whole page of it, or nothing where nobody has marked any in it
     * @param isPage whether any good part of the text will do, as nobody has marked the words
     */
    record Evidence(String document, String text, boolean isPage) {

        boolean isIn(Shown passage) {
            if (document != null && !passage.document().equals(document)) {
                return false;
            }
            String shown = squeezed(passage.text());
            String looked = squeezed(text);
            if (!isPage) {
                return shown.contains(looked);
            }
            List<String> windows = IntStream.iterate(0, from -> from + WINDOW <= shown.length(), from -> from + WINDOW / 2)
                    .mapToObj(from -> shown.substring(from, from + WINDOW)).toList();
            return windows.stream().filter(looked::contains).count() > SHARE_OF_A_PAGE * windows.size();
        }
    }

    /** Without what may change as a text is cut into pieces or printed: spaces, and the marks of Markdown's emphasis. */
    static String squeezed(String text) {
        return text.replaceAll("[\\s\\u3000*]+", "");
    }

    /** All exams in the folders of this one, by name. */
    static List<Exam> all(Path root) throws IOException {
        List<Exam> exams = new ArrayList<>();
        for (Path folder : folders(root)) {
            exams.add(read(folder));
        }
        return exams;
    }

    static List<Path> folders(Path root) throws IOException {
        try (Stream<Path> there = Files.list(root)) {
            return there.filter(Files::isDirectory).sorted().toList();
        }
    }

    static Exam read(Path folder) throws IOException {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setCodePointLimit(20_000_000);
        Map<?, ?> yaml = new Yaml(new SafeConstructor(options)).load(Files.readString(folder.resolve(QUESTIONS)));
        Map<?, ?> acl = (Map<?, ?>) yaml.get("acl");
        List<Question> questions = new ArrayList<>();
        for (Object each : (List<?>) yaml.get("questions")) {
            questions.add(question((Map<?, ?>) each));
        }
        return new Exam(folder.getFileName().toString(), documents(folder, acl), questions);
    }

    /**
     * The shop of V-5, with its 90 questions, for which only the document with the answer is known, and the 44 that follow
     * another (point 153). The ranking was tuned with them, so they are all for practice.
     */
    static Exam shop() throws IOException {
        List<Document> documents = documents(SHOP, Map.of());
        List<Question> questions = new ArrayList<>();
        for (String line : Files.readAllLines(SHOP.resolve("questions.tsv"))) {
            String[] parts = line.split("\t");
            questions.add(new Question("shop-" + (questions.size() + 1), Part.PRACTICE, parts[1].equals("meaning") ? Kind.PARAPHRASE
                    : Kind.TEXT, parts[2], "", List.of(), List.of(new Evidence(parts[0], "", false)), parts[0]));
        }
        for (String line : Files.readAllLines(SHOP.resolve("follow-ups.tsv"))) {
            String[] parts = line.split("\t");
            questions.add(new Question("shop-" + (questions.size() + 1), Part.PRACTICE, Kind.FOLLOW_UP, parts[3],
                    parts[1] + "\n" + parts[2], List.of(), List.of(new Evidence(null, parts[4], false)), parts[4]));
        }
        return new Exam("shop", documents, questions);
    }

    private static List<Document> documents(Path folder, Map<?, ?> acl) throws IOException {
        List<Path> files;
        try (Stream<Path> there = Files.walk(folder)) {
            files = there.filter(file -> file.toString().endsWith(".md")).sorted().toList();
        }
        List<Document> documents = new ArrayList<>();
        for (Path file : files) {
            String id = folder.relativize(file).toString().replace('\\', '/').replaceFirst("\\.md$", "");
            String[] parts = Files.readString(file).split("\n", 2);
            Object readers = acl.containsKey(id) ? acl.get(id) : acl.containsKey("*") ? acl.get("*") : List.of(Acl.PUBLIC);
            documents.add(new Document(id, parts[0].replaceFirst("^#+ *", ""), parts[1], strings(readers)));
        }
        return documents;
    }

    private static Question question(Map<?, ?> yaml) {
        String id = (String) yaml.get("id");
        try {
            Set<Object> unknown = new HashSet<>(yaml.keySet());
            unknown.removeAll(List.of("id", "part", "kind", "question", "before", "groups", "evidence", "answer"));
            if (!unknown.isEmpty()) {
                throw new IllegalArgumentException("unknown fields " + unknown);
            }
            List<Evidence> evidence = new ArrayList<>();
            for (Object each : (List<?>) Optional.<Object>ofNullable(yaml.get("evidence")).orElse(List.of())) {
                Map<?, ?> one = (Map<?, ?>) each;
                boolean isPage = one.containsKey("page");
                evidence.add(new Evidence((String) one.get("document"), (String) one.get(isPage ? "page" : "text"), isPage));
            }
            Kind kind = Kind.of((String) yaml.get("kind"));
            return new Question(id, Part.valueOf(((String) yaml.get("part")).toUpperCase(Locale.ROOT)),
                    kind == Kind.TABLE && evidence.getFirst().isPage() ? Kind.TABLE_ON_PAGE : kind, (String) yaml.get("question"),
                    Optional.ofNullable((String) yaml.get("before")).orElse(""),
                    strings(Optional.<Object>ofNullable(yaml.get("groups")).orElse(List.of())), evidence, (String) yaml.get("answer"));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("The question " + id + " is not well formed: " + e.getMessage(), e);
        }
    }

    private static List<String> strings(Object list) {
        return ((List<?>) list).stream().map(String.class::cast).toList();
    }

    Document document(String id) {
        return documents.stream().filter(document -> document.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(name + " has no document " + id));
    }

    /** Whether the one who asks may see the document. */
    boolean isFor(Question question, String document) {
        Set<String> entries = Set.copyOf(Acl.entriesFor(question.groups().isEmpty() ? Optional.empty() : Optional.of("somebody"),
                question.groups()));
        return document(document).acl().stream().anyMatch(entries::contains);
    }

    /** How many questions of which kind there are, such as "value 8, table 7". */
    static String kinds(List<Question> questions) {
        return Arrays.stream(Kind.values()).filter(kind -> questions.stream().anyMatch(question -> question.kind() == kind))
                .map(kind -> kind.name().toLowerCase(Locale.ROOT).replace('_', ' ') + " "
                        + questions.stream().filter(question -> question.kind() == kind).count()).collect(Collectors.joining(", "));
    }
}
