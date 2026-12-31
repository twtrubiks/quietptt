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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 加入我的最愛、找看板、推文、刪文、改標題、編輯文章：畫面的辨識，以及 `Session` 送了什麼鍵。
 * 提示的畫面照 pttbbs `board.c`／`name.c`／`bbs.c`／`edit.c` 原始碼排的（真機畫面在 `RealActionScreensTest`）；真機不一樣時以真機為準改。
 */
class ActionsTest {
    private val connections = FakeConnections()

    @After
    fun tearDown() {
        connections.close()
    }

    // ---- 畫面辨識 ----

    @Test
    fun favoritesListingAllBoardsIsTold() {
        val favorites = ScreenParser.parse(Screen.of(FAVORITES)) as Page.Favorites
        assertFalse(favorites.allBoards)
        val all = ScreenParser.parse(Screen.of(ALL_BOARDS)) as Page.Favorites
        assertTrue(all.allBoards)
        assertEquals(listOf("Stock", "MobileComm", "Soft_Job", "Gossiping"), all.boards.map { it.name })
    }

    @Test
    fun boardNamePromptAndCandidates() {
        val prompt = ScreenParser.parse(Screen.of(SEARCH_PROMPT))
        assertTrue("$prompt", prompt is Page.BoardNamePrompt && !prompt.adding && prompt.typed == "" && prompt.candidates == null)
        val typed = ScreenParser.parse(Screen.of(replaceRow(SEARCH_PROMPT, 1, "請輸入看板名稱(按空白鍵自動搜尋): Mob"))) as Page.BoardNamePrompt
        assertEquals("Mob", typed.typed)
        val listed = ScreenParser.parse(Screen.of(CANDIDATES)) as Page.BoardNamePrompt
        assertEquals("Mobile", listed.typed)
        assertEquals(listOf("MobileComm", "Mobile_Fav", "MobilePay", "Mobile-game", "MobileSales"), listed.candidates)
        assertFalse(listed.more)
        val more = ScreenParser.parse(Screen.of(replaceRow(CANDIDATES, 23, " ◆ 按空白鍵可列出更多項目                    [按任意鍵繼續]"))) as Page.BoardNamePrompt
        assertTrue(more.more)
        val adding = ScreenParser.parse(Screen.of(ADD_PROMPT)) as Page.BoardNamePrompt
        assertTrue(adding.adding)
        assertTrue(ScreenParser.parse(Screen.of(KEYWORD_PROMPT)) is Page.BoardKeywordPrompt)
    }

    @Test
    fun commentDeleteTitlePromptsAreRecognized() {
        assertTrue(ScreenParser.parse(Screen.of(PUSH_TYPE_PROMPT)) is Page.PushPrompt)
        val comment = ScreenParser.parse(Screen.of(COMMENT_PROMPT))
        assertTrue("$comment", comment is Page.CommentPrompt && comment.type == PushType.PUSH)
        val aligned = ScreenParser.parse(Screen.of(replaceRow(ARTICLE, 23, "噓 someone     :")))
        assertTrue("$aligned", aligned is Page.CommentPrompt && aligned.type == PushType.BOO)
        val confirm = ScreenParser.parse(Screen.of(COMMENT_CONFIRM))
        assertTrue("$confirm", confirm is Page.ConfirmPrompt)
        assertTrue(ScreenParser.parse(Screen.of(DELETE_PROMPT)) is Page.DeletePrompt)
        val title = ScreenParser.parse(Screen.of(TITLE_PROMPT))
        assertTrue("$title", title is Page.TitlePrompt && title.current == "[問題] 谷歌地圖GPS無法定位問題")
        val yn = ScreenParser.parse(Screen.of(TITLE_CONFIRM))
        assertTrue("$yn", yn is Page.ConfirmPrompt && yn.text == "確定(Y/N)?[n]")
        val editor = ScreenParser.parse(Screen.of(EDITOR)) as Page.Editor
        assertEquals(1, editor.line)
        assertEquals(12, (ScreenParser.parse(Screen.of(editorAt(12))) as Page.Editor).line)
        // 列表的標題裡有這些字不算
        val list = ScreenParser.parse(Screen.of(replaceRow(LIST, 5, Fixtures.articleRow(153894, title = "標題：請確定刪除(Y/N)?"))))
        assertTrue("$list", list is Page.ArticleList)
    }

    @Test
    fun editableBodyStopsBeforeTheSignature() {
        val text = ArticleText(
            listOf(
                " 作者  someone (nick)                                        看板  Test",
                " 標題  [測試] 標題",
                " 時間  Fri Nov  6 09:19:28 2026",
                "───────────────────────────────────────",
                "第一行",
                "",
                "第三行 --",
                "--",
                "※ 發信站: 批踢踢實業坊(ptt.cc), 來自: 1.2.3.4 (臺灣)",
                "推 a: 推文",
            ),
            lastLine = 9,
            complete = true,
        )
        assertEquals(listOf("第一行", "", "第三行 --"), text.editableBody())
        assertEquals("--", text.lineAfterBody())
        // 沒有「--」就到「※ 發信站」為止；什麼都沒有就整篇
        val noDashes = ArticleText(text.lines.take(4) + "第一行" + text.lines[8], 6, true)
        assertEquals(listOf("第一行"), noDashes.editableBody())
        assertEquals(text.lines[8], noDashes.lineAfterBody())
        val bare = ArticleText(text.lines.take(4) + "第一行", 5, true)
        assertEquals(listOf("第一行"), bare.editableBody())
        assertEquals(null, bare.lineAfterBody())
        // 簽名檔整段被作者刪掉、後面有推文：推文不是本文
        val pushed = ArticleText(text.lines.take(4) + "第一行" + "推 a 不是推文" + viewPush(1) + viewPush(2), 8, true)
        assertEquals(listOf("第一行", "推 a 不是推文"), pushed.editableBody())
        assertEquals(viewPush(1), pushed.lineAfterBody())
    }

    @Test
    fun longLinesTakeSeveralRowsInTheEditor() {
        // 一行滿 511 個 byte 就切（中文算 2）
        assertEquals(1, editorRows(""))
        assertEquals(1, editorRows("a".repeat(510)))
        assertEquals(2, editorRows("a".repeat(511)))
        assertEquals(2, editorRows("a".repeat(1020)))
        assertEquals(3, editorRows("a".repeat(1021)))
        assertEquals(1, editorRows("中".repeat(255)))
        assertEquals(2, editorRows("中".repeat(256)))
        assertEquals(2, editorRows("中".repeat(255) + "a"))
        assertEquals(2, editorRows("中".repeat(510)))
        assertEquals(3, editorRows("中".repeat(511)))
        // 有空白就切在最後一個空白後面，後半那個長的詞整個到下一行：一行裝得少，行數變多
        assertEquals(2, editorRows("a".repeat(300) + " " + "b".repeat(300)))
        assertEquals(3, editorRows("a".repeat(300) + " " + "b".repeat(300) + " " + "c".repeat(300)))
        assertEquals(2, editorRows("中".repeat(150) + " " + "文".repeat(150)))
        assertEquals(3, editorRows("中".repeat(150) + " " + "文".repeat(150) + " " + "字".repeat(150)))
        // 空白在很前面：全形字切過去下一行還是放不下，就不照空白切
        assertEquals(2, editorRows("- " + "中".repeat(400)))
    }

    // ---- 我的最愛 ----

    @Test
    fun favoriteEditPromptsAreRecognized() {
        val confirm = ScreenParser.parse(Screen.of(DELETE_FAVORITE_CONFIRM))
        assertTrue("$confirm", confirm is Page.ConfirmPrompt && confirm.text.startsWith("你確定刪除嗎"))
        assertTrue(ScreenParser.parse(Screen.of(MOVE_FAVORITE_PROMPT)) is Page.MoveFavoritePrompt)
        val cursor2 = ScreenParser.parse(Screen.of(FAVORITES_CURSOR_2)) as Page.Favorites
        assertEquals(2, cursor2.cursor)
    }

    @Test
    fun removeFavoriteMovesTheCursorPressesDAndAnswersY() = runBlocking {
        val ptt = bbs(FAVORITES)
        val session = connections.connect(ptt)
        val boards = withTimeout(TEST_TIMEOUT_MS) { session.removeFavorite(Board(2, "MobileComm", "資訊", "")) }
        assertEquals(listOf("2\r", "d", "y\r"), ptt.received)
        assertEquals(listOf("Stock", "Soft_Job", "Gossiping"), boards.map { it.name })
    }

    @Test
    fun aBallRacingAnyKeyNeverChangesAnotherFavorite() {
        val board = Board(2, "MobileComm", "資訊", "")
        val removed = connections.everyFrame({ bbs(FAVORITES) }, { it }) { removeFavorite(board).map { it.name } }
        val moved = connections.everyFrame({ bbs(FAVORITES) }, { it }) { moveFavorite(board, 1).map { it.name } }
        val added = connections.everyFrame({ bbs(FAVORITES) }, { it }) { addFavorite("Test") }
        for (all in listOf(removed, moved, added)) for (one in all) assertEquals("$one", all.first().result, one.result)
    }

