package com.twtrubiks.quietptt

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
}
