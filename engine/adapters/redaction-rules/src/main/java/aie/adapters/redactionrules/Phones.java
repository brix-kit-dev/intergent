package aie.adapters.redactionrules;

import aie.ports.RedactionPort.Kind;
import aie.ports.RedactionPort.Likelihood;
import com.google.i18n.phonenumbers.PhoneNumberMatch;
import com.google.i18n.phonenumbers.PhoneNumberUtil;
import com.google.i18n.phonenumbers.PhoneNumberUtil.Leniency;
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberFormat;
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberType;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The telephone numbers of a text, as Google's libphonenumber finds them (point 117). It is what Android knows the numbers in
 * a text with, and Microsoft's Presidio, which masks personal data. It has the numbers of every country, so none of them is
 * described here.
 *
 * <p>The library takes what stands right beside a number, such as the date of a booking, for a part of it, and then finds
 * neither. So {@link #BESIDE} is taken out first.
 *
 * <p>What it finds is a number that someone may have. An order's number may be the same: two in three numbers of 10 digits are
 * someone's in North America. So a number is likely a telephone's
 * <ul>
 *   <li>behind a plus sign, or behind a word for a telephone, as {@link Words} knows them;
 *   <li>when it is a mobile number of Japan, or one of China in a Chinese text, as hardly anything else starts like them;
 *   <li>when it is in the groups that such a number is written in.
 * </ul>
 * Any other is possibly one, and so is one behind a word for something else, or one that is no person's, such as a company's
 * that costs its callers nothing.
 */
final class Phones {

    private static final PhoneNumberUtil LIBRARY = PhoneNumberUtil.getInstance();
    /**
     * Whose numbers are found as they are written at home, wherever the engine runs: those of the engine's three markets, and
     * of Taiwan, Hong Kong and Britain. Those of any other country are found behind a plus sign.
     */
    private static final String[] COUNTRIES = "JP,US,CN,TW,HK,GB".split(",");
    private static final int JAPAN = 81;
    private static final int CHINA = 86;
    /** The kinds of numbers that companies have and no person. */
    private static final Set<PhoneNumberType> OF_NO_PERSON = EnumSet.of(
            PhoneNumberType.TOLL_FREE, PhoneNumberType.SHARED_COST, PhoneNumberType.PREMIUM_RATE, PhoneNumberType.UAN);
    /** The fewest digits of a number that needs neither a plus sign nor a word: one without its area code looks like anything. */
    private static final int FEWEST_DIGITS = 10;
    /**
     * How many digits the library reads at most of the texts that are masked together, such as a history: those of some 45
     * numbers. It computes for up to a few tenths of a millisecond for each, and a history of nothing else would keep a
     * processor busy for seconds (point 100). What it does not read is hidden from a model when it has as many digits as a
     * number, and does not raise the text's class.
     */
    private static final int MOST_DIGITS = 500;
    /** As many digits as the shortest number of these countries has, with no more between them than stands in a number. */
    private static final Pattern DIGITS = Pattern.compile("[(\\[+]{0,2}+[0-9](?:[- ./()\\[\\]+‐-―−ー\\u200b]{0,4}+[0-9]){7,}+");
    /** What may stand right beside a number and is no part of it. */
    private static final Pattern BESIDE = Pattern.compile("(?=[0-9+])(?:" + String.join("|",
            // How many people come, and a time or a day: 2 people, 5pm, 2名, 12月25日.
            "(?<![0-9]|[0-9]-)[0-9]{1,2}(?: ?(?i:[ap]m|people|persons|guests|adults)(?![A-Za-z])|(?=[年月日時分名人位個点枚]))",
            // The plus sign before a national number.
            "\\+(?=0)",
            // A date: 2026-12-25, 12/25 or 25/12/2026. With a hyphen and more digits behind it, it is none.
            "(?<![0-9])[0-9]{4}([-/.])[0-9]{1,2}\\1[0-9]{1,2}(?!-?[0-9])",
            "(?<![0-9+])[0-9]{1,2}/[0-9]{1,2}(?:/[0-9]{2,4})?(?!-?[0-9])",
            // A time, up to a billionth of a second. What stands before the colon may be a label: 電話1:03-1234-5678, 10:03-1234-5678.
            "(?<![0-9])(?:[0-9]|(?<!\\p{L}))[0-9]:[0-9]{2}(?::[0-9]{2}(?:\\.[0-9]{1,9})?)?(?![0-9]|-[0-9]{3,4}-?[0-9]{4}(?!-?[0-9]))",
            // The numbers of a house and a room: 1-2-3-405. Behind a plus sign, they are the end of a number: +375 152 45-09-11.
            "(?<![0-9]|[0-9]-|\\+[0-9 ]{0,8})[0-9]{1,2}(?:-[0-9]{1,2}){1,3}(?:-[0-9]{3,4})?(?!-?[0-9])",
            // A price, and the address of a computer.
            "(?<![0-9])(?:[0-9]{1,3}(?:,[0-9]{3}){1,3}|[0-9]{1,9})(?=[円元])",
            "(?<![0-9.])[0-9]{1,3}(?:\\.[0-9]{1,3}){3}(?![0-9.])") + ")");

    /** Whose numbers are left as they are. */
    private final Published published;
    /** How many digits the library may still read. */
    private int left = MOST_DIGITS;

    Phones(Published published) {
        this.published = published;
    }

    /** Each stretch of a text that may be a number, or some beside each other, as the library reads it. */
    static List<String> stretches(String text) {
        return DIGITS.matcher(readable(text)).results().map(MatchResult::group).toList();
    }

    /** The text with each number masked that is at least as likely, noting the kind when there was one. */
    String masked(String text, Likelihood least, Set<Kind> found) {
        String readable = BESIDE.matcher(readable(text)).replaceAll(beside -> nothing(beside.end() - beside.start()));
        TreeMap<Integer, Mask> masks = new TreeMap<>();
        for (Matcher some = DIGITS.matcher(readable); some.find();) {
            int digits = digits(some.group());
            if (published.hasDigits(digitsOf(some.group()), 0)) {
                continue;
            }
            if (digits <= left) {
                left -= digits;
                find(text, some.group(), some.start(), least, masks);
            } else if (digits >= FEWEST_DIGITS && least == Likelihood.POSSIBLE) {
                add(masks, some.start(), some.end(), Likelihood.POSSIBLE);
            }
        }
        if (masks.isEmpty()) {
            return text;
        }
        found.add(Kind.PHONE);
        StringBuilder masked = new StringBuilder(text.length());
        int copied = 0;
        for (Map.Entry<Integer, Mask> mask : masks.entrySet()) {
            masked.append(text, copied, mask.getKey())
                    .append(mask.getValue().likelihood() == Likelihood.LIKELY ? RuleRedaction.placeholder(Kind.PHONE) : RuleRedaction.ANY_NUMBER);
            copied = mask.getValue().end();
        }
        return masked.append(text, copied, text.length()).toString();
    }

    /** Where a number that starts at a place ends, and how likely it is a telephone's. */
    private record Mask(int end, Likelihood likelihood) {
    }

    /** Adds a number. Those that overlap are masked as one: another country may read some of the same digits its own way. */
    private static void add(TreeMap<Integer, Mask> masks, int start, int end, Likelihood likelihood) {
        int first = start;
        int last = end;
        for (Map.Entry<Integer, Mask> other = masks.lowerEntry(end); other != null && other.getValue().end() > first;
                other = masks.lowerEntry(end)) {
            masks.remove(other.getKey());
            first = Math.min(first, other.getKey());
            last = Math.max(last, other.getValue().end());
        }
        masks.put(first, new Mask(last, likelihood));
    }

    /**
     * Adds the numbers among some digits that are likely enough. One that is likely a number of one country is taken out for
     * the next, and so is one that is published. One that is only possibly so may be a likely one there: 138 5414 5536 is a
     * mobile number of China, and in other groups one of Utah.
     *
     * @param start where in the text the digits stand
     */
    private void find(String text, String digits, int start, Likelihood least, TreeMap<Integer, Mask> masks) {
        StringBuilder readable = new StringBuilder(digits);
        for (String country : COUNTRIES) {
            for (PhoneNumberMatch number : LIBRARY.findNumbers(readable.toString(), country, Leniency.VALID, Long.MAX_VALUE)) {
                Likelihood likelihood = likelihood(number, text, start + number.start());
                boolean known = published.hasDigits(LIBRARY.getNationalSignificantNumber(number.number()), number.number().getCountryCode());
                if (known || likelihood == Likelihood.LIKELY) {
                    readable.replace(number.start(), number.end(), nothing(number.end() - number.start()));
                }
                if (!known && likelihood != null && likelihood.compareTo(least) >= 0) {
                    // A bracket around the whole of it is none of its own: (03-1234-5678), [03-1234-5678].
                    boolean around = "([".indexOf(number.rawString().charAt(0)) >= 0
                            && number.rawString().chars().filter(c -> "()[]".indexOf(c) >= 0).count() % 2 == 1;
                    add(masks, start + number.start() + (around ? 1 : 0), start + number.end(), likelihood);
                }
            }
        }
    }

    /** What is put in the place of as many characters that are not to be read: full stops, which stand in no number. */
    private static String nothing(int characters) {
        return "。".repeat(characters);
    }

    /** How likely a number that someone may have is a telephone's here, or null when it says too little to be one. */
    private static Likelihood likelihood(PhoneNumberMatch number, String text, int start) {
        String written = number.rawString();
        Words.Meaning word = written.contains("+") ? Words.Meaning.PHONE : Words.before(text, start);
        boolean usual = isInUsualGroups(number);
        if (word != Words.Meaning.PHONE && (digits(written) < FEWEST_DIGITS || word == Words.Meaning.CODE && !usual)) {
            return null;
        }
        PhoneNumberType type = LIBRARY.getNumberType(number.number());
        if (word == Words.Meaning.ELSE || word == Words.Meaning.CODE || OF_NO_PERSON.contains(type)) {
            return Likelihood.POSSIBLE;
        }
        int country = number.number().getCountryCode();
        boolean mobile = type == PhoneNumberType.MOBILE && (country == JAPAN && (written.startsWith("0") || written.startsWith("(0"))
                || country == CHINA && divisions(written).isEmpty() && isChinese(text));
        return word == Words.Meaning.PHONE || mobile || usual ? Likelihood.LIKELY : Likelihood.POSSIBLE;
    }

    /**
     * Whether something divides the number, and only where it is divided at home: 03-12345678 as well as 03-1234-5678. It has
     * the 0 that it starts with there: (888) 234-5678 is a company's in the United States, and no one's in China, where that
     * would be 0888. When its country's code stands before it, something divides these two too: 8170-4278-8869 is a parcel's.
     */
    private static boolean isInUsualGroups(PhoneNumberMatch number) {
        Set<Integer> written = divisions(number.rawString());
        String atHome = LIBRARY.format(number.number(), PhoneNumberFormat.NATIONAL);
        Set<Integer> usual = divisions(atHome);
        int more = digits(number.rawString()) - digits(atHome);
        if (more > 0) {
            int withoutTheCode = LIBRARY.getNationalSignificantNumber(number.number()).length();
            usual.add(withoutTheCode);
            return written.contains(withoutTheCode) && usual.containsAll(written);
        }
        return more == 0 && !written.isEmpty() && usual.containsAll(written);
    }

    /** How many digits stand behind each place where something divides the digits. */
    private static Set<Integer> divisions(String number) {
        Set<Integer> divisions = new HashSet<>();
        int left = digits(number);
        int all = left;
        for (int i = 0; i < number.length(); i++) {
            if (Character.isDigit(number.charAt(i))) {
                left--;
            } else if (left > 0 && left < all) {
                divisions.add(left);
            }
        }
        return divisions;
    }

    private static int digits(CharSequence number) {
        return (int) number.chars().filter(Character::isDigit).count();
    }

    private static String digitsOf(CharSequence number) {
        return number.chars().filter(Character::isDigit).collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }

    /** Whether a text has Chinese characters, and none of the kana that a Japanese one has among them. */
    private static boolean isChinese(String text) {
        boolean characters = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '\u3041' && c <= '\u30fa') {
                return false;
            }
            characters |= c >= '\u4e00' && c <= '\u9fff';
        }
        return characters;
    }

    /**
     * The text as the library reads it best, and as long: the digits, the signs and the spaces of any width as those of ASCII.
     * A tab sets things apart, as in a table.
     */
    private static StringBuilder readable(String text) {
        StringBuilder readable = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int digit = Character.digit(c, 10);
            if (digit >= 0) {
                readable.append((char) ('0' + digit));
            } else if (RuleRedaction.isSpace(c)) {
                readable.append(c == '\t' ? c : ' ');
            } else {
                // A keyboard for half-width kana gives ｰ for a hyphen. A zero-width space is what the library passes over.
                readable.append(c == 'ｰ' ? '-' : RuleRedaction.isUnseen(c) ? '\u200b' : RuleRedaction.halfWidth(c));
            }
        }
        return readable;
    }
}
