package aie.adapters.redactionrules;

import static org.assertj.core.api.Assertions.assertThat;

import aie.ports.RedactionPort.Kind;
import aie.ports.RedactionPort.Likelihood;
import aie.ports.RedactionPort.Redacted;
import com.google.i18n.phonenumbers.PhoneNumberMatch;
import com.google.i18n.phonenumbers.PhoneNumberUtil;
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberFormat;
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberType;
import com.google.i18n.phonenumbers.Phonenumber.PhoneNumber;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Which telephone numbers of a text are masked (point 117). One that is likely a telephone's makes the text personal data. One
 * that may as well be something else's, such as an order's, is only not shown to a model, as [number].
 */
class PhonesTest {

    private static final PhoneNumberUtil LIBRARY = PhoneNumberUtil.getInstance();

    private final RuleRedaction redaction = new RuleRedaction();

    private void assertLikely(String text, String masked) {
        for (Likelihood least : Likelihood.values()) {
            assertThat(redaction.redact(text, least)).as("%s of %s", least, text).isEqualTo(new Redacted(masked, Set.of(Kind.PHONE)));
        }
    }

    private void assertOnlyHidden(String text, String masked) {
        assertThat(redaction.redact(text, Likelihood.LIKELY)).isEqualTo(new Redacted(text, Set.of()));
        assertThat(redaction.redact(text, Likelihood.POSSIBLE)).isEqualTo(new Redacted(masked, Set.of(Kind.PHONE)));
    }

    /** As people write them in Japan, China, the United States, Taiwan, Hong Kong and Britain, and abroad. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Call 090-1234-5678 after six|Call [phone] after six",
        "電話は03-1234-5678です|電話は[phone]です",
        "お届け先は09012345678です|お届け先は[phone]です",
        "090 1234 5678|[phone]",
        "(03) 1234-5678|[phone]",
        "(03) - 1234-5678|[phone]",
        "03（1234）5678|[phone]",
        "（03-1234-5678）|（[phone]）",
        "[+81 90-1234-5678]|[[phone]]",
        "((090)1234-5678)|([phone])",
        "03 12345678|[phone]",
        "045-123-4567|[phone]",
        "0467-12-3456|[phone]",
        "04992-2-0001|[phone]",
        "050-1234-5678|[phone]",
        "０９０ー１２３４ー５６７８|[phone]",
        "٠٩٠١٢٣٤٥٦٧٨|[phone]",
        "0 9 0 1 2 3 4 5 6 7 8|[phone]",
        "0️⃣9️⃣0️⃣1️⃣2️⃣3️⃣4️⃣5️⃣6️⃣7️⃣8️⃣|[phone]️⃣",
        "138 0013 8000|[phone]",
        "138-0013-8000|[phone]",
        "138 5414 5536|[phone]",
        "北京 010-12345678|北京 [phone]",
        "0755-8234-5678|[phone]",
        "张三，13812345678，上海市浦东新区世纪大道100号|张三，[phone]，上海市浦东新区世纪大道100号",
        "(415) 555-0134|[phone]",
        "415-555-0134|[phone]",
        "415.555.0134|[phone]",
        "1-415-555-0134|[phone]",
        "0912-345-678|[phone]",
        "電話 9123 4567|電話 [phone]",
        "07911 123456|[phone]",
        "020 7946 0958|[phone]",
        "+81 90-1234-5678|[phone]",
        "(+81 (0)90-1234-5678)|([phone])",
        "＋86 138 0013 8000|[phone]",
        "Our US office: +1 (415) 555-0134.|Our US office: [phone].",
        "+33612345678|[phone]",
        "81-90-1234-5678|[phone]",
        "0081-90-1234-5678|[phone]",
    })
    void aNumberAsItIsUsuallyWrittenIsLikelyATelephones(String text, String masked) {
        assertLikely(text, masked);
    }

    /** Whatever people type, or an input method or a copied page leaves, between the groups of a number. */
    @ParameterizedTest
    @ValueSource(strings = {"-", "‐", "–", "—", "―", "−", "－", "ー", "ｰ", ".", "．", "/", " ", "\u00a0", "\u2009", "\u3000",
        "  ", " - ", "\u200b-"})
    void aNumberIsMaskedWhateverStandsBetweenItsDigits(String between) {
        assertLikely("電話は" + String.join(between, "090", "1234", "5678") + "です", "電話は[phone]です");
    }

