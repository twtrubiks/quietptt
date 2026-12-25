package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.terminal.ColorSpan
import com.twtrubiks.quietptt.core.terminal.Keys
import com.twtrubiks.quietptt.core.terminal.Screen
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * 太長的行被 PTT 折成好幾列的文章（[LineWrap]）：一頁露出的行比列少、「第 y/y 頁」不一定到底。
 * 對著照 pmore 原始碼寫的閱讀器（[Pmore]）讀，一行都不能漏、不能重複、順序要對。
 */
class LongLineTest {
    private val connections = FakeConnections()

    @After
    fun close() = connections.close()

    @Test
    fun wrappedRowsAreOneLineAndNothingIsLost() {
        val reader = Pmore(ARTICLE)
        val first = reader.page()
        // 第一頁 23 列：分隔線一列、兩行各折成兩列，所以只露出 20 行（進度列寫「第 01~20 行」）
        assertEquals(setOf(8, 11), first.continued)
        assertEquals(1 to 20, first.progress.firstLine to first.progress.lastLine)
        val text = ArticleText.EMPTY + first
        assertEquals(ARTICLE.take(20), text.withoutSeparator())
        assertEquals((1..20).toList(), text.numbers.distinct())
        // 整篇：折開的接回一行，跟檔案一樣
        val whole = read(reader)
        assertTrue(whole.complete)
        assertEquals(ARTICLE, whole.withoutSeparator())
        assertEquals(ARTICLE.size, whole.end)
    }

    @Test
    fun theLastPageIsOneHundredPercentNotTheLastPageNumber() {
        // 結尾有長行：頁數已經是最後一頁了，下面還有幾行沒露出來
        val reader = Pmore(LONG_ENDING)
        reader.press(Keys.END)
        val page = reader.page()
        assertEquals(page.progress.pages, page.progress.page)
        assertTrue("${page.progress}", page.progress.percent < 100)
        assertFalse(page.progress.isLast)
        assertEquals(LONG_ENDING, read(Pmore(LONG_ENDING)).withoutSeparator())
    }

    @Test
    fun aLineCutByTheBottomOfThePageIsLeftForTheNextPage() {
        // 第 22 行折成三列，第一頁只露出第一列：不算讀到，下一頁從它開始
        val file = HEADER + List(18) { "第 ${it + 4} 行" } + "長".repeat(100) + List(30) { "後面第 ${it + 23} 行" }
        val reader = Pmore(file)
        val first = reader.page()
        assertEquals(21, first.progress.lastLine)
        reader.press(Keys.PAGE_DOWN)
        val next = reader.page()
        assertEquals(22, next.progress.firstLine)
        assertEquals("長".repeat(100), (ArticleText.EMPTY + first + next).lines[22])
        // 推文剛好也是 78 欄寬：不會折，照樣算讀到了
        val pushes = HEADER + List(60) { push("user$it", "第 $it 則") }
        assertEquals(22, Pmore(pushes).page().progress.lastLine)
    }

    @Test
    fun spacesAndColorsSurviveTheWrap() {
        // 英文斷在空白上：畫面上看不到列尾的空白，接回去要補；接下來的列顏色跟著往後挪
        val words = "abcde ".repeat(30).trimEnd()
        val page = Pmore(HEADER + "" + words + "結束").page()
        assertEquals(words, (ArticleText.EMPTY + page).lines[5])
        val span = ColorSpan(0, 3, fg = 1, bg = 0, bold = true)
        val colored = page.copy(colors = page.body.indices.map { if (it == 6) listOf(span) else emptyList() })
        assertEquals(listOf(span.copy(start = 78, end = 81)), (ArticleText.EMPTY + colored).colors[5])
    }

    @Test
    fun aWarningInTheFooterStillCountsTheWrappedRows() {
        // 第 1 頁的行號被警告蓋住：照寬度認折行，下一頁接得上
        val reader = Pmore(ARTICLE)
        val rows = reader.screen().lines().dropLast(1) + "  瀏覽 第 1/3 頁 ( 30%)  ▲此頁內容含移位碼,可能會顯示偽造的系統訊息  (←)離開"
        val first = ScreenParser.parse(Screen.of(rows.joinToString("\n"))) as Page.ArticleView
        assertEquals(1 to 20, first.progress.firstLine to first.progress.lastLine)
        reader.press(Keys.PAGE_DOWN)
        assertEquals(ARTICLE.take(41), (ArticleText.EMPTY + first + reader.page()).withoutSeparator().take(41))
    }

