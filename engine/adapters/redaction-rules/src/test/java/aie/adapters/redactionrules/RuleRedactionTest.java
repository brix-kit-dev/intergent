package aie.adapters.redactionrules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.ports.RedactionPort.Kind;
import aie.ports.RedactionPort.Redacted;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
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
        assertThat(redaction.redact(text)).isEqualTo(new Redacted(masked, Set.of(Kind.EMAIL)));
    }

    /** A card number that passes the Luhn check becomes [card], however its digits are grouped or written. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "My card is 4111 1111 1111 1111.|My card is [card].",
        "カード番号は4111-1111-1111-1111です|カード番号は[card]です",
        "５５５５５５５５５５５５４４４４|[card]",
        "Amex 378282246310005 here|Amex [card] here",
        "JCB 3530 1113 3330 0000|JCB [card]",
    })
    void aCardNumberIsMasked(String text, String masked) {
        assertThat(redaction.redact(text)).isEqualTo(new Redacted(masked, Set.of(Kind.CARD)));
    }

    /**
     * A telephone number becomes [phone]: national ones from 0, Japanese and Chinese, with or without hyphens, spaces, the
     * long vowel mark or brackets; Chinese mobile numbers; and international ones after +.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Call 090-1234-5678 after six|Call [phone] after six",
        "電話は03-1234-5678です|電話は[phone]です",
        "(03) 1234-5678|[phone]",
        "フリーダイヤル0120-123-456まで|フリーダイヤル[phone]まで",
        "09012345678|[phone]",
        "０９０ー１２３４ー５６７８|[phone]",
        "北京 010-12345678|北京 [phone]",
        "我的手机是13800138000|我的手机是[phone]",
        "138 0013 8000|[phone]",
        "+81 90-1234-5678|[phone]",
        "Our US office: +1 (415) 555-0100.|Our US office: [phone].",
        "＋86 138 0013 8000|[phone]",
    })
    void aPhoneNumberIsMasked(String text, String masked) {
        assertThat(redaction.redact(text)).isEqualTo(new Redacted(masked, Set.of(Kind.PHONE)));
    }

    @Test
    void eachPieceIsMaskedAndEachKindNoted() {
        Redacted redacted = redaction.redact(
                "Email a.b@example.com, phone 090-1234-5678, card 5555 5555 5555 4444, again a.b@example.com");

        assertThat(redacted.text()).isEqualTo("Email [email], phone [phone], card [card], again [email]");
        assertThat(redacted.found()).containsExactlyInAnyOrder(Kind.EMAIL, Kind.PHONE, Kind.CARD);
    }

    /**
     * The digits of an email address or a card are not read as a phone: emails go first, then cards, then phones. A card
     * whose digits fail the Luhn check is not masked at all, rather than taken for something else.
     */
    @Test
    void theDigitsOfAnAddressOrACardAreNotAPhone() {
        assertThat(redaction.redact("09012345678@example.jp")).isEqualTo(new Redacted("[email]", Set.of(Kind.EMAIL)));
        assertThat(redaction.redact("4111 1111 1111 1111")).isEqualTo(new Redacted("[card]", Set.of(Kind.CARD)));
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
        assertThat(redaction.redact(text)).isEqualTo(new Redacted(text, Set.of()));
    }

    @Test
    void aTextIsRequired() {
        assertThatThrownBy(() -> redaction.redact(null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Masking needs a text");
    }

    /** The placeholders are part of what the model is told, so they never change. */
    @Test
    void thePlaceholdersAreFixed() {
        assertThat(RuleRedaction.placeholder(Kind.PHONE)).isEqualTo("[phone]");
        assertThat(RuleRedaction.placeholder(Kind.EMAIL)).isEqualTo("[email]");
        assertThat(RuleRedaction.placeholder(Kind.CARD)).isEqualTo("[card]");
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
        assertThat(redaction.redact(text).text()).isEqualTo(masked);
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
        RuleRedaction redaction = new RuleRedaction();
        long least = Long.MAX_VALUE;
        for (int time = 0; time < times && least > limit; time++) {
            long started = CLOCK.getCurrentThreadCpuTime();
            redaction.redact(text);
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
        "01 02 ", "0. ", "4111 1111 1111 1111 ", " @", "é@", "1\u200b"})
    void aTextMadeToBeSlowIsMaskedInTime(String unit) {
        for (String text : List.of("a@" + unit.repeat(31_998 / unit.length()), unit.repeat(32_000 / unit.length()))) {
            assertThat(leastNanos(text, 5, MOST_TIMES * ordinary) / 1_000_000).as(unit + ", in ms")
                    .isLessThanOrEqualTo(MOST_TIMES * ordinary / 1_000_000);
        }
        assertThat(redaction.redact(unit.repeat(31_900 / unit.length()) + " or mail me at taro@example.com").found()).contains(Kind.EMAIL);
    }

    /**
     * A number after a plus sign is 8 to 15 digits, however they are set apart, and what follows it stays: also a year right
     * after it, with which it would have too many.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "+81 90-1234-5678|[phone]",
        "+81 90 1234 5678 2026|[phone] 2026",
        "+1 (415) 555-0100, ok|[phone], ok",
        "+８１（９０）１２３４ー５６７８|[phone]",
        "+4 1 5 5 5 5 0 1 0 0|[phone]",
        "+81-3-1234-5678 090-1234-5678|[phone] [phone]",
        "+33 6 12 34 56 78 090-1234-5678|[phone] [phone]",
        "+81-3-1234-5678 (03)1234-5678|[phone] [phone]",
        "+86 10 1234 5678 13800138000|[phone] [phone]",
        "+49 30 1234 0567 890|[phone]",
        "+415）55581|[phone]",
        "+1234567|+1234567",
        "+12345678|[phone]",
        "+123456789012345|[phone]",
        "+1234567890123456|+1234567890123456",
        "TEL+81 90-1234-5678|TEL[phone]",
        "(+81) 90-1234-5678|[phone]",
        "+ 81 (0)90-1234-5678|[phone]",
        "+81 090-1234-5678|[phone]",
        "+81 (90-1234-5678)|[phone]",
        "090-1234-5678 +81 80 1234 5678|[phone] [phone]",
        "+1 415 555 0100 4111 1111 1111 1111|[phone] [card]",
        "+442079460958 090-1234-5678|[phone] [phone]",
        "+33612345678 12345|[phone] 12345",
        "+81 90-1234-5678 12/05|[phone] 12/05",
        "+81 (0)3-1234-5678 12/05|[phone] 12/05",
        "+86 138 0013 8000 12/05|[phone] 12/05",
        "+86 755 8234 5678 12/05|[phone] 12/05",
        "+1 (415) 555-0100 2pm|[phone] 2pm",
        "Disney+ 2026-12-26 and A+ 12345678|Disney+ 2026-12-26 and A+ 12345678",
        "+ 2026-12-26|+ 2026-12-26",
        "+1,415,555,0100|[phone]",
        "+090-1234-5678|+[phone]",
        "5+12345678 and 5 + 12345678|5+12345678 and 5 + 12345678",
        "+10,000,000円 at 10:30:00+0900 12345|+10,000,000円 at 10:30:00+0900 12345",
    })
    void aNumberAfterAPlusSignIsTakenDigitByDigit(String text, String masked) {
        assertThat(redaction.redact(text).text()).isEqualTo(masked);
    }

    /**
     * Point 117: a number is masked whatever digits stand beside it, such as a date, a time, a member's number, a card's
     * expiry date or another number, and they stay as they were.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "12/05 090-1234-5678|12/05 [phone]",
        "2026-12-05 080-1234-5678|2026-12-05 [phone]",
        "12 05 03-1234-5678|12 05 [phone]",
        "10:05 03-1234-5678|10:05 [phone]",
        "10:05 090 1234 5678|10:05 [phone]",
        "会員番号 00123 090-1234-5678|会員番号 00123 [phone]",
        "〒060-0001 090-1234-5678|〒060-0001 [phone]",
        "1. 03-1234-5678 02 090-1234-5678|1. [phone] 02 [phone]",
        "1.090-1234-5678 2.03-1234-5678|1.[phone] 2.[phone]",
        "連絡先1:03-1234-5678|連絡先1:[phone]",
        "090-1234-5678 12345|[phone] 12345",
        "090-1234-5678 080-1234-5678|[phone] [phone]",
        "03-1234-5678/090-1234-5678、0120-123-456|[phone]/[phone]、[phone]",
        "注文 5 13800138000 3 件|注文 5 [phone] 3 件",
        "4111 1111 1111 1111 12/27|[card] 12/27",
        "4111-1111-1111-1111 12/27 123|[card] 12/27 123",
        "4111111111111111 1227|[card] 1227",
        "12/27 4111 1111 1111 1111|12/27 [card]",
        "1 4111 1111 1111 1111|1 [card]",
        "3782 822463 10005 12/27|[card] 12/27",
        "2026-12-05 4111 1111 1111 1111 090-1234-5678|2026-12-05 [card] [phone]",
        "12/05 4111 1111 1111 1111|12/05 [card]",
        "14:05 03-1234-5678|14:05 [phone]",
        "12/05 03 1234-5678|12/05 [phone]",
        "1.03-1234-5678|1.[phone]",
        "0312345678 2名|[phone] 2名",
        "09012345678 12|[phone] 12",
        "03 12345678 2名|[phone] 2名",
        "TEL0312345678FAX0312345679|TEL[phone]FAX[phone]",
        "12/10、03 1234 5678|12/10、[phone]",
        "10:30。06 1234 5678|10:30。[phone]",
        "内線2297:03 1234 5678|内線2297:[phone]",
        "415 555 0100 2pm|[phone] 2pm",
        "12345 415 555 0100 2026-12-05|12345 [phone] 2026-12-05",
        "60587 1 212 555 0100|60587 [phone]",
        "(415) 555 0100 1200|[phone] 1200",
        "4111-1111-1111-1111 5555-5555-5555-4444|[card] [card]",
    })
    void aNumberIsMaskedWhateverStandsBesideIt(String text, String masked) {
        assertThat(redaction.redact(text).text()).isEqualTo(masked);
    }

    /** Point 117: where the digits can be read as two numbers that overlap, no part of either is left. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "060-0001 0120-123-456|[phone]",
        "〒060-0001 0120-123-456|〒060-0001 [phone]",
        "060-0001-0120-123-456|[phone]",
        "+4111 1111 1111 1111|[card]",
    })
    void noPartOfANumberIsLeftWhereTwoOverlap(String text, String masked) {
        assertThat(redaction.redact(text).text()).isEqualTo(masked);
    }

    /** Point 117: whatever people type, or an input method or a copied page leaves, between the groups of a number. */
    @ParameterizedTest
    @ValueSource(strings = {"-", "‐", "\u2011", "–", "—", "―", "−", "－", "ー", "ｰ", "─", "~", "～", "〜", ".", "．", "。", "・", "･",
        "/", "／", ",", "、", "_", "=", "*", "の", " ", "\u00a0", "\u2009", "\u202f", "\u3000", "\t", "  ", " - ", " − ", "--", " / ", "\u200b",
        "-\u200b", "\u2060-"})
    void aNumberIsMaskedWhateverStandsBetweenItsDigits(String between) {
        String phone = String.join(between, "090", "1234", "5678");
        String abroad = "+" + String.join(between, "81", "90", "1234", "5678");
        String card = String.join(between, "4111", "1111", "1111", "1111");

        assertThat(redaction.redact("電話は" + phone + "、海外は" + abroad + "、カードは" + card + "です"))
                .isEqualTo(new Redacted("電話は[phone]、海外は[phone]、カードは[card]です", Set.of(Kind.PHONE, Kind.CARD)));
        assertThat(redaction.redact("12/05 " + phone).text()).isEqualTo("12/05 [phone]");
    }

    /** Point 117: the same numbers in other groups, digit by digit, in other digits, or with their country's code. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "0 9 0 1 2 3 4 5 6 7 8|[phone]",
        "０ ９ ０ － １ ２ ３ ４ － ５ ６ ７ ８|[phone]",
        "０９０-1234−５６７８|[phone]",
        "0️⃣9️⃣0️⃣1️⃣2️⃣3️⃣4️⃣5️⃣6️⃣7️⃣8️⃣|[phone]️⃣",
        "٠٩٠١٢٣٤٥٦٧٨|[phone]",
        "0901-234-5678|[phone]",
        "090-1234-56-78|[phone]",
        "0120-12-34-56|[phone]",
        "06 12 34 56 78|[phone]",
        "04992-2-0001|[phone]",
        "03（1234）5678|[phone]",
        "（090-1234-5678）|（[phone]）",
        "1380-0138-000|[phone]",
        "0755-82345678|[phone]",
        "0755-8888 8888|[phone]",
        "(415) 555-0100|[phone]",
        "415-555-0100|[phone]",
        "415.555.0100|[phone]",
        "415 555 0100|[phone]",
        "818 555-0100|[phone]",
        "(818) 555-0100|[phone]",
        "860-555-0100|[phone]",
        "1 415 555 0100|[phone]",
        "1-818-555-0100|[phone]",
        "1 (415) 555-0100|[phone]",
        "12125550100|[phone]",
        "81-90-1234-5678|[phone]",
        "819012345678|[phone]",
        "81 3 1234 5678|[phone]",
        "8613800138000|[phone]",
        "0081-90-1234-5678|[phone]",
        "00819012345678|[phone]",
        "0081312345678|[phone]",
        "008613800138000|[phone]",
        "0014155550100|[phone]",
        "81 (0)90-1234-5678|[phone]",
        "03 1234-5678|[phone]",
        "03・1234-5678|[phone]",
        "07 3123 4567|[phone]",
        "07911 123456|[phone]",
        "138 0013-8000|[phone]",
        "13800 138000|[phone]",
        "0081 090-1234-5678|0081 [phone]",
        "010-81-90-1234-5678|010-[phone]",
        "4111-1111 1111-1111|[card]",
        "41111111 11111111|[card]",
        "3782 8224 6310 005|[card]",
        "3056 930902 5904|[card]",
        "30569309025904|[card]",
        "2223003122003222|[card]",
        "3530111333300000|[card]",
        "6011000990139424|[card]",
        "6222 0212 3456 7890 128|[card]",
        "62220212345678903|[card]",
        "4 1 1 1 1 1 1 1 1 1 1 1 1 1 1 1|[card]",
        "\u202a090-1234-5678\u202c|\u202a[phone]\u202c",
    })
    void aNumberIsMaskedInWhateverGroupsItIsWritten(String text, String masked) {
        assertThat(redaction.redact(text).text()).isEqualTo(masked);
    }

    /** Point 117: what looks like a number only when it is taken apart: parcels, dates and times, amounts, addresses. */
    @ParameterizedTest
    @ValueSource(strings = {
        "お問い合わせ番号 4901-2345-6789",
        "4901-2345-6789 4901-2345-6790",
        "0312-3456-7890",
        "05/12/2026 10:30",
        "2026-12-05 1000-1200",
        "25-05-2026 1030",
        "25/05/2026 1030",
        "2026/12/05 09:05:07",
        "2026-12-26T01:50:09.123456789Z",
        "at 2026-12-26 01:50:09.12345678",
        "2026-0901-2345-67",
        "192.168.10.200, 10.0.19045.3803",
        "35.68123620, 139.76712480",
        "0.0122073751 or 0.9012345678 dollars",
        "¥1,234,567 and 0,5",
        "05 12 23 31 38 43",
        "1 2 3 4 5 6 7 8 9 10 11 12",
        "22.5 23.0 23.5 24.0 24.5 25.0",
        "146-52-67890-1",
        "0078-5210-5876",
        "7610-0986-6757 7671-1088-5471",
        "250-1234567-1234567",
        "0900-1800 1200-1300",
        "0900-1800 1000-1700",
        "0900-1800 365日",
        "12/05 4901-2345-6789",
        "12/03 1400-1600",
        "12-03 1400-1600",
        "26/12/03 1400-1600",
        "12/03、1400-1600",
        "14:03 10023456",
        "14：05 1002 3456",
        "05 12 2026 10:30",
        "150-0001 2026/12/05",
        "サイズ130 4901-2345-6789",
        "サイズは 120 130 140 150 160 がありますか",
        "23 24 25 26 27 28 29",
        "サイズ 50 60 70 80 90 100 110",
        "26 28 30 32 34 36 38 40",
        "2026/03 1400-1600",
        "2026 12 03 1400 1600",
        "12 05 1400-1600",
        "No.07 1400-1600",
        "注文番号 2026-12-03-1234-5678",
        "UPC 0049000028911",
        "0012345678901234",
        "注文番号 740766-20260107-0401459948",
        "order 249-8601359-0169284",
        "300・500・1000円",
        "250・500・1000円",
        "211-555-0100 or 415-911-0100 or 292-555-0100",
        "8170-4278-8869",
        "900 450 1800",
        "300 450 500 1000 1200",
        "予算は15000〜100000円です",
        "予算は15000-100000円です",
        "品番 04512、04513",
        "品番 04512 04513",
        "JAN 4901234567894",
        "ISBN 978-4-10-123454-0",
        "IMEI 356938035643809",
        "variant=43210987654328",
        "SF1234567890128",
        "1Z12345E0205271688",
        "注文番号 20261205-00122",
        "注文番号 263126-20261205-00012345",
        "注文番号 363126-20261211-0000001006",
        "注文番号 503-1234567-1234562",
        "注文番号 4155550100",
        "注文番号 81312345678",
        "090------1234------5678",
        "〒060-0001 1-2-3",
        "03-1234-567",
    })
    void whatOnlyLooksLikeANumberInPartsStaysAsItWas(String text) {
        assertThat(redaction.redact(text)).isEqualTo(new Redacted(text, Set.of()));
    }

    /** Point 117: an address in full-width letters, with a full stop of another kind, with accents, or with spaces at its at sign. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "ｔａｒｏ＠ｅｘａｍｐｌｅ．ｃｏ．ｊｐ|[email]",
        "メールはtaro@example．comです|メールは[email]です",
        "taro@example。com|[email]",
        "taro@example.com。Thanks|[email]。Thanks",
        "Mail taro @ example.com, or hanako ＠example.jp|Mail [email], or [email]",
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
        assertThat(redaction.redact(text).text()).isEqualTo(masked);
    }

    /** Point 117: a name behind an at sign, as on Instagram, is no address, however many dots it has. */
    @ParameterizedTest
    @ValueSource(strings = {"Instagram @nike.japan", "See @tokyo. Com is a word", "taro   @example.com", "taro@example. Please", "@ 3.50 each"})
    void aNameBehindAnAtSignStaysAsItWas(String text) {
        assertThat(redaction.redact(text)).isEqualTo(new Redacted(text, Set.of()));
    }

    /**
     * Point 117: some numbers look like any other, such as an American one with nothing between its digits. Only a word for a
     * telephone in front of them tells them from an order's.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Call me at 4155550100|Call me at [phone]",
        "My phone number is: 4155550100.|My phone number is: [phone].",
        "Tel. No. 612 345 678|Tel. No. [phone]",
        "mobile (4155550100) 2pm|mobile ([phone]) 2pm",
        "ＴＥＬ：1234-5678|ＴＥＬ：[phone]",
        "電話番号は 075582345678 です|電話番号は [phone] です",
        "携帯の番号は、81312345678|携帯の番号は、[phone]",
        "电话：0755 8234 5678|电话：[phone]",
        "手机号码是9123 4567|手机号码是[phone]",
        "电话 0755-8234-5678，订单 4155550100|电话 [phone]，订单 4155550100",
        "My order number is 4155550100|My order number is 4155550100",
        "Call me about order 4155550100|Call me about order 4155550100",
        "iPhone 4155550100|iPhone 4155550100",
        "電話 2026-12-05 10:00|電話 2026-12-05 10:00",
        "電話 12/05 1000-1200|電話 12/05 1000-1200",
        "電話 1234567|電話 1234567",
        "電話 12345678901234|電話 12345678901234",
    })
    void aNumberBehindAWordForATelephoneIsMaskedHoweverItLooks(String text, String masked) {
        assertThat(redaction.redact(text).text()).isEqualTo(masked);
    }

    /**
     * Point 117: no day of the year, in any of the ways it is written, turns what stands behind it into a number: a time, a
     * parcel's number or an order's.
     */
    @Test
    void noDateTurnsWhatStandsBehindItIntoANumber() {
        List<String> behind = List.of("1000-1300", "1400-1600", "0900-1800", "10:30-12:00", "1030", "4901-2345-6789", "7610-0986-6757",
                "10023456", "8234 5678", "¥12,800", "250-1234567-1234567");
        List<String> masked = new ArrayList<>();
        for (LocalDate day = LocalDate.of(2026, 1, 1); day.getYear() == 2026; day = day.plusDays(1)) {
            for (String form : List.of("MM/dd", "M/d", "yyyy/MM/dd", "yyyy-MM-dd", "yyyy.MM.dd", "yy/MM/dd", "dd/MM/yyyy", "yyyyMMdd", "MM/dd HH:mm")) {
                String date = day.atTime(day.getDayOfYear() % 24, day.getDayOfYear() % 60).format(DateTimeFormatter.ofPattern(form));
                for (String each : behind) {
                    if (!redaction.redact(date + " " + each).found().isEmpty()) {
                        masked.add(date + " " + each);
                    }
                }
            }
        }
        assertThat(masked).isEmpty();
    }

    /**
     * Point 117: the numbers of goods, orders and parcels stay, whatever their digits, where no card has as many or starts
     * like them; of those that could be a card, few are masked. Of 2,000 at random, each a digit for a #.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "JAN 49###########|0",
        "ISBN 978-4-##-######-#|0",
        "variant=4#############|0",
        "order 5############|0",
        "order ######-########-########|0",
        "parcel 1##############|0",
        "parcel ####-####-####|5",
        "parcel ############|5",
        "parcel ####-####-#### ####-####-####|10",
        "item ################|120",
    })
    void theNumbersOfGoodsOrdersAndParcelsStayAsTheyWere(String form, int most) {
        Random random = new Random(117);
        List<String> masked = new ArrayList<>();
        for (int i = 0; i < 2_000; i++) {
            StringBuilder text = new StringBuilder(form);
            for (int at = form.indexOf('#'); at >= 0; at = form.indexOf('#', at + 1)) {
                text.setCharAt(at, (char) ('0' + random.nextInt(10)));
            }
            if (!redaction.redact(text.toString()).found().isEmpty()) {
                masked.add(text.toString());
            }
        }
        assertThat(masked).hasSizeLessThanOrEqualTo(most);
    }

    /** A long text costs no more than a pass over it, even one long run of digits or one of digits and spaces. */
    @Test
    void aLongTextIsMaskedInTime() {
        long started = System.nanoTime();

        assertThat(redaction.redact("1234567890".repeat(3200)).found()).isEmpty();
        assertThat(redaction.redact("1  2  3  4  5  6  7  8  9  0  ".repeat(1000)).found()).isEmpty();
        assertThat(redaction.redact("a".repeat(31980) + " 090-1234-5678").found()).containsExactly(Kind.PHONE);
        assertThat(System.nanoTime() - started).isLessThan(2_000_000_000L);
    }
}
