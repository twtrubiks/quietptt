package com.twtrubiks.quietptt

import com.twtrubiks.quietptt.core.ptt.SessionClosedException
import com.twtrubiks.quietptt.core.ptt.UnconfirmedException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 送出去的事一頁一份：頁面重建拿到的是同一份，那一頁拿掉之後再進來是新的。 */
class PendingSendsTest {
    @Test
    fun aRebuiltPageGetsTheSameSending() {
        val pending = PendingSends()
        val sending = pending.of("post-Test") { Sending() }
        sending.active = true
        // 送到一半頁面重建（轉螢幕、切到別的 App 被收掉）：拿到的是同一份，還在送
        val again = pending.of("post-Test") { Sending() }
        assertSame(sending, again)
        assertTrue(again.active)
        // 背景送好了，回來的那一頁看得到
        sending.active = false
        sending.done = true
        assertTrue(pending.of("post-Test") { Sending() }.done)
    }

    @Test
    fun eachPageHasItsOwn() {
        val pending = PendingSends()
        assertNotSame(pending.of("post-Test") { Sending() }, pending.of("post-Gossiping") { Sending() })
    }

    @Test
    fun aPageTakenOffTheStackStartsOver() {
        val pending = PendingSends()
        val sent = pending.of("post-Test") { Sending() }.apply { done = true }
        pending.forget("post-Test")
        val fresh = pending.of("post-Test") { Sending() }
        assertNotSame(sent, fresh)
        assertFalse(fresh.done)
    }

    @Test
    fun onePageCanKeepMoreThanOneThing() {
        val pending = PendingSends()
        val deleting = pending.of("article-Test-1") { Sending() }
        val summary = pending.of("article-Test-1", "summary") { SummaryJob() }
        summary.question = "打到一半"
        // 頁面重建：兩件各拿到自己的那一份
        assertSame(deleting, pending.of("article-Test-1") { Sending() })
        assertSame(summary, pending.of("article-Test-1", "summary") { SummaryJob() })
        assertNotSame(summary, pending.of("article-Test-2", "summary") { SummaryJob() })
    }

    @Test
    fun leavingThePageClosesWhatIsStillRunning() {
        val pending = PendingSends()
        var closed = 0
        pending.of("article-Test-1") { Sending() }
        pending.of("article-Test-1", "summary") { AutoCloseable { closed++ } }
        pending.forget("article-Test-2")
        assertEquals(0, closed)
        pending.forget("article-Test-1")
        assertEquals(1, closed)
    }

    @Test
    fun aFailureWaitsUntilSomeoneLooks() = runBlocking {
        val notices = Notices()
        // 背景時失敗的先留著，回前景一次說完；說過的不再說
        notices.add("推文失敗：連線已經中斷")
        notices.add("刪除失敗：連線已經中斷")
        val shown = mutableListOf<String>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) { notices.collect { shown += it } }
        yield()
        first.cancelAndJoin()
        assertEquals(listOf("推文失敗：連線已經中斷", "刪除失敗：連線已經中斷"), shown)
        val second = launch(start = CoroutineStart.UNDISPATCHED) { notices.collect { shown += it } }
        notices.add("修改標題失敗：PTT 不讓改標題")
        yield()
        second.cancelAndJoin()
        assertEquals(listOf("推文失敗：連線已經中斷", "刪除失敗：連線已經中斷", "修改標題失敗：PTT 不讓改標題"), shown)
    }

    @Test
    fun anUnconfirmedOneIsNotCalledAFailure() {
        assertEquals("推文失敗：連線已經中斷", failureText("推文", SessionClosedException()))
        assertEquals("推文不確定有沒有成功（連線已經中斷），請重新整理看看", failureText("推文", UnconfirmedException(SessionClosedException())))
    }
}
