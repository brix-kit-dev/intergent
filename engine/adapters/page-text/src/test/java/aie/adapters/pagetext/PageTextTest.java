package aie.adapters.pagetext;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Point 150: what a page says to its readers, and nothing that they do not see. */
class PageTextTest {

    @Test
    void whatThePageSaysKeepsItsLayout() {
        assertThat(PageText.of("""
                <!DOCTYPE html>
                <html lang="ja"><head><title>営業時間 | しおかぜ商店</title><style>p { color: red }</style></head>
                <body>
                <nav><a href="/">ホーム</a> <a href="/faq">よくある質問</a></nav>
                <h1>営業時間</h1>
                <p>平日は<b>10時</b>から
                   19時まで。<br>水曜日は休みです。</p>
                <h2>祝日</h2>
                <ul><li>元日：休み</li><li>ほかの祝日
                  <ol><li>午前</li><li><p>午後</p></li></ol></li></ul>
                <table><caption>店舗</caption><thead><tr><th>店</th><th>時間</th></tr></thead>
                <tbody><tr><td><p>本店</p></td><td>10時 &ndash; 19時</td></tr><tr><td>駅前店</td><td></td></tr></tbody></table>
                <p>詳しくは<a href="https://shop.example/hours">こちら</a>。</p>
                <pre>A  1
                 B 2</pre>
                </body></html>
                """)).isEqualTo("""
                # 営業時間

                平日は10時から 19時まで。
                水曜日は休みです。

                ## 祝日

                - 元日：休み
                - ほかの祝日
                  1. 午前
                  2. 午後

                店舗
                店 | 時間
                --- | ---
                本店 | 10時 – 19時
                駅前店 |

                詳しくはこちら。

                A  1
                 B 2""");
    }

    @ParameterizedTest
    @ValueSource(strings = {"<script>secret()</script>", "<!-- secret -->", "<div hidden>secret</div>", "<p style='color:red; DISPLAY : none'>secret</p>",
            "<span aria-hidden=true>secret</span>", "<noscript>secret</noscript>", "<template><p>secret</p></template>",
            "<button>secret</button>", "<nav><ul><li>secret</li></ul></nav>", "<select><option>secret</select>",
            "<svg><title>secret</title></svg>", "<iframe src=x>secret</iframe>", "<input value=secret>", "<p title=secret></p>",
            "<div style='visibility:hidden'>secret</div>", "<textarea>secret</textarea>"})
    void whatNoReaderSeesIsLeftOut(String hidden) {
        assertThat(PageText.of("<body><p>Open from 10</p>" + hidden + "<p>to 19</p>")).isEqualTo("Open from 10\n\nto 19");
    }

    @Test
    void onlyTheMainPartOfAPageThatMarksItCounts() {
        assertThat(PageText.of("<header>Shop</header><main><p>Open</p></main><footer>© Shop</footer>")).isEqualTo("Open");
        assertThat(PageText.of("<div>Shop</div><div role='main'>Open</div>")).isEqualTo("Open");
        assertThat(PageText.of("<header>Shop</header><p>Open</p><footer>Call us</footer>")).isEqualTo("Shop\n\nOpen\n\nCall us");
        assertThat(PageText.of("<main><script>fill()</script></main><p>Open</p>")).as("a main part that says nothing").isEqualTo("Open");
    }

    /** Pages laid out in tables hold whole texts in a cell, which stay as they are. */
    @Test
    void aRowThatHoldsMoreThanALineStaysAsItIs() {
        assertThat(PageText.of("<table><tr><td>Menu</td><td><h2>Hours</h2><p>From 10.</p><table><tr><td>Mon</td><td>Tue</td></tr></table>"
                + "</td></tr></table>")).isEqualTo("Menu\n\n## Hours\n\nFrom 10.\n\nMon | Tue");
    }

