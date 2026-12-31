package com.twtrubiks.quietptt.core.ptt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 文章現在的標題（[currentTitle]）：改標題只改列表，文章裡「標題」那一行還是發文時的。 */
class CurrentTitleTest {
    private fun row(title: String, author: String = "tester") = ArticleSummary(685, null, null, "12/26", author, title)

    private fun width(text: String) = text.sumOf { if (it.code < 0x80) 1L else 2L }
    private fun cutAt(title: String, columns: Int) = title.indices.map { title.take(it) }.last { width(it) <= columns }

    /** 列表上看到的標題：pttbbs 的 `vs_col_render` 是 46 欄放不下就留 44 欄、補「…」（真機也是）。 */
    private fun listed(title: String) = if (width(title) <= 46) title else cutAt(title, 44) + "…"

    @Test
    fun headerIsUsedWhenTheListAgrees() {
        assertEquals(CurrentTitle("[問題] 合約到期"), row("[問題] 合約到期").currentTitle("[問題] 合約到期"))
        assertEquals(CurrentTitle("Re: [問題] 合約到期"), row("R: [問題] 合約到期").currentTitle("Re: [問題] 合約到期"))
        assertEquals(CurrentTitle("Re: Re:[問題] 合約到期"), row("R: [問題] 合約到期").currentTitle("Re: Re:[問題] 合約到期"))
        assertEquals(CurrentTitle("Fw: [新聞] 轉來的"), row("轉 [新聞] 轉來的").currentTitle("Fw: [新聞] 轉來的"))
        assertEquals(CurrentTitle("[轉錄][新聞] 轉來的"), row("轉 [新聞] 轉來的").currentTitle("[轉錄][新聞] 轉來的"))
        assertEquals("空白不比", CurrentTitle("[問題]  兩個空白"), row("[問題] 兩個空白").currentTitle("[問題]  兩個空白"))
    }

    @Test
    fun retitledArticleUsesTheList() {
        assertEquals(CurrentTitle("[問題] 已解決"), row("[問題] 已解決").currentTitle("[問題] 合約到期"))
        assertEquals("回文、轉錄的記號換回 PTT 的寫法", CurrentTitle("Re: 新的"), row("R: 新的").currentTitle("Re: 舊的"))
        assertEquals(CurrentTitle("Fw: 新的"), row("轉 新的").currentTitle("Fw: 舊的"))
        assertEquals("後面加字", CurrentTitle("[問題] 合約到期（已解決）"), row("[問題] 合約到期（已解決）").currentTitle("[問題] 合約到期"))
        assertEquals("後面拿掉", CurrentTitle("[問題] 合約"), row("[問題] 合約").currentTitle("[問題] 合約到期"))
    }

    @Test
    fun titlesPttMasksAreNotTheTitle() {
        // 隱藏的文章、封鎖的作者：列表上的標題是 PTT 換掉的（pttbbs `readdoent`），不是改過標題
        for (masked in listOf("隱 [已隱藏]", "[已封鎖]", "鎖 [已封鎖]")) {
            assertEquals(masked, CurrentTitle("[問題] 合約到期"), row(masked).currentTitle("[問題] 合約到期"))
        }
        assertTrue(row("隱 [已隱藏]").hidden)
        assertFalse("封鎖的打得開", row("[已封鎖]").hidden)
    }

    @Test
    fun longTitlesAreCutInTheList() {
        // 前面多一個半形字：切的地方會落在中文字中間
        for (pad in listOf("", "a")) {
            val whole = "Re: [測試] $pad" + "很長的標題".repeat(5) // 61、62 個 byte
            val inList = row("R: " + listed(whole.removePrefix("Re: ")))
            assertTrue(inList.title, inList.cut)
            assertFalse("「…」不算標題的一部分", inList.subject.endsWith("…"))
            assertTrue(whole.removePrefix("Re: ").startsWith(inList.subject))
            assertEquals("標頭的對得上就是完整的", CurrentTitle(whole), inList.currentTitle(whole))
            assertEquals("剛在 App 改的先看", CurrentTitle(whole), inList.currentTitle(whole, "[測試] 舊的"))
            assertEquals("完整的不知道", CurrentTitle("Re: ${inList.subject}", cut = true), inList.currentTitle("[測試] 舊的"))
            assertEquals("Re: ${inList.subject}…", inList.currentTitle("[測試] 舊的")?.shown)
        }
    }

    /** 真機：同一篇依序改成 46、47、63 個 byte，列表上是這樣。 */
    @Test
    fun realLongTitles() {
        val old = "[測試] QPTT033322 長標題"
        for ((whole, inList) in listOf(
            "[測試] QPTT033322 天地玄黃宇宙洪荒日月盈昃辰宿" to "[測試] QPTT033322 天地玄黃宇宙洪荒日月盈昃辰宿",
            "[測試] QPTT033322天地玄黃宇宙洪荒日月盈昃辰宿列" to "[測試] QPTT033322天地玄黃宇宙洪荒日月盈昃辰…",
            "[測試] QPTT033322 天地玄黃宇宙洪荒日月盈昃辰宿列張寒來暑往秋收a" to "[測試] QPTT033322 天地玄黃宇宙洪荒日月盈昃辰…",
        )) {
            assertEquals(inList, listed(whole))
            assertEquals(CurrentTitle(whole), row(inList).currentTitle(whole, old))
            // 重新打開：只知道列表上的，完整的不多加「…」
            assertEquals(CurrentTitle(inList.removeSuffix("…"), cut = whole != inList), row(inList).currentTitle(old))
            assertEquals(inList, row(inList).currentTitle(old)?.shown)
        }
    }

    @Test
    fun titlesThatFitAreNotCut() {
        for (columns in 43..46) {
            val full = "[測試] " + "a".repeat((columns - 7) % 2) + "滿".repeat((columns - 7) / 2)
            assertEquals(columns.toLong(), width(full))
            assertEquals("$columns 欄放得下，標頭是舊的也不加「…」", CurrentTitle(full), row(full).currentTitle("[測試] 舊的"))
            assertEquals("開頭一樣、後面拿掉的是改過", CurrentTitle(full), row(full).currentTitle(full + "後面還有"))
        }
        // 自己用「…」結尾的短標題：整個都是標題
        val dots = row("[心得] 好累…")
        assertFalse(dots.cut)
        assertEquals("[心得] 好累…", dots.subject)
        assertEquals("改短、又用「…」結尾：不是被切掉的", CurrentTitle("[心得] 好累…"), dots.currentTitle("[心得] 好累的一天"))
    }

    @Test
    fun withoutARowTheFirstKnownTitleIsUsed() {
        assertEquals(CurrentTitle("標頭的"), null.currentTitle(null, "標頭的"))
        assertEquals("被刪的那列不是標題", CurrentTitle("標頭的"), row("(本文已被刪除) [tester]", author = "-").currentTitle("標頭的"))
        assertEquals("還沒讀到標頭", CurrentTitle("Re: 列表的"), row("R: 列表的").currentTitle(null))
        assertNull(null.currentTitle(null))
    }
}
