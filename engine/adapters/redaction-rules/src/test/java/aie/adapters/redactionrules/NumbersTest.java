package aie.adapters.redactionrules;

import static org.assertj.core.api.Assertions.assertThat;

import aie.ports.RedactionPort.Kind;
import aie.ports.RedactionPort.Likelihood;
import aie.ports.RedactionPort.Redacted;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Which numbers of a text are masked (M3-4-2, point 117). A number is likely a telephone's or a card's, and then the text is
 * personal data; or it may as well be something else, such as an order's, and then a model is only not shown it, as
 * [number]; or it is neither, and stays.
 */
class NumbersTest {

    private final RuleRedaction redaction = new RuleRedaction();

    private void assertLikely(String text, String masked) {
        assertThat(redaction.redact(text, Likelihood.LIKELY).text()).isEqualTo(masked);
        assertThat(redaction.redact(text, Likelihood.POSSIBLE).text()).isEqualTo(masked);
    }

    private void assertPossible(String text, String masked) {
        assertThat(redaction.redact(text, Likelihood.LIKELY)).isEqualTo(new Redacted(text, Set.of()));
        assertThat(redaction.redact(text, Likelihood.POSSIBLE).text()).isEqualTo(masked);
    }

    private void assertNone(String text) {
        assertThat(redaction.redact(text, Likelihood.LIKELY)).isEqualTo(new Redacted(text, Set.of()));
        assertThat(redaction.redact(text, Likelihood.POSSIBLE)).isEqualTo(new Redacted(text, Set.of()));
    }

