package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.ptt.ShiftingBoard.Post
import com.twtrubiks.quietptt.core.terminal.Keys
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 列表列出來之後序號位移了（別人刪文、搜尋結果重算）、列表的回應分兩段到、上一個操作的鍵還沒回應就被取消、在終端畫面換了別篇：
 * 開文章、推文、刪文不落到別篇，搜尋結果不混進別的文章。
 * 看板是 [ShiftingBoard]。
 */
class ListShiftTest {
    private val connections = FakeConnections()
    private val a = Post("me", "[測試] 甲")
    private val b = Post("me", "[測試] 乙")
    private val c = Post("me", "[測試] 丙")
    private val d = Post("me", "[測試] 丁")
    private val other = Post("other", "[問卦] 別人的")

    @After
    fun tearDown() {
        connections.close()
    }

    private fun Post.row(index: Int) = ArticleSummary(index, null, null, date, author, title)

    private fun ArticleText.shows(post: Post) = lines.any { it.contains("這是「${post.title}」") }

    private fun <T> onBoard(vararg posts: Post, test: suspend CoroutineScope.(ShiftingBoard, Session) -> T): T = runBlocking {
        val board = ShiftingBoard(posts.toList())
        val session = connections.connect(board.ptt)
        withTimeout(TEST_TIMEOUT_MS) { test(board, session) }
    }

    private suspend fun refused(action: suspend () -> Unit) {
        try {
            action()
        } catch (e: RefusedException) {
            assertEquals(Session.ARTICLE_GONE, e.message)
            return
        }
        fail("找不到那篇不該成功")
    }

    @Test
    fun openingFollowsTheArticleInSearchResults() = onBoard(other, a, b, c, d) { board, session ->
        val results = session.searchArticles("Test", BY_ME)!!
        assertEquals(listOf("甲", "乙", "丙", "丁"), results.articles.map { it.title.takeLast(1) })
        board.posts = listOf(other, b, c, d)
        // 原本的第 3 筆是丙，現在是丁
        assertTrue(session.wholeArticle("Test", ArticleRef.Numbered(3), BY_ME, results.articles[2]).shows(c))
        // 最後一筆的序號 PTT 上已經沒有了
        assertTrue(session.wholeArticle("Test", ArticleRef.Numbered(4), BY_ME, results.articles[3]).shows(d))
    }

    @Test
    fun openingFollowsTheArticleToThePageBefore() {
        val many = (1..45).map { Post("user$it", "第 $it 篇") }
        onBoard(*many.toTypedArray()) { board, session ->
            session.showBoard("Test")
            board.posts = many.drop(1)
            assertTrue(session.wholeArticle("Test", ArticleRef.Numbered(21), row = many[20].row(21)).shows(many[20]))
        }
    }

    @Test
    fun pushingGoesToTheSameArticle() = onBoard(a, b, c, d) { board, session ->
        session.showBoard("Test")
        board.posts = listOf(b, c, d)
        session.push("Test", ArticleRef.Numbered(3), PushType.PUSH, "推丙", row = c.row(3))
        assertEquals(listOf(emptyList(), listOf("推丙"), emptyList<String>()), board.posts.map { it.pushes })
    }

    @Test
    fun deletingAndRetitlingGoToTheSameArticle() = onBoard(a, b, c, d) { board, session ->
        session.showBoard("Test")
        board.posts = listOf(b, c, d)
        session.editTitle("Test", 4, "[測試] 丁改", row = d.row(4))
        assertEquals(listOf("乙", "丙", "丁改"), board.posts.map { it.title.removePrefix("[測試] ") })
        session.deleteArticle("Test", 3, row = c.row(3))
        assertEquals(listOf("乙", "丁改"), board.posts.map { it.title.removePrefix("[測試] ") })
    }

