package aie.adapters.redactionrules;

import static aie.adapters.redactionrules.Run.BRACKET;
import static aie.adapters.redactionrules.Run.COMMA;
import static aie.adapters.redactionrules.Run.DOT;
import static aie.adapters.redactionrules.Run.HYPHEN;
import static aie.adapters.redactionrules.Run.OTHER;
import static aie.adapters.redactionrules.Run.SLASH;
import static aie.adapters.redactionrules.Run.SPACE;

import aie.ports.RedactionPort.Kind;
import aie.ports.RedactionPort.Likelihood;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;

/**
 * The telephone and payment card numbers of a text (M3-4-2, point 117).
 *
 * <p>It reads the digits of the text, half-width, full-width or of another script, into runs ({@link Run}): digits with
 * nothing between them but separators, which are spaces, hyphens, dots and whatever else people, input methods and copied
 * pages put between the groups of a number. A run holds more than the number: the date before it, the card's expiry date after
 * it, the next number. So it looks for a number from each group of the run to each group within reach. What it finds may
 * overlap, where the groups can be read in two ways; it masks all of it, so that no part of a number is left.
 *
 * <p>How likely some groups are a number, their form says first: {@link Phones} and {@link Cards}. Then what stands before
 * them does:
 * <ul>
 *   <li>8 to 15 digits behind a plus sign are likely a telephone's, in any groups;
 *   <li>what may be a telephone's is likely one behind a word for it, as {@link Words} knows them, and so are most other
 *       numbers of 8 to 13 digits;
 *   <li>behind a word for something else, such as an order, a number is possibly a telephone's or a card's at most.
 * </ul>
 */
final class Numbers {

    /** The most digits of a telephone number with its country's code, after a plus sign. */
    private static final int MOST_DIGITS_ABROAD = 15;
    /** The most digits of one behind a word for a telephone. */
    private static final int MOST_DIGITS_BEHIND_A_WORD = 13;
    /** The fewest digits of a number: a telephone's behind a plus sign or a word. */
    private static final int FEWEST_DIGITS = 8;
    /** The most characters between two groups of a number, such as a hyphen with spaces around it. */
    private static final int WIDEST_GAP = 5;
    /** What no number has between its digits. */
    private static final int NONE = -1;

    private final String text;
    private final Likelihood least;
    private final Set<Kind> found;
    private final StringBuilder masked = new StringBuilder();
    /** How much of the text is in {@link #masked} already. */
    private int copied;

    /** Whether the text is Chinese, where 11 digits that start like a mobile number are hardly anything else. */
    private final boolean isChinese;
    private final Run run;
    /** What stands behind the last digit so far, and how many characters of it. */
    private int gap;
    private int gapLength;
    /** Where the plus sign in front of the run is, or -1. */
    private int plus = -1;
    /** Whether the last plus sign stands behind a number or right behind a letter, so that a space behind it makes it theirs. */
    private boolean plusBehindOther;

    /** The number found from each group on, if any: its last group or -1, its kind, and how likely it is. */
    private int[] last = new int[64];
    private Kind[] kind = new Kind[64];
    private Likelihood[] likelihood = new Likelihood[64];

    private Numbers(String text, Likelihood least, Set<Kind> found) {
        this.text = text;
        this.least = least;
        this.found = found;
        this.isChinese = isChinese(text);
        this.run = new Run(text);
    }

