package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.ptt.ShiftingBoard.Post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 推文、改標題、刪文途中連線斷了（[com.twtrubiks.quietptt.core.transport.FakePtt.hangUpAtFrame]）：從第 1 個 frame 試到最後一個。
 * PTT 收到最後確認、已經做下去的要說「不確定有沒有成功」（[UnconfirmedException]），還沒做的才是單純的斷線。
 */
class LostConnectionTest {
    private val connections = FakeConnections()
    private val a = Post("me", "[測試] 甲", pushes = listOf("一樓"))
    private val b = Post("me", "[測試] 乙")
    private val posts = listOf(a, b, Post("other", "[問卦] 丙"))

    @After
    fun tearDown() {
        connections.close()
    }

    private fun Post.row(index: Int) = ArticleSummary(index, null, null, date, author, title)

    private fun everyFrame(action: suspend Session.() -> Unit) = runBlocking(Dispatchers.IO) {
        suspend fun run(frame: Int): Pair<ShiftingBoard, Result<Unit>> {
            val board = ShiftingBoard(posts)
            val session = connections.connect(board.ptt)
            session.showBoard("Test")
            if (frame > 0) board.ptt.hangUpAtFrame(frame)
            return board to runCatching { withTimeout(40_000) { session.action() } }
        }
        val (calm, done) = run(0)
        assertTrue("$done", done.isSuccess && calm.posts != posts)
        val all = (1..calm.ptt.frames).map { frame -> async { run(frame) } }.awaitAll().filter { (_, result) -> result.isFailure }
        for ((board, result) in all) {
            val error = result.exceptionOrNull()
            assertEquals("$error ${board.posts}", board.posts != posts, error is UnconfirmedException)
            assertTrue("$error", error is UnconfirmedException || error is SessionClosedException)
        }
        // 前面至少一次還沒做、至少一次做下去了
        assertEquals(setOf(true, false), all.map { (_, result) -> result.exceptionOrNull() is UnconfirmedException }.toSet())
    }

    @Test
    fun aPush() = everyFrame { push("Test", ArticleRef.Numbered(1), PushType.PUSH, "二樓 ok", row = a.row(1)) }

    @Test
    fun aRetitle() = everyFrame { editTitle("Test", 2, "[測試] 乙改", row = b.row(2)) }

    @Test
    fun aDelete() = everyFrame { deleteArticle("Test", 2, row = b.row(2)) }
}