    /**
     * The digits of a telephone number in the groups it is usually written in: a national one from 0, a mobile one of China,
     * an American one, or any of them with its country's code. Of those in one group, a Japanese mobile number only.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Call 090-1234-5678 after six|Call [phone] after six",
        "電話は03-1234-5678です|電話は[phone]です",
        "(03) 1234-5678|[phone]",
        "03（1234）5678|[phone]",
        "（03）1234-5678|[phone]",
        "(+81 (0)90-1234-5678)|([phone])",
        "03 (1234-5678|[phone]",
        "03（1234-5678）|[phone]",
        "（090-1234-5678）|（[phone]）",
        "フリーダイヤル0120-123-456まで|フリーダイヤル[phone]まで",
        "No. 0120-123-456|No. [phone]",
        "5ABCD090-1234-5678|5ABCD[phone]",
        "0800-123-4567|[phone]",
        "045-123-4567|[phone]",
        "0467-12-3456|[phone]",
        "04992-2-0001|[phone]",
        "03 1234 5678|[phone]",
        "03 1234-5678|[phone]",
        "03・1234-5678|[phone]",
        "03 12345678|[phone]",
        "09012345678|[phone]",
        "05012345678|[phone]",
        "お届け先は09012345678です|お届け先は[phone]です",
        "０９０ー１２３４ー５６７８|[phone]",
        "０９０-1234−５６７８|[phone]",
        "٠٩٠١٢٣٤٥٦٧٨|[phone]",
        "0 9 0 1 2 3 4 5 6 7 8|[phone]",
        "０ ９ ０ － １ ２ ３ ４ － ５ ６ ７ ８|[phone]",
        "0️⃣9️⃣0️⃣1️⃣2️⃣3️⃣4️⃣5️⃣6️⃣7️⃣8️⃣|[phone]️⃣",
        "\u202a090-1234-5678\u202c|\u202a[phone]\u202c",
        "0901-234-5678|[phone]",
        "0901234-5678|[phone]",
        "0800-1234567|[phone]",
        "0120-123456|[phone]",
        "(03)/1234-5678|[phone]",
        "07911 123456|[phone]",
        "01234 567 890|[phone]",
        "0912-345-678|[phone]",
        "北京 010-12345678|北京 [phone]",
        "138 0013 8000|[phone]",
        "138 0013-8000|[phone]",
        "138-12345678|[phone]",
        "1381234-5678|[phone]",
        "1 3 8 1 2 3 4 5 6 7 8|[phone]",
        "(415) 555-0134|[phone]",
        "415-555-0134|[phone]",
        "415.555.0134|[phone]",
        "415 555 0134|[phone]",
        "818 555-0134|[phone]",
        "(818) 555-0134|[phone]",
        "1 415 555 0134|[phone]",
        "1-818-555-0134|[phone]",
        "1 (415) 555-0134|[phone]",
        "81-90-1234-5678|[phone]",
        "81 3 1234 5678|[phone]",
        "81 (0)90-1234-5678|[phone]",
        "0081-90-1234-5678|[phone]",
        "0081 090-1234-5678|[phone]",
        "0086 138 0013 8000|[phone]",
        "82-10-1234-5678|[phone]",
        "852 9123 4567|[phone]",
        "886-912-345-678|[phone]",
        "+81 90-1234-5678|[phone]",
        "Our US office: +1 (415) 555-0134.|Our US office: [phone].",
        "＋86 138 0013 8000|[phone]",
    })
    void aNumberInItsUsualGroupsIsLikelyATelephones(String text, String masked) {
        assertLikely(text, masked);
        assertThat(redaction.redact(text, Likelihood.LIKELY).found()).containsExactly(Kind.PHONE);
    }

    /**
     * The same digits with nothing between them, or in groups that few write, or with a sign of another kind between each two
     * groups, are as well those of an order or a parcel. So are groups of 3 and 7, which banks write, a postal code before
     * another number, and round numbers.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "注文番号 15012345678 はいつ届きますか|注文番号 [number] はいつ届きますか",
        "Where is 13812345678?|Where is [number]?",
        "0312345678|[number]",
        "お客様番号は0123456789です|お客様番号は[number]です",
        "075582345678|[number]",
        "4155550134|[number]",
        "14155550134|[number]",
        "819012345678|[number]",
        "821012345678|[number]",
        "85291234567|[number]",
        "8613800138000|[number]",
        "886912345678|[number]",
        "00819012345678|[number]",
        "008613800138000|[number]",
        "0014155550134|[number]",
        "00442079460958|[number]",
        "0044 20 7946 0958|[number]",
        "0033 6 12 34 56 78|[number]",
        "00 33 6 12 34 56 78|[number]",
        "0049 1511 2345 67890|[number]",
        "090-1234-56-78|[number]",
        "0120-12-34-56|[number]",
        "0901 2345 67 8|[number]",
        "06 12 34 56 78|[number]",
        "07 3123 4567|[number]",
        "05 8190 8645|[number]",
        "080050 232309|[number]",
        "090/1234-5678|[number]",
        "045、123-4567|[number]",
        "0755-8234-5678|[number]",
        "0755-82345678|[number]",
        "0755-8888 8888|[number]",
        "1380-0138-000|[number]",
        "13812 345678|[number]",
        "138 00138 000|[number]",
        "1380 0138000|[number]",
        "13800-138-000|[number]",
        "415-5550134|[number]",
        "1 415 5550134|[number]",
        "018-1234567|[number]",
        "060-0042 1203号室|[number]号室",
        "060-0042 3980円|[number]円",
        "250 500 1000ml|[number]ml",
        "250 340 5670|[number]",
        "0 1 2 3 4 5 6 7 8 0|[number]",
        "0 7 9 1 1 1 2 3 4 5 6|[number]",
        "UPC 0049000028911|UPC [number]",
    })
    void digitsThatMayBeATelephonesOrSomethingElsesAreOnlyHidden(String text, String masked) {
        assertPossible(text, masked);
        assertThat(redaction.redact(text, Likelihood.POSSIBLE).found()).containsExactly(Kind.PHONE);
    }

    /** What looks like a number only when it is taken apart: parcels, dates and times, amounts, lists of sizes, addresses. */
    @ParameterizedTest
    @ValueSource(strings = {
        "お問い合わせ番号 4901-2345-6789",
        "4901-2345-6789 4901-2345-6790",
        "サイズ130 4901-2345-6789",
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
        "139.76712480 35.68123620",
        "0.0122073751 or 0.9012345678 dollars",
        "20 0.9012345678",
        "¥1,234,567 and 0,5",
        "05 12 23 31 38 43 02",
        "01 02 03 04 05",
        "1 2 3 4 5 6 7 8 9 10 11 12",
        "22.5 23.0 23.5 24.0 24.5 25.0",
        "146-52-67890-1",
        "7610-0986-6757 7671-1088-5471",
        "250-1234567-1234567",
        "0900-1800 1200-1300",
        "0900-1800 1000-1700",
        "0900-1800 365日",
        "営業 0900-2100 3500円",
        "Dec 03 1400-1600",
        "Dec 03 1400 1600 for two",
        "12/05 4901-2345-6789",
        "12/03 1400-1600",
        "12-03 1400-1600",
        "26/12/03 1400-1600",
        "12/03、1400-1600",
        "14:03 10023456",
        "14：05 1002 3456",
        "1:03 1234 5678",
        "1/05 6524 5037",
        "2026/01 2076 7963",
        "05 12 2026 10:30",
        "150-0001 2026/12/05",
        "サイズは 120 130 140 150 160 がありますか",
        "23 24 25 26 27 28 29",
        "サイズ 50 60 70 80 90 100 110",
        "26 28 30 32 34 36 38 40",
        "256 512 1024 GB",
        "2026/03 1400-1600",
        "2026 12 03 1400 1600",
        "12 05 1400-1600",
        "No.07 1400-1600",
        "注文番号 2026-12-03-1234-5678",
        "0012345678901234",
        "注文番号 740766-20260107-0401459948",
        "order 249-8601359-0169284",
        "order 12345-3517880259",
        "order 0263154196-12345",
        "300・500・1000円",
        "250・500・1000円",
        "211-555-0134 or 415-911-0134 or 292-555-0134 or 200-555-0134 or 115-555-0134 or 415-155-0134",
        "8170-4278-8869",
        "900 450 1800",
        "300 450 500 1000 1200",
        "予算は15000〜100000円です",
        "予算は15000-100000円です",
        "品番 04512、04513",
        "品番 04512 04513",
        "品番 0312/345678、0313/345679",
        "商品 07578757 12345",
        "138090031 12",
        "13 9300 27753",
        "0049 1511 2345 678901",
        "緯度 09.09029080",
        "0、9、3、1、7、5、2、8、4、6",
        "評価は 5 4 3 5 4 4 5 3 2 5 です",
        "評価は 1 0 3 5 4 2 5 1 4 3 2 5 です",
        "JAN 4901234567894",
        "JAN 0734567890123",
        "ISBN 978-4-10-123454-0",
        "IMEI 356938035643809",
        "variant=43210987654328",
        "SF1234567890128",
        "1Z12345E0205271688",
        "注文番号 20261205-00122",
        "注文番号 263126-20261205-00012345",
        "注文番号 363126-20261211-0000001006",
        "注文番号 503-1234567-1234562",
        "注文番号 81312345678",
        "090------1234------5678",
        "〒060-0001 1-2-3",
        "〒 060-0001 1234",
        "〒150-0201 123456",
        "〒075-5000 410円",
        "生年月日 1985/12/05 1000-1200",
        "生年月日 31/12/1985 1000-1200",
        "生年月日 1985/1/1 1000-1200",
        "03-1234-567",
        "1380-0138-00",
        "9123 4567",
        "612 345 678",
        "Version 1.2.3, build 20261120",
        "The years 2026 and 1999",
        "12345678901234567890123",
        "123090123456789",
        "1230123456789",
        "4111 1111 1111 1112",
    })
    void whatOnlyLooksLikeANumberInPartsStaysAsItWas(String text) {
        assertNone(text);
    }

