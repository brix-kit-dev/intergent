package aie.core.gateway.internal;

import aie.core.trust.api.Checks;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The address of a page, as someone reads it who looks for a telephone number or an email address in it (point 188). */
final class PageAddress {

    /** One address may carry another in it, such as where to go after a login, and that one again. */
    private static final int MOST_DECODINGS = 4;
    /** Only what stands for characters, so that a percent sign of another meaning does not keep the rest from being read. */
    private static final Pattern ENCODED = Pattern.compile("(?:%[0-9A-Fa-f]{2})++");
    /** The place between two words here and nowhere else: phone_number, phoneNumber, phonenumber, /tel/. No contact_id is a contact. */
    private static final Pattern BETWEEN_WORDS = Pattern.compile("(?:_|(?<=\\p{Ll})(?=\\p{Lu}))(?!(?i:id)(?!\\p{L}))|(?<=\\p{L})/"
            + "|(?i:(?<=tel|phone|mobile)(?=no|num)|(?<=\\p{L})(?=phone))");
    /** More digits than any page's address needs. To read a few thousand closely, in each way, takes seconds. */
    private static final int MOST_DIGITS = 200;

    private PageAddress() {
    }

    /** Whether an address likely holds personal data, or has too many digits to tell. */
    static boolean holdsPersonalData(String url, Checks checks) {
        List<String> readings = readings(url);
        return readings.getFirst().chars().filter(Character::isDigit).count() > MOST_DIGITS || checks.holdPersonalData(readings);
    }

    /**
     * The ways to read an address: %40 is an @ and %2540 a %40, a plus sign is one or a space that a form writes so, and its words
     * are divided by other signs than those of a text. The first has all that it says decoded, with its plus signs.
     */
    static List<String> readings(String url) {
        String plain = url;
        String form = url;
        List<String> forms = new ArrayList<>();
        for (int i = 0; i < MOST_DECODINGS; i++) {
            plain = decoded(plain);
            form = decoded(form.replace('+', ' '));
            forms.add(form); // The next turn makes a space of a plus sign that was encoded, as in %2B81.
        }
        Set<String> readings = new LinkedHashSet<>(List.of(plain));
        readings.addAll(forms);
        readings.add(BETWEEN_WORDS.matcher(plain).replaceAll(" "));
        readings.add(BETWEEN_WORDS.matcher(form).replaceAll(" "));
        return List.copyOf(readings);
    }

    private static String decoded(String text) {
        return ENCODED.matcher(text).replaceAll(
                some -> Matcher.quoteReplacement(URLDecoder.decode(some.group(), StandardCharsets.UTF_8)));
    }
}