    @Test
    fun markFavoriteReadMovesTheCursorAndPressesLowercaseV() = runBlocking {
        val ptt = bbs(FAVORITES)
        val session = connections.connect(ptt)
        val boards = withTimeout(TEST_TIMEOUT_MS) { session.markFavoriteRead(Board(2, "MobileComm", "資訊", "", unread = true), read = true) }
        assertEquals(listOf("2\r", "v"), ptt.received)
        assertEquals(listOf(true, false, true, true), boards.map { it.unread })
    }

    @Test
    fun markFavoriteUnreadPressesUppercaseV() = runBlocking {
        val ptt = bbs(FAVORITES_2_READ)
        val session = connections.connect(ptt)
        val boards = withTimeout(TEST_TIMEOUT_MS) { session.markFavoriteRead(Board(2, "MobileComm", "資訊", ""), read = false) }
        assertEquals(listOf("V"), ptt.received)
        assertEquals(listOf(true, true, true, true), boards.map { it.unread })
    }

    @Test
    fun markFavoriteReadPressesNothingWhenPttAlreadyAgrees() = runBlocking {
        // App 列的是舊的（還有藍點），PTT 上已經沒有「ˇ」：再按 v 畫面不會變
        val ptt = bbs(FAVORITES_2_READ)
        val session = connections.connect(ptt)
        val boards = withTimeout(TEST_TIMEOUT_MS) { session.markFavoriteRead(Board(2, "MobileComm", "資訊", "", unread = true), read = true) }
        assertEquals(emptyList<String>(), ptt.received)
        assertEquals(listOf(true, false, true, true), boards.map { it.unread })
    }

    @Test
    fun moveFavoriteAnswersTheNewPosition() = runBlocking {
        val ptt = bbs(FAVORITES)
        val session = connections.connect(ptt)
        val boards = withTimeout(TEST_TIMEOUT_MS) { session.moveFavorite(Board(2, "MobileComm", "資訊", ""), 1) }
        assertEquals(listOf("2\r", "M", "1\r"), ptt.received)
        assertEquals(listOf("MobileComm", "Stock", "Soft_Job", "Gossiping"), boards.map { it.name })
    }

    @Test
    fun aStaleListDoesNotRemoveOrMoveAnotherBoard() = runBlocking {
        // App 列的是舊的：以為第 2 個是 Gossiping，PTT 上第 2 個是 MobileComm。游標移過去看到不對就停，不按 d、M
        for (action in listOf<suspend Session.(Board) -> Unit>({ removeFavorite(it) }, { moveFavorite(it, 1) })) {
            val ptt = bbs(FAVORITES)
            val session = connections.connect(ptt)
            try {
                withTimeout(TEST_TIMEOUT_MS) { session.action(Board(2, "Gossiping", "綜合", "")) }
                fail("序號對到別的板不該動手")
            } catch (e: UnexpectedScreenException) {
                assertTrue(e.message!!, e.message!!.contains("MobileComm"))
            }
            assertEquals(listOf("2\r"), ptt.received)
        }
    }

    @Test
    fun aDeleteQuestionLeftOnScreenIsAnsweredNo() = runBlocking {
        val ptt = bbs(DELETE_FAVORITE_CONFIRM)
        val session = connections.connect(ptt)
        val boards = withTimeout(TEST_TIMEOUT_MS) { session.allFavorites() }
        assertEquals(listOf("n\r"), ptt.received)
        assertEquals(listOf("Stock", "MobileComm", "Soft_Job", "Gossiping"), boards.map { it.name })
    }

    @Test
    fun moveFavoriteOutOfRangeIsReported() = runBlocking {
        val ptt = bbs(FAVORITES)
        val session = connections.connect(ptt)
        try {
            withTimeout(TEST_TIMEOUT_MS) { session.moveFavorite(Board(2, "MobileComm", "資訊", ""), 99) }
            fail("超出範圍不該成功")
        } catch (e: UnexpectedScreenException) {
            assertTrue(e.message!!, e.message!!.contains("輸入範圍有誤"))
        }
        assertEquals(listOf("2\r", "M", "99\r", "\r"), ptt.received)
    }

    @Test
    fun addFavoriteTypesTheBoardNameAfterA() = runBlocking {
        val ptt = bbs(FAVORITES)
        val session = connections.connect(ptt)
        assertTrue(withTimeout(TEST_TIMEOUT_MS) { session.addFavorite("Test") })
        assertEquals(listOf("a", "Test\r"), ptt.received)
    }

    @Test
    fun addFavoriteAlreadyThereSendsNothing() = runBlocking {
        val ptt = bbs(FAVORITES)
        val session = connections.connect(ptt)
        assertFalse(withTimeout(TEST_TIMEOUT_MS) { session.addFavorite("mobilecomm") })
        assertEquals(emptyList<String>(), ptt.received)
    }

    @Test
    fun addFavoriteOfAMissingBoardFails() = runBlocking {
        val ptt = bbs(FAVORITES)
        val session = connections.connect(ptt)
        try {
            withTimeout(TEST_TIMEOUT_MS) { session.addFavorite("NoSuchBoard") }
            fail("沒有這個板不該成功")
        } catch (e: UnexpectedScreenException) {
            assertTrue(e.message!!, e.message!!.contains("沒有這個看板"))
        }
        assertEquals(listOf("a", "NoSuchBoard\r"), ptt.received)
    }

    @Test
    fun searchBoardsByNameListsCandidatesThenCancels() = runBlocking {
        val ptt = bbs(FAVORITES)
        val session = connections.connect(ptt)
        val boards = withTimeout(TEST_TIMEOUT_MS) { session.searchBoards("Mob").boards }
        assertEquals(listOf("MobileComm", "Mobile_Fav", "MobilePay", "Mobile-game", "MobileSales"), boards.map { it.name })
        // s、打字加空白、（PTT 自動補成 Mobile）刪掉 6 個字加 Enter 取消
        assertEquals(listOf("s", "Mob ", Keys.BACKSPACE.repeat(6) + "\r"), ptt.received)
        assertTrue(session.page is Page.Favorites)
    }

    @Test
    fun searchBoardsByKeywordListsAllBoardsWithSlash() = runBlocking {
        val ptt = bbs(FAVORITES)
        val session = connections.connect(ptt)
        val boards = withTimeout(TEST_TIMEOUT_MS) { session.searchBoards("手機").boards }
        assertEquals(listOf("MobileComm"), boards.map { it.name })
        assertEquals("[通訊] 手機o平板o資費 請進!", boards[0].title)
        // y 列出全部、/ 關鍵字、左鍵清掉關鍵字、y 回到我的最愛
        assertEquals(listOf("y", "/", "手機\r", Keys.LEFT, "y"), ptt.received)
        assertTrue(session.page.let { it is Page.Favorites && !it.allBoards })
    }

    @Test
    fun searchBoardsByKeywordWithNoMatchDismissesTheMessage() = runBlocking {
        val ptt = bbs(FAVORITES)
        val session = connections.connect(ptt)
        val boards = withTimeout(TEST_TIMEOUT_MS) { session.searchBoards("沒有這種板").boards }
        assertEquals(emptyList<Board>(), boards)
        assertEquals(listOf("y", "/", "沒有這種板\r", "\r", "y"), ptt.received)
        assertTrue(session.page.let { it is Page.Favorites && !it.allBoards })
    }