    /**
     * A number is masked whatever digits stand beside it, such as a date, a time, a member's number, a card's expiry date or
     * another number, and they stay as they were.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "12/05 090-1234-5678|12/05 [phone]",
        "2026-12-05 080-1234-5678|2026-12-05 [phone]",
        "2026-12-05 03 1234 5678|2026-12-05 [phone]",
        "12 05 03-1234-5678|12 05 [phone]",
        "10:05 03-1234-5678|10:05 [phone]",
        "10:05 090 1234 5678|10:05 [phone]",
        "会員番号 00123 090-1234-5678|会員番号 00123 [phone]",
        "〒060-0001 090-1234-5678|〒060-0001 [phone]",
        "〒060-0001 0120-123-456|〒060-0001 [phone]",
        "1. 03-1234-5678 02 090-1234-5678|1. [phone] 02 [phone]",
        "1.090-1234-5678 2.03-1234-5678|1.[phone] 2.[phone]",
        "連絡先1:03-1234-5678|連絡先1:[phone]",
        "電話1：03 1234 5678|電話1：[phone]",
        "090-1234-5678 12345|[phone] 12345",
        "090-1234-5678 080-1234-5678|[phone] [phone]",
        "03-1234-5678/090-1234-5678、0120-123-456|[phone]/[phone]、[phone]",
        "14:05 03-1234-5678|14:05 [phone]",
        "12/05 03 1234-5678|12/05 [phone]",
        "1.03-1234-5678|1.[phone]",
        "09012345678 12|[phone] 12",
        "12/10、03 1234 5678|12/10、[phone]",
        "10:30。06 1234 5678|10:30。[phone]",
        "内線2297:03 1234 5678|内線2297:[phone]",
        "1/23 06-2135-1450|1/23 [phone]",
        "9 (03)1933-6086|9 [phone]",
        "12 1 3 8 1 2 3 4 5 6 7 8|12 [phone]",
        "0120-123(456)-2|[phone]-2",
        "0120 123 456、5名|[phone]、5名",
        "1-2-3-4丁目 0120-123-456|1-2-3-4丁目 [phone]",
        "1/08、06 2058 4003|1/08、[phone]",
        "5 09012345678 2026|5 [phone] 2026",
        "(415) 555 0134 1200|[phone] 1200",
        "2026/12/05 09:05:07 03-1234-5678|2026/12/05 09:05:07 [phone]",
        "12345-090-1234-5678|12345-[phone]",
        "100-09009207984|100-[phone]",
        "2026-09092151840|2026-[phone]",
        "012345678 090-1234-5678|012345678 [phone]",
        "4111 1111 1111 1111 12/27|[card] 12/27",
        "4111-1111-1111-1111 12/27 123|[card] 12/27 123",
        "4111111111111111 1227|[card] 1227",
        "12/27 4111 1111 1111 1111|12/27 [card]",
        "1 4111 1111 1111 1111|1 [card]",
        "注文番号 12 4111 1111 1111 1111|注文番号 12 [card]",
        "3782 822463 10005 12/27|[card] 12/27",
        "2026-12-05 4111 1111 1111 1111 090-1234-5678|2026-12-05 [card] [phone]",
        "12/05 4111 1111 1111 1111|12/05 [card]",
        "4111-1111-1111-1111 5555-5555-5555-4444|[card] [card]",
    })
    void aNumberIsFoundWhateverStandsBesideIt(String text, String masked) {
        assertLikely(text, masked);
    }

    /** Beside more digits with the same between them, a number that others look like too is only hidden. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "03 12345678 2名|[number] 2名",
        "0312345678 2名|[number] 2名",
        "0 3 1 2 3 4 5 6 7 8, 12|[number], 12",
        "5)0120 123 456 2名|5)[number] 2名",
        "0120-123 456 2名|[number] 2名",
        "5725076260-2026|[number]-2026",
        "1-3665621535、12345|1-[number]、12345",
        "2026 4155550134 3名|2026 [number] 3名",
        "2026 3 4155550134|2026 3 [number]",
        "0033 6 12 34 56 78, 12|[number], 12",
        "003 06032905 123, 12|[number], 12",
        "415 555 0134 2pm|[number] 2pm",
        "12345 415 555 0134 2026-12-05|12345 [number] 2026-12-05",
        "60587 1 212 555 0134|60587 [number]",
        "Room 305 415 555 0134|Room 305 [number]",
        "19:00 03 1234 5678|19:00 [number]",
        "注文 5 13800138000 3 件です|注文 5 [number] 3 件です",
        "4111 1111 11111111 12/27|[number] 12/27",
        "電気の供給地点番号 03-0011-1234-5678-9012-3456|電気の供給地点番号 [number]-5678-9012-3456",
        "注文番号 20261225-09012345678|注文番号 20261225-[number]",
    })
    void aNumberBesideOthersLikeItIsOnlyHidden(String text, String masked) {
        assertPossible(text, masked);
    }

    /** Where the digits can be read as two numbers that overlap, no part of either is left. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "060-0001 0120-123-456|[phone]",
        "060-0001-0120-123-456|[phone]",
        "+4111 1111 1111 1111|[card]",
        "+81 90 4111 1111 1111 1111|[phone] [card]",
        "+86 10 1234 5678 13800138000|[phone] [number]",
    })
    void noPartOfANumberIsLeftWhereTwoOverlap(String text, String masked) {
        assertThat(redaction.redact(text, Likelihood.POSSIBLE).text()).isEqualTo(masked);
    }

    /** Whatever people type, or an input method or a copied page leaves, between the groups of a number. */
    @ParameterizedTest
    @ValueSource(strings = {"-", "‐", "\u2011", "–", "—", "―", "−", "－", "ー", "ｰ", "─", "━", "˗", "⁃", "一", "~", "～", "〜", ".", "．", "。", "｡", "・",
        "･", "·", "•", "‧", "∙", "⋅", "/", "／", "|", "｜", ",", "，", "、", "､", "_", "＿", "=", "＝", "*", "＊", "の", " ", "\u00a0", "\u2009", "\u202f",
        "\u3000", "\t", "  ", " - ", " − ", " --- ", "--", " / ", "\u200b", "-\u200b", "\u2060-"})
    void aNumberIsMaskedWhateverStandsBetweenItsDigits(String between) {
        String phone = String.join(between, "090", "1234", "5678");
        String abroad = "+" + String.join(between, "81", "90", "1234", "5678");
        String card = String.join(between, "4111", "1111", "1111", "1111");

        assertLikely("電話は" + phone + "、海外は" + abroad + "、カードは" + card + "です", "電話は[phone]、海外は[phone]、カードは[card]です");
        assertLikely("12/05 " + phone, "12/05 [phone]");
    }

