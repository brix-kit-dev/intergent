package aie.adapters.storepg;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;

/**
 * Cuts texts into the terms that a search compares (blueprint 11.2, V-5), as PostgreSQL itself takes a whole sentence of
 * Japanese or Chinese for one word. Lucene takes every two of their characters in a row, and other words as they are, in
 * small letters and without the commonest English ones. Documents and questions are cut alike, or nothing would be found.
 */
final class SearchTerms {

    /**
     * Which way of cutting this is. Every piece in the index keeps it, as another way, another version of Lucene's too, finds
     * only what was cut like it: with the way changes this name, and the index must be made anew.
     */
    static final String TOKENIZER = "cjk-bigrams-1";
    /**
     * How many terms of a question are searched for, each once. The time of a search grows with them. Of a question with
     * more, those of hiragana alone are the first to go: Japanese writes its courtesies and endings in them, and hardly any
     * of what is asked for.
     */
    static final int ASKED = 64;

    private static final Analyzer ANALYZER = new CJKAnalyzer();

    private SearchTerms() {
    }

    /**
     * A piece of a document as a tsvector is written: each term with its places in the title and the text after it. Those in
     * the title have the weight A, the highest, as PostgreSQL's manual does it (12.3.1): of a text that says a word, the one
     * that is about it comes first.
     */
    static String vector(String title, String text) {
        Map<String, List<String>> places = new LinkedHashMap<>();
        int place = 0;
        for (String term : of(title)) {
            places.computeIfAbsent(term, first -> new ArrayList<>()).add(++place + "A");
        }
        for (String term : of(text)) {
            places.computeIfAbsent(term, first -> new ArrayList<>()).add(String.valueOf(++place));
        }
        return places.entrySet().stream().map(term -> quoted(term.getKey()) + ":" + String.join(",", term.getValue()))
                .collect(Collectors.joining(" "));
    }

    /** The question as a tsquery is written, for texts with any of its terms, or empty when it has none. */
    static String query(String question) {
        List<String> terms = of(question).stream().distinct().toList();
        Stream<String> asked = terms.size() <= ASKED ? terms.stream()
                : terms.stream().sorted(Comparator.comparing(SearchTerms::isHiragana)).limit(ASKED);
        return asked.map(SearchTerms::quoted).collect(Collectors.joining(" | "));
    }

    private static boolean isHiragana(String term) {
        return term.codePoints().allMatch(character -> Character.UnicodeScript.of(character) == Character.UnicodeScript.HIRAGANA);
    }

    private static List<String> of(String text) {
        List<String> terms = new ArrayList<>();
        try (TokenStream cut = ANALYZER.tokenStream("", text)) {
            CharTermAttribute term = cut.addAttribute(CharTermAttribute.class);
            cut.reset();
            while (cut.incrementToken()) {
                terms.add(term.toString());
            }
            cut.end();
        } catch (IOException e) {
            throw new UncheckedIOException("A text in memory could not be read", e);
        }
        return terms;
    }

    /** A term as it is, whatever signs it holds. */
    private static String quoted(String term) {
        return "'" + term.replace("\\", "\\\\").replace("'", "''") + "'";
    }
}