    @Test
    fun showFavoritesLeavesTheAllBoardsListing() = runBlocking {
        val ptt = bbs(ALL_BOARDS)
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.showFavorites() }
        assertEquals(listOf("y"), ptt.received)
    }

    // ---- 推文 ----

    @Test
    fun pushAnswersTypeTextAndConfirm() = runBlocking {
        val ptt = bbs(ARTICLE)
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.push("MobileComm", ArticleRef.Numbered(153897), PushType.BOO, "嘘一下") }
        assertEquals(listOf("X", "2", "嘘一下", "\r", "y\r"), ptt.received)
        assertTrue(session.page is Page.ArticleList)
    }

    @Test
    fun aPushThatDoesNotFitIsClearedAndNotSent() = runBlocking {
        // 「推 someone:」：60－7＝53 個 byte。打 54 個，PTT 丟掉最後一個：清掉（Ctrl-C）、不按 Enter，說這個板最多幾個
        val ptt = bbs(ARTICLE)
        val session = connections.connect(ptt)
        try {
            withTimeout(TEST_TIMEOUT_MS) { session.push("MobileComm", ArticleRef.Numbered(153897), PushType.PUSH, "a".repeat(54)) }
            fail("太長了不該送出")
        } catch (e: PushTooLongException) {
            assertEquals(53, e.maxBytes)
        }
        assertEquals(listOf("X", "1", "a".repeat(54), Keys.ctrl('C')), ptt.received)
        assertTrue("${session.page}", session.page is Page.ArticleView)
    }

    @Test
    fun theLimitComesFromThePromptOfAlignedAndIpBoards() = runBlocking {
        // 對齊的板：代號補到 12 個字，60－12＝48；再開了 IP 的板少 15：33。中文放不下就丟掉，後面的英數字還放得下照收
        for ((room, expected) in listOf(48 to 48, 33 to 33)) {
            val ptt = bbs(ARTICLE, pushPrompt = "推 someone     :", pushRoom = room)
            val session = connections.connect(ptt)
            try {
                withTimeout(TEST_TIMEOUT_MS) {
                    session.push("MobileComm", ArticleRef.Numbered(153897), PushType.PUSH, "a".repeat(room - 1) + "中b")
                }
                fail("太長了不該送出")
            } catch (e: PushTooLongException) {
                assertEquals(expected, e.maxBytes)
            }
        }
    }

    @Test
    fun aModeratorOnAClosedBoardIsNotPushedForcibly() = runBlocking {
        // 板主在禁止推文的板：不替使用者用管理身份推，答預設的不要、說原因
        val ptt = bbs(ARTICLE, moderatorOnClosedBoard = true)
        val session = connections.connect(ptt)
        val e = runCatching { withTimeout(TEST_TIMEOUT_MS) { session.push("MobileComm", ArticleRef.Numbered(153897), PushType.PUSH, "公告") } }
            .exceptionOrNull()
        assertTrue("$e", e is RefusedException && e.message!!.contains("禁止推文"))
        assertEquals(listOf("X", "\r"), ptt.received)
    }

    @Test
    fun booingWhereBoosAreOffIsCancelledNotTurnedIntoAnArrow() = runBlocking {
        // 選單沒有「2.給它噓聲」：答 2 PTT 會默默換成 →。答 1 進輸入框、Ctrl-C 清掉，什麼都不推
        val ptt = bbs(ARTICLE, noBoo = true)
        val session = connections.connect(ptt)
        val e = runCatching { withTimeout(TEST_TIMEOUT_MS) { session.push("MobileComm", ArticleRef.Numbered(153897), PushType.BOO, "噓") } }
            .exceptionOrNull()
        assertTrue("$e", e is RefusedException && e.message!!.contains("不能噓"))
        assertEquals(listOf("X", "1", Keys.ctrl('C')), ptt.received)
        // 推照樣可以
        val ptt2 = bbs(ARTICLE, noBoo = true)
        val session2 = connections.connect(ptt2)
        withTimeout(TEST_TIMEOUT_MS) { session2.push("MobileComm", ArticleRef.Numbered(153897), PushType.PUSH, "推") }
        assertEquals(listOf("X", "1", "推", "\r", "y\r"), ptt2.received)
    }

    @Test
    fun aPushThatJustFitsIsSent() = runBlocking {
        val ptt = bbs(ARTICLE)
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.push("MobileComm", ArticleRef.Numbered(153897), PushType.PUSH, "一".repeat(26) + "a") }
        assertEquals(listOf("X", "1", "一".repeat(26) + "a", "\r", "y\r"), ptt.received)
    }

    @Test
    fun pushAsTheAuthorSkipsTheTypeQuestion() = runBlocking {
        val ptt = bbs(ARTICLE, owner = true)
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.push("MobileComm", ArticleRef.Numbered(153897), PushType.PUSH, "補充") }
        assertEquals(listOf("X", "補充", "\r", "y\r"), ptt.received)
    }

    @Test
    fun pushDeniedSaysWhy() = runBlocking {
        val ptt = bbs(ARTICLE, canPush = false)
        val session = connections.connect(ptt)
        try {
            withTimeout(TEST_TIMEOUT_MS) { session.push("MobileComm", ArticleRef.Numbered(153897), PushType.PUSH, "x") }
            fail("不給推不該成功")
        } catch (e: UnexpectedScreenException) {
            assertEquals("本板禁止快速連續推文，請再等 42 秒", e.message)
        }
        assertEquals(listOf("X", "\r"), ptt.received)
    }

    // ---- 文章資訊（Q）、同標題 ----

    @Test
    fun articleInfoBoxIsRead() {
        val screen = Screen.of(POST_INFO_153897)
        assertTrue(ScreenParser.parse(screen) is Page.PressAnyKey)
        val info = ScreenParser.articleInfo(screen)!!
        assertEquals("1f2-Ab_9", info.aid)
        assertEquals("https://www.ptt.cc/bbs/MobileComm/M.1762412345.A.1B2.html", info.url)
        assertEquals(listOf("這一篇文章值 34 Ptt幣"), info.notes)
        assertNull(ScreenParser.articleInfo(Screen.of(LIST)))
    }

    @Test
    fun articleInfoMovesTheCursorAndPressesQTogether() = runBlocking {
        val ptt = bbs(LIST)
        val session = connections.connect(ptt)
        val info = withTimeout(TEST_TIMEOUT_MS) { session.articleInfo("MobileComm", ArticleRef.Numbered(153897)) }
        assertEquals("1f2-Ab_9", info.aid)
        // 按掉框用 Enter，不用 Q（框裡再按 Q 是切換列表顯示文章價格）
        assertEquals(listOf("153897\rQ", "\r"), ptt.received)
        assertTrue("${session.page}", session.page is Page.ArticleList)
    }

    @Test
    fun articleInfoOnTheCursorOnlyPressesQ() = runBlocking {
        // 游標已經在那篇上：跳過去 PTT 什麼都不回，不打序號
        val ptt = bbs(LIST)
        val session = connections.connect(ptt)
        val info = withTimeout(TEST_TIMEOUT_MS) { session.articleInfo("MobileComm", ArticleRef.Numbered(153909)) }
        assertEquals("1fA0zz-Q", info.aid)
        assertEquals(listOf("Q", "\r"), ptt.received)
    }

    @Test
    fun articleInfoOfAPinnedArticleCountsFromTheEnd() = runBlocking {
        val ptt = bbs(LIST)
        val session = connections.connect(ptt)
        val info = withTimeout(TEST_TIMEOUT_MS) { session.articleInfo("MobileComm", ArticleRef.Pinned(fromBottom = 1)) }
        assertEquals(listOf(Keys.END + Keys.UP + "Q", "\r"), ptt.received)
        assertEquals("1Zz9_-aB", info.aid)
        assertEquals(listOf("特殊文章，無價格記錄"), info.notes)
    }

    @Test
    fun aPageShowingOnlySomeOfThePinnedArticlesGoesToTheEndBeforeCounting() = runBlocking {
        // 看過離最後面十來篇的那篇，退回來那頁最下面只露出第一篇置底文：照那頁數會數成最後一筆（拿到別篇）。先按 End，全部看得到才數
        val row = ArticleSummary(null, 'm', 7, "7/18", "starskyjth", "[置底] 2024下半年閒聊區")
        val ptt = bbs(LIST_PARTLY_PINNED)
        val info = withTimeout(TEST_TIMEOUT_MS) { connections.connect(ptt).articleInfo("MobileComm", ArticleRef.Pinned(fromBottom = 1), row = row) }
        assertEquals("1Zz9_-aB", info.aid)
        assertEquals(listOf(Keys.END, Keys.END + Keys.UP + "Q", "\r"), ptt.received)
        // 沒露出來的那篇也找得到
        val rules = ArticleSummary(null, '!', null, "2/22", "starskyjth", "[公告] MobileComm 板規")
        val ptt2 = bbs(LIST_PARTLY_PINNED)
        val session2 = connections.connect(ptt2)
        assertEquals("1Zz9_-aC", withTimeout(TEST_TIMEOUT_MS) { session2.articleInfo("MobileComm", ArticleRef.Pinned(fromBottom = 0), row = rules) }.aid)
        assertEquals(listOf(Keys.END, Keys.END + "Q", "\r"), ptt2.received)
    }

    @Test
    fun articleInfoFromInsideTheArticleLeavesItFirst() = runBlocking {
        // 文章頁「⋮」的「查詢文章資訊」：終端開著那篇，左鍵退回列表（游標就在那篇上，只按 Q），框按掉停在列表；
        // 之後文章頁往下讀，自己再打開那篇（游標還在上面，只按 Enter）
        val ptt = bbs(ARTICLE)
        val session = connections.connect(ptt)
        val info = withTimeout(TEST_TIMEOUT_MS) { session.articleInfo("MobileComm", ArticleRef.Numbered(153909)) }
        assertEquals("1fA0zz-Q", info.aid)
        assertTrue("${session.page}", session.page is Page.ArticleList)
        val page = withTimeout(TEST_TIMEOUT_MS) { session.openArticle("MobileComm", ArticleRef.Numbered(153909)) }
        assertTrue("$page", page.progress.firstLine <= 1)
        assertEquals(listOf(Keys.LEFT, "Q", "\r", "\r" + Keys.CTRL_L), ptt.received)
    }

    @Test
    fun subjectDropsTheReplyMark() {
        val list = ScreenParser.parse(Screen.of(LIST)) as Page.ArticleList
        assertEquals("[問題] 合約到期，無換機需求 怎選", list.articles.first { it.index == 153893 }.subject)
        assertEquals("[討論] s24u 綠線案例", list.articles.first { it.index == 153897 }.subject)
        assertEquals("[新聞] 標題", ArticleSummary(1, null, null, "11/07", "someone", "轉 [新聞] 標題").subject)
        // 記號後面一定有空白：這是一般文章的標題
        assertEquals("轉職問題", ArticleSummary(1, null, null, "11/07", "someone", "轉職問題").subject)
    }

    // ---- 刪文、改標題、編輯 ----

    @Test
    fun deleteMovesTheCursorThenAnswersY() = runBlocking {
        val ptt = bbs(LIST)
        val session = connections.connect(ptt)
        val list = withTimeout(TEST_TIMEOUT_MS) { session.deleteArticle("MobileComm", 153897) }
        assertTrue(list.articles.first { it.index == 153897 }.deleted)
        assertEquals(listOf("153897\r", "d", "y\r"), ptt.received)
    }

    @Test
    fun aNoticeAfterDeletingIsDismissed() = runBlocking {
        // 真機（Test 板）：答 y 之後列表上疊一個「請按任意鍵繼續」；文章確實刪了，不能當成失敗
        val ptt = bbs(LIST, deleteNotice = true)
        val session = connections.connect(ptt)
        val list = withTimeout(TEST_TIMEOUT_MS) { session.deleteArticle("MobileComm", 153897) }
        assertTrue(list.articles.first { it.index == 153897 }.deleted)
        assertEquals(listOf("153897\r", "d", "y\r", "\r"), ptt.received)
    }

    @Test
    fun aDeleteThatLeavesNoRowStillCounts() = runBlocking {
        // 看板上人少時 PTT 不留「-」那列：那個序號換成下一篇。不是同一篇（作者、日期不一樣）就是刪掉了
        val ptt = bbs(LIST, deleteForm = true, deleteRemoves = true)
        val session = connections.connect(ptt)
        val list = withTimeout(TEST_TIMEOUT_MS) { session.deleteArticle("MobileComm", 153897) }
        assertEquals("mizukawa", list.articles.first { it.index == 153897 }.author)
        assertEquals(listOf("153897\r", "d", "y\r", "\r"), ptt.received)
    }

    @Test
    fun deleteInTheFullScreenForm() = runBlocking {
        // 真機（整個畫面的表單）：按 d 整個畫面清掉、第 4 列問；答 y 之後那列換成「已刪除文章。」、任意鍵，按掉回到列表
        val ptt = bbs(LIST, deleteForm = true)
        val session = connections.connect(ptt)
        val list = withTimeout(TEST_TIMEOUT_MS) { session.deleteArticle("MobileComm", 153897) }
        assertTrue(list.articles.first { it.index == 153897 }.deleted)
        assertEquals(listOf("153897\r", "d", "y\r", "\r"), ptt.received)
    }

    @Test
    fun deleteAPostThatPaysBackItsEarnings() = runBlocking {
        // 有稿酬的文章：問之前先印「刪除此文會收回稿酬 …」，問題往下推到第 6 列（照原始碼排的）。答 y 之後多一列「支付清潔費 …」
        val ptt = bbs(LIST, deleteForm = true, deleteFee = true)
        val session = connections.connect(ptt)
        val list = withTimeout(TEST_TIMEOUT_MS) { session.deleteArticle("MobileComm", 153897) }
        assertTrue(list.articles.first { it.index == 153897 }.deleted)
        assertEquals(listOf("153897\r", "d", "y\r", "\r"), ptt.received)
    }

    @Test
    fun deleteWithNoReactionFailsQuickly() = runBlocking {
        // 不是自己的文章：PTT 一個字都不回
        val ptt = bbs(LIST, mine = false)
        val session = connections.connect(ptt)
        val started = System.currentTimeMillis()
        try {
            withTimeout(TEST_TIMEOUT_MS) { session.deleteArticle("MobileComm", 153909) }
            fail("沒反應不該成功")
        } catch (e: UnexpectedScreenException) {
            assertTrue(e.message!!, e.message!!.contains("沒有反應"))
        }
        assertTrue(System.currentTimeMillis() - started < Session.SHORT_TIMEOUT_MS + 3_000)
        assertEquals(listOf("d"), ptt.received)
    }

    @Test
    fun deleteFromSearchResultsLeavesTheSearchAndFindsTheArticleByAid() = runBlocking {
        // pttbbs 在搜尋模式不給刪：讀文章代碼、退出搜尋、在整個列表用 # 跳過去再刪
        val ptt = bbs(LIST)
        val session = connections.connect(ptt)
        val search = ArticleSearch(SearchKind.AUTHOR, "chanifa")
        val list = withTimeout(TEST_TIMEOUT_MS) { session.deleteArticle("MobileComm", 1, search) }
        assertTrue(list.articles.first { it.index == 153897 }.deleted)
        assertEquals(listOf("a", "chanifa\r", "Q", "\r", Keys.LEFT, "#", "1f2-Ab_9\r", "d", "y\r"), ptt.received)
    }

    @Test
    fun aSlowedAidSearchStillJumpsToTheArticle() = runBlocking {
        val ptt = bbs(LIST, aidAlert = "限速中")
        val session = connections.connect(ptt)
        val list = withTimeout(TEST_TIMEOUT_MS) { session.deleteArticle("MobileComm", 1, ArticleSearch(SearchKind.AUTHOR, "chanifa")) }
        assertTrue(list.articles.first { it.index == 153897 }.deleted)
        assertEquals(listOf("a", "chanifa\r", "Q", "\r", Keys.LEFT, "#", "1f2-Ab_9\r", "\r", "d", "y\r"), ptt.received)
    }

    @Test
    fun aRefusedAidSearchSaysWhy() = runBlocking {
        val ptt = bbs(LIST, aidAlert = "未搜尋")
        val session = connections.connect(ptt)
        try {
            withTimeout(TEST_TIMEOUT_MS) { session.editTitle("MobileComm", 1, "新標題", ArticleSearch(SearchKind.AUTHOR, "chanifa")) }
            fail("被拒絕不該成功")
        } catch (e: RefusedException) {
            assertEquals("操作太快，請放慢速度。", e.message)
        }
        assertEquals(listOf("#", "1f2-Ab_9\r", "\r"), ptt.received.takeLast(3))
    }

    @Test
    fun anArticleGoneFromTheBoardIsReported() = runBlocking {
        val ptt = bbs(LIST, aidGone = true)
        val session = connections.connect(ptt)
        try {
            withTimeout(TEST_TIMEOUT_MS) { session.editTitle("MobileComm", 1, "新標題", ArticleSearch(SearchKind.AUTHOR, "chanifa")) }
            fail("找不到那篇不該成功")
        } catch (e: UnexpectedScreenException) {
            assertTrue(e.message!!, e.message!!.contains("找不到這篇"))
        }
        assertEquals(listOf("a", "chanifa\r", "Q", "\r", Keys.LEFT, "#", "1f2-Ab_9\r", "\r"), ptt.received)
    }

    @Test
    fun editTitleClearsTheOldOneAndConfirms() = runBlocking {
        val ptt = bbs(LIST)
        val session = connections.connect(ptt)
        val list = withTimeout(TEST_TIMEOUT_MS) { session.editTitle("MobileComm", 153909, "[問題] 新標題") }
        assertEquals("[問題] 新標題", list.articles.first { it.index == 153909 }.title)
        assertEquals(listOf("T", Keys.ctrl('Y') + "[問題] 新標題\r", "y\r"), ptt.received)
    }

    @Test
    fun editTitleThatCostsMoneyIsDeclined() = runBlocking {
        val ptt = bbs(LIST)
        val session = connections.connect(ptt)
        try {
            withTimeout(TEST_TIMEOUT_MS) { session.editTitle("MobileComm", 153909, "要錢") }
            fail("要扣稿費不該答 y")
        } catch (e: UnexpectedScreenException) {
            assertEquals("修改此標題需扣除全部稿費 120 Ptt幣", e.message)
        }
        assertEquals(listOf("T", Keys.ctrl('Y') + "要錢\r", "n\r"), ptt.received)
    }

    @Test
    fun editArticleDeletesTheOldBodyAndTypesTheNewOne() = runBlocking {
        val ptt = bbs(LIST)
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) {
            session.editArticle("MobileComm", 153909, oldBody = OLD_BODY, afterBody = "--", newBody = "新的第一行\n新的第二行")
        }
        assertEquals(
            listOf(
                "E", // 游標已在 153909 上，直接按 E
                Keys.DOWN.repeat(4), // 本文從第 5 行開始
                Keys.ctrl('Y').repeat(OLD_BODY.size),
                "\r" + Keys.UP + "新的第一行\r新的第二行", // 在「--」上面空出一列再打
                Keys.ctrl('X'),
                "s\r",
            ),
            ptt.received,
        )
        assertTrue(session.page is Page.ArticleList)
    }

    @Test
    fun editArticleGivesUpWhenTheFileDoesNotMatch() = runBlocking {
        val ptt = bbs(LIST)
        val session = connections.connect(ptt)
        try {
            withTimeout(TEST_TIMEOUT_MS) {
                // 以為本文只有一列：刪一列之後游標停的不是「--」，要放棄
                session.editArticle("MobileComm", 153909, oldBody = OLD_BODY.take(1), afterBody = "--", newBody = "x")
            }
            fail("對不上不該存檔")
        } catch (e: UnexpectedScreenException) {
            assertTrue(e.message!!, e.message!!.contains("沒有存檔"))
        }
        assertEquals(listOf("E", Keys.DOWN.repeat(4), Keys.ctrl('Y'), Keys.ctrl('X'), "a\r"), ptt.received)
        assertTrue(session.page is Page.ArticleList)
    }

    @Test
    fun editArticleDoesNotSaveWhenOneRowTooManyIsGone() = runBlocking {
        // 本文後面該是「--」，多刪了一列停在「※ 發信站」：簽名檔的「--」已經不見了，不能存
        val session = connections.connect(bbs(LIST))
        try {
            withTimeout(TEST_TIMEOUT_MS) {
                session.editArticle("MobileComm", 153909, oldBody = OLD_BODY + "多一行", afterBody = "--", newBody = "x")
            }
            fail("對不上不該存檔")
        } catch (e: UnexpectedScreenException) {
            assertTrue(e.message!!, e.message!!.contains("※ 發信站"))
        }
        assertTrue(session.page is Page.ArticleList)
    }

    @Test
    fun editArticleDeletesEveryRowOfALongLine() = runBlocking {
        // 檔案裡一行 300 個中文字，編輯器裡是兩行：要多刪一行。第一行就是長行（畫面上只看得到前 79 欄）也找得到本文從哪開始
        val long = "中文".repeat(150)
        val file = EDITOR_FILE.take(4) + long.take(255) + long.drop(255) + "尾" + EDITOR_FILE.drop(4 + OLD_BODY.size)
        val ptt = bbs(LIST, file = file)
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) {
            session.editArticle("MobileComm", 153909, oldBody = listOf(long, "尾"), afterBody = "--", newBody = "變短了")
        }
        assertEquals(EDITOR_FILE.take(4) + "變短了" + EDITOR_FILE.drop(4 + OLD_BODY.size), editedFile)
        assertEquals(listOf(Keys.ctrl('Y').repeat(3), "\r" + Keys.UP + "變短了", Keys.ctrl('X'), "s\r"), ptt.received.takeLast(4))
    }

    @Test
    fun editArticleWithoutASignatureStopsAtTheFirstPush() = runBlocking {
        val pushes = listOf(editorPush(1), editorPush(2), "")
        val ptt = bbs(LIST, file = EDITOR_FILE.take(4) + OLD_BODY + pushes)
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) {
            session.editArticle("MobileComm", 153909, oldBody = OLD_BODY, afterBody = viewPush(1), newBody = "新的")
        }
        assertEquals(EDITOR_FILE.take(4) + "新的" + pushes, editedFile)
        assertEquals("s\r", ptt.received.last())
    }

    @Test
    fun aLongParagraphDoesNotBreakThePushBelowTheBody() = runBlocking {
        // 編輯器一行滿 511 byte 就切，看的是整行：在推文那一行的前面打，推文會從空白的地方被切碎
        val pushes = listOf(editorPush(1), editorPush(2), "")
        val session = connections.connect(bbs(LIST, file = EDITOR_FILE.take(4) + OLD_BODY + pushes))
        withTimeout(TEST_TIMEOUT_MS) {
            session.editArticle("MobileComm", 153909, oldBody = OLD_BODY, afterBody = viewPush(1), newBody = "開頭\n$LONG_PARAGRAPH\n結尾")
        }
        assertEquals(EDITOR_FILE.take(4) + "開頭" + LONG_PARAGRAPH_ROWS + "結尾" + pushes, editedFile)
    }

    @Test
    fun aLongReplyDoesNotBreakTheNextPush() = runBlocking {
        val session = connections.connect(bbs(LIST, file = FILE_WITH_PUSHES))
        withTimeout(TEST_TIMEOUT_MS) {
            session.editArticle(
                "MobileComm", 153909, oldBody = OLD_BODY, afterBody = "--", newBody = "新的本文",
                replies = listOf(reply(3, LONG_PARAGRAPH), reply(20, "回第二十則"), reply(PUSHES, LONG_PARAGRAPH)),
            )
        }
        val expected = (FILE_WITH_PUSHES.take(4) + "新的本文" + FILE_WITH_PUSHES.drop(4 + OLD_BODY.size)).toMutableList()
        expected.addAll(expected.indexOf(editorPush(PUSHES)) + 1, LONG_PARAGRAPH_ROWS)
        expected.add(expected.indexOf(editorPush(20)) + 1, "回第二十則")
        expected.addAll(expected.indexOf(editorPush(3)) + 1, LONG_PARAGRAPH_ROWS)
        assertEquals(expected, editedFile)
    }

    @Test
    fun editArticleWithNothingAfterTheBody() = runBlocking {
        // 檔案結尾的換行讓編輯器最後多一行空的，再下面都是「~」
        val ptt = bbs(LIST, file = EDITOR_FILE.take(4) + OLD_BODY + "")
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) {
            session.editArticle("MobileComm", 153909, oldBody = OLD_BODY, afterBody = null, newBody = "新的")
        }
        assertEquals(EDITOR_FILE.take(4) + "新的" + "", editedFile)
        assertEquals("s\r", ptt.received.last())
    }

    @Test
    fun editArticleCanBeTriedAgainAfterItGaveUp() = runBlocking {
        val ptt = bbs(LIST)
        val session = connections.connect(ptt)
        runCatching {
            withTimeout(TEST_TIMEOUT_MS) {
                session.editArticle("MobileComm", 153909, oldBody = OLD_BODY.take(2), afterBody = "--", newBody = "x")
            }
        }.onSuccess { fail("對不上不該存檔") }
        withTimeout(TEST_TIMEOUT_MS) {
            session.editArticle("MobileComm", 153909, oldBody = OLD_BODY, afterBody = "--", newBody = "新的")
        }
        assertEquals(EDITOR_FILE.take(4) + "新的" + EDITOR_FILE.drop(4 + OLD_BODY.size), editedFile)
        assertEquals("s\r", ptt.received.last())
    }

    @Test
    fun editArticleInsertsRepliesUnderTheirPushes() = runBlocking {
        val ptt = bbs(LIST, file = FILE_WITH_PUSHES)
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) {
            session.editArticle(
                "MobileComm", 153909, oldBody = OLD_BODY, afterBody = "--", newBody = OLD_BODY.joinToString("\n"),
                replies = listOf(reply(3, "回第三則\n第二列"), reply(PUSHES, "回最後一則"), reply(20, "回第二十則")),
            )
        }
        val total = FILE_WITH_PUSHES.size
        assertEquals(
            listOf(
                "E", // 本文沒改：不碰本文
                Keys.ctrl('T'),
                Keys.ESC + "L", "$total\r", Keys.ctrl('E') + "\r回最後一則", // 最後一行：到行尾換行再打
                Keys.ESC + "L", "${total - (PUSHES - 20)}\r", Keys.DOWN, "\r" + Keys.UP + "回第二十則",
                Keys.ESC + "L", "${total - (PUSHES - 3)}\r", Keys.DOWN, "\r" + Keys.UP + "回第三則\r第二列",
                Keys.ctrl('X'),
                "s\r",
            ),
            ptt.received,
        )
        val expected = FILE_WITH_PUSHES.toMutableList()
        expected.add(expected.indexOf(editorPush(PUSHES)) + 1, "回最後一則")
        expected.addAll(expected.indexOf(editorPush(20)) + 1, listOf("回第二十則"))
        expected.addAll(expected.indexOf(editorPush(3)) + 1, listOf("回第三則", "第二列"))
        assertEquals(expected, editedFile)
        assertTrue(session.page is Page.ArticleList)
    }

    @Test
    fun editArticleFindsThePushWhenNewOnesArrived() = runBlocking {
        // App 讀完之後又多了兩則推文：從檔尾數會差兩行，照畫面上的字找回來
        val newer = FILE_WITH_PUSHES + listOf(editorPush(PUSHES + 1), editorPush(PUSHES + 2))
        val ptt = bbs(LIST, file = newer)
        val session = connections.connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) {
            session.editArticle(
                "MobileComm", 153909, oldBody = OLD_BODY, afterBody = "--", newBody = "新的本文",
                replies = listOf(reply(20, "回第二十則")),
            )
        }
        val expected = (newer.take(4) + "新的本文" + newer.drop(4 + OLD_BODY.size)).toMutableList()
        expected.add(expected.indexOf(editorPush(20)) + 1, "回第二十則")
        assertEquals(expected, editedFile)
        assertEquals(listOf(Keys.ctrl('X'), "s\r"), ptt.received.takeLast(2))
    }

    @Test
    fun editArticleGivesUpWhenThePushIsNotThere() = runBlocking {
        val ptt = bbs(LIST, file = FILE_WITH_PUSHES)
        val session = connections.connect(ptt)
        try {
            withTimeout(TEST_TIMEOUT_MS) {
                session.editArticle(
                    "MobileComm", 153909, oldBody = OLD_BODY, afterBody = "--", newBody = OLD_BODY.joinToString("\n"),
                    replies = listOf(PushReply(fromEnd = 5, push = "推 nobody: 沒有這則" + " ".repeat(40) + "11/07 10:01", text = "回")),
                )
            }
            fail("找不到推文不該存檔")
        } catch (e: UnexpectedScreenException) {
            assertTrue(e.message!!, e.message!!.contains("沒有存檔"))
        }
        assertEquals(listOf(Keys.ctrl('X'), "a\r"), ptt.received.takeLast(2))
        assertEquals(FILE_WITH_PUSHES, editedFile)
        assertTrue(session.page is Page.ArticleList)
    }

    @Test
    fun editorRowsAreMatchedToPushesWithoutTheColorCodes() {
        val shown = viewPush(7)
        assertTrue(editorRowShows(editorPush(7).take(79), shown))
        assertFalse(editorRowShows(editorPush(8).take(79), shown))
        assertFalse(editorRowShows("回第七則", shown))
        assertFalse(editorRowShows("", shown))
        // 被切在全形字中間：最後那個字不算
        assertTrue(editorRowShows(editorPush(7).substringBefore("則推文") + "則推?", shown))
    }

    /** 假 PTT 編輯器裡最後的檔案內容。 */
    private var editedFile: List<String> = emptyList()

    /** 第 [n] 則推文下面的回應（[PushReply]）：照 App 的算法，從文章最後一行（最後一則推文）往回數。 */
    private fun reply(n: Int, text: String) = PushReply(fromEnd = PUSHES - n, push = viewPush(n), text = text)

    /**
     * 假 PTT：我的最愛（a 增加、s 找板名、y 全部看板、/ 關鍵字）、MobileComm 列表（d 刪、T 改標題、E 編輯）、文章（X 推文）。
     * 畫面照原始碼排，按鍵的反應也照原始碼。
     */
    private fun bbs(
        first: String,
        owner: Boolean = false,
        canPush: Boolean = true,
        mine: Boolean = true,
        deleteNotice: Boolean = false,
        deleteForm: Boolean = false,
        deleteFee: Boolean = false,
        deleteRemoves: Boolean = false,
        file: List<String> = EDITOR_FILE,
        aidGone: Boolean = false,
        aidAlert: String? = null,
        pushPrompt: String = "推 someone:",
        moderatorOnClosedBoard: Boolean = false,
        noBoo: Boolean = false,
        pushRoom: Int = 53,
    ): FakePtt {
        var at = first
        // 推文輸入框：「推 代號:」後面打了的字（pttbbs `getdata`：放不下的字丟掉、後面窄的還放得下照收）
        var pushed = ""
        fun typed(input: String): String = buildString {
            var width = pushed.sumOf { if (it.code < 0x80) 1 else 2 }
            append(pushed)
            for (c in input) {
                val w = if (c.code < 0x80) 1 else 2
                if (width + w <= pushRoom) {
                    append(c)
                    width += w
                }
            }
        }
        var editor = FakeEditor(file)
        // 編輯器的視窗：最上面那列是檔案第幾行（0 起）；Esc-L 的提示開著沒
        var top = 0
        var asking = false
        var cursorRow: Int? = null
        fun editorScreen(): String {
            if (editor.line - 1 < top) top = editor.line - 1
            if (editor.line - 1 > top + 22) top = editor.line - 23
            val rows = editor.screen(top).toMutableList()
            if (asking) rows[22] = "跳至第幾行:"
            cursorRow = editor.line - 1 - top
            editedFile = editor.file
            return (rows + editorStatus(editor.line, editor.column)).joinToString("\n")
        }
        return FakePtt(first) { input ->
            Thread.sleep(LAG_MS)
            val next: String? = when {
                // 我的最愛
                at == FAVORITES && input == "a" -> ADD_PROMPT
                at == ADD_PROMPT && input == "Test\r" -> FAVORITES_WITH_TEST
                at == ADD_PROMPT && input.endsWith("\r") -> FAVORITES
                at == FAVORITES && input == "s" -> SEARCH_PROMPT
                at == SEARCH_PROMPT && input == "Mob " -> CANDIDATES
                at == CANDIDATES && input == Keys.BACKSPACE.repeat(6) + "\r" -> FAVORITES
                at == FAVORITES && input == "y" -> ALL_BOARDS
                // 刪除、移動（pttbbs `fav_cmd_toggle_or_del`、`imovefav`，照原始碼排的）
                at == FAVORITES && input == "2\r" -> FAVORITES_CURSOR_2
                at == FAVORITES_CURSOR_2 && input == "v" -> FAVORITES_2_READ
                at == FAVORITES_2_READ && input == "V" -> FAVORITES_CURSOR_2
                at == FAVORITES_CURSOR_2 && input == "d" -> DELETE_FAVORITE_CONFIRM
                at == DELETE_FAVORITE_CONFIRM && input == "y\r" -> FAVORITES_WITHOUT_2
                at == DELETE_FAVORITE_CONFIRM && input.endsWith("\r") -> FAVORITES_CURSOR_2
                at == FAVORITES_CURSOR_2 && input == "M" -> MOVE_FAVORITE_PROMPT
                at == MOVE_FAVORITE_PROMPT && input == "1\r" -> FAVORITES_MOVED_2_TO_1
                at == MOVE_FAVORITE_PROMPT && input.endsWith("\r") -> MOVE_FAVORITE_BAD
                at == MOVE_FAVORITE_BAD -> FAVORITES_CURSOR_2
                at == ALL_BOARDS && input == "y" -> FAVORITES
                at == ALL_BOARDS && input == "/" -> KEYWORD_PROMPT
                at == KEYWORD_PROMPT && input == "手機\r" -> KEYWORD_RESULTS
                at == KEYWORD_PROMPT && input.endsWith("\r") -> NO_KEYWORD_MATCH
                at == NO_KEYWORD_MATCH && input == "\r" -> ALL_BOARDS
                at == KEYWORD_RESULTS && input == Keys.LEFT -> ALL_BOARDS
                // 推文
                at == ARTICLE && input == "X" -> when {
                    // 板主在禁止推文的板（pttbbs `comment` 的 `BRD_NO_COMMENTS`）：問要不要以管理身份強制推文，Enter 是不要
                    moderatorOnClosedBoard -> FORCED_PUSH_QUESTION
                    !canPush -> PUSH_DENIED
                    noBoo -> PUSH_TYPE_PROMPT_NO_BOO
                    owner -> replaceRow(COMMENT_PROMPT, 23, "→" + pushPrompt.drop(1))
                    else -> PUSH_TYPE_PROMPT
                }
                at == PUSH_DENIED && input == "\r" -> ARTICLE
                at == FORCED_PUSH_QUESTION && input == "\r" -> ARTICLE
                at == PUSH_TYPE_PROMPT_NO_BOO && input.length == 1 -> replaceRow(COMMENT_PROMPT, 23, pushPrompt)
                at == PUSH_TYPE_PROMPT && input == "2" -> replaceRow(COMMENT_PROMPT, 23, "噓" + pushPrompt.drop(1))
                at == PUSH_TYPE_PROMPT && input.length == 1 -> replaceRow(COMMENT_PROMPT, 23, pushPrompt)
                // 推文輸入框：打字回顯、Ctrl-C 清掉回到文章、Enter 問確定
                at.startsWith(ARTICLE_BODY) && at != ARTICLE && at != COMMENT_CONFIRM && input == Keys.ctrl('C') -> {
                    pushed = ""
                    ARTICLE
                }
                at.startsWith(ARTICLE_BODY) && at != ARTICLE && at != COMMENT_CONFIRM && input == "\r" -> COMMENT_CONFIRM
                at.startsWith(ARTICLE_BODY) && at != ARTICLE && at != COMMENT_CONFIRM && at != PUSH_TYPE_PROMPT && at != PUSH_DENIED &&
                    at != PUSH_TYPE_PROMPT_NO_BOO && at != FORCED_PUSH_QUESTION -> {
                    val line = at.lines()[23].let { it.substring(0, it.indexOf(':') + 1) }
                    pushed = typed(input)
                    replaceRow(ARTICLE, 23, line + pushed)
                }
                at == COMMENT_CONFIRM && input == "y\r" -> LIST
                // 搜尋作者 → 結果（游標在第 1 筆）；結果裡 Q 看文章代碼、左鍵退出搜尋；整個列表 # 打代碼跳到那篇（`select_by_aid`）
                at == LIST && input == "a" -> AUTHOR_PROMPT
                at == AUTHOR_PROMPT && input == "chanifa\r" -> RESULTS
                at == RESULTS && input == "Q" -> RESULTS_INFO
                at == RESULTS_INFO && input == "\r" -> RESULTS
                at == RESULTS && input == Keys.LEFT -> LIST
                at == LIST && input == "#" -> AID_ASK
                // 「使用限制」（pttbbs `select_by_aid` 的 `activity_nav_track`）：限速中按掉之後照樣跳過去，其他是拒絕、回到列表
                at == AID_ASK && input == "1f2-Ab_9\r" && aidAlert != null -> Fixtures.activityAlert(aidAlert, "操作太快，請放慢速度。")
                at.startsWith("  使用限制") && input == "\r" -> {
                    show(AID_ASK)
                    if (aidAlert == "限速中") LIST_ON_153897 else LIST
                }
                at == AID_ASK && input == "1f2-Ab_9\r" && !aidGone -> LIST_ON_153897
                at == AID_ASK && input.endsWith("\r") -> AID_NOT_FOUND
                at == AID_NOT_FOUND && input == "\r" -> LIST
                // 列表：游標、刪除、改標題、編輯
                at == LIST && input == "153897\r" -> LIST_ON_153897
                // 文章資訊（`Q`，`view_postinfo`）：移游標跟 Q 一起送；Enter 按掉框
                at == LIST && input == "153897\rQ" -> POST_INFO_153897
                at == LIST && input == "Q" -> POST_INFO_153909
                at == LIST && input == Keys.END + Keys.UP + "Q" -> POST_INFO_PINNED
                at == LIST_PARTLY_PINNED && input == Keys.END -> LIST_AT_END
                at == LIST_AT_END && input == Keys.END + Keys.UP + "Q" -> POST_INFO_PINNED
                at == LIST_AT_END && input == Keys.END + "Q" -> POST_INFO_RULES
                at.contains("文章代碼(AID)") && input == "\r" -> LIST
                // 文章頁「⋮」的「查詢文章資訊」：左鍵退回列表（游標停在剛剛那篇 153909），之後 Enter 再打開
                at == ARTICLE && input == Keys.LEFT -> LIST
                at == LIST && input == "\r" + Keys.CTRL_L -> ARTICLE
                at == LIST_ON_153897 && input == "d" -> when {
                    deleteFee -> DELETE_FORM_FEE
                    deleteForm -> DELETE_FORM
                    else -> replaceRow(LIST_ON_153897, 1, "請確定刪除(Y/N)?[N] ")
                }
                // 真機：整個畫面的表單，答 y 之後同一張表單印「已刪除文章。」、任意鍵
                at == DELETE_FORM && input == "y\r" -> DELETE_FORM_DONE
                at == DELETE_FORM_FEE && input == "y\r" -> DELETE_FORM_FEE_DONE
                at == DELETE_FORM_FEE_DONE && input == "\r" -> LIST_DELETED
                // 看板上人少：刪掉的那列不留，後面的往前移一號（pttbbs `SAFE_ARTICLE_DELETE_NUSER`）
                at == DELETE_FORM_DONE && input == "\r" -> if (deleteRemoves) LIST_REMOVED else LIST_DELETED
                // 真機：刪掉之後列表上疊一個「請按任意鍵繼續」（列表沒清掉）
                at.startsWith(LIST_HEADER) && at.lines()[1].startsWith("請確定刪除") && input == "y\r" ->
                    if (deleteNotice) DELETED_NOTICE else LIST_DELETED
                at == DELETED_NOTICE && input == "\r" -> LIST_DELETED
                at == LIST && input == "d" && mine -> replaceRow(LIST, 1, "請確定刪除(Y/N)?[N] ")
                at == LIST && input == "T" -> TITLE_PROMPT
                at == TITLE_PROMPT && input == Keys.ctrl('Y') + "要錢\r" -> FEE_CONFIRM
                at == FEE_CONFIRM && input == "n\r" -> LIST
                at == TITLE_PROMPT && input.endsWith("\r") -> TITLE_CONFIRM
                at == TITLE_CONFIRM && input == "y\r" -> LIST_RETITLED
                at == LIST && input == "E" -> {
                    editor = FakeEditor(file)
                    top = 0
                    editorScreen()
                }
                // 跳行（`prompt_goto_line`→`goto_line`：那一行放在畫面中間）
                at.contains("║插入│") && input == Keys.ESC + "L" -> {
                    asking = true
                    editorScreen()
                }
                at.contains("║插入│") && asking -> {
                    asking = false
                    input.trim().toIntOrNull()?.let {
                        editor.goTo(it)
                        top = (it - 1 - 11).coerceAtLeast(0)
                    }
                    editorScreen()
                }
                at.contains("║插入│") && input == Keys.ctrl('X') -> SAVE_PROMPT
                at.contains("║插入│") -> {
                    editor.type(input)
                    editorScreen()
                }
                at == SAVE_PROMPT && (input == "s\r" || input == "a\r") -> LIST
                else -> null
            }
            if (next != null) {
                at = next
                show(next, cursorRow.takeIf { next.contains("║插入│") })
            }
        }
    }

    private companion object {
        const val LAG_MS = 300L
        const val TEST_TIMEOUT_MS = 12_000L

        val FAVORITES = Fixtures.text("favorites")
        val FAVORITES_WITH_TEST = replaceRow(FAVORITES, 7, boardRow(5, "Test", "測試", "測試板"))
        // 游標從第 1 筆（第 3 列）移到第 2 筆（第 4 列）
        val FAVORITES_CURSOR_2: String = FAVORITES.lines().let { rows ->
            replaceRow(replaceRow(FAVORITES, 3, " " + rows[3].drop(1)), 4, ">" + rows[4].drop(1))
        }
        // 游標在第 2 筆、按了 v：那一列板名前的「ˇ」變成兩格空白
        val FAVORITES_2_READ: String = replaceRow(FAVORITES_CURSOR_2, 4, FAVORITES_CURSOR_2.lines()[4].replaceFirst("ˇ", "  "))
        val DELETE_FAVORITE_CONFIRM = replaceRow(FAVORITES_CURSOR_2, 23, "你確定刪除嗎? [N/y]")
        // 刪掉第 2 筆：後面的往上補、序號重排，游標留在第 4 列
        val FAVORITES_WITHOUT_2: String = FAVORITES.lines().let { rows ->
            var s = replaceRow(FAVORITES, 4, ">" + rows[5].drop(1).replaceFirst(" 3 ", " 2 "))
            s = replaceRow(s, 5, rows[6].replaceFirst(" 4 ", " 3 "))
            replaceRow(s, 6, "")
        }
        val MOVE_FAVORITE_PROMPT = replaceRow(FAVORITES_CURSOR_2, 22, "請輸入新次序:")
        val MOVE_FAVORITE_BAD = replaceRow(FAVORITES_CURSOR_2, 23, " ◆ 輸入範圍有誤!                                                [按任意鍵繼續]")
        // 第 2 筆移到第 1 位：兩筆對調序號、游標留在第 4 列
        val FAVORITES_MOVED_2_TO_1: String = FAVORITES.lines().let { rows ->
            replaceRow(replaceRow(FAVORITES, 3, " " + rows[4].drop(1).replaceFirst(" 2 ", " 1 ")), 4, ">" + rows[3].drop(1).replaceFirst(" 1 ", " 2 "))
        }
        // 我的最愛按 y 列出全部看板：第 1 列變「[y]只列最愛」，最下面那列還是「我的最愛」（真機 `board-keyword-results`；
        // 「看板列表」是分類、即時熱門看板的列表）
        val ALL_BOARDS = replaceRow(
            replaceRow(FAVORITES, 1, "[y]只列最愛 [→]進入 [s]找看板 [/]搜尋 [c]新文章 [S]排序 [PgUp]上頁 [PgDn]下頁"),
            23,
            Fixtures.text("board-keyword-results").lines()[23],
        )
        val SEARCH_PROMPT = replaceRow(
            replaceRow(FAVORITES, 0, "【 搜尋全站看板 】  (若要限定搜尋範圍為目前列表請改用 Ctrl-S)"),
            1,
            "請輸入看板名稱(按空白鍵自動搜尋): ",
        )
        val ADD_PROMPT = replaceRow(
            replaceRow(FAVORITES, 0, "【 增加我的最愛 】"),
            1,
            "請輸入欲加入的看板名稱(按空白鍵自動搜尋)：",
        )
        val CANDIDATES: String = run {
            var s = replaceRow(SEARCH_PROMPT, 1, "請輸入看板名稱(按空白鍵自動搜尋): Mobile")
            s = replaceRow(s, 2, "────────────────────────────────相關資訊一覽表────────────────────────────────")
            s = replaceRow(s, 3, "MobileComm   Mobile_Fav")
            s = replaceRow(s, 4, "MobilePay    ...")
            s = replaceRow(s, 5, "Mobile-game")
            s = replaceRow(s, 6, "MobileSales")
            (7..23).fold(s) { acc, row -> replaceRow(acc, row, "") }
        }
        val KEYWORD_PROMPT = replaceRow(ALL_BOARDS, 22, "請輸入看板中文關鍵字:")
        val KEYWORD_RESULTS: String = (4..6).fold(replaceRow(ALL_BOARDS, 3, boardRow(1, "MobileComm", "資訊", "[通訊] 手機o平板o資費 請進!"))) { acc, row ->
            replaceRow(acc, row, "")
        }
        val NO_KEYWORD_MATCH = replaceRow(ALL_BOARDS, 23, " ◆ 沒有任何看板標題有此關鍵字                          [按任意鍵繼續]")

        val LIST = Fixtures.text("article-list")
        val LIST_HEADER = LIST.lines()[0]
        val LIST_ON_153897 = LIST.replace(">153909", " 153909").replace(" 153897", ">153897")
        /** 按 End 之後：游標在最後一篇置底文上。 */
        val LIST_AT_END = LIST.replace(">153909", " 153909").replace("    ★  !", ">   ★  !")
        /** 離最後面十來篇的那頁（從它前面 10 篇列起）：最下面只露出第一篇置底文，板規在下一頁。 */
        val LIST_PARTLY_PINNED: String = LIST_ON_153897.lines().toMutableList().also { lines ->
            lines.add(3, Fixtures.articleRow(153891))
            lines.removeAt(22 + 1)
        }.joinToString("\n")
        val LIST_DELETED = replaceRow(LIST_ON_153897, 8, Fixtures.articleRow(153897, push = "34", mark = '+', date = "11/06", author = "-", title = "(本文已被刪除) [chanifa]", cursor = ">"))
        /** 刪掉的那列不留：153897 換成原本的下一篇（mizukawa 的 153898）。 */
        val LIST_REMOVED = replaceRow(LIST_ON_153897, 8, Fixtures.articleRow(153897, push = "12", mark = '+', date = "11/06", author = "mizukawa", title = "[購機] 安卓機選擇", cursor = ">"))
        val DELETE_PROMPT = replaceRow(LIST, 1, "請確定刪除(Y/N)?[N] ")
        val DELETE_FORM = Fixtures.text("delete-form")
        val DELETE_FORM_DONE = Fixtures.text("delete-form-done")
        val DELETE_FORM_FEE = Fixtures.text("delete-form-fee")
        val DELETE_FORM_FEE_DONE = Fixtures.text("delete-form-fee-done")
        val DELETED_NOTICE = replaceRow(
            replaceRow(replaceRow(LIST_DELETED, 1, "請確定刪除(Y/N)?[N] y"), 14, "正在刪除文章: [討論] s24u 綠線案例"),
            23,
            " ▄▄▄▄▄▄▄▄▄▄▄▄▄▄▄ 請按任意鍵繼續 ▄▄▄▄▄▄▄▄▄▄▄▄▄▄▄   ",
        )
        val TITLE_PROMPT = replaceRow(LIST, 22, "標題：[問題] 谷歌地圖GPS無法定位問題")
        val TITLE_CONFIRM = replaceRow(LIST, 22, "確定(Y/N)?[n] ")
        val FEE_CONFIRM = replaceRow(LIST, 22, "修改此標題需扣除全部稿費 120 Ptt幣，確定(Y/N)?[n] ")
        val LIST_RETITLED = replaceRow(LIST, 20, Fixtures.articleRow(153909, push = "  ", mark = '+', date = "11/07", author = "ansonptt", title = "[問題] 新標題", cursor = ">"))

        /**
         * 文章資訊的框（pttbbs `view_postinfo`，照原始碼排的）：疊在 [base] 游標那列 [cursorRow] 的下面（放不下、或超過畫面 2/3 就放上面），
         * 內容的右邊界「│」在第 76 欄；框的另一邊清一列，最下面 `pressanykey`。
         */
        fun postInfo(base: String, cursorRow: Int, aid: String, title: String, price: String = "這一篇文章值 34 Ptt幣"): String {
            fun boxRow(text: String) = text + " ".repeat(maxOf(1, 76 - text.sumOf { if (Screen.isWide(it)) 2 else 1 })) + "│"
            val box = listOf(
                "┌" + "─".repeat(37) + "┐",
                boxRow("│ 文章代碼(AID): #$aid (MobileComm) [ptt.cc] $title"),
                boxRow("│ 文章網址: https://www.ptt.cc/bbs/MobileComm/M.1762412345.A.1B2.html"),
                boxRow("│ $price"),
                "└" + "─".repeat(37) + "┘",
            )
            val below = cursorRow + box.size + 1 <= 23 && cursorRow < 15
            val first = if (below) cursorRow + 1 else cursorRow - box.size
            var s = replaceRow(base, if (below) first + box.size else first - 1, " ")
            box.forEachIndexed { i, line -> s = replaceRow(s, first + i, line) }
            return replaceRow(s, 23, " ▄▄▄▄▄▄▄▄▄▄▄▄▄▄▄ 請按任意鍵繼續 ▄▄▄▄▄▄▄▄▄▄▄▄▄▄▄   ")
        }
        // 搜作者 chanifa 的結果：2 筆（序號是結果裡的第幾筆），第 1 筆就是整個列表的 153897
        val AUTHOR_PROMPT = replaceRow(LIST, 23, "搜尋作者: ")
        val RESULTS: String = run {
            val lines = LIST.replace("看板《MobileComm》", "系列《MobileComm》").lines().toMutableList()
            for (row in 3 until 23) lines[row] = ""
            lines[3] = Fixtures.articleRow(1, push = "34", mark = '+', date = "11/06", author = "chanifa", title = "[討論] s24u 綠線案例", cursor = ">")
            lines[4] = Fixtures.articleRow(2, push = "10", mark = '+', author = "chanifa", title = "[討論] 國外Samsung fold8 綠線案例")
            lines[23] = " 系列文章  (^P)發表 (y)回應 (X)推文 (d)刪除 (→)閱讀 (b)進板  (←)離開 (h)說明"
            lines.joinToString("\n")
        }
        val RESULTS_INFO = postInfo(RESULTS, cursorRow = 3, aid = "1f2-Ab_9", title = "[討論] s24u 綠線案例")
        val AID_ASK = replaceRow(LIST, 23, "搜尋文章代碼(AID): #")
        val AID_NOT_FOUND = replaceRow(
            replaceRow(replaceRow(LIST, 21, " "), 22, "找不到這個文章代碼(AID)，可能是文章已消失，或是你找錯看板了"),
            23, " ▄▄▄▄▄▄▄▄▄▄▄▄▄▄▄ 請按任意鍵繼續 ▄▄▄▄▄▄▄▄▄▄▄▄▄▄▄   ",
        )
        val POST_INFO_153897 = postInfo(LIST_ON_153897, cursorRow = 8, aid = "1f2-Ab_9", title = "[討論] s24u 綠線案例")
        val POST_INFO_153909 = postInfo(LIST, cursorRow = 20, aid = "1fA0zz-Q", title = "[問題] 谷歌地圖GPS")
        val POST_INFO_PINNED = postInfo(LIST, cursorRow = 21, aid = "1Zz9_-aB", title = "[置底] 2024下半年閒聊區", price = "特殊文章，無價格記錄")
        val POST_INFO_RULES = postInfo(LIST_AT_END, cursorRow = 22, aid = "1Zz9_-aC", title = "[公告] MobileComm 板規", price = "特殊文章，無價格記錄")

        val ARTICLE = Fixtures.text("article")
        val ARTICLE_BODY = ARTICLE.lines().take(23).joinToString("\n")
        val PUSH_TYPE_PROMPT = replaceRow(ARTICLE, 23, "您覺得這篇文章 1.值得推薦 2.給它噓聲 3.只加→註解 [1]? ")
        val COMMENT_PROMPT = replaceRow(ARTICLE, 23, "推 someone:")
        val COMMENT_CONFIRM = replaceRow(ARTICLE, 23, "推 someone:嘘一下                                        確定[y/N]:")
        /** 板上不給噓（`BRD_NO_DOWNVOTE`）：選單沒有「2.給它噓聲」。 */
        val PUSH_TYPE_PROMPT_NO_BOO = replaceRow(ARTICLE, 23, "您覺得這篇文章 1.值得推薦 3.只加→註解 [1]? ")
        val FORCED_PUSH_QUESTION = replaceRow(ARTICLE, 23, "此板目前禁止推文，要以管理身份強制推文嗎？ [y/N]: ")
        val PUSH_DENIED = replaceRow(ARTICLE, 23, " ◆ 本板禁止快速連續推文，請再等 42 秒                  [按任意鍵繼續]")

        /** 照 pttbbs `brdlist_coldefs` 排一列看板：序號 7 欄、空白、未讀 2 欄、板名 13 欄、分類 4 欄、空白、◎、標題。 */
        fun boardRow(index: Int, name: String, category: String, title: String) =
            "%7d ".format(index) + "  " + name.padEnd(13) + category + " ◎" + title

        fun editorStatus(line: Int, column: Int = 1) = " 編輯文章  (^Z)說明 (^X)存檔 (^C)色碼 (^V)彩色   ║插入│aipr║%3d:%3d".format(line, column)

        /** 打進編輯器會被切成兩行的一段（312 個中文字，624 byte），與切成的兩行（沒有空白：切在放不下的那個字前面）。 */
        val LONG_PARAGRAPH = "這一段故意打得很長，看看下面那一行會不會被切壞。".repeat(13)
        val LONG_PARAGRAPH_ROWS = listOf(LONG_PARAGRAPH.take(255), LONG_PARAGRAPH.drop(255))
        val EDITOR = replaceRow(List(24) { "" }.joinToString("\n"), 23, editorStatus(1))
        fun editorAt(line: Int) = replaceRow(EDITOR, 23, editorStatus(line))
        val OLD_BODY = listOf("第一行", "", "第三行")
        val EDITOR_FILE = listOf(
            "作者: ansonptt (安森) 看板: MobileComm",
            "標題: [問題] 谷歌地圖GPS無法定位問題",
            "時間: Fri Nov  7 10:00:00 2026",
            "",
        ) + OLD_BODY + listOf("--", "※ 發信站: 批踢踢實業坊(ptt.cc), 來自: 1.2.3.4 (臺灣)")
        const val PUSHES = 30

        /** 第 [n] 則推文在文章頁看到的樣子，與在編輯器裡的樣子（ESC 畫成「*」，pttbbs `FormatCommentString`、`edit_outs_attr_n`）。 */
        fun viewPush(n: Int) = "推 user$n".padEnd(14) + ": 第 $n 則推文".let { it + " ".repeat(40) } + " 11/07 10:%02d".format(n)
        fun editorPush(n: Int) = "*[1;37m推 *[33m" + "user$n".padEnd(12) + "*[m*[33m: 第 $n 則推文" + " ".repeat(40) + "*[m 11/07 10:%02d".format(n)
        val FILE_WITH_PUSHES = EDITOR_FILE + listOf("※ 文章網址: https://www.ptt.cc/bbs/MobileComm/M.1.A.html") + (1..PUSHES).map(::editorPush)
        val SAVE_PROMPT: String = replaceRow(
            replaceRow(List(24) { "" }.joinToString("\n"), 0, "檔案處理"),
            2,
            "確定要儲存檔案嗎？ ",
        )
    }
}
