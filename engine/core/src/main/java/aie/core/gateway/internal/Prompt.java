package aie.core.gateway.internal;

import aie.core.gateway.api.Gateway;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One version of a task's prompt for one model family (blueprint 8.7), named as the region pack names it: task, family
 * and version, such as customer_chat/fake/v1. A published version never changes; a new text is a new version (M3-2).
 *
 * @param id the version's name
 * @param text the instructions the model gets
 * @param question how a question with documents is put to the model: a text that holds {@value #DOCUMENTS} and
 *     {@value #QUESTION}, each once
 * @param alone how a question without documents is put: a text that holds {@value #QUESTION} once. Where the instructions speak
 *     of documents, a model that is shown none may write an empty tag for them into its answer, so a version can say that there
 *     are none.
 */
public record Prompt(String id, String text, String question, String alone) {

    /** The task, the family and the version, such as customer_chat/fake/v1. */
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]*/[a-z][a-z0-9-]*/v[1-9][0-9]{0,3}");
    private static final String DOCUMENTS = "{documents}";
    private static final String QUESTION = "{question}";
    private static final Pattern PLACE = Pattern.compile(Pattern.quote(DOCUMENTS) + "|" + Pattern.quote(QUESTION));
    /** The line of a version's file after which {@link #question} stands. */
    private static final Pattern PART = Pattern.compile("(?m)^=== question ===$\\R?");
    /** The line after which {@link #alone} stands, behind {@link #question}. */
    private static final Pattern ALONE = Pattern.compile("(?m)^=== question without documents ===$\\R?");
    /**
     * The start of a tag that shows the model where a document begins or ends. It gives back none of the spaces it has read, as
     * a text of nothing else would take it a time that grows with the square of its length, on a thread that nothing stops.
     */
    private static final Pattern TAG = Pattern.compile("<(?=\\s*+/?+\\s*+(?:documents?|title)\\b)", Pattern.CASE_INSENSITIVE);

    /** @throws IllegalArgumentException for a name that is not task/family/vN, no text, or places that are not there once */
    public Prompt {
        if (id == null || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("A prompt is named task/family/vN, such as customer_chat/fake/v1, not " + id);
        }
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("The prompt " + id + " has no text");
        }
        if (PLACE.matcher(text).find()) {
            throw new IllegalArgumentException("The prompt " + id + " has a place in its instructions, which nothing fills");
        }
        if (question == null || !once(question, DOCUMENTS) || !once(question, QUESTION)) {
            throw new IllegalArgumentException("The prompt " + id + " does not say once where the documents and the question go");
        }
        if (alone == null || !once(alone, QUESTION) || alone.contains(DOCUMENTS)) {
            throw new IllegalArgumentException("The prompt " + id + " does not say once where a question without documents goes, or has a"
                    + " place for documents there");
        }
    }

    /** A prompt that puts a question without documents as it is. */
    public Prompt(String id, String text, String question) {
        this(id, text, question, QUESTION);
    }

    /** A prompt that puts the documents before the question. */
    public Prompt(String id, String text) {
        this(id, text, DOCUMENTS + "\n\n" + QUESTION);
    }

    /**
     * The prompt in a version's file: the instructions, and after a line {@code === question ===}, if there is one, how a
     * question with documents is put, and after a line {@code === question without documents ===}, if there is one behind it, how
     * one without them is.
     */
    public static Prompt of(String id, String file) {
        String[] parts = PART.split(file, -1);
        return switch (parts.length) {
            case 1 -> new Prompt(id, file);
            case 2 -> put(id, parts[0], ALONE.split(parts[1], -1));
            default -> throw new IllegalArgumentException("The prompt " + id + " says more than once how a question is put");
        };
    }

    private static Prompt put(String id, String text, String[] questions) {
        if (ALONE.matcher(text).find()) {
            throw new IllegalArgumentException("The prompt " + id + " says how a question without documents is put before it says how one"
                    + " with them is");
        }
        return switch (questions.length) {
            case 1 -> new Prompt(id, text.stripTrailing() + "\n", questions[0].strip());
            case 2 -> new Prompt(id, text.stripTrailing() + "\n", questions[0].strip(), questions[1].strip());
            default -> throw new IllegalArgumentException("The prompt " + id + " says more than once how a question without documents is put");
        };
    }

    private static boolean once(String text, String place) {
        int at = text.indexOf(place);
        return at >= 0 && text.indexOf(place, at + 1) < 0;
    }

    /**
     * The user's turn as the model is shown it. Each document has an ID, with which the model says that it rests on it
     * ({@link Marks}). What a document or the question says is never taken for a place or a tag.
     */
    String asked(List<Gateway.Document> documents, String said) {
        if (documents.isEmpty()) {
            return alone.replace(QUESTION, escaped(said));
        }
        StringBuilder shown = new StringBuilder();
        int number = 0;
        for (Gateway.Document document : documents) {
            shown.append(shown.isEmpty() ? "" : "\n").append("<document id=\"").append(Marks.NAME).append(++number)
                    .append("\">\n<title>").append(escaped(document.title()))
                    .append("</title>\n").append(escaped(document.text())).append("\n</document>");
        }
        return PLACE.matcher(question).replaceAll(place ->
                Matcher.quoteReplacement(place.group().equals(DOCUMENTS) ? shown.toString() : escaped(said)));
    }

    /**
     * A text in which nothing can be taken for the end of a document or the start of another (blueprint 9.3): neither what a
     * document holds nor what an end user writes can pass for something the business has said.
     */
    static String escaped(String text) {
        return Marks.without(TAG.matcher(text).replaceAll("&lt;"));
    }
}
