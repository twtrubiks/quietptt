package com.twtrubiks.quietptt

import com.twtrubiks.quietptt.core.ptt.pushMaxBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 推文列的長度檢查：照 pttbbs `comment` 輸入框收得下的 byte 數（`pushMaxBytes`），中文算 2。 */
class PushTextTest {
    @Test
    fun emptyAndTooLongAreRefused() {
        assertEquals("請輸入內容", pushProblem("  ", maxBytes = 48))
        assertNull(pushProblem("推", maxBytes = 48))
        // 對齊的板：代號補到 12 個字，60－12＝48
        val aligned = pushMaxBytes("someone", aligned = true, showsIp = false)
        assertNull(pushProblem("一".repeat(24), aligned))
        assertEquals("太長了（最多 48 個字元，中文算 2 個；現在 49 個）", pushProblem("一".repeat(24) + "a", aligned))
        // 開了 IP 的板再少 15
        val withIp = pushMaxBytes("someone", aligned = true, showsIp = true)
        assertNull(pushProblem("a".repeat(33), withIp))
        assertEquals(true, pushProblem("a".repeat(34), withIp)?.startsWith("太長了"))
        // 沒對齊的板照自己的代號長度：短代號放得比較多
        assertNull(pushProblem("a".repeat(57), pushMaxBytes("abc", aligned = false, showsIp = false)))
    }
}
