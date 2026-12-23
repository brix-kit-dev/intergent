package aie.app;

/**
 * The platform threads that carry the virtual threads requests run on (point 96). Before Java 24, a virtual thread that
 * waits for a slow client inside Tomcat keeps the platform thread that carries it, and the JDK makes at most 256 of those.
 * So 256 clients that send half a body, or do not read their answer, would stop every other request of the instance until
 * the first of them is given up. From Java 24 on, a waiting virtual thread keeps none (JEP 491), so an api runs on Java 25.
 *
 * <p>On an older Java the engine lets the JDK make as many as the connections may keep. The other requests then go on,
 * though the first of them wait some seconds while the threads are made. Each thread takes memory, and once made it stays
 * for hours, though its client has gone. It is a way to keep going there, not a cure, so the api says so in its log as it
 * starts.
 */
final class CarrierThreads {

    /** The Java this runs on, such as 25. */
    static final int JAVA = Runtime.version().feature();
    /** The JDK's own setting. It is read once, as the first virtual thread starts. */
    static final String SETTING = "jdk.virtualThreadScheduler.maxPoolSize";
    /** More than an api's connections (server.tomcat.max-connections) and the answers it writes, each of which may wait. */
    static final int ENOUGH = 10_000;

    /** The first Java whose waiting virtual threads keep no platform thread. */
    private static final int CURED = 24;

    private CarrierThreads() {
    }

    /** Whether a waiting virtual thread keeps its platform thread on this Java. */
    static boolean areKept(int java) {
        return java < CURED;
    }

    /**
     * Lets the JDK make enough of them on a Java that keeps them, unless the operator set how many. It must come before
     * the first virtual thread starts.
     */
    static void allowEnough(int java) {
        if (areKept(java) && System.getProperty(SETTING) == null) {
            System.setProperty(SETTING, Integer.toString(ENOUGH));
        }
    }
}