    /** The text with each number masked that is at least as likely, noting the kinds there were. */
    static String masked(String text, Likelihood least, Set<Kind> found) {
        return new Numbers(text, least, found).read();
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

    private String read() {
        int next;
        for (int i = 0; i < text.length(); i = next) {
            int point = text.codePointAt(i);
            next = i + Character.charCount(point);
            int digit = Character.digit(point, 10);
            if (digit >= 0) {
                add(digit, i, next);
            } else if (isPlus(point)) {
                plus(i);
            } else if (run.count() > 0 || plus >= 0) {
                between(point);
            }
        }
        end();
        return copied == 0 ? text : masked.append(text, copied, text.length()).toString();
    }

    private void add(int digit, int start, int end) {
        if (run.count() == 0 && plusBehindOther && gapLength > 0) {
            plus = -1;
        }
        // Spaces beside something else, as around a hyphen, set nothing apart of their own.
        run.add(digit, start, end, gap == SPACE ? SPACE : gap & ~SPACE);
        gap = 0;
        gapLength = 0;
    }

    /**
     * A plus sign starts a run. One right behind a digit adds two numbers up, and so does one with spaces around it; one
     * right behind a letter with a space after it ends a name, such as Disney+, and so does one behind another, as in C++.
     */
    private void plus(int at) {
        boolean behindDigits = run.count() > 0;
        boolean sum = behindDigits && gapLength == 0;
        end();
        plus = sum || at > 0 && isPlus(text.charAt(at - 1)) ? -1 : at;
        plusBehindOther = behindDigits || at > 0 && Character.isLetter(text.charAt(at - 1));
    }

    private void between(int point) {
        if (RuleRedaction.isUnseen(point)) {
            return;
        }
        int separator = separator(point);
        if (separator == NONE || ++gapLength > WIDEST_GAP || run.count() == 0 && separator != SPACE && separator != BRACKET) {
            end();
            return;
        }
        gap |= separator;
    }

    private static boolean isPlus(int point) {
        return point == '+' || point == '＋' || point == '﹢';
    }

    /** The family of a character that may stand between two groups of a number, or {@link #NONE}. */
    private static int separator(int point) {
        return switch (point) {
            case ' ', '\t' -> SPACE;
            // The character for one is typed for a dash too.
            case '-', '−', 'ー', 'ｰ', '─', '━', '˗', '⁃', '一' -> HYPHEN;
            case '.', '．', '。', '｡' -> DOT;
            case '/', '／', '|', '｜' -> SLASH;
            case ',', '，', '、', '､' -> COMMA;
            // Also what sets the two ends of a range apart, and the things of a list.
            case '_', '＿', '=', '＝', '*', '＊', 'の', '~', '～', '〜', '・', '･', '·', '•', '‧', '∙', '⋅' -> OTHER;
            case '(', ')', '（', '）' -> BRACKET;
            default -> point < 0x80 ? NONE : switch (Character.getType(point)) {
                case Character.SPACE_SEPARATOR -> SPACE;
                case Character.DASH_PUNCTUATION -> HYPHEN;
                default -> NONE;
            };
        };
    }

    /** Masks the numbers of the run, which ends here. */
    private void end() {
        if (run.count() >= FEWEST_DIGITS) {
            find();
            mask();
        }
        run.clear();
        gap = 0;
        gapLength = 0;
        plus = -1;
    }

    /** Notes the longest number from each group on. */
    private void find() {
        int groups = run.groups();
        if (last.length < groups) {
            last = new int[2 * groups];
            kind = new Kind[2 * groups];
            likelihood = new Likelihood[2 * groups];
        }
        Arrays.fill(last, 0, groups, -1);
        // No country's code starts with 0: the plus sign stands before a national number, or before the offset of a time.
        if (run.digit(0, 0) == 0) {
            plus = -1;
        }
        Words.Meaning word = plus >= 0 ? Words.Meaning.UNKNOWN : Words.before(text, run.from(0));
        for (int group = 0; group < groups; group++) {
            if (run.canStart(group)) {
                find(group, groups, true, word);
            }
        }
        // From the last group back, so that the next number in its usual groups is known. No other reaches into it.
        int next = groups;
        for (int group = groups - 1; group >= 0; group--) {
            if (last[group] >= 0) {
                next = group;
            } else if (run.canStart(group)) {
                find(group, next, false, word);
            }
        }
        if (run.isDate(0)) {
            return;
        }
        if (plus >= 0) {
            findBehindAPlusSign();
        } else if (word == Words.Meaning.PHONE && last[0] < 0) {
            findBehindAWord();
        }
    }

    /** Notes the longest number that starts with this group and ends before that one, in its usual groups or in others. */
    private void find(int start, int limit, boolean usual, Words.Meaning word) {
        for (int end = start; end < limit && run.total(start, end) <= Cards.MOST_DIGITS; end++) {
            Likelihood phone = usual ? Phones.usual(run, start, end) : Phones.unusual(run, start, end);
            if (phone == Likelihood.POSSIBLE && start == end && isChinese && Phones.isChineseMobile(run, start, run.size(start))) {
                phone = Likelihood.LIKELY;
            }
            if (phone != null) {
                note(start, end, Kind.PHONE, start > 0 ? phone : behind(word, Words.Meaning.PHONE, phone));
                continue;
            }
            Likelihood card = usual ? Cards.usual(run, start, end) : Cards.unusual(run, start, end);
            if (card != null) {
                note(start, end, Kind.CARD, start > 0 ? card : behind(word, Words.Meaning.CARD, card));
            }
        }
    }

    /** How likely a number of a kind is behind these words, or null when they make it none. */
    private static Likelihood behind(Words.Meaning word, Words.Meaning ofItsKind, Likelihood likelihood) {
        if (word == ofItsKind) {
            return Likelihood.LIKELY;
        }
        return switch (word) {
            case ELSE -> Likelihood.POSSIBLE;
            case CODE -> likelihood == Likelihood.LIKELY ? Likelihood.POSSIBLE : null;
            default -> likelihood;
        };
    }

    /** Notes a number, in the place of a shorter one from the same group unless that is more likely. */
    private void note(int start, int end, Kind ofKind, Likelihood howLikely) {
        if (howLikely != null && (last[start] < 0 || howLikely.compareTo(likelihood[start]) >= 0)) {
            last[start] = end;
            kind[start] = ofKind;
            likelihood[start] = howLikely;
        }
    }

    /**
     * Notes the number behind a plus sign, whatever its groups. It takes whole groups up to the most digits it may have. Once
     * it is whole, it takes no more; and once it has the fewest, it leaves another number behind it whole. Up to three
     * digits and a comma before every three more make an amount of it.
     */
    private void findBehindAPlusSign() {
        int whole = wholeAbroad();
        int end = 0;
        int thousands = 0;
        for (int total = 0; end < run.groups() && run.total(0, end) <= MOST_DIGITS_ABROAD && total < whole
                && (total < FEWEST_DIGITS || last[end] < 0); end++) {
            thousands += end > 0 && run.before(end) == COMMA && run.size(end) == 3 ? 1 : 0;
            total = run.total(0, end);
        }
        boolean amount = run.size(0) <= 3 && thousands == end - 1;
        if (end > 0 && run.total(0, end - 1) >= FEWEST_DIGITS && end - 1 >= last[0] && !amount) {
            note(0, end - 1, Kind.PHONE, Likelihood.LIKELY);
        }
    }

    /** With how many digits the number after the plus sign is whole, where its country's code tells: 1, 81 or 86. */
    private int wholeAbroad() {
        int one = run.digit(0, 0);
        int two = run.digit(0, 1);
        if (one == 1) {
            return 11;
        }
        if (one != 8 || two != 1 && two != 6) {
            return MOST_DIGITS_ABROAD;
        }
        // The 0 that a national number starts with may stand behind the code, in brackets.
        int at = run.digit(0, 2) == 0 ? 3 : 2;
        boolean mobile = two == 1 ? run.digit(0, at + 1) == 0 : run.digit(0, at) == 1 && run.digit(0, at + 1) >= 3;
        return at + (two == 1 ? mobile ? 10 : 9 : mobile ? 11 : 10);
    }

    /**
     * Notes the number behind a word for a telephone, though it looks like no telephone's: one of another country, or one
     * without its area code. None starts with 1, as the times and the prices behind such a word do, or with 0 when it has 8
     * digits; its last group has 3 digits or more; and it is no date and not several things, such as prices. Tens may be, and so
     * may two groups of 5 digits or more.
     */
    private void findBehindAWord() {
        int start = run.digit(0, 0);
        if (start == 1 || run.isDateInOne(0)) {
            return;
        }
        int longest = -1;
        for (int end = 0; end < run.groups() && run.total(0, end) <= MOST_DIGITS_BEHIND_A_WORD
                && (run.between(0, end) & ~(SPACE | HYPHEN | DOT)) == 0; end++) {
            int total = run.total(0, end);
            if (total >= (start == 0 ? FEWEST_DIGITS + 1 : FEWEST_DIGITS) && run.size(end) >= 3) {
                longest = end;
            }
            boolean whole = total >= 10 || total == FEWEST_DIGITS && (end == 0 || run.shape(0, end) == 0x44);
            if (whole || total >= FEWEST_DIGITS && end + 1 < run.groups() && last[end + 1] >= 0) {
                break;
            }
        }
        if (longest >= 0 && !run.areThings(0, longest)) {
            boolean several = run.areTens(0, longest) || longest == 1 && run.size(0) == run.size(1) && run.size(0) >= 5;
            note(0, longest, Kind.PHONE, several ? Likelihood.POSSIBLE : Likelihood.LIKELY);
        }
    }

    /** Whether a number was found from this group on that is likely enough. */
    private boolean isFound(int group) {
        return last[group] >= 0 && likelihood[group].compareTo(least) >= 0;
    }

    /**
     * Masks what was found in the run. Numbers that overlap are masked as one, with the placeholder of each kind that is
     * likely, or with that of a number when none is.
     */
    private void mask() {
        for (int group = 0; group < run.groups(); group++) {
            if (!isFound(group)) {
                continue;
            }
            int start = group;
            int end = -1;
            Set<Kind> likely = EnumSet.noneOf(Kind.class);
            for (; end < 0 || group <= end; group++) {
                if (isFound(group) && last[group] > end) {
                    end = last[group];
                    found.add(kind[group]);
                    if (likelihood[group] == Likelihood.LIKELY) {
                        likely.add(kind[group]);
                    }
                }
            }
            group = end;
            replace(start == 0 && plus >= 0 ? plus : run.from(start), run.to(end), likely);
        }
    }

    /** Puts the placeholders in the place of what stands from here to there, and of a bracket that belongs to it. */
    private void replace(int start, int end, Set<Kind> kinds) {
        int open = 0;
        boolean closed = false;
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c == '(' || c == '（') {
                open++;
            } else if (c == ')' || c == '）') {
                closed |= open == 0;
                open = Math.max(0, open - 1);
            }
        }
        if (closed && start > copied && (text.charAt(start - 1) == '(' || text.charAt(start - 1) == '（')) {
            start--;
        }
        if (open > 0 && end < text.length() && (text.charAt(end) == ')' || text.charAt(end) == '）')) {
            end++;
        }
        masked.append(text, copied, start);
        String space = "";
        for (Kind each : kinds) {
            masked.append(space).append(RuleRedaction.placeholder(each));
            space = " ";
        }
        if (kinds.isEmpty()) {
            masked.append(RuleRedaction.ANY_NUMBER);
        }
        copied = end;
    }
}
