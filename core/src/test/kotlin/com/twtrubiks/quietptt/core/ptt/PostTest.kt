package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.terminal.Keys
import com.twtrubiks.quietptt.core.terminal.Screen
import com.twtrubiks.quietptt.core.transport.FakePtt
import com.twtrubiks.quietptt.core.transport.FakePtt.Companion.replaceRow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 發文：表單、編輯器、存檔提示的辨識，以及 `Session.post` 送了什麼鍵。
 * 畫面照 pttbbs `do_general`／`edit.c` 原始碼排的（真機畫面在 `RealActionScreensTest`）；真機不一樣時以真機為準改 fixture 與 `ScreenParser`。
 */
class PostTest {
    private val connections = FakeConnections()

    @After
    fun tearDown() {
        connections.close()
    }

    @Test
    fun postFormListsTheCategories() {
        val page = ScreenParser.parse(Screen.of(POST_FORM))
        assertTrue("$page", page is Page.PostForm)
        page as Page.PostForm
        assertEquals("Gossiping", page.board)
        assertEquals(listOf("問卦", "新聞", "爆卦", "公告", "協尋"), page.categories)
        assertFalse(page.titleAsked)
        assertTrue((ScreenParser.parse(Screen.of(TITLE_PROMPT)) as Page.PostForm).titleAsked)
    }

    @Test
    fun editorAndSavePromptsAreRecognized() {
        val editor = ScreenParser.parse(Screen.of(EDITOR))
        assertTrue("$editor", editor is Page.Editor && editor.insertMode && !editor.indentMode)
        val indented = ScreenParser.parse(Screen.of(replaceRow(EDITOR, 23, EDITOR_STATUS.replace("│aipr║", "│aIpr║"))))
        assertTrue("$indented", indented is Page.Editor && indented.indentMode)
        // 第四格是格式（pttbbs `edit_msg`）：「m」是 BBS，「M」是 Markdown（左邊的標籤也換成「編輯 Markdown」）
        val bbs = EDITOR_STATUS.replace("│aipr║  1:  1", "│aipm║ 12:  7")
        val markdown = bbs.replace("編輯文章", "編輯 Markdown").replace("│aipm║", "│aipM║")
        for (status in listOf(bbs, markdown)) {
            val page = ScreenParser.parse(Screen.of(replaceRow(EDITOR, 23, status)))
            assertTrue("$status: $page", page is Page.Editor && page.insertMode && !page.indentMode && page.line == 12 && page.column == 7)
        }
        assertTrue(ScreenParser.parse(Screen.of(SAVE_PROMPT)) is Page.SavePrompt)
        assertTrue(ScreenParser.parse(Screen.of(SIGNATURE_PROMPT)) is Page.SignaturePrompt)
        assertTrue(ScreenParser.parse(Screen.of(ANONYMOUS_PROMPT)) is Page.AnonymousPrompt)
        assertTrue(ScreenParser.parse(Screen.of(CONFIRM_PROMPT)) is Page.ConfirmPrompt)
    }

    @Test
    fun postOptionsOpensTheFormThenCancelsIt() = runBlocking {
        val ptt = gossiping()
        val session = connections.connect(ptt)
        val options = withTimeout(TEST_TIMEOUT_MS) { session.postOptions("Gossiping") }
        assertEquals(listOf("問卦", "新聞", "爆卦", "公告", "協尋"), options.categories)
        // Ctrl-P、種類不選、標題空白（pttbbs：標題空的就取消）
        assertEquals(listOf(Keys.ctrl('P'), "\r", "\r"), ptt.received)
    }

    @Test
    fun postTypesCategoryTitleBodyThenSaves() = runBlocking {
        val ptt = gossiping()
        val session = connections.connect(ptt)
        val list = withTimeout(TEST_TIMEOUT_MS) {
            session.post("Gossiping", NewPost(category = 0, title = "有沒有安靜的八卦", body = "安安\n\n大家好", signature = '2'))
        }
        assertTrue(list.isBoard("Gossiping"))
        assertEquals(
            listOf(Keys.ctrl('P'), "1\r", "有沒有安靜的八卦\r", "安安\r\r大家好", Keys.ctrl('X'), "s\r", "2\r", "\r"),
            ptt.received,
        )
    }