    @Test
    fun nothingIsTouchedWhenTheArticleIsGone() = onBoard(a, b, c, d) { board, session ->
        session.showBoard("Test")
        // 丙不見了，第 3 篇換成同一個人同一天的丁
        board.posts = listOf(a, b, d)
        refused { session.deleteArticle("Test", 3, row = c.row(3)) }
        refused { session.editTitle("Test", 3, "[測試] 改", row = c.row(3)) }
        session.searchArticles("Test", BY_ME)
        refused { session.push("Test", ArticleRef.Numbered(3), PushType.PUSH, "推丙", BY_ME, c.row(3)) }
        refused { session.openArticle("Test", ArticleRef.Numbered(3), BY_ME, c.row(3)) }
        assertEquals(listOf(a, b, d), board.posts)
    }

    @Test
    fun aRetitledArticleStillOpens() {
        // 列表的標題改了、標頭還是舊的；列出來之後又改了一次
        val sold = Post("seller", "[已售] 手機", headerTitle = "[販售] 手機")
        onBoard(other, sold, a) { board, session ->
            session.showBoard("Test")
            assertTrue(session.wholeArticle("Test", ArticleRef.Numbered(2), row = sold.row(2)).shows(sold))
            val again = sold.copy(title = "[徵求] 手機")
            board.posts = listOf(other, again, a)
            assertTrue(session.wholeArticle("Test", ArticleRef.Numbered(2), row = sold.row(2)).shows(again))
        }
    }

    @Test
    fun anArticleLeftOpenIsNotTakenForAnother() = onBoard(a, b, other) { _, session ->
        session.openArticle("Test", ArticleRef.Numbered(1), row = a.row(1))
        val opened = session.openArticle("Test", ArticleRef.Numbered(2), row = b.row(2))
        assertTrue((ArticleText.EMPTY + opened).shows(b))
    }

    @Test
    fun aDeletedRowIsToldRightAway() = onBoard(a, Post("-", "(本文已被刪除) [me]"), c) { _, session ->
        session.showBoard("Test")
        try {
            session.openArticle("Test", ArticleRef.Numbered(2))
            fail("被刪的打不開")
        } catch (e: RefusedException) {
            assertEquals("這篇文章已經被刪了", e.message)
        }
    }

    @Test
    fun aHiddenRowIsToldRightAway() = onBoard(a, Post("someone", "[已隱藏]", kind = "隱"), c) { _, session ->
        session.showBoard("Test")
        try {
            session.openArticle("Test", ArticleRef.Numbered(2))
            fail("隱藏的打不開")
        } catch (e: RefusedException) {
            assertEquals("這篇文章被隱藏了，打不開", e.message)
        }
    }

    @Test
    fun aHalfDrawnListIsNotTakenAsTheResults() {
        val posts = (1..40).map { if (it % 4 == 0) Post("me", "我的第 $it 篇") else Post("user$it", "第 $it 篇") }
        onBoard(*posts.toTypedArray()) { board, session ->
            session.showBoard("Test")
            for (split in listOf(0.1, 0.5, 0.95)) {
                board.splitAt = split
                val results = session.reloadBoard("Test", BY_ME)!!
                assertEquals("切在 $split", (1..10).map { it to "me" }, results.articles.map { it.index to it.author })
                assertEquals(Page.Drawing.DONE, results.drawing)
            }
        }
    }

    /** 按鍵送出去、還沒回應就取消 [action]（使用者返回、點了別的）。 */
    private suspend fun ShiftingBoard.cancelInFlight(action: suspend () -> Unit) = coroutineScope {
        val sent = ptt.received.size
        val job = launch { action() }
        while (ptt.received.size == sent) delay(5)
        delay(50)
        job.cancelAndJoin()
    }

    @Test
    fun theNextArticleWaitsForTheBackKeyStillInFlight() = onBoard(a, b, c) { board, session ->
        session.openArticle("Test", ArticleRef.Numbered(1), row = a.row(1))
        board.lagMs = LAG_MS
        // 返回之後馬上點下一篇：看板那一頁的左鍵送出去了、還沒回來就被取消
        board.cancelInFlight { session.showBoard("Test") }
        assertTrue(session.wholeArticle("Test", ArticleRef.Numbered(2), row = b.row(2)).shows(b))
        assertFalse("多按了左鍵，退出看板了", board.left)
    }

