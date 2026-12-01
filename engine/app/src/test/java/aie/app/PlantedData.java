package aie.app;

import java.util.List;

/**
 * Personal data that the spot checks of S-6 plant on their way to the log (M3-7-1), and that no log may hold: verify.sh
 * fails the build when its log holds any of them, which BuildLogPlantedTest holds to these values. Each is used nowhere
 * else, so a find is a leak.
 */
final class PlantedData {

    /** A telephone number, which the log shows as [phone]. */
    static final String PHONE = "090-3141-5926";
    /** An email address, which the log shows as [email]. */
    static final String EMAIL = "spot.check.m371@example.com";
    /** A card number that passes the Luhn check, which the log shows as [card]. */
    static final String CARD = "4539 1488 0343 6467";
    /**
     * Not personal data: words of a message, which no log line holds, not even the error of a write the database refuses
     * or the warning of a model that fails.
     */
    static final String ROW = "sakura-m371";
    /** All of them. */
    static final List<String> ALL = List.of(PHONE, EMAIL, CARD, ROW);

    private PlantedData() {
    }
}