    /** With nothing between its digits, in groups that few write, or as a company's that costs its callers nothing. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "お客様番号は0312345678です|お客様番号は[number]です",
        "番号は15012345678です|番号は[number]です",
        "预算 15000-135000 可以吗|预算 [number] 可以吗",
        "0755123456 か|[number] か",
        "4155550134|[number]",
        "Where is 13812345678?|Where is [number]?",
        "注文番号 15012345678 はいつ届きますか|注文番号 [number] はいつ届きますか",
        "819012345678|[number]",
        "8170-4278-8869|[number]",
        "1380-0138-000|[number]",
        "1 13869253663|[number]",
        "0120-123-456|[number]",
        "0800-123-4567|[number]",
        "0570-064-000|[number]",
        "(900) 234-5678|[number]",
        "400-820-8820|[number]",
        "1-800-555-0199|[number]",
        "(888) 234-5678|[number]",
    })
    void aNumberThatMayAsWellBeSomethingElsesIsOnlyHidden(String text, String masked) {
        assertOnlyHidden(text, masked);
    }

    /** Dates and times, prices, sizes, addresses, and the numbers of goods, orders and parcels. */
    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "2026-12-05 1000-1200",
        "05/12/2026 10:30",
        "2026/12/05 09:05:07",
        "2026-12-26T01:50:09.123456789Z",
        "12/03 1400-1600",
        "12/03、1400-1600",
        "14:03 1002 3456",
        "営業時間 0900-1800 (1200-1300)",
        "生年月日 1985/12/05 1000-1200",
        "¥1,234,567 and 0,5",
        "予算は15000〜100000円です",
        "250・500・1000円",
        "预算10000-15000元之间",
        "サイズは 120 130 140 150 160 がありますか",
        "26 28 30 32 34 36 38 40",
        "22.5 23.0 23.5 24.0 24.5 25.0",
        "35.689487, 139.691706",
        "〒060-0001 1-2-3",
        "〒150-0001 2026/12/05",
        "192.168.10.200, 10.0.19045.3803",
        "お問い合わせ番号 4901-2345-6789",
        "4901-2345-6789 4901-2345-6790",
        "146-52-67890-1",
        "249-8601359-0169284",
        "注文番号 2026-12-03-1234-5678",
        "注文番号 740766-20260107-0401459948",
        "JAN 4901234567894",
        "ISBN 978-4-10-123454-0",
        "IMEI 356938035643809",
        "1Z12345E0205271688",
        "12345678901234567890123",
        "9123 4567",
        "03-333-3333",
        "The years 2026 and 1999",
    })
    void whatIsNoTelephonesNumberStaysAsItWas(String text) {
        for (Likelihood least : Likelihood.values()) {
            assertThat(redaction.redact(text, least)).isEqualTo(new Redacted(text, Set.of()));
        }
    }

    /** What the library would take for a part of the number, and find neither. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "12/25 090-1234-5678|12/25 [phone]",
        "2026-12-25 03 1234 5678|2026-12-25 [phone]",
        "12月25日19時03-1234-5678|12月25日19時[phone]",
        "19:00 090 1234 5678 2名|19:00 [phone] 2名",
        "090-1234-5678 12/25 19:00 2名|[phone] 12/25 19:00 2名",
        "+81 90 1234 5678 12/25|[phone] 12/25",
        "+1 (415) 555-0134 5pm, 2 people|[phone] 5pm, 2 people",
        "渋谷1-2-3 03-1234-5678|渋谷1-2-3 [phone]",
        "渋谷1-2-3-405 03 1234 5678|渋谷1-2-3-405 [phone]",
        "〒150-0001 03-1234-5678|〒150-0001 [phone]",
        "1200円 03 1234 5678|1200円 [phone]",
        "03-1234-5678,1200円|[phone],1200円",
        "03 1234 5678 12,800円|[phone] 12,800円",
        "10:03-1234-5678|10:[phone]",
        "19:00-090-1234-5678|19:00-[phone]",
        "5pm(415)555-0134|5pm[phone]",
        "192.168.1.10 03-1234-5678|192.168.1.10 [phone]",
        "TEL03-1234-5678|TEL[phone]",
        "+090-1234-5678|+[phone]",
        "+81/90/1234/5678|[phone]",
        "電話1:03-1234-5678|電話1:[phone]",
        "1.090-1234-5678|1.[phone]",
        "1. 2. 3. 4. 5. 6. 7. 8. 080.2525.1626|1. 2. 3. 4. 5. 6. 7. 8. [phone]",
        "090-1234-5678 080-1234-5678|[phone] [phone]",
        "03-1234-5678/090-1234-5678|[phone]/[phone]",
        "03-1234-5678・090-1234-5678|[phone]・[phone]",
        "電話・090-1234-5678・2名|電話・[phone]・2名",
        "John\t702 243 6530\t2|John\t[phone]\t2",
        "+81-3-1234-5678 (03)1234-5678|[phone] [phone]",
        "090-1234-5678 12345|[phone] 12345",
        "2026-12-25 03-1234-5678/2|2026-12-25 [phone]/2",
        "(415) 555-0134 1200円|[phone] 1200円",
    })
    void aNumberIsFoundBesideADateATimeAndTheLike(String text, String masked) {
        assertLikely(text, masked);
    }

    /**
     * Whatever the rules take out before the library reads a text, they leave no number that it finds by itself: 3000 numbers at
     * random, with something on either side of each.
     */
    @Test
    void noNumberIsLeftThatTheLibraryFindsByItself() {
        Random random = new Random(117);
        String[] forms = {"090-?###-####", "080 ?### ####", "070?#######", "03-3###-####", "06?#######", "0467-12-####", "138########", "139 #### ####",
            "415?######", "(415) ?##-####", "0912-###-###", "020 7### ####", "+81 90 ?### ####", "+1 415 ?## ####", "+86 138 #### ####"};
        String[] beside = {"電話", "12/25", "2026-12-25", "19:00", "2名", "5pm", "2 people", "渋谷1-2-3", "〒150-0001", "405", "1200円", "¥3,980", "A-12", "No.5",
            "1)", "12", "2026", "注文番号 12345", "192.168.1.1", "4111 1111 1111 1111", "山田", "Tel:", "ext. 12", "-", "+", "0", "「", "→"};
        String[] between = {"", " ", "、", ",", "・", "/", "\t", "　", " - ", "-", "。", ". ", ";", ":", "(", "|", "\u200b", "~", "〜", "—"};
        List<String> left = new ArrayList<>();
        for (int i = 0; i < 3000; i++) {
            String number = filled(forms[random.nextInt(forms.length)], random);
            String text = beside[random.nextInt(beside.length)] + between[random.nextInt(between.length)] + number
                    + between[random.nextInt(between.length)] + beside[random.nextInt(beside.length)];
            if (redaction.redact(text, Likelihood.POSSIBLE).text().contains(number) && isFoundByTheLibrary(number, text)) {
                left.add(text);
            }
        }
        assertThat(left).isEmpty();
    }

    private static boolean isFoundByTheLibrary(String number, String text) {
        for (String country : List.of("JP", "US", "CN", "TW", "HK", "GB")) {
            for (PhoneNumberMatch match : LIBRARY.findNumbers(text, country)) {
                if (match.rawString().replaceAll("[^0-9]", "").equals(number.replaceAll("[^0-9]", ""))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Behind a word for a telephone, a number is likely one however it is written; behind one for something else, only possibly. */
    @Test
    void theWordsBeforeANumberSayWhatItIs() {
        assertLikely("Call me at 4155550134", "Call me at [phone]");
        assertLikely("電話番号\n0312345678", "電話番号\n[phone]");
        assertLikely("手机号码是15012345678", "手机号码是[phone]");
        assertLikely("電話 23456789", "電話 [phone]");
        assertLikely("カード 090-1234-5678", "カード [phone]");
        assertLikely("注文番号 12345 090-1234-5678", "注文番号 12345 [phone]");
        assertLikely("注文番号 +819012345678", "注文番号 [phone]");
        assertOnlyHidden("注文番号 090-1234-5678", "注文番号 [number]");
        assertOnlyHidden("5F03-1234-5678", "5F[number]");
        assertOnlyHidden("電話 0120-123-456", "電話 [number]");
    }

    /**
     * Every country's numbers are found behind a plus sign, with a date before them and a count behind them, and those of
     * the six countries also as they are written at home.
     */
    @Test
    void everyCountrysNumbersAreFound() {
        List<String> left = new ArrayList<>();
        for (String country : LIBRARY.getSupportedRegions()) {
            for (PhoneNumberType type : List.of(PhoneNumberType.MOBILE, PhoneNumberType.FIXED_LINE)) {
                PhoneNumber example = LIBRARY.getExampleNumberForType(country, type);
                if (example == null) {
                    continue;
                }
                List<PhoneNumberFormat> forms = new ArrayList<>(List.of(PhoneNumberFormat.INTERNATIONAL, PhoneNumberFormat.E164));
                if (Set.of("JP", "US", "CN", "TW", "GB").contains(country)) {
                    forms.add(PhoneNumberFormat.NATIONAL);
                }
                for (PhoneNumberFormat form : forms) {
                    String number = LIBRARY.format(example, form);
                    if (number.chars().filter(Character::isDigit).count() >= 8
                            && !redaction.redact("12/25 19:00 " + number + " 2名", Likelihood.LIKELY).text().equals("12/25 19:00 [phone] 2名")) {
                        left.add(country + " " + number);
                    }
                }
            }
        }
        assertThat(left).isEmpty();
    }

    /** None is left for its digits, or for what stands beside it: 200 at random in each form. A ? is a digit from 2 to 8. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "090-?###-####|LIKELY", "080 ?### ####|LIKELY", "070?#######|LIKELY", "(090)?###-####|LIKELY", "03-3###-####|LIKELY", "06-6### ####|LIKELY",
        "138-####-####|LIKELY", "139 #### ####|LIKELY", "+81 90 ?### ####|LIKELY", "+81-3-3###-####|LIKELY", "+86 138 #### ####|LIKELY",
        "+8190?#######|LIKELY", "0912-###-###|LIKELY", "033#######|POSSIBLE", "138########|POSSIBLE",
    })
    void noNumberIsLeftWhateverItsDigitsAndNeighbours(String form, Likelihood least) {
        Random random = new Random(117);
        List<String> before = List.of("", "電話は", "12/25 ", "2026-12-25 ", "19:00 ", "渋谷1-2-3 ", "2名、", "(");
        List<String> behind = List.of("", "です", " 12/25", " 19:00", " 2名", "、3人", ")", " 5pm", " 18:00-20:00");
        List<String> left = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            String number = filled(form, random);
            String first = before.get(random.nextInt(before.size()));
            String last = behind.get(random.nextInt(behind.size()));
            String placeholder = least == Likelihood.LIKELY ? "[phone]" : "[number]";
            if (!redaction.redact(first + number + last, least).text().replace("[phone]", placeholder).equals(first + placeholder + last)) {
                left.add(first + number + last);
            }
        }
        assertThat(left).isEmpty();
    }

    /**
     * The numbers of goods, orders and parcels never make a text personal data. How many of 300 at random are hidden at most:
     * two in three of 10 digits are someone's in North America.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "JAN 49###########|0",
        "ISBN 978-4-##-######-#|0",
        "order 250-#######-#######|0",
        "order ######-########-########|0",
        "parcel ####-####-####|30",
        "parcel ############|30",
        "注文番号 ###########|80",
        "注文番号 ##########|220",
    })
    void theNumbersOfGoodsOrdersAndParcelsAreAtMostHidden(String form, int mostHidden) {
        Random random = new Random(117);
        int hidden = 0;
        for (int i = 0; i < 300; i++) {
            String text = filled(form, random);
            assertThat(redaction.redact(text, Likelihood.LIKELY).found()).as(text).isEmpty();
            hidden += redaction.redact(text, Likelihood.POSSIBLE).found().isEmpty() ? 0 : 1;
        }
        assertThat(hidden).isLessThanOrEqualTo(mostHidden);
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

    /** No day of the year makes the hours, the parcel or the price behind it a telephone's number, in any way it is written. */
    @Test
    void noDateMakesWhatStandsBehindItATelephonesNumber() {
        List<String> masked = new ArrayList<>();
        for (LocalDate day = LocalDate.of(2026, 1, 1); day.getYear() == 2026; day = day.plusDays(1)) {
            for (String form : List.of("MM/dd", "M/d", "yyyy/MM/dd", "yyyy-MM-dd", "yyyy.MM.dd", "dd/MM/yyyy", "MM/dd HH:mm")) {
                String date = day.atTime(day.getDayOfYear() % 24, day.getDayOfYear() % 60).format(DateTimeFormatter.ofPattern(form));
                for (String behind : List.of("1000-1300", "10:30-12:00", "7610-0986-6757", "10023456", "¥12,800", "250-1234567-1234567")) {
                    if (redaction.redact(date + " " + behind, Likelihood.POSSIBLE).text().contains("[phone]")) {
                        masked.add(date + " " + behind);
                    }
                }
            }
        }
        assertThat(masked).isEmpty();
    }

    /**
     * Point 100: the library reads 500 digits at most of the texts that are masked together, those of the last ones first. What
     * it does not read is hidden from a model when it is as long as a number with its area code; sizes are not.
     */
    @Test
    void aNumberBehindManyOthersIsHiddenToo() {
        String text = "090-1234-5678、".repeat(45) + "12/25 19:00 070-1234-5678、¥12,800、120 130 140";

        assertThat(redaction.redact(text, Likelihood.POSSIBLE).text())
                .isEqualTo("[phone]、".repeat(45) + "12/25 19:00 [number]、¥12,800、120 130 140");
        assertThat(redaction.redact(text, Likelihood.LIKELY).text())
                .isEqualTo("[phone]、".repeat(45) + "12/25 19:00 070-1234-5678、¥12,800、120 130 140");
        assertThat(redaction.redact(List.of("電話 090-1234-5678", text, "電話 9123 4567"), Likelihood.POSSIBLE)).extracting(Redacted::text)
                .containsExactly("電話 [number]", "[phone]、".repeat(44) + "[number]、12/25 19:00 [number]、¥12,800、120 130 140",
                        "電話 [phone]");
    }
}