    @Test
    fun goingBackWaitsForThePageStillInFlight() = onBoard(a.copy(pages = 3), b) { board, session ->
        session.openArticle("Test", ArticleRef.Numbered(1), row = a.row(1))
        board.lagMs = LAG_MS
        board.cancelInFlight { session.articlePage("Test", ArticleRef.Numbered(1), line = 30, row = a.row(1)) }
        assertEquals(2, session.showBoard("Test").articles.size)
        assertFalse(board.left)
    }

    @Test
    fun aSearchLeftAtItsPromptIsCancelled() = onBoard(a, other, b) { board, session ->
        session.showBoard("Test")
        board.lagMs = LAG_MS
        // 按了搜尋馬上返回：PTT 停在「搜尋作者:」
        board.cancelInFlight { session.searchArticles("Test", BY_ME) }
        assertTrue(session.wholeArticle("Test", ArticleRef.Numbered(3), row = b.row(3)).shows(b))
        assertEquals(3, session.showBoard("Test").articles.size)
        assertFalse(board.left)
    }

    @Test
    fun anArticleOpenedInTheTerminalIsNotTakenForTheOneOnScreen() = onBoard(a.copy(pages = 3), b) { board, session ->
        val row = b.row(2)
        for (action in listOf<suspend () -> Unit>(
            { assertTrue((ArticleText.EMPTY + session.openArticle("Test", ArticleRef.Numbered(2), row = row)).shows(b)) },
            { session.push("Test", ArticleRef.Numbered(2), PushType.PUSH, "推乙", row = row) },
        )) {
            session.openArticle("Test", ArticleRef.Numbered(2), row = row)
            // 在終端畫面退出去、打開甲、翻到第 2 頁：看不到標頭
            for (keys in listOf(Keys.LEFT, "1\r", "\r", Keys.PAGE_DOWN)) {
                val before = session.screens.value
                session.typeInTerminal(keys)
                session.screens.first { it !== before }
            }
            action()
        }
        assertEquals(emptyList<String>(), board.posts[0].pushes)
        assertEquals(listOf("推乙"), board.posts[1].pushes)
    }

    @Test
    fun anotherSearchTypedInTheTerminalIsNotTakenForOurs() = onBoard(a, other, b) { _, session ->
        session.searchArticles("Test", BY_ME)
        for (keys in listOf(Keys.LEFT, "a", "other\r")) {
            val before = session.screens.value
            session.typeInTerminal(keys)
            session.screens.first { it !== before }
        }
        assertEquals(listOf("me", "me"), session.searchArticles("Test", BY_ME)!!.articles.map { it.author })
    }

    @Test
    fun anUpdateInTwoPiecesIsOnlySeenWhole() = onBoard(a.copy(pages = 3), other, b) { board, session ->
        session.showBoard("Test")
        board.synchronized = true
        val seen = CopyOnWriteArrayList<Page>()
        val watching = launch(Dispatchers.Default) { session.screens.collect { seen += ScreenParser.parse(it) } }
        for (split in listOf(0.01, 0.3, 0.6, 0.99)) {
            board.splitAt = split
            assertTrue(session.wholeArticle("Test", ArticleRef.Numbered(1), row = a.row(1)).shows(a))
            assertEquals(2, session.searchArticles("Test", BY_ME)!!.articles.size)
            assertEquals(3, session.showBoard("Test").articles.size)
        }
        watching.cancelAndJoin()
        val half = seen.filter { it is Page.Unknown || it is Page.ArticleList && it.drawing == Page.Drawing.PARTIAL }
        assertTrue("看到畫到一半的：${half.firstOrNull()?.screen}", half.isEmpty())
    }

    private companion object {
        /** 比「返回之後點下一篇」的間隔長。 */
        const val LAG_MS = 300L
        const val TEST_TIMEOUT_MS = 20_000L
        val BY_ME = ArticleSearch(SearchKind.AUTHOR, "me")
    }
}
