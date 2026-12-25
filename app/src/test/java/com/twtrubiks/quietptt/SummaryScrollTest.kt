package com.twtrubiks.quietptt

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 追問的回答邊寫邊長時，摘要頁要不要跟著捲到最下面（[keepsFollowing]）。 */
class SummaryScrollTest {
    @Test
    fun aGrowingAnswerIsFollowed() {
        // 本來在最底，回答多了一行：位置沒動、最底變遠
        assertTrue(keepsFollowing(following = true, seen = 1000, value = 1000, max = 1063))
    }

    @Test
    fun scrollingUpStopsFollowing() {
        assertFalse(keepsFollowing(following = true, seen = 1000, value = 900, max = 1000))
        // 往上捲的同時回答又長了
        assertFalse(keepsFollowing(following = true, seen = 1000, value = 990, max = 1063))
        // 之後回答再長也不拉回去；往下捲但還沒到底也一樣
        assertFalse(keepsFollowing(following = false, seen = 900, value = 900, max = 1200))
        assertFalse(keepsFollowing(following = false, seen = 900, value = 1100, max = 1200))
    }

    @Test
    fun scrollingBackToTheEndFollowsAgain() {
        assertTrue(keepsFollowing(following = false, seen = 900, value = 1200, max = 1200))
    }

    @Test
    fun shrinkingContentKeepsFollowing() {
        // 沒答成的那一題拿掉、鍵盤收起來：最底變近，位置跟著被推回最底，不是使用者捲的
        assertTrue(keepsFollowing(following = true, seen = 1000, value = 800, max = 800))
    }
}
