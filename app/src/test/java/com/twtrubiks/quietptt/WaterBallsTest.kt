package com.twtrubiks.quietptt

import com.twtrubiks.quietptt.core.ptt.WaterBall
import com.twtrubiks.quietptt.core.ptt.WaterBallResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 水球的紀錄（只在記憶體）：一個對象一串、沒看的幾顆、提醒；內容與代號的檢查、結果的字。 */
class WaterBallsTest {
    @Test
    fun receivedBallsAreGroupedByPeerNewestThreadFirst() {
        val balls = WaterBalls()
        balls.signedIn("me")
        balls.received(WaterBall("alice", "安安"), notify = true)
        balls.received(WaterBall("bob", "在嗎"), notify = true)
        balls.received(WaterBall("Alice", "哈囉"), notify = true)
        assertEquals(listOf("alice", "bob"), balls.threads.map { it.peer })
        assertEquals(listOf("安安", "哈囉"), balls.threads[0].messages.map { it.text })
        assertEquals(2, balls.threads[0].unread)
        assertEquals(3, balls.unread)
        assertEquals(WaterBall("Alice", "哈囉"), balls.banner)
    }

    @Test
    fun theOpenConversationIsNeitherUnreadNorAnnounced() {
        val balls = WaterBalls()
        balls.received(WaterBall("alice", "安安"), notify = true)
        balls.viewing("ALICE")
        assertEquals(0, balls.unread)
        assertNull(balls.banner)
        balls.received(WaterBall("alice", "還在嗎"), notify = true)
        assertEquals(0, balls.unread)
        assertNull(balls.banner)
        // 別人丟來的照樣提醒
        balls.received(WaterBall("bob", "嗨"), notify = true)
        assertEquals("bob", balls.banner?.from)
        balls.viewing(null)
        balls.received(WaterBall("alice", "掰"), notify = true)
        assertEquals(1, balls.thread("alice").unread)
    }

    @Test
    fun ballsReceivedInTheBackgroundAreSummedUpOnReturn() {
        val balls = WaterBalls()
        balls.foreground(false)
        balls.received(WaterBall("alice", "安安"), notify = true)
        balls.received(WaterBall("bob", "在嗎"), notify = true)
        balls.received(WaterBall("Alice", "哈囉"), notify = true)
        // 在背景不一顆一顆跳，照樣算沒看
        assertNull(balls.banner)
        assertNull(balls.away)
        assertEquals(3, balls.unread)
        balls.foreground(true)
        assertEquals(WaterAway(3, listOf("alice", "bob")), balls.away)
        assertEquals("你不在的時候收到 3 顆水球", waterAwayLabel(balls.away!!))
        balls.dismissAway()
        assertNull(balls.away)
        // 下一次回來沒有新的就不再跳
        balls.foreground(false)
        balls.foreground(true)
        assertNull(balls.away)
        // 回到前景之後收到的照平常跳
        balls.received(WaterBall("bob", "嗨"), notify = true)
        assertEquals("bob", balls.banner?.from)
    }

    @Test
    fun openingTheOnlySendersConversationClosesTheSummary() {
        val balls = WaterBalls()
        balls.foreground(false)
        balls.received(WaterBall("alice", "安安"), notify = true)
        balls.received(WaterBall("alice", "在嗎"), notify = false)
        balls.foreground(true)
        // 提醒關著的時候收到的不算進去
        assertEquals(WaterAway(1, listOf("alice")), balls.away)
        balls.viewing("Alice")
        assertNull(balls.away)
    }

    @Test
    fun withTheReminderOffBallsAreStillKept() {
        val balls = WaterBalls()
        balls.received(WaterBall("alice", "安安"), notify = false)
        assertNull(balls.banner)
        assertEquals(1, balls.unread)
    }

    @Test
    fun dismissingOnlyClosesTheBallItWasShownFor() {
        val balls = WaterBalls()
        val first = WaterBall("alice", "安安")
        balls.received(first, notify = true)
        val second = WaterBall("bob", "嗨")
        balls.received(second, notify = true)
        // 第一顆的時間到了：現在顯示的是第二顆，不收
        balls.dismissBanner(first)
        assertEquals(second, balls.banner)
        balls.dismissBanner(second)
        assertNull(balls.banner)
    }

    @Test
    fun signingInAsSomeoneElseForgetsEverything() {
        val balls = WaterBalls()
        balls.signedIn("me")
        balls.received(WaterBall("alice", "安安"), notify = true)
        balls.signedIn("ME")
        assertEquals(1, balls.threads.size)
        balls.signedIn("other")
        assertTrue(balls.threads.isEmpty())
        assertNull(balls.banner)
    }

    @Test
    fun textIsOneLineAndFitsThePrompt() {
        assertEquals("安安 在嗎", cleanWaterText("  安安\n在嗎\t"))
        assertEquals("請輸入內容", waterTextProblem(" \n "))
        // 27 個中文字 54 byte 剛好；再多一個就太長
        assertNull(waterTextProblem("一".repeat(27)))
        assertTrue(waterTextProblem("一".repeat(27) + "a")!!.startsWith("太長了"))
    }

    @Test
    fun userIdsAreLettersAndDigits() {
        assertTrue(validUserId("someone"))
        assertTrue(validUserId(" a1 "))
        assertFalse(validUserId("a"))
        assertFalse(validUserId("1abc"))
        assertFalse(validUserId("some_one"))
        assertFalse(validUserId("abcdefghijklm"))
    }

    @Test
    fun onlyDeliveredResultsAreNotFailures() {
        assertNull(waterStatusLabel(WaterStatus.Received))
        assertEquals("已送出", waterStatusLabel(WaterStatus.Done(WaterBallResult.SENT)))
        assertFalse(waterStatusFailed(WaterStatus.Done(WaterBallResult.PROBABLY_SENT)))
        assertFalse(waterStatusFailed(WaterStatus.Sending))
        for (result in WaterBallResult.entries - setOf(WaterBallResult.SENT, WaterBallResult.PROBABLY_SENT)) {
            assertTrue("$result", waterStatusFailed(WaterStatus.Done(result)))
        }
        assertEquals("沒有送出：畫面不對", waterStatusLabel(WaterStatus.Failed("畫面不對")))
    }
}
