package aie.ports;

import java.util.List;

/**
 * What a search goes through. All of it narrows the search itself, so that what the asker may not see takes no place among the
 * hits.
 *
 * @param knowledgeBases the engine's IDs of those whose documents are searched
 * @param readers who asks: every entry of an acl that lets them in
 * @param dataClasses the names of the data classes to search
 * @param filter which documents by their attributes, or null for all
 */
public record SearchScope(String applicationId, List<String> knowledgeBases, List<String> readers, List<String> dataClasses,
        DocumentFilter filter) {

    public SearchScope {
        knowledgeBases = List.copyOf(knowledgeBases);
        readers = List.copyOf(readers);
        dataClasses = List.copyOf(dataClasses);
    }
}
