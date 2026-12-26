package aie.adapters.redactionrules;

import static org.assertj.core.api.Assertions.assertThat;

import aie.ports.RedactionPort.Kind;
import aie.ports.RedactionPort.Likelihood;
import aie.ports.RedactionPort.Redacted;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Which payment card numbers of a text are masked (M3-4-2, point 117). */
class CardsTest {

    private final RuleRedaction redaction = new RuleRedaction();

    private void assertLikely(String text, String masked) {
        for (Likelihood least : Likelihood.values()) {
            assertThat(redaction.redact(text, least)).isEqualTo(new Redacted(masked, Set.of(Kind.CARD)));
        }
    }

    private void assertOnlyHidden(String text, String masked) {
        assertThat(redaction.redact(text, Likelihood.LIKELY)).isEqualTo(new Redacted(text, Set.of()));
        assertThat(redaction.redact(text, Likelihood.POSSIBLE)).isEqualTo(new Redacted(masked, Set.of(Kind.CARD)));
    }

    private void assertNone(String text) {
        assertThat(redaction.redact(text, Likelihood.LIKELY)).isEqualTo(new Redacted(text, Set.of()));
        assertThat(redaction.redact(text, Likelihood.POSSIBLE).found()).as(text).doesNotContain(Kind.CARD);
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
        "カード 4111 1111 11111111|カード [card]",
    })
    void aCardNumberIsLikely(String text, String masked) {
        assertLikely(text, masked);
    }

    /** Whatever stands beside it, such as its expiry date, stays as it was. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "4111 1111 1111 1111 12/27|[card] 12/27",
        "4111-1111-1111-1111 12/27 123|[card] 12/27 123",
        "4111111111111111 1227|[card] 1227",
        "12/27 4111 1111 1111 1111|12/27 [card]",
        "1 4111 1111 1111 1111|1 [card]",
        "注文番号 12 4111 1111 1111 1111|注文番号 12 [card]",
        "3782 822463 10005 12/27|[card] 12/27",
        "4111-1111-1111-1111 5555-5555-5555-4444|[card] [card]",
    })
    void aCardNumberIsFoundWhateverStandsBesideIt(String text, String masked) {
        assertLikely(text, masked);
    }

    /** Whatever people type, or an input method or a copied page leaves, between the groups of a number. */
    @ParameterizedTest
    @ValueSource(strings = {"-", "‐", "\u2011", "–", "—", "―", "−", "－", "ー", "ｰ", "─", "━", "˗", "⁃", "一", "~", "～", "〜", ".", "．", "。", "｡", "・",
        "･", "·", "•", "/", "／", ",", "，", "、", "､", "_", "＿", "=", "＝", "*", "＊", " ", "\u00a0", "\u2009", "\u202f", "\u3000", "\t", "  ", " - ",
        " --- ", "\u200b", "-\u200b"})
    void aCardNumberIsMaskedWhateverStandsBetweenItsDigits(String between) {
        assertLikely("カードは" + String.join(between, "4111", "1111", "1111", "1111") + "です", "カードは[card]です");
    }

    /** In other groups, or behind a word for something else, it is only possibly one. One of groups of 3 digits is a list. */
    @Test
    void aCardNumberInOtherGroupsIsOnlyHidden() {
        for (String text : List.of("4111-1111 1111-1111", "41111111 11111111", "411111 1111 111111", "3782 8224 631 0005", "6222 0212 3456 77772",
                "411 111 111 117 7773")) {
            assertOnlyHidden(text, "[number]");
        }
        assertOnlyHidden("注文番号 4111111111111111", "注文番号 [number]");
        assertOnlyHidden("5F4111 1111 1111 1111", "5F[number]");
        assertOnlyHidden("2026-12-25 4111 11 1111 111111", "2026-12-25 [number]");
        assertOnlyHidden("4111 11 1111 111111 2026-12-25", "[number] 2026-12-25");
        assertNone("411 111 111 111 111 1");
        assertNone("4111/1111 11111111");
        assertNone("9 41111111 11111111 9");
    }

    @ParameterizedTest
    @ValueSource(strings = {"4111 1111 1111 1112", "JAN 4901234567894", "ISBN 978-4-10-123454-0", "IMEI 356938035643809", "variant=43210987654328",
        "1Z12345E0205271688", "0012345678901234", "SF1234567890128", "+4111 1111 1111 1111", "0.4111111111111111"})
    void whatIsNoCardsNumberStaysAsItWas(String text) {
        assertNone(text);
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
            String card = card(first, length);
            assertLikely("a " + card, "a [card]");
            char last = card.charAt(length - 1);
            assertNone("a " + card.substring(0, length - 1) + (last == '9' ? '0' : (char) (last + 1)));
        }
        for (String first : notIssued.split(",")) {
            assertNone("a " + card(first, length));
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
}
