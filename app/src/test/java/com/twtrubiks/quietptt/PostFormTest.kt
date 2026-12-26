package com.twtrubiks.quietptt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 發文頁：標題的檢查（含分類最多 45 個 byte）、沒選分類的判斷、簽名檔的字、確認對話框的內容。 */
class PostFormTest {
    @Test
    fun titleMustFitWithItsCategory() {
        assertEquals("請輸入標題", titleProblem("  ", null))
        assertNull(titleProblem("有沒有安靜的八卦", "問卦"))
        // 19 個中文字 38 byte 加「[問卦] 」7 byte = 45，剛好
        assertNull(titleProblem("一".repeat(19), "問卦"))
        assertTrue(titleProblem("一".repeat(19) + "a", "問卦")!!.startsWith("標題太長"))
        assertNull(titleProblem("一".repeat(22) + "a", null))
        assertTrue(titleProblem("一".repeat(23), null)!!.startsWith("標題太長"))
    }

    @Test
    fun aPostWithoutACategoryIsNoticed() {
        assertTrue(missingCategory(null, "有沒有安靜的八卦"))
        assertFalse(missingCategory("問卦", "有沒有安靜的八卦"))
        // 自己在標題開頭打的分類也算有
        assertFalse(missingCategory(null, "[問卦] 有沒有安靜的八卦"))
        assertFalse(missingCategory(null, "  ［問卦］有沒有安靜的八卦"))
        // 方括號不在開頭、沒關起來、裡面是空的：不算
        assertTrue(missingCategory(null, "有沒有 [問卦] 的八卦"))
        assertTrue(missingCategory(null, "[問卦 有沒有安靜的八卦"))
        assertTrue(missingCategory(null, "[] 有沒有安靜的八卦"))
    }

    @Test
    fun signatureLabels() {
        assertEquals("不使用簽名檔", signatureLabel("0"))
        assertEquals("簽名檔 3", signatureLabel("3"))
        assertEquals("隨機簽名檔", signatureLabel("x"))
        assertEquals(11, SIGNATURES.size)
    }

    @Test
    fun theFooterIsTheDefaultUnlessCustomised() {
        assertEquals("-----\nSent from QuietPTT", sentFromFooter(""))
        assertEquals("-----\nSent from QuietPTT", sentFromFooter("  \n "))
        assertEquals("-----\n安靜的手機", sentFromFooter("安靜的手機"))
        // 分隔線固定在最上面；頭尾的空列、列尾的空白、控制字元拿掉
        assertEquals("-----\n第一列\n\n第三列", sentFromFooter("\n第一列  \n\n第\u001b三列\n\n"))
        assertEquals("文末加上「Sent from QuietPTT」", sentFromLabel(""))
        assertEquals("文末加上「安靜的手機」", sentFromLabel("安靜的手機"))
        assertEquals("文末加上「第一列…」", sentFromLabel("第一列\n第二列"))
    }

    @Test
    fun aCustomFooterIsLimitedToThreeNarrowLines() {
        assertNull(footerTextProblem(""))
        assertNull(footerTextProblem("a\nb\nc\n"))
        assertEquals("最多 3 列", footerTextProblem("a\nb\nc\nd"))
        // 39 個中文字 78 格剛好；再多一個 ASCII 就太寬
        assertNull(footerTextProblem("一".repeat(39)))
        assertTrue(footerTextProblem("一".repeat(39) + "a")!!.startsWith("每列最多 78 格"))
        assertEquals(5, columnWidth("a中b "))
    }

    @Test
    fun summaryShowsTheFullTitleAndTheFirstSixtyCharacters() {
        val summary = postSummary("問卦", "安靜", "a".repeat(70))
        assertTrue(summary.startsWith("標題：[問卦] 安靜\n內文：" + "a".repeat(60) + "…"))
        assertTrue(postSummary(null, "安靜", "").contains("（空白）"))
    }
}