    /** 好幾行都寫滿 78 欄、只有一行真的折了：照前後的樣子挑，每一行都跟檔案一樣。 */
    @Test
    fun theWrappedRowIsPickedByWhatIsAroundIt() {
        val full = "寫到剛好滿的一行".repeat(5).take(39)
        // 自己斷行的人：多寫兩個字的那行折下來一小截，夾在段落中間
        val brokenByHand = HEADER + listOf("", full, full, full + "多了兩", full, full, "寫完了。", "") + List(30) { "後面第 $it 行" }
        assertEquals(brokenByHand, read(Pmore(brokenByHand)).withoutSeparator())
        // 整段寫成一行的人：折完就是空行
        val paragraphs = HEADER + listOf("", full, "這行是另外一行，不是上面折下來的", "這行也是", "", full + "這一段是整段寫成一行的，折完就結束了", "") + List(30) { "後面第 $it 行" }
        assertEquals(paragraphs, read(Pmore(paragraphs)).withoutSeparator())
        // 網址從中間斷開
        val link = "https://example.com/" + "abcdefghij".repeat(9)
        val links = HEADER + listOf("", full, "另外一行，寫得比較長一點，不過後面還有字", "", link, "圖說") + List(30) { "後面第 $it 行" }
        assertEquals(links, read(Pmore(links)).withoutSeparator())
    }

    /** 文章結尾有空行：最後一頁下面空的列分不出是空行還是沒有東西，跟上一頁重疊的部分對得出來。 */
    @Test
    fun blankLinesAtTheEndDoNotShiftTheLineNumbers() {
        val file = HEADER + List(30) { "本文第 ${it + 4} 行" } + listOf("很長".repeat(50), "中間", "也很長".repeat(20) + "。", "最後一行", "", "", "")
        val text = read(Pmore(file))
        assertTrue(text.complete)
        assertEquals(file, text.withoutSeparator())
        // 先跳到底、再從頭讀下來
        val end = Pmore(file).apply { repeat(3) { press(Keys.END); press(Keys.PAGE_DOWN) } }.page()
        assertTrue("${end.progress}", end.progress.isLast)
        var filled = ArticleText.EMPTY + end
        val reader = Pmore(file)
        repeat(5) { filled += reader.page(); reader.press(Keys.PAGE_DOWN) }
        assertTrue(filled.complete)
        assertEquals(file, filled.withoutSeparator())
    }

    /** 讀完之後又從中間某一行重讀一頁（跳到某一行、檢查新推文）：文章沒改的話一行都不少。 */
    @Test
    fun readingAPageAgainFromAnyLineLosesNothing() {
        for (seed in 0 until 60) {
            val file = if (seed == 0) ARTICLE else randomArticle(Random(seed), lines = 80)
            val text = read(Pmore(file))
            val reader = Pmore(file)
            for (line in 1..file.size) {
                reader.press(":$line\r")
                val again = text + reader.page()
                assertEquals("$seed 第 $line 行", text.lines.joinToString("").filter { it != ' ' }, again.lines.joinToString("").filter { it != ' ' })
                assertEquals("$seed 第 $line 行", file.size, again.end)
                assertTrue("$seed 第 $line 行", again.complete)
            }
        }
    }

    /** 亂數排的文章：長行、剛好 77～80 欄的行、引言、空行、圖、推文混在一起，每一篇的字都要一個不少、照順序。 */
    @Test
    fun randomArticlesAreReadWithoutLosingAnything() {
        repeat(3_000) { seed ->
            val file = randomArticle(Random(seed))
            val text = read(Pmore(file))
            assertTrue("$seed", text.complete)
            assertEquals("$seed", file.size, text.end)
            assertEquals("$seed", file.joinToString("").filter { it != ' ' }, text.withoutSeparator().joinToString("").filter { it != ' ' })
            // 「檢查新推文」重讀第一頁：文章沒改的話併進去一個字都不變（App 靠這個知道本文沒改）
            assertEquals("$seed", text, text + Pmore(file).page())
        }
    }

