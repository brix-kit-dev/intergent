package aie.adapters.redactionrules;

/**
 * What the words before a number say it is, in the languages the engine's visitors write (point 117), as the hotwords of
 * Google's Sensitive Data Protection and the context words of Microsoft's Presidio do. Many numbers look like any other: an
 * American one of 10 digits with nothing between them like an order's, an order's of 11 digits like a Chinese mobile one.
 * The words move a number between likely and possible. So where a word is missing here, a number of 10 digits or more
 * that the library finds is still hidden from a model; one of fewer is hidden only behind a word for a telephone.
 */
final class Words {

    /** What a number is, by the words right before it. */
    enum Meaning {
        /** A telephone's. */
        PHONE,
        /** A payment card's. */
        CARD,
        /** Something else's, such as an order's, a member's or an account's. */
        ELSE,
        /** The end of a code of letters and digits, such as a parcel's 1Z12345E0205271688. */
        CODE,
        /** They do not tell. */
        UNKNOWN
    }

    private static final String[] PHONE = ("tel,telephone,phone,cellphone,cell,mobile,mob,fax,call,text,sms,ring,dial,contact,whatsapp,wechat,wx,vx,my number,"
            + "our number,reach me,reach us,電話,携帯,スマホ,ファックス,連絡先,电话,手机,手機,座机,固话,传真,联系方式,微信,☎,📞,📱,℡").split(",");
    private static final String[] CARD = "card,visa,mastercard,jcb,amex,カード,卡,クレジット,信用卡".split(",");
    private static final String[] ELSE = ("order,booking,reservation,confirmation,ticket,invoice,receipt,tracking,parcel,package,member,membership,customer,account,"
            + "case,reference,ref,item,part,model,serial,code,sku,jan,isbn,imei,注文,予約,会員,伝票,追跡,書留,記録,受付,品番,型番,口座,店番,銀行,支店,订单,訂單,单号,"
            + "编号,快递,会员,账户,银行").split(",");
    /** The words for a number: 注文番号 is an order's, by the character before 番号, and この番号 tells nothing. */
    private static final String[] NUMBER = "number,no,num,id,番号,号码,號碼,号,號,码,碼,コード".split(",");
    /** What else may stand between such a word and its number, besides a few spaces and signs. */
    private static final String[] BETWEEN = "is,at,on,me,us,to,の,は,が,に,を,へ,是,为,為".split(",");
    /** How many of those may stand in a row, as in "phone number is" or 携帯の番号は. */
    private static final int MOST_BETWEEN = 3;
    /** The signs that may, and how many of them and of spaces in a row. */
    private static final String SIGNS = ":.,#=()[]+-、・「」『』【】→\n\r";
    private static final int MOST_SIGNS = 4;
    /** The most letters in a row that make a code of the digits on both sides of them. */
    private static final int MOST_LETTERS_IN_A_CODE = 3;

    private Words() {
    }

    /** What the words before this place in the text say. It looks at a few characters only, however long the text is. */
    static Meaning before(String text, int place) {
        int end = place;
        boolean named = false;
        for (int between = 0; between <= MOST_BETWEEN; between++) {
            end = withoutSigns(text, end);
            if (lengthOfOneBefore(text, end, PHONE) > 0) {
                return Meaning.PHONE;
            }
            if (lengthOfOneBefore(text, end, CARD) > 0) {
                return Meaning.CARD;
            }
            if (lengthOfOneBefore(text, end, ELSE) > 0 || named && isNoun(text, end)) {
                return Meaning.ELSE;
            }
            int length = lengthOfOneBefore(text, end, NUMBER);
            named = length > 0;
            length = named ? length : lengthOfOneBefore(text, end, BETWEEN);
            if (length == 0) {
                break;
            }
            end -= length;
        }
        return endsACode(text, place) ? Meaning.CODE : Meaning.UNKNOWN;
    }

    /** The place before the signs that stand before this one, and before the one digit of a label such as 電話1: among them. */
    private static int withoutSigns(String text, int place) {
        int end = place;
        for (int signs = 0; signs < MOST_SIGNS && end > 0; signs++) {
            boolean label = signs > 0 && end > 1 && Character.isDigit(text.charAt(end - 1)) && Character.isLetter(text.charAt(end - 2));
            if (!label && !isSign(text.charAt(end - 1))) {
                break;
            }
            end--;
        }
        return end;
    }

    /** Whether the character that ends here is one of a Japanese or a Chinese noun: a kanji or a katakana. */
    private static boolean isNoun(String text, int end) {
        if (end == 0) {
            return false;
        }
        Character.UnicodeScript script = Character.UnicodeScript.of(text.charAt(end - 1));
        return script == Character.UnicodeScript.HAN && text.charAt(end - 1) != '的' || script == Character.UnicodeScript.KATAKANA;
    }

    /** Whether the number ends a code: digits before it, with nothing between but a few Latin letters, not even its own bracket. */
    private static boolean endsACode(String text, int place) {
        if (!Character.isDigit(text.charAt(place))) {
            return false;
        }
        int at = place - 1;
        while (at >= 0 && place - at <= MOST_LETTERS_IN_A_CODE && RuleRedaction.isLatin(text.charAt(at))) {
            at--;
        }
        return at >= 0 && at < place - 1 && Character.isDigit(text.charAt(at));
    }

    /** The length of the word of these that ends here, or 0. A Latin one starts where no other letter stands before it. */
    private static int lengthOfOneBefore(String text, int end, String[] words) {
        for (String word : words) {
            int start = end - word.length();
            if (start >= 0 && isAt(text, start, word)
                    && (start == 0 || !RuleRedaction.isLatin(word.charAt(0)) || !RuleRedaction.isLatin(text.charAt(start - 1)))) {
                return word.length();
            }
        }
        return 0;
    }

    private static boolean isAt(String text, int start, String word) {
        for (int i = word.length() - 1; i >= 0; i--) {
            if (Character.toLowerCase(RuleRedaction.halfWidth(text.charAt(start + i))) != word.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSign(char c) {
        return RuleRedaction.isSpace(c) || RuleRedaction.isUnseen(c) || SIGNS.indexOf(RuleRedaction.halfWidth(c)) >= 0;
    }
}