    /**
     * A number after a plus sign is 8 to 15 digits, however they are set apart, and what follows it stays: where the country's
     * code tells how long the number is, whatever it is.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "+81 90 1234 5678 2026|[phone] 2026",
        "+81 90 1234 5678 12|[phone] 12",
        "+81 3 1234 5678 2026|[phone] 2026",
        "+81 (0)90 1234 5678 12|[phone] 12",
        "+81 (0)3 1234 5678 12|[phone] 12",
        "+86 138 0013 8000 12|[phone] 12",
        "+86 10 1234 5678 12|[phone] 12",
        "+86 112 3456 7890 12|[phone] 12",
        "+1 415 555 0134 2026|[phone] 2026",
        "+8 1 9 0 1 2 3 4 5 6 7 8|[phone]",
        "+8 1 3 1 2 3 4 5 6 7 8|[phone]",
        "+8 1 (0) 9 0 1 2 3 4 5 6 7 8|[phone]",
        "+8 1 (0) 3 1 2 3 4 5 6 7 8|[phone]",
        "+8 6 1 3 8 0 0 1 3 8 0 0 0|[phone]",
        "+8 6 1 0 1 2 3 4 5 6 7 8|[phone]",
        "+1 4 1 5 5 5 5 0 1 3 4|[phone]",
        "+6 1 4 1 2 3 4 5 6 7 8|[phone]",
        "+9 1 9 8 7 6 5 4 3 2 1 0|[phone]",
        "+1 (415) 555-0134, ok|[phone], ok",
        "+８１（９０）１２３４ー５６７８|[phone]",
        "+4 1 5 5 5 5 0 1 3 4|[phone]",
        "+81-3-1234-5678 090-1234-5678|[phone] [phone]",
        "+33 6 12 34 56 78 090-1234-5678|[phone] [phone]",
        "+81-3-1234-5678 (03)1234-5678|[phone] [phone]",
        "+49 30 1234 0567 890|[phone]",
        "+415）55581|[phone]",
        "+290 12345 090-1234-5678|[phone] [phone]",
        "+ 852 9123 4567|[phone]",
        "+(852) 9123 4567|[phone]",
        "+1234567|+1234567",
        "+12345678|[phone]",
        "+123456789012345|[phone]",
        "+1234567890123456|+1234567890123456",
        "TEL+81 90-1234-5678|TEL[phone]",
        "(+81) 90-1234-5678|[phone]",
        "＋81 (0)90-1234-5678|[phone]",
        "﹢81 90-1234-5678|[phone]",
        "+ 81 (0)90-1234-5678|[phone]",
        "+81 090-1234-5678|[phone]",
        "+81 (90-1234-5678)|[phone]",
        "+(81) 90-1234-5678|[phone]",
        "090-1234-5678 +81 80 1234 5678|[phone] [phone]",
        "+1 415 555 0134 4111 1111 1111 1111|[phone] [card]",
        "+442079460958 090-1234-5678|[phone] [phone]",
        "+33612345678 12345|[phone] 12345",
        "+81 90-1234-5678 12/05|[phone] 12/05",
        "+81 (0)3-1234-5678 12/05|[phone] 12/05",
        "+86 138 0013 8000 12/05|[phone] 12/05",
        "+86 755 8234 5678 12/05|[phone] 12/05",
        "+1 (415) 555-0134 2pm|[phone] 2pm",
        "Disney+ 2026-12-26 and A+ 12345678|Disney+ 2026-12-26 and A+ 12345678",
        "A+ 12345678|A+ 12345678",
        "+α 12345678|+α 12345678",
        "+-12345678|+-12345678",
        "C++ 20261225|C++ 20261225",
        "++ 20261225|++ 20261225",
        "+/-12345678|+/-12345678",
        "+ 2026-12-26|+ 2026-12-26",
        "+1,415,555,0134|[phone]",
        "+84912345678, 100|[phone]",
        "+852,912,345,67|[phone]",
        "+1,234,567,890円|+1,234,567,890円",
        "+090-1234-5678|+[phone]",
        "5+12345678 and 5 + 12345678|5+12345678 and 5 + 12345678",
        "+10,000,000円 at 10:30:00+0900 12345|+10,000,000円 at 10:30:00+0900 12345",
    })
    void aNumberAfterAPlusSignIsTakenDigitByDigit(String text, String masked) {
        assertLikely(text, masked);
    }

    /**
     * Behind a word for a telephone, a number that may be one is likely one, and so is one of another country, or one without
     * its area code. Prices, sizes and times stand there too: nothing that starts with 1, and no list.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Call me at 4155550134|Call me at [phone]",
        "My phone number is: 4155550134.|My phone number is: [phone].",
        "phone number is at 4155550134|phone number is at [phone]",
        "Tel. No. 612 345 678|Tel. No. [phone]",
        "mobile (4155550134) 2pm|mobile ([phone]) 2pm",
        "ＴＥＬ：2345-6789|ＴＥＬ：[phone]",
        "電話番号は 075582345678 です|電話番号は [phone] です",
        "携帯の番号は、819012345678|携帯の番号は、[phone]",
        "电话：0755 8234 5678|电话：[phone]",
        "手机号码是9123 4567|手机号码是[phone]",
        "電話::: 4155550134|電話::: [phone]",
        "電話1：4155550134|電話1：[phone]",
        "電話 23456789|電話 [phone]",
        "電話 2345-6789 123|電話 [phone] 123",
        "電話 91234567 2026|電話 [phone] 2026",
        "電話 4155 552 671 123|電話 [phone] 123",
        "電話 351 912 345 678|電話 [phone]",
        "電話 912 34 567 090-1234-5678|電話 [phone] [phone]",
        "電話 9123 4560|電話 [phone]",
        "電話 91234560|電話 [phone]",
        "電話 6330-4690|電話 [phone]",
        "電話 020 5474 3160|電話 [phone]",
        "電話 912 912 912|電話 [phone]",
        "電話 83 77 1971 2967|電話 [phone]",
        "電話 91234 5678|電話 [phone]",
        "電話 612 345 6789 123|電話 [phone] 123",
        "電話 612 345 678 090-1234-5678|電話 [phone] [phone]",
        "電話 012 345 678|電話 [phone]",
        "電話 6123456789012|電話 [phone]",
        "電話 2026-12-05 10:00|電話 2026-12-05 10:00",
        "電話 20261205|電話 20261205",
        "電話 20260101|電話 20260101",
        "電話 20261231|電話 20261231",
        "電話 20261301|電話 [phone]",
        "電話 20261232|電話 [phone]",
        "電話 20260001|電話 [phone]",
        "電話 20260100|電話 [phone]",
        "電話 21260105|電話 [phone]",
        "電話 12/05 1000-1200|電話 12/05 1000-1200",
        "電話 2130-2200|電話 2130-2200",
        "電話 2355-2400|電話 2355-2400",
        "電話 2355-2500|電話 [phone]",
        "電話 2105-2160|電話 [phone]",
        "電話 2105-2157|電話 [phone]",
        "電話 2200-2130|電話 [phone]",
        "電話 1234567|電話 1234567",
        "電話 2345678|電話 2345678",
        "電話 1234-5678|電話 1234-5678",
        "電話 0123-4567|電話 0123-4567",
        "電話 2345 67 89|電話 2345 67 89",
        "電話 2345/6789|電話 2345/6789",
        "電話 21234567890123|電話 21234567890123",
        "mobile 5000 10000 mAh|mobile 5000 10000 mAh",
        "電話は10-12 13-17時の間にお願いします|電話は10-12 13-17時の間にお願いします",
        "手机 128 256 512 哪个好|手机 128 256 512 哪个好",
    })
    void aNumberBehindAWordForATelephoneIsLikelyOne(String text, String masked) {
        assertLikely(text, masked);
    }

    /** A form shows the word for a telephone on the line before its number. */
    @Test
    void aWordOnTheLineBeforeSaysWhatANumberIs() {
        assertLikely("電話番号\n4155550134", "電話番号\n[phone]");
        assertLikely("Phone\r\n4155550134", "Phone\r\n[phone]");
    }

