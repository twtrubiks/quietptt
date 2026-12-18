package com.twtrubiks.quietptt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 終端畫面一列多高：整頁塞得進寬與高、放大只照高度、一律整數 px 捨去（24 列加起來不超過可用的高）。 */
class TerminalLayoutTest {
    // 行高 1px 時 80 欄的寬：等寬字型一欄大約是字的 0.6 倍，字是行高的 0.8 倍
    private val columnsWidth = 80 * 0.6f * 0.8f

    private fun line(wholePage: Boolean, width: Float, height: Float) = terminalLinePx(
        wholePage = wholePage,
        width = width,
        height = height,
        rows = 24,
        columnsWidth = columnsWidth,
        minLine = 34f,
        maxLine = 69f,
    )

    @Test
    fun wholePageFitsTheWidthOfAPortraitPhone() {
        // 直著放：寬度先不夠
        val px = line(wholePage = true, width = 1058f, height = 1800f)
        assertTrue(px * columnsWidth <= 1058f)
        assertEquals(27, px)
    }

    @Test
    fun wholePageFitsTheHeightOfALandscapePhone() {
        // 橫著放：高度先不夠
        val px = line(wholePage = true, width = 2300f, height = 800f)
        assertEquals(33, px)
        assertTrue(px * 24 <= 800)
        assertTrue(px * columnsWidth <= 2300f)
    }

    @Test
    fun zoomFollowsTheHeightOnly() {
        // 放大：比整頁大，80 欄超過寬度（橫著捲）
        val px = line(wholePage = false, width = 1058f, height = 1800f)
        assertEquals(69, px)
        assertTrue(px * columnsWidth > 1058f)
        assertEquals(50, line(wholePage = false, width = 1058f, height = 1200f))
    }

    @Test
    fun zoomStaysWithinItsLimits() {
        assertEquals(34, line(wholePage = false, width = 1058f, height = 400f))
        assertEquals(69, line(wholePage = false, width = 1058f, height = 4000f))
    }

    @Test
    fun rowsNeverAddUpToMoreThanTheHeight() {
        // 捨去：37.9px 一列算 37，24 列 888px，不會因為四捨五入多出來切掉最後一列
        val px = line(wholePage = false, width = 1058f, height = 910f)
        assertEquals(37, px)
        assertTrue(px * 24 <= 910)
    }

    @Test
    fun atLeastOnePixel() {
        assertEquals(1, line(wholePage = true, width = 0f, height = 0f))
    }
}