    /** App 的讀法：先到底、再從上面或下面補中間缺的，跟一頁一頁翻的一樣不漏。 */
    @Test
    fun jumpingToTheEndAndFillingTheGapLosesNothing() = runBlocking {
        for (seed in 0 until 12) {
            val file = if (seed == 0) LONG_ENDING else randomArticle(Random(seed), lines = 90)
            val session = connections.connect(Pmore.ptt(Fixtures.text("article-list")) { file })
            val ref = ArticleRef.Numbered(153909)
            var text = ArticleText.EMPTY + withTimeout(TIMEOUT_MS) { session.openArticle("MobileComm", ref) }
            val end = withTimeout(TIMEOUT_MS) { session.articleEnd("MobileComm", ref) }
            assertTrue("$seed ${end.progress}", end.progress.isLast)
            text += end
            var rounds = 0
            while (!text.complete) {
                val gap = text.gaps.first()
                val line = if (rounds % 2 == 0) gap.first else maxOf(gap.first, gap.last - Session.PAGE_LINES)
                val next = text + withTimeout(TIMEOUT_MS) { session.articlePage("MobileComm", ref, line = line) }
                assertTrue("$seed 第 $line 行：沒有讀到新的", next != text && ++rounds < 40)
                text = next
            }
            assertEquals("$seed", file.size, text.end)
            assertEquals("$seed", file.joinToString("").filter { it != ' ' }, text.withoutSeparator().joinToString("").filter { it != ' ' })
            // 整篇一次讀完（複製全文、AI 摘要）也一樣
            val whole = withTimeout(TIMEOUT_MS) { session.wholeArticle("MobileComm", ref) }
            assertTrue("$seed", whole.complete)
            assertEquals("$seed", file.joinToString("").filter { it != ' ' }, whole.withoutSeparator().joinToString("").filter { it != ' ' })
        }
    }

    private fun Pmore.page() = ScreenParser.parse(Screen.of(screen())) as Page.ArticleView

    /** 一頁一頁 PgDn 讀到底。 */
    private fun read(reader: Pmore): ArticleText {
        var text = ArticleText.EMPTY + reader.page()
        repeat(200) {
            if (text.complete) return text
            reader.press(Keys.PAGE_DOWN)
            text += reader.page()
        }
        return text
    }

    /** 檔案裡的行：拿掉標頭下面那條分隔線（跟第 3 行同號的那列）。 */
    private fun ArticleText.withoutSeparator() = lines.filterIndexed { i, _ -> i == 0 || numbers[i] != numbers[i - 1] }.map { it.trimEnd() }

    private companion object {
        const val TIMEOUT_MS = 20_000L
        val HEADER = listOf(" 作者  someone (某人)                                         看板  Test", " 標題  [測試] 很長的行", " 時間  Fri Sep 10 18:48:46 2021")

        /** 推文一列：時間從第 67 欄起，整列 78 欄（[ArticleText.items]）。 */
        fun push(user: String, text: String): String = "推 $user: $text".let { it + " ".repeat(67 - widthOf(it)) } + "12/19 12:09"

        /** 前面兩行引言各折成兩列，後面接推文。 */
        val ARTICLE = HEADER + listOf(
            "", "※ 引述《someone (某人)》之銘言：", ": 短的一行",
            ": " + "引言很長".repeat(12), ": https://example.com/a.jpg", ": " + "引言更長一點".repeat(12) + "。", "",
        ) + List(40) { "本文第 ${it + 11} 行" } + listOf("--", "※ 發信站: 批踢踢實業坊(ptt.cc)") + List(20) { push("user$it", "第 $it 則") }

        /** 結尾那頁有三行長的。 */
        val LONG_ENDING = HEADER + List(50) { "本文第 ${it + 4} 行" } + List(3) { "結尾的長行$it" + "很長".repeat(50) } +
            listOf("--", "※ 發信站: 批踢踢實業坊(ptt.cc)") + List(6) { push("user$it", "第 $it 則") }

        /** Big5 有的字（假 PTT 用 Big5 送，沒有的字會變成「?」）。 */
        const val CHINESE = "天地玄黃宇宙洪荒日月盈昃辰宿列張寒來暑往秋收冬藏閏餘成歲律呂調陽雲騰致雨露結為霜，。「」？！"

        fun randomArticle(random: Random, lines: Int = random.nextInt(1, 150)): List<String> {
            fun chinese(columns: Int) = String(CharArray(columns / 2) { CHINESE.random(random) }) + if (columns % 2 == 1) "x" else ""
            fun english(columns: Int) = String(CharArray(columns) { if (it % 7 == 6 && it < columns - 1) ' ' else 'a' + random.nextInt(26) })
            val body = List(lines) {
                when (random.nextInt(12)) {
                    0 -> ""
                    1 -> chinese(random.nextInt(81, 600))
                    2 -> english(random.nextInt(81, 400))
                    3 -> ": " + chinese(random.nextInt(70, 120))
                    4 -> chinese(random.nextInt(76, 83))
                    5 -> "─".repeat(39)
                    6 -> "a" + chinese(random.nextInt(81, 300))
                    else -> chinese(random.nextInt(2, 60))
                }
            }
            return HEADER + body + "--" + "※ 發信站: 批踢踢實業坊(ptt.cc)" + List(random.nextInt(0, 60)) { push("user$it", chinese(random.nextInt(2, 40))) }
        }
    }
}