    /**
     * What a word before a number says of it: a word for a telephone or a card makes it likely one; a word for something else,
     * or letters that make a code of it, only possibly. A word further away, or inside another word, says nothing.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "phone 98765 43210|phone [number]",
        "携帯 2980 3980円|携帯 [number]円",
        "phone number is at me 4155550134|phone number is at me [number]",
        "電話:::: 4155550134|電話:::: [number]",
        "hotel 4155550134|hotel [number]",
        "iPhone 4155550134|iPhone [number]",
        "Call me about order 4155550134|Call me about order [number]",
        "My order number is 4155550134|My order number is [number]",
        "注文番号 090-1234-5678|注文番号 [number]",
        "確認番号は090-1234-5678です|確認番号は[number]です",
        "パスコード:090-1234-5678|パスコード:[number]",
        "订单号15012345678什么时候发货|订单号[number]什么时候发货",
        "取货码 15012345678|取货码 [number]",
        "注文番号 4111111111111111|注文番号 [number]",
        "5F03-1234-5678|5F[number]",
        "5ABC090-1234-5678|5ABC[number]",
        "12ABCD4155550134|12ABCD[number]",
    })
    void aWordForSomethingElseMakesANumberOnlyPossible(String text, String masked) {
        assertPossible(text, masked);
    }

    /** What a word says goes for the number right behind it, and not for one behind a plus sign, which says more. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "注文番号 12345 090-1234-5678|注文番号 12345 [phone]",
        "注文番号 +819012345678|注文番号 [phone]",
        "注文番号 12345、カード 4111 1111 1111 1111|注文番号 12345、カード [card]",
        "我的号码是13812345678|我的号码是[phone]",
    })
    void aWordSaysNothingOfOtherNumbers(String text, String masked) {
        assertLikely(text, masked);
    }

    /** Every word the rules know, with a number whose form alone says something else. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "4155550134|4155550134|[phone]|tel,telephone,phone,cellphone,cell,mobile,mob,fax,call,text,sms,ring,dial,contact,whatsapp,wechat,wx,vx,"
                + "my number,our number,reach me,reach us,電話,携帯,スマホ,ファックス,連絡先,电话,手机,手機,座机,固话,传真,联系方式,微信,☎,📞,📱,℡,"
                + "phone number,phone no,phone num,phone id,電話番号,电话号码,電話號碼,电话号,電話號,电话码,電話碼,電話コード,"
                + "phone is,call at,call on,call me,call us,text to,電話の,電話は,電話が,電話に,電話を,電話へ,电话是,电话为,電話為",
        "4111 1111 11111111|4111 1111 11111111|[card]|card,visa,mastercard,jcb,amex,カード,卡,クレジット,信用卡",
        "090-1234-5678|[phone]|[number]|order,booking,reservation,confirmation,ticket,invoice,receipt,tracking,parcel,package,member,membership,"
                + "customer,account,case,reference,ref,item,part,model,serial,code,sku,jan,isbn,imei,注文,予約,会員,伝票,追跡,書留,記録,受付,品番,型番,"
                + "口座,店番,銀行,支店,订单,訂單,单号,编号,快递,会员,账户,银行",
    })
    void eachWordIsKnown(String number, String alone, String behindIt, String words) {
        Likelihood least = behindIt.equals("[number]") ? Likelihood.POSSIBLE : Likelihood.LIKELY;
        assertThat(redaction.redact(number, Likelihood.LIKELY).text()).isEqualTo(alone);
        for (String word : words.split(",")) {
            assertThat(redaction.redact(word + " " + number, least).text()).isEqualTo(word + " " + behindIt);
            assertThat(redaction.redact(word.toUpperCase(Locale.ROOT) + "：" + number, least).text())
                    .isEqualTo(word.toUpperCase(Locale.ROOT) + "：" + behindIt);
        }
    }

    /** In a Chinese text, which has no kana, eleven digits that start like a mobile number are likely one. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "张三，13812345678，上海市浦东新区世纪大道100号|张三，[phone]，上海市浦东新区世纪大道100号",
        "19912345678 是我的|[phone] 是我的",
        "我13812345678|我[phone]",
    })
    void aMobileNumberInAChineseTextIsLikely(String text, String masked) {
        assertLikely(text, masked);
    }

    /** An issuer's first digits and as many as its cards have, and the check every card passes, make a card's number. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "My card is 4111 1111 1111 1111.|My card is [card].",
        "カード番号は4111-1111-1111-1111です|カード番号は[card]です",
        "５５５５５５５５５５５５４４４４|[card]",
        "Amex 378282246310005 here|Amex [card] here",
        "3782 822463 10005|[card]",
        "3056 930902 5904|[card]",
        "3056 9309 0259 04|[card]",
        "JCB 3530 1113 3330 0000|JCB [card]",
        "6222 0212 3456 7890 128|[card]",
        "4 1 1 1 1 1 1 1 1 1 1 1 1 1 1 1|[card]",
    })
    void aCardNumberIsLikely(String text, String masked) {
        assertLikely(text, masked);
        assertThat(redaction.redact(text, Likelihood.LIKELY).found()).containsExactly(Kind.CARD);
    }

    /** In other groups it is only possibly one, and one of groups of 3 digits or fewer is a list. */
    @Test
    void aCardNumberInOtherGroupsIsOnlyHidden() {
        for (String text : List.of("4111-1111 1111-1111", "41111111 11111111", "411111 1111 111111", "3782 8224 631 0005", "6222 0212 3456 77772",
                "411 111 111 117 7773")) {
            assertPossible(text, "[number]");
            assertThat(redaction.redact(text, Likelihood.POSSIBLE).found()).containsExactly(Kind.CARD);
        }
        assertNone("411 111 111 111 111 1");
        assertNone("4111/1111 11111111");
        assertNone("9 41111111 11111111 9");
    }

