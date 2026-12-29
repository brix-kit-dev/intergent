package aie.modules.knowledge.api;

/** Reads the text of a web page that a host pushes, so that the engine keeps, searches and quotes that alone (point 150). */
@FunctionalInterface
public interface PageReader {

    /** What someone who opens the page reads, or empty when it says nothing, as one that a script fills in the browser. */
    String read(String html);
}
