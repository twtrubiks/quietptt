package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.terminal.Cell
import com.twtrubiks.quietptt.core.terminal.Keys
import com.twtrubiks.quietptt.core.terminal.Screen

/**
 * [text] 開頭的一個鍵（[Session] 收到水球之後試送的那一個）：方向鍵、Home 這類跳脫序列「ESC [ … 結尾字」整段算一個，
 * 其他是一個字（emoji 這種兩個 char 的也算一個）。
 */
internal fun firstKey(text: String): String {
    if (text.length > 2 && text.startsWith(Keys.ESC + "[")) {
        // CSI 的結尾是 0x40～0x7E 的一個字（「A」「~」…），前面是數字、分號
        val end = (2 until text.length).firstOrNull { text[it] in '@'..'~' } ?: return text
        return text.substring(0, end + 1)
    }
    return text.substring(0, text.offsetByCodePoints(0, 1))
}

/**
 * 水球是 PTT 隨時畫在最下面一列的（pttbbs `chat_on_write_deliver` → `format_write_alert`：不管現在在哪一頁，直接蓋掉那列的進度列、說明列），
 * 蓋著的時候 [ScreenParser] 會認不出那一頁。這裡把每個畫面先過一次（[pass]）：
 * 最下面一列是水球（[ScreenParser.waterBall]）就換回被蓋掉之前的那一列，再交給後面認；水球第一次出現時回傳它。
 *
 * 被蓋掉之前的那一列：上一個最下面不是水球的畫面的最下面一列。換頁時 PTT 會重畫最下面一列、水球就不在了，所以只要記最近的一份。
 * 同一個人連丟兩顆一模一樣的、中間最下面一列沒有重畫過：畫面沒有變，分不出來，只算一顆。
 * 只在 [Session] 收資料的那個 coroutine 裡用，不用鎖。
 */
internal class WaterBallWatch {
    private var footer: List<Cell>? = null
    private var showing: String? = null

    /** 回傳（遮掉水球的畫面，新出現的水球）；[screen] 最下面不是水球就原樣回傳。 */
    fun pass(screen: Screen): Pair<Screen, WaterBall?> {
        val bottom = screen.rows - 1
        val ball = ScreenParser.waterBall(screen)
        if (ball == null) {
            footer = screen.cells[bottom]
            showing = null
            return screen to null
        }
        val line = screen.lines[bottom]
        val fresh = line != showing
        showing = line
        val restored = footer ?: List(screen.cols) { Cell.BLANK }
        val masked = Screen(screen.cells.dropLast(1) + listOf(restored), screen.cursorRow, screen.cursorCol)
        return masked to ball.takeIf { fresh }
    }
}
