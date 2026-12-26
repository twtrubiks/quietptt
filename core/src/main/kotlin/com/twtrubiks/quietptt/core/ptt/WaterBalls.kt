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
 * 水球是 PTT 隨時畫上來的（pttbbs `chat_on_msg_deliver` → `format_write_alert`：不管現在在哪一頁，直接蓋掉最下面一列的進度列、說明列；
 * 最下面一列開著輸入框時蓋掉它上面那一列，[ScreenParser.waterBallRow]），蓋著的時候 [ScreenParser] 會認不出那一頁。
 * 這裡把每個畫面先過一次（[pass]）：有水球就把那一列換回被蓋掉之前的樣子，再交給後面認；水球第一次出現時回傳它。
 *
 * 被蓋掉之前的樣子：上一個沒有水球的畫面的那一列。換頁時 PTT 會重畫那一列、水球就不在了，所以只要記最近的一份。
 * 同一個人連丟兩顆一模一樣的、中間那一列沒有重畫過：畫面沒有變，分不出來，只算一顆。
 * 只在 [Session] 收資料的那個 coroutine 裡用，不用鎖。
 */
internal class WaterBallWatch {
    private var clean: Screen? = null
    private var showing: String? = null

    /** 回傳（遮掉水球的畫面，新出現的水球）；[screen] 沒有水球就原樣回傳。 */
    fun pass(screen: Screen): Pair<Screen, WaterBall?> {
        val row = ScreenParser.waterBallRow(screen)
        val before = clean
        // 倒數第 2 列本來就是這個樣子：文章裡貼的水球（連顏色），底下剛好開了輸入框
        val pasted = row != null && row != screen.rows - 1 && before != null && before.cells[row] == screen.cells[row]
        if (row == null || pasted) {
            clean = screen
            showing = null
            return screen to null
        }
        val line = screen.lines[row]
        val fresh = line != showing
        showing = line
        val restored = before?.cells?.get(row) ?: List(screen.cols) { Cell.BLANK }
        val masked = Screen(screen.cells.mapIndexed { index, cells -> if (index == row) restored else cells }, screen.cursorRow, screen.cursorCol)
        return masked to ScreenParser.waterBall(screen).takeIf { fresh }
    }
}
