package aie.adapters.redactionrules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.ports.RedactionPort;
import aie.ports.RedactionPort.Kind;
import aie.ports.RedactionPort.Likelihood;
import aie.ports.RedactionPort.Redacted;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RuleRedactionTest {

    private final RuleRedaction redaction = new RuleRedaction();

    /** M3-4-2: an email address, half-width or with a full-width at sign, becomes [email]. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Mail me at taro.yamada@example.co.jp please|Mail me at [email] please",
        "連絡先：hanako＠example.com|連絡先：[email]",
        "first.last+shop@mail-server.example.org.|[email].",
    })
    void anEmailAddressIsMasked(String text, String masked) {
        for (Likelihood least : Likelihood.values()) {
            assertThat(redaction.redact(text, least)).isEqualTo(new Redacted(masked, Set.of(Kind.EMAIL)));
        }
    }

    @Test
    void eachPieceIsMaskedAndEachKindNoted() {
        Redacted redacted = redaction.redact(
                "Email a.b@example.com, phone 090-1234-5678, card 5555 5555 5555 4444, order 15012345678, again a.b@example.com",
                Likelihood.POSSIBLE);

        assertThat(redacted.text()).isEqualTo("Email [email], phone [phone], card [card], order [number], again [email]");
        assertThat(redacted.found()).containsExactlyInAnyOrder(Kind.EMAIL, Kind.PHONE, Kind.CARD);
    }

    /**
     * The digits of an email address are read as neither a card nor a phone, and those of a card not as a phone: emails go first,
     * then cards, then phones. A card and the phone behind it are each found.
     */
    @Test
    void eachDigitIsReadAsOneKindOnly() {
        assertThat(redaction.redact("09012345678@example.jp", Likelihood.LIKELY)).isEqualTo(new Redacted("[email]", Set.of(Kind.EMAIL)));
        assertThat(redaction.redact("4111111111111111@example.jp", Likelihood.LIKELY)).isEqualTo(new Redacted("[email]", Set.of(Kind.EMAIL)));
        assertThat(redaction.redact("4111 1111 1111 1111", Likelihood.LIKELY)).isEqualTo(new Redacted("[card]", Set.of(Kind.CARD)));
        for (String both : List.of("4111111111111111 080 1234 5678", "4412 9303 8047 7473 080-2628-6675")) {
            assertThat(redaction.redact(both, Likelihood.LIKELY)).isEqualTo(new Redacted("[card] [phone]", Set.of(Kind.CARD, Kind.PHONE)));
        }
    }

    /** What only looks a little like such data stays as it was: dates, times, prices, postal codes, versions, orders. */
    @ParameterizedTest
    @ValueSource(strings = {
        "Order 12345 arrived on 2026-11-20 at 10:30.",
        "〒100-0001 東京都千代田区千代田1-1",
        "合計は¥12,800です",
        "4111 1111 1111 1112",
        "Version 1.2.3, build 20261120",
        "ISBN 978-4-06-123456-7",
        "Room 0123, floor 3",
        "The years 2026 and 1999",
        "x@y and @someone",
        "12345678901234567890123",
        "注文番号 A0001234",
        "123090123456789",
        "1230123456789",
        "",
    })
    void textWithoutPersonalDataStaysAsItWas(String text) {
        assertThat(redaction.redact(text, Likelihood.POSSIBLE)).isEqualTo(new Redacted(text, Set.of()));
    }

    @Test
    void aTextAndALikelihoodAreRequired() {
        assertThatThrownBy(() -> redaction.redact((String) null, Likelihood.LIKELY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Masking needs a text, and how likely what it masks must be personal data");
        assertThatThrownBy(() -> redaction.redact("Hello", null)).isInstanceOf(IllegalArgumentException.class);
    }

    /** The placeholders are part of what the model is told, so they never change. */
    @Test
    void thePlaceholdersAreFixed() {
        assertThat(RuleRedaction.placeholder(Kind.PHONE)).isEqualTo("[phone]");
        assertThat(RuleRedaction.placeholder(Kind.EMAIL)).isEqualTo("[email]");
        assertThat(RuleRedaction.placeholder(Kind.CARD)).isEqualTo("[card]");
        assertThat(RuleRedaction.ANY_NUMBER).isEqualTo("[number]");
    }

    /**
     * Where an address ends: after the letters, two or more, that its last label starts with, whatever labels come before
     * it. What touches it after that is the rest of its domain, and no address of its own.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "a@b.co.jp|[email]",
        "a@b.com.1|[email].1",
        "a@b.1.com|[email]",
        "a@b.com.|[email].",
        "a@b.com..x|[email]..x",
        "a@b.com.1@c.org|[email].1@c.org",
        "a@b.1.c@d.com|a@[email]",
        "a@@b.com|a@@b.com",
        "@b.com and x@.com|@b.com and x@.com",
        "a@b.com@c.org|[email]@c.org",
        "a@b.c|a@b.c",
        "a@b.com-x|[email]-x",
        "a@b.com-x.org|[email]",
        "a@b.com2|[email]2",
        "a@b.c1.x2|a@b.c1.x2",
        "日本a@b.com日本|日本[email]日本",
        "a@b.com,c@d.org;e＠f.net|[email],[email];[email]",
    })
    void anAddressEndsWithItsLastLabelOfLetters(String text, String masked) {
        assertThat(redaction.redact(text, Likelihood.LIKELY).text()).isEqualTo(masked);
    }

    /**
     * How many times as long as an ordinary text of its length, with numbers and addresses in it, a text may take to mask,
     * whatever it is made of (point 100). The slowest there are take a few times as long.
     */
    private static final int MOST_TIMES = 25;
    /** The processor's time and not the clock's, so that other work on the machine does not count. */
    private static final ThreadMXBean CLOCK = ManagementFactory.getThreadMXBean();
    /** The least that an ordinary text of 32,000 characters took to mask, over enough times to warm up. */
    private static long ordinary;

    @BeforeAll
    static void maskAnOrdinaryText() {
        ordinary = leastNanos("Order 1234 of 12/05: call 090-1234-5678 or mail taro@example.com. ".repeat(500).substring(0, 32_000), 40, 0);
    }

    /** The least time that masking the text took, of so many times at most: the first at or under the limit is the last. */
    private static long leastNanos(String text, int times, long limit) {
        return leastNanos(List.of(text), times, limit);
    }

    private static long leastNanos(List<String> texts, int times, long limit) {
        RuleRedaction redaction = new RuleRedaction();
        long least = Long.MAX_VALUE;
        for (int time = 0; time < times && least > limit; time++) {
            long started = CLOCK.getCurrentThreadCpuTime();
            redaction.redact(texts, Likelihood.POSSIBLE);
            least = Math.min(least, CLOCK.getCurrentThreadCpuTime() - started);
        }
        return least;
    }

    /**
     * Point 100: a text of the longest length costs about as much as any other, whatever it is made of, and overflows no
     * stack, as an address with thousands of labels did before. A number after a plus sign that turns out too long is not
     * split into groups in every way there is.
     */
    @ParameterizedTest
    @ValueSource(strings = {"a.", "a@", "a.a@", "1.a@b.", ".+764094014187862103017510", " +123456789012345678901234", " +1(1)1(1)1",
        ".+1 1 1 1 1 1 1 1 1 1 1 1 1 1 1 1", ".+12345678 0 1 2 3 4 5 6 7 8 9 0", ".+12345678 13 1 2 3 4 5 6 7 8 9 0", "0 ", "1 1-", "01-1", "13", "((0", "＋９０",
        "01 02 ", "0. ", "4111 1111 1111 1111 ", "0 9 0 1 2 3 4 5 6 7 8 ", "電話番号の番号の番号は1234 5678。", " @", "é@", "1\u200b", "123,"})
    void aTextMadeToBeSlowIsMaskedInTime(String unit) {
        for (String text : List.of("a@" + unit.repeat(31_998 / unit.length()), unit.repeat(32_000 / unit.length()))) {
            assertThat(leastNanos(text, 5, MOST_TIMES * ordinary) / 1_000_000).as(unit + ", in ms")
                    .isLessThanOrEqualTo(MOST_TIMES * ordinary / 1_000_000);
        }
        assertThat(redaction.redact(unit.repeat(31_900 / unit.length()) + " or mail me at taro@example.com", Likelihood.POSSIBLE)
                .found()).contains(Kind.EMAIL);
    }

    /** Point 117: a history of 50 texts, each as slow as a text of its length can be, costs no more than a long text may. */
    @ParameterizedTest
    @ValueSource(strings = {"1+1 /./0 0/- —", "@1--2/９25090-123 ", "19:1.2.3.40012/2:", "1 ", "-—1/ ", "123,"})
    void aHistoryMadeToBeSlowIsMaskedInTime(String unit) {
        List<String> history = Collections.nCopies(50, unit.repeat(700 / unit.length()));

        assertThat(leastNanos(history, 5, MOST_TIMES * ordinary) / 1_000_000).as(unit + ", in ms")
                .isLessThanOrEqualTo(MOST_TIMES * ordinary / 1_000_000);
    }

    /** Point 117: an address in full-width letters, with a full stop of another kind, with accents, or with spaces at its at sign. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "ｔａｒｏ＠ｅｘａｍｐｌｅ．ｃｏ．ｊｐ|[email]",
        "メールはtaro@example．comです|メールは[email]です",
        "taro@example。com|[email]",
        "taro@example.com。Thanks|[email]。Thanks",
        "Mail taro @ example.com, or hanako ＠example.jp|Mail [email], or [email]",
        "taro  @  example.com|[email]",
        "josé@example.com|[email]",
        "taro\u200b@example.com|[email]",
        "taro@exam\u00adple.com|[email]",
        "taro@\u200bexample.com|[email]",
        "taro@example.com2名分|[email]2名分",
        "taro@example.com-山田|[email]-山田",
        "taro@example.com09012345678まで|[email][phone]まで",
        "taro@example. com|[email]",
        "taro @example.jp2名|[email]2名",
        "ｔａｒｏー０１＠ｅｘａｍｐｌｅ．ｊｐ|[email]",
        "サーバーtaro@example.com|サーバー[email]",
        "o'brien@example.com or 'taro@example.com'|[email] or '[email]'",
    })
    void anAddressIsMaskedHoweverItIsWritten(String text, String masked) {
        assertThat(redaction.redact(text, Likelihood.LIKELY).text()).isEqualTo(masked);
    }

    /** Point 117: a name behind an at sign, as on Instagram, is no address, however many dots it has. */
    @ParameterizedTest
    @ValueSource(strings = {"Instagram @nike.japan", "See @tokyo. Com is a word", "taro   @example.com", "taro@example. Please", "@ 3.50 each"})
    void aNameBehindAnAtSignStaysAsItWas(String text) {
        assertThat(redaction.redact(text, Likelihood.POSSIBLE)).isEqualTo(new Redacted(text, Set.of()));
    }

    /** A long text costs no more than a pass over it, even one long run of digits or one of digits and spaces, which are hidden. */
    @Test
    void aLongTextIsMaskedInTime() {
        long started = System.nanoTime();

        assertThat(redaction.redact("1234567890".repeat(3200), Likelihood.POSSIBLE).text()).isEqualTo("[number]");
        assertThat(redaction.redact("1  2  3  4  5  6  7  8  9  0  ".repeat(1000), Likelihood.POSSIBLE).text()).endsWith("[number]  ");
        assertThat(redaction.redact("a".repeat(31980) + " 090-1234-5678", Likelihood.LIKELY).found()).containsExactly(Kind.PHONE);
        assertThat(System.nanoTime() - started).isLessThan(2_000_000_000L);
    }

    /**
     * Point 134: what a business publishes is no secret, however it is written, and no other number or address is known by it.
     * The digits of 090-1234-5678 stand in two published barcodes, by chance.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
        "お電話は03-1234-5678です|お電話は03-1234-5678です",
        "電話0312345678まで|電話0312345678まで",
        "Call +81 3 1234 5678 or +81-3-1234-5678|Call +81 3 1234 5678 or +81-3-1234-5678",
        "電話：０３（１２３４）５６７８|電話：０３（１２３４）５６７８",
        "電話は03-1234-5679か090-1234-5678です|電話は[phone]か[phone]です",
        "03-1234-5678 / 090-1234-5678|03-1234-5678 / [phone]",
        "Call +1 (202) 555-0143, not +1 (202) 555-0144|Call +1 (202) 555-0143, not [phone]",
        "お客様の番号は 1234-5678 ですか|お客様の番号は 1234-5678 ですか",
        "大阪店の電話は06-6789-1234です|大阪店の電話は06-6789-1234です",
        "メールは INFO@Example.JP へ|メールは INFO@Example.JP へ",
        "ｉｎｆｏ＠ｅｘａｍｐｌｅ．ｊｐ と taro@example.jp|ｉｎｆｏ＠ｅｘａｍｐｌｅ．ｊｐ と [email]",
        "myinfo@example.jp and info@example.jp.com|[email] and [email]",
        "品番 15012345678 と 15012345679|品番 15012345678 と [number]",
    })
    void whatIsPublishedStaysAsItIs(String text, String masked) {
        RedactionPort knowing = redaction.knowing(List.of("お電話：03-1234-5678（10時から）、海外からは +1 202-555-0143", "メール：info@example.jp",
                "鉄フライパン 4901234567894 品番：15012345678", "JAN 4989012345678", "大阪店 +81667891234"));

        assertThat(knowing.redact(text, Likelihood.POSSIBLE).text()).isEqualTo(masked);
        assertThat(knowing.redact(List.of("Hello", text), Likelihood.POSSIBLE).getLast().text()).isEqualTo(masked);
        assertThat(knowing.redact(text, Likelihood.POSSIBLE).found().isEmpty()).as("nothing found").isEqualTo(masked.equals(text));
    }

    /** No one publishes a card's number on purpose. */
    @Test
    void aPublishedCardIsMasked() {
        String card = "Card 4111 1111 1111 1111";

        assertThat(redaction.knowing(List.of(card)).redact(card, Likelihood.LIKELY).text()).isEqualTo("Card [card]");
    }

    @Test
    void whatNothingPublishesIsMaskedAsEver() {
        assertThat(redaction.knowing(List.of())).isSameAs(redaction);
        assertThat(redaction.knowing(List.of("We have no telephone.")).redact("03-1234-5678 a@b.example", Likelihood.LIKELY).text())
                .isEqualTo("[phone] [email]");
    }

    /** Point 100: however many numbers a business publishes, they take none of what is read of the others, and little time. */
    @Test
    void aLongListOfPublishedNumbersIsReadInAMoment() {
        StringBuilder list = new StringBuilder();
        for (int number = 1000; number < 3000; number++) {
            list.append("店").append(number).append("：03-1234-").append(number).append('\n');
        }
        long started = System.nanoTime();

        RedactionPort knowing = redaction.knowing(List.of(list.toString()));
        List<Redacted> masked = knowing.redact(List.of("私の番号は 2345 6789 です。電話 2345 6789", list.toString()), Likelihood.POSSIBLE);

        assertThat(masked.getLast().text()).isEqualTo(list.toString());
        assertThat(masked.getFirst().text()).doesNotContain("電話 2345 6789");
        assertThat(System.nanoTime() - started).isLessThan(5_000_000_000L);
    }
}
