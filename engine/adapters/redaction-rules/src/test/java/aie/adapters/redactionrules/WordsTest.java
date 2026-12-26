package aie.adapters.redactionrules;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What the words right before a number say it is (point 117). */
class WordsTest {

    private static Words.Meaning before(String text) {
        return Words.before(text + "1", text.length());
    }

    /** A few short words and signs may stand between; a word further away, or inside another word, says nothing. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', ignoreLeadingAndTrailingWhitespace = false, value = {
        "My phone number is: |PHONE",
        "phone number is at |PHONE",
        "Tel. No. |PHONE",
        "mobile (|PHONE",
        "ＴＥＬ：|PHONE",
        "携帯の番号は、|PHONE",
        "手机号码是|PHONE",
        "電話1：|PHONE",
        "My card is |CARD",
        "カード番号：|CARD",
        "Call me about order |ELSE",
        "My order number is |ELSE",
        "確認番号は|ELSE",
        "パスコード:|ELSE",
        "取货码 |ELSE",
        "1Z12345E|CODE",
        "5F|CODE",
        "5ABC|CODE",
        "ABC|UNKNOWN",
        "5ABCD|UNKNOWN",
        "hotel |UNKNOWN",
        "iPhone |UNKNOWN",
        "phone number is at me |UNKNOWN",
        "電話::: |PHONE",
        "電話:::: |UNKNOWN",
        "この番号は|UNKNOWN",
        "我的号码是|UNKNOWN",
        "|UNKNOWN",
    })
    void theWordRightBeforeANumberSaysWhatItIs(String text, Words.Meaning meaning) {
        assertThat(before(text == null ? "" : text)).isEqualTo(meaning);
    }

    /** A form shows the word on the line before its number. */
    @Test
    void theWordMayStandOnTheLineBefore() {
        assertThat(before("電話番号\n")).isEqualTo(Words.Meaning.PHONE);
        assertThat(before("Order\r\n")).isEqualTo(Words.Meaning.ELSE);
    }

    @Test
    void eachWordIsKnown() {
        assertKnown(Words.Meaning.PHONE, "tel,telephone,phone,cellphone,cell,mobile,mob,fax,call,text,sms,ring,dial,contact,whatsapp,wechat,wx,vx,"
                + "my number,our number,reach me,reach us,電話,携帯,スマホ,ファックス,連絡先,电话,手机,手機,座机,固话,传真,联系方式,微信,☎,📞,📱,℡,"
                + "phone number,phone no,phone num,phone id,電話番号,电话号码,電話號碼,电话号,電話號,电话码,電話碼,電話コード,"
                + "phone is,call at,call on,call me,call us,text to,電話の,電話は,電話が,電話に,電話を,電話へ,电话是,电话为,電話為");
        assertKnown(Words.Meaning.CARD, "card,visa,mastercard,jcb,amex,カード,卡,クレジット,信用卡");
        assertKnown(Words.Meaning.ELSE, "order,booking,reservation,confirmation,ticket,invoice,receipt,tracking,parcel,package,member,membership,"
                + "customer,account,case,reference,ref,item,part,model,serial,code,sku,jan,isbn,imei,注文,予約,会員,伝票,追跡,書留,記録,受付,品番,型番,"
                + "口座,店番,銀行,支店,订单,訂單,单号,编号,快递,会员,账户,银行");
    }

    private static void assertKnown(Words.Meaning meaning, String words) {
        for (String word : words.split(",")) {
            assertThat(before(word + " ")).as(word).isEqualTo(meaning);
            assertThat(before(word.toUpperCase(Locale.ROOT) + "：")).as(word).isEqualTo(meaning);
        }
    }
}
