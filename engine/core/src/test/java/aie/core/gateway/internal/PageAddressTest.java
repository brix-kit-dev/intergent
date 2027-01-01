package aie.core.gateway.internal;

import static org.assertj.core.api.Assertions.assertThat;

import aie.core.trust.api.CheckMode;
import aie.core.trust.api.Checks;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Which numbers and email addresses are found in an address is in AnswersTest, with the rules that find them. */
class PageAddressTest {

    @Test
    void anAddressIsReadAsItIsMeant() {
        assertThat(PageAddress.readings("/hours")).containsExactly("/hours");
        assertThat(PageAddress.readings("/b?c=1+2%2B3")).containsExactly("/b?c=1+2+3", "/b?c=1 2+3", "/b?c=1 2 3");
        assertThat(PageAddress.readings("/b?c=a%2540d")).containsExactly("/b?c=a@d", "/b?c=a%40d");
        assertThat(PageAddress.readings("/phone_noHome/1/2?contact_id=3")).containsExactly("/phone_noHome/1/2?contact_id=3",
                "/phone no Home 1/2?contact_id=3");
    }

    /** What is no character is left as it is, and what stands beside it is read all the same. */
    @Test
    void whatIsNotEncodedStaysAsItIs() {
        assertThat(PageAddress.readings("/100%/%zz/%")).contains("/100%/%zz/%");
        assertThat(PageAddress.readings("/100%?a=%40$1\\")).contains("/100%?a=@$1\\");
        assertThat(PageAddress.readings("/%FF%E5%96")).allMatch(reading -> !reading.isEmpty());
    }

    /** A text in Japanese has some thousand digits of its own once it is encoded, and none is meant. */
    @Test
    void anAddressOfTooManyDigitsIsNotRead() {
        List<String> read = new ArrayList<>();
        Checks checks = new Checks() {
            @Override
            public Input input(String task, String text) {
                throw new UnsupportedOperationException();
            }

            @Override
            public String masked(String text) {
                read.add(text);
                return text;
            }

            @Override
            public Output output(String task, CheckMode mode, String instructions) {
                throw new UnsupportedOperationException();
            }
        };

        assertThat(PageAddress.holdsPersonalData("/" + "%E5%96%B6".repeat(200), checks)).isFalse();
        assertThat(PageAddress.holdsPersonalData("/" + "1".repeat(200), checks)).isFalse();
        assertThat(read).containsExactly("/" + "営".repeat(200), "/" + "1".repeat(200));
        assertThat(PageAddress.holdsPersonalData("/" + "%2531".repeat(201), checks)).isTrue();
        assertThat(read).containsExactly("/" + "営".repeat(200), "/" + "1".repeat(200));
    }
}