    /** The first digits and the lengths that issuers give out, at the ends of each range and beside them. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "14|30,36,38,39|29,31,35,37,40",
        "15|34,37|33,35,36,38,40",
        "16|40,55,69,3528,3589,2200,2720|39,70,3527,3590,2199,2721",
        "17|60,69|59,70,40",
        "18|60,69|59,70,40",
        "19|40,69|39,70",
        "13|none|40,55,60",
        "20|none|40,55,60",
    })
    void aCardStartsAsItsIssuerGivesItOut(int length, String issued, String notIssued) {
        for (String first : issued.equals("none") ? new String[0] : issued.split(",")) {
            assertLikely("a " + card(first, length), "a [card]");
        }
        for (String first : notIssued.split(",")) {
            assertNone("a " + card(first, length));
        }
        for (String first : issued.equals("none") ? new String[0] : issued.split(",")) {
            String card = card(first, length);
            char last = card.charAt(length - 1);
            assertNone("a " + card.substring(0, length - 1) + (last == '9' ? '0' : (char) (last + 1)));
        }
    }

    /** A number of this length with these first digits that passes the check, filled up with 7s. */
    private static String card(String first, int length) {
        StringBuilder card = new StringBuilder(first).append("7".repeat(length - 1 - first.length())).append('0');
        int sum = 0;
        for (int i = 0; i < length; i++) {
            int digit = (card.charAt(length - 1 - i) - '0') * (1 + i % 2);
            sum += digit > 9 ? digit - 9 : digit;
        }
        card.setCharAt(length - 1, (char) ('0' + (10 - sum % 10) % 10));
        return card.toString();
    }

