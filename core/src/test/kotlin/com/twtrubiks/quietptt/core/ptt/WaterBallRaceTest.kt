package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.ptt.ShiftingBoard.Post
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 水球剛好搶在 App 送的鍵之前到 PTT：那個鍵被拿去收掉水球，App 送的時候還不知道（[everyFrame]）。
 * 每個操作都從第 1 個 frame 試到最後一個：做成了要跟沒有水球時一模一樣，沒做成就要丟例外、什麼都沒改。
 * 看板是 [ShiftingBoard]。
 */
class WaterBallRaceTest {
    private val connections = FakeConnections()
    private val a = Post("me", "[測試] 甲", pushes = listOf("一樓"))
    private val b = Post("me", "[測試] 乙")
    private val c = Post("other", "[問卦] 丙")
    private val posts = listOf(a, b, c)

    @After
    fun tearDown() {
        connections.close()
    }

    private fun Post.row(index: Int) = ArticleSummary(index, null, null, date, author, title)

    /** 做成了：看板要符合 [done]、回傳值跟沒有水球時一樣；丟了例外：看板要跟原來一樣。 */
    private fun <T> everyFrame(done: (ShiftingBoard) -> Boolean = { it.posts == posts }, action: suspend Session.() -> T) {
        val all = connections.everyFrame({ ShiftingBoard(posts) }, { it.ptt }, prepare = { showBoard("Test") }, action = action)
        for (one in all) {
            if (one.result.isFailure) {
                assertEquals("$one", posts, one.board.posts)
            } else {
                assertTrue("$one ${one.board.posts}", done(one.board))
                assertEquals("$one", all.first().result, one.result)
            }
        }
    }

    @Test
    fun aPushIsNeverLostQuietly() =
        everyFrame({ it.posts[0].pushes == listOf("一樓", "二樓 ok") }) { push("Test", ArticleRef.Numbered(1), PushType.PUSH, "二樓 ok", row = a.row(1)) }

    @Test
    fun aRetitleIsNeverLostOrGarbled() =
        everyFrame({ it.posts[1].title == "[測試] 乙改" }) { editTitle("Test", 2, "[測試] 乙改", row = b.row(2)); Unit }

    @Test
    fun aDeleteIsNeverLostQuietly() =
        everyFrame({ it.posts == listOf(a, c) }) { deleteArticle("Test", 2, row = b.row(2)); Unit }

    @Test
    fun theRightArticleOpensAnyway() =
        everyFrame { openArticle("Test", ArticleRef.Numbered(1), row = a.row(1)).screen.lines }

    @Test
    fun theRightArticleOpensWithoutARowToCompare() =
        everyFrame { openArticle("Test", ArticleRef.Numbered(1)).screen.lines }

    @Test
    fun theSearchLooksForTheWholeWord() =
        everyFrame { searchArticles("Test", ArticleSearch(SearchKind.AUTHOR, "other"))?.articles?.map { it.title } }
}