    @Test
    fun postClearsTheBoardTemplateBeforeTyping() = runBlocking {
        // 板主設了發文範本：編輯器一開就有字，先 Ctrl-Y 刪光才打內文
        val ptt = gossiping(template = true)
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.post("Gossiping", NewPost(category = 0, title = "有範本", body = "安安")) }
        assertEquals(
            listOf(Keys.ctrl('P'), "1\r", "有範本\r", Keys.ctrl('Y').repeat(23), "安安", Keys.ctrl('X'), "s\r", "0\r", "\r"),
            ptt.received,
        )
    }

    @Test
    fun postAddsTheFooterAfterABlankLine() = runBlocking {
        val ptt = gossiping()
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) {
            session.post("Gossiping", NewPost(category = null, title = "有尾巴", body = "安安\n", footer = "-----\nSent from QuietPTT"))
        }
        assertEquals("安安\r\r-----\rSent from QuietPTT", ptt.received[3])
    }

    @Test
    fun aProblemAfterSavingSaysThePostMayBeOut() = runBlocking {
        // 答了 s 之後停在認不出來的畫面：文章可能已經發出去了，不能當成一般的失敗讓人重試（會發兩篇）
        val ptt = gossiping(strangeAfterSave = true)
        val session = connections.connect(ptt)
        try {
            withTimeout(TEST_TIMEOUT_MS) { session.post("Gossiping", NewPost(category = null, title = "怪怪的", body = "")) }
            fail("認不出存檔之後的畫面不該成功")
        } catch (e: PostUnconfirmedException) {
            assertTrue(e.message!!, e.message!!.contains("可能已經發出去了"))
        }
    }

    @Test
    fun aPostTheContentCheckRefusesIsNotOut() = runBlocking {
        // 存檔被內容檢查擋下、回到編輯器：沒有存，放棄（Ctrl-X、a）回到列表，說 PTT 的原因；不說成「可能已經發出去」
        val ptt = gossiping(refused = true)
        val session = connections.connect(ptt)
        val e = runCatching { withTimeout(TEST_TIMEOUT_MS) { session.post("Gossiping", NewPost(category = null, title = "不給過", body = "")) } }
            .exceptionOrNull()
        assertTrue("$e", e is NotSavedException && e.message!!.contains("內容含有本站禁止的字詞。"))
        assertEquals(listOf(Keys.ctrl('X'), "a\r", "\r"), ptt.received.takeLast(3))
        assertTrue("${session.page}", session.page is Page.ArticleList)
    }

    @Test
    fun noCategoryIsJustEnter() = runBlocking {
        val ptt = gossiping()
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.post("Gossiping", NewPost(category = null, title = "沒分類", body = "")) }
        assertEquals(listOf(Keys.ctrl('P'), "\r", "沒分類\r", Keys.ctrl('X'), "s\r", "0\r", "\r"), ptt.received)
    }

    @Test
    fun notAllowedToPostSaysWhy() = runBlocking {
        val ptt = gossiping(canPost = false)
        val session = connections.connect(ptt)
        try {
            withTimeout(TEST_TIMEOUT_MS) { session.postOptions("Gossiping") }
            fail("不能發文該丟例外")
        } catch (e: RefusedException) {
            // PTT 明白拒絕、不是卡住：App 不給「重新連線」
            assertEquals("無法發文: 您在本看板沒有發表文章權限", e.message)
        }
        // 按掉訊息回到列表
        assertEquals(listOf(Keys.ctrl('P'), "\r"), ptt.received)
    }

    @Test
    fun imageUrlsFollowBePtt() {
        assertEquals("https://i.imgur.com/AbCdEfG.jpg", imageUrl("https://imgur.com/AbCdEfG"))
        assertEquals("https://i.imgur.com/AbCdEfG.jpg", imageUrl("https://i.imgur.com/AbCdEfG"))
        assertEquals("https://i.imgur.com/AbCdEfG.png", imageUrl("https://i.imgur.com/AbCdEfG.png"))
        assertEquals("https://i.imgur.com/AbCdEfG.gif", imageUrl("https://i.imgur.com/AbCdEfG.gifv"))
        assertEquals("https://i.imgur.com/AbCdEfG.gif?1", imageUrl("https://i.imgur.com/AbCdEfG.gifv?1"))
        assertEquals("https://i.imgur.com/AbCdEfG.jpg", imageUrl("https://imgur.dcard.tw/AbCdEfG"))
        assertEquals("https://example.com/a/b.JPG?x=1", imageUrl("https://example.com/a/b.JPG?x=1"))
        // http 換成 https（Android 不准明碼連線；使用者回報 http://i.imgur.com/…jpg 載不出來，同一張 https 可以）
        assertEquals("https://i.imgur.com/AbCdEfG.jpg", imageUrl("http://i.imgur.com/AbCdEfG.jpg"))
        assertEquals("https://i.imgur.com/AbCdEfG.jpg", imageUrl("http://imgur.com/AbCdEfG"))
        assertEquals("https://example.com/a/b.png", imageUrl("HTTP://example.com/a/b.png"))
        assertEquals(null, imageUrl("https://imgur.com/a/AbCdEfG"))
        assertEquals(null, imageUrl("https://imgur.com/gallery/AbCdEfG"))
        assertEquals(null, imageUrl("https://www.ptt.cc/bbs/Gossiping/M.1.A.1.html"))
        assertEquals(null, imageUrl("https://example.com/page.html"))
    }

    @Test
    fun aBallRacingAnyKeyNeverPostsAWrongTitle() {
        val all = connections.everyFrame({ gossiping() }, { it }) { post("Gossiping", NewPost(category = 0, title = "有沒有安靜的八卦", body = "安安", signature = '2')) }
        for (one in all) {
            val titles = one.ptt.received.filter { it.endsWith("八卦\r") }.map { it.removePrefix(Keys.ctrl('Y')).removePrefix("[問卦] ") }
            assertTrue("$one", one.result.isSuccess)
            assertEquals("$one", listOf("有沒有安靜的八卦\r"), titles)
            assertEquals("$one", 1, one.ptt.received.count { it == "s\r" })
        }
    }

    /** 停在 Gossiping 列表的假 PTT：Ctrl-P 進表單、Enter 兩次取消；打了標題進編輯器，Ctrl-X 存檔、問簽名檔、回列表。 */
    private fun gossiping(canPost: Boolean = true, strangeAfterSave: Boolean = false, template: Boolean = false, refused: Boolean = false): FakePtt {
        var at = LIST
        return FakePtt(LIST) { input ->
            Thread.sleep(LAG_MS)
            val next = when {
                at == LIST && input == Keys.ctrl('P') -> if (canPost) POST_FORM else NO_PERMISSION
                at == NO_PERMISSION && input == "\r" -> LIST
                at == POST_FORM && input.endsWith("\r") -> TITLE_PROMPT
                at == TITLE_PROMPT && input == "\r" -> LIST
                at == TITLE_PROMPT && input.endsWith("\r") -> if (template) TEMPLATE_EDITOR else EDITOR
                // 範本只有兩行：Ctrl-Y 按到第二個就刪光了，多按的沒事
                at == TEMPLATE_EDITOR && input.startsWith(Keys.ctrl('Y').repeat(2)) && input.all { it == Keys.ctrl('Y')[0] } -> EDITOR
                at.endsWith(EDITOR_STATUS) && input == Keys.ctrl('X') -> SAVE_PROMPT
                // 打內文：編輯器把字畫上去（哪一列都好，畫面變了就行）
                at.endsWith(EDITOR_STATUS) -> replaceRow(EDITOR, 0, input.replace("\r", " "))
                at == SAVE_PROMPT && input == "s\r" -> if (strangeAfterSave) STRANGE else SIGNATURE_PROMPT
                // 內容檢查不給過（pttbbs `content_check_saved`）：整頁提示、任意鍵，回到編輯器讓人改
                at == SIGNATURE_PROMPT && input.endsWith("\r") -> if (refused) CONTENT_REFUSED else SAVED
                at == CONTENT_REFUSED && input == "\r" -> EDITOR
                at == SAVE_PROMPT && input == "a\r" -> ABORTED
                at == ABORTED && input == "\r" -> LIST
                at == SAVED && input == "\r" -> LIST
                else -> null
            }
            if (next != null) {
                at = next
                show(next)
            }
        }
    }

    private companion object {
        const val LAG_MS = 300L
        const val TEST_TIMEOUT_MS = 10_000L

        val LIST = Fixtures.text("article-list").replace("看板《MobileComm》", "看板《Gossiping》")

        /** 認不出來、也不會再變的畫面。 */
        val STRANGE = (listOf("系統忙碌中") + List(23) { "" }).joinToString("\n")

        /** pttbbs `do_general`：第 19 列「發表文章於【 板名 】 敘述 看板」、第 21 列「種類：」（每個分類 `%4.4s`，也就是兩個中文字）。 */
        val POST_FORM: String = replaceRow(
            replaceRow(List(24) { "" }.joinToString("\n"), 19, "發表文章於【 Gossiping 】 [八卦] 安靜的八卦板 看板"),
            21,
            "種類：1.問卦 2.新聞 3.爆卦 4.公告 5.協尋 (1-5或不選)",
        )
        val TITLE_PROMPT = replaceRow(POST_FORM, 22, "標題：[問卦] ")
        const val EDITOR_STATUS = " 編輯文章  (^Z)說明 (^X)存檔 (^C)色碼 (^V)彩色   ║插入│aipr║  1:  1"

        /** 空的編輯器照真的畫（fixture `post-editor`）：第 0 列空白，檔案結尾之後的每一列一個「~」。 */
        val EDITOR = replaceRow((listOf("") + List(23) { "~" }).joinToString("\n"), 23, EDITOR_STATUS)

        /** 板主設了發文範本：編輯器一開就有那幾行。 */
        val TEMPLATE_EDITOR: String = replaceRow(replaceRow(EDITOR, 0, "※ 八卦板務請到 GossipPicket 檢舉板實名詢問"), 1, "※ (↑看完提醒請刪除ctrl + y)")
        val SAVE_PROMPT: String = replaceRow(
            replaceRow(replaceRow(List(24) { "" }.joinToString("\n"), 0, "【 檔案處理 】"), 1, "[S]儲存 (A)放棄 (E)繼續 (R/W/D)讀寫刪暫存檔"),
            2,
            "確定要儲存檔案嗎？ ",
        )
        val SIGNATURE_PROMPT = replaceRow(List(24) { "" }.joinToString("\n"), 0, "請選擇簽名檔 (1-9, 0=不加 x=隨機)[0]: ")
        val ANONYMOUS_PROMPT = replaceRow(List(24) { "" }.joinToString("\n"), 1, "請輸入你想用的ID，或直接按[Enter]暱名，或按[r][R]用真名：")
        val CONFIRM_PROMPT = replaceRow(replaceRow(List(24) { "" }.joinToString("\n"), 3, "使用名稱: someone"), 4, "確定[y/N]? ")
        val SAVED = replaceRow(List(24) { "" }.joinToString("\n"), 23, "                               請按任意鍵繼續")
        val CONTENT_REFUSED = Fixtures.alertScreen("內容檢查", "未送出", "內容含有本站禁止的字詞。")
        val ABORTED = replaceRow(replaceRow(List(24) { "" }.joinToString("\n"), 1, "文章 沒有 存入"), 23, "                               請按任意鍵繼續")
        val NO_PERMISSION = replaceRow(LIST, 23, " ◆ 無法發文: 您在本看板沒有發表文章權限" + " ".repeat(20) + "[按任意鍵繼續]")
    }
}