    /**
     * No digits make an exception: of 3,000 numbers in each form, at random, each is masked, those in the usual groups also
     * when they must be likely ones. A # is any digit, a ? one from 2 to 8.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "090-####-####|[phone]", "080 #### ####|[phone]", "070########|[phone]", "050.####.####|[phone]", "(090)####-####|[phone]",
        "03-?###-####|[phone]", "06 ?### ####|[phone]", "(04)?###-####|[phone]", "(02) ?### ####|[phone]", "03 ?###-####|[phone]",
        "045-###-####|[phone]", "0120-###-###|[phone]", "0120 ### ###|[phone]", "0467-##-####|[phone]", "0912-###-###|[phone]",
        "138-####-####|[phone]", "139 #### ####|[phone]", "415-?0#-####|[phone]", "(212) ?2#-####|[phone]", "1-617-?3#-####|[phone]",
        "+81 90 #### ####|[phone]", "+81-3-?###-####|[phone]", "+86 138 #### ####|[phone]", "+1 415 ?0# ####|[phone]", "+44 20 #### ####|[phone]",
        "81-90-####-####|[phone]", "82 10 #### ####|[phone]", "tel 415?0#####|[phone]", "电话 075?#######|[phone]", "tel ?###-####|[phone]",
        "03?#######|[number]", "0120######|[number]", "138########|[number]", "415?0#####|[number]", "0081 90########|[number]",
        "008190########|[number]", "0755-?###-####|[number]", "0755 ?### ####|[number]", "0755-?#######|[number]", "06 1# ## ## ##|[number]",
        "138## ######|[number]", "415 ?0#####|[number]", "150 #### ####|[number]", "250 ?0# ####|[number]",
    })
    void noNumberIsLeftWhateverItsDigits(String form, String placeholder) {
        Random random = new Random(117);
        Likelihood least = placeholder.equals("[phone]") ? Likelihood.LIKELY : Likelihood.POSSIBLE;
        List<String> left = new ArrayList<>();
        for (int i = 0; i < 3_000; i++) {
            String text = filled(form, random);
            if (redaction.redact(text, least).text().chars().anyMatch(Character::isDigit)) {
                left.add(text);
            }
        }
        assertThat(left).isEmpty();
    }

    /**
     * The numbers of goods, orders and parcels: how many of 2,000 at random are masked although they must be likely a
     * telephone's or a card's, and how many when they may be.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "JAN 49###########|0|0",
        "ISBN 978-4-##-######-#|0|0",
        "variant=4#############|0|0",
        "order 5############|0|0",
        "order ######-########-########|0|0",
        "order 250-#######-#######|0|0",
        "parcel 1##############|0|0",
        "parcel ####-####-####|0|200",
        "parcel ############|0|200",
        "####-####-#### ####-####-####|0|380",
        "注文番号 ##########|0|1400",
        "注文番号 ###########|0|400",
        "###########|20|400",
        "注文番号 ################|0|90",
        "################|90|90",
    })
    void fewNumbersOfGoodsOrdersAndParcelsAreMasked(String form, int mostLikely, int mostPossible) {
        Random random = new Random(117);
        int likely = 0;
        int possible = 0;
        for (int i = 0; i < 2_000; i++) {
            String text = filled(form, random);
            likely += redaction.redact(text, Likelihood.LIKELY).found().isEmpty() ? 0 : 1;
            possible += redaction.redact(text, Likelihood.POSSIBLE).found().isEmpty() ? 0 : 1;
        }
        assertThat(likely).isLessThanOrEqualTo(mostLikely);
        assertThat(possible).isLessThanOrEqualTo(mostPossible);
    }

    /** The form with a digit at random for each # and ?. */
    private static String filled(String form, Random random) {
        StringBuilder text = new StringBuilder(form);
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '#') {
                text.setCharAt(i, (char) ('0' + random.nextInt(10)));
            } else if (text.charAt(i) == '?') {
                text.setCharAt(i, (char) ('2' + random.nextInt(7)));
            }
        }
        return text.toString();
    }

    /**
     * No day of the year, in any of the ways it is written, turns what stands behind it into a number: a time, a parcel's
     * number or an order's.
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
                    if (!redaction.redact(date + " " + each, Likelihood.POSSIBLE).found().isEmpty()) {
                        masked.add(date + " " + each);
                    }
                }
            }
        }
        assertThat(masked).isEmpty();
    }
}