    /** The line below the header is how pieces of a long table know it (point 167). Only the first row can be one. */
    @Test
    void theHeaderOfATableIsMarked() {
        assertThat(PageText.of("<table><tr><th>Plan</th><th>Price</th></tr><tr><td>Basic</td><td>10</td></tr>"
                + "<tr><th>Pro</th><th>20</th></tr></table><table><tr><th>Day</th><td>Mon</td></tr></table>"))
                .isEqualTo("Plan | Price\n--- | ---\nBasic | 10\nPro | 20\n\nDay | Mon");
        assertThat(PageText.of("<table><thead><tr><td>A</td><td>B</td></tr></thead><tr><td>1</td><td>2</td></tr></table>"))
                .isEqualTo("A | B\n--- | ---\n1 | 2");
        assertThat(PageText.of("<table><tr><th>Hours</th></tr><tr><td>10 to 19</td></tr></table>")).isEqualTo("Hours\n10 to 19");
    }

    /** What is said in the third column must not seem to be in the second. */
    @Test
    void anEmptyCellKeepsItsColumn() {
        assertThat(PageText.of("<table><tr><th></th><th>Basic</th><th>Pro</th></tr><tr><td>Seats</td><td></td><td>5</td></tr>"
                + "<tr><td> </td><td></td><td>10</td></tr><tr><td></td><td> </td><td></td></tr><tr><td>Price</td><td>1</td><td>2</td></tr></table>"))
                .isEqualTo("| | Basic | Pro\n--- | --- | ---\nSeats | | 5\n| | | 10\nPrice | 1 | 2");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '~', textBlock = """
            <ruby>営業<rp>(</rp><rt>えいぎょう</rt><rp>)</rp></ruby>時間~営業時間
            Open&nbsp;&nbsp;now &amp; here~Open now & here
            5 < 7 and 9 > 8~5 < 7 and 9 > 8
            <p>One<p>Two~One\\n\\nTwo
            <img src=a.png alt='営業時間 10時から'><img src=b.png>~営業時間 10時から
            営業\u200B時<wbr>間~営業時間
            Just words.~Just words.
            <ins>New</ins> and <del>old</del>~New and old
            <dl><dt>Hours<dd>10 to 19</dl>~Hours\\n10 to 19
            <ul><li><ul><li>deep</ul></ul>~- - deep
            """)
    void thePageIsReadAsABrowserReadsIt(String html, String text) {
        assertThat(PageText.of(html)).isEqualTo(text.replace("\\n", "\n"));
    }

    /** The database takes neither of these, and a page can name them. */
    @ParameterizedTest
    @ValueSource(strings = {"&#0;", "&#xD800;", "&#x110000;", "\0"})
    void aSignThatIsNoneIsNotPassedOn(String sign) {
        String text = PageText.of("<p>a" + sign + "b</p>");

        assertThat(text).startsWith("a").endsWith("b").doesNotContain("\0");
        assertThat(text.chars().noneMatch(character -> Character.isSurrogate((char) character))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "<p></p>", "<div id=root></div><script src=app.js></script>", "<!-- x -->", "<img src=a.png>", "<ul></ul>"})
    void aPageThatSaysNothingIsEmpty(String html) {
        assertThat(PageText.of(html)).isEmpty();
    }

    /** What anyone can make of a request's 1 MiB is read in time, and without a stack that runs out. */
    @ParameterizedTest
    @ValueSource(strings = {"<b>", "<div>", "<li>", "<table><tr><td>", "<ul><li>", "<p>a", "<i>a</b>", "<td>", "&nbsp;", "<!--", "<a b=c d>",
            "<ol>", "<tr>", "<ruby>", "<h1>", "<br>", "a ", "<pre>", "<select>", "<svg><g>", "<table>", "<button>"})
    void anyMebibyteIsReadInTime(String part) {
        String html = part.repeat((1 << 20) / part.length());

        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(20), () -> PageText.of(html));
    }
}
