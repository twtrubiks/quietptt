package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.terminal.Keys

/**
 * 假 PTT 的編輯器（pttbbs `edit.c`，插入模式、不自動縮排）：游標在 [file] 的第 [line] 行第 [column] 欄（都從 1 起，開起來在 1:1）。
 * 一行滿 511 個 byte（`WRAPMARGIN`，中文算 2）就切成兩行，切在哪裡照 `raw_insert_char`、`insert_dchar`——
 * 看的是**整行**（連游標後面的字），所以在一行的前面打很長的字，切壞的是後面那些字。
 */
internal class FakeEditor(file: List<String>) {
    /** 每行一個 byte 一格：全形字的第二格是 [HALF]。 */
    private val rows = file.ifEmpty { listOf("") }.map(::cells).toMutableList()
    private var y = 0
    private var x = 0

    val file: List<String> get() = rows.map { row -> row.filter { it != HALF } }
    val line: Int get() = y + 1
    val column: Int get() = x + 1

    /** 畫面上的 23 列，最上面是檔案第 [top] 行（0 起）：每行只畫前 79 欄，檔案結尾之後是「~」（`display_buffer`）。 */
    fun screen(top: Int = 0): List<String> = List(23) { i ->
        rows.getOrNull(top + i)?.let { it.take(wideStart(it, SHOWN)).filter { c -> c != HALF } } ?: "~"
    }

    /** 跳到第 [n] 行行首（Esc-L，`goto_line`）。 */
    fun goTo(n: Int) {
        y = (n - 1).coerceIn(0, rows.lastIndex)
        x = 0
    }

    /** 一次收到的按鍵：上下、Ctrl-T（檔尾）、Ctrl-E（行尾）、Ctrl-Y（刪一行）、Enter，其他的是字。 */
    fun type(input: String) {
        var i = 0
        while (i < input.length) {
            when {
                input.startsWith(Keys.UP, i) -> {
                    moveTo(y - 1)
                    i += Keys.UP.length
                    continue
                }
                input.startsWith(Keys.DOWN, i) -> {
                    moveTo(y + 1)
                    i += Keys.DOWN.length
                    continue
                }
            }
            when (val c = input[i++]) {
                Keys.ctrl('T')[0] -> goTo(rows.size)
                Keys.ctrl('E')[0] -> x = rows[y].length
                Keys.ctrl('Y')[0] -> deleteLine()
                '\r' -> split(x)
                else -> {
                    require(c >= ' ') { "假編輯器沒有這個鍵：${c.code}" }
                    if (c.code < 0x80) insertByte(c) else insertWide(c)
                }
            }
        }
    }

    private fun moveTo(row: Int) {
        y = row.coerceIn(0, rows.lastIndex)
        x = wideStart(rows[y], x.coerceAtMost(rows[y].length))
    }

    /** `delete_line`：只剩一行時清空；刪的是最後一行就停在上一行。 */
    private fun deleteLine() {
        if (rows.size == 1) rows[0] = "" else rows.removeAt(y)
        y = y.coerceAtMost(rows.lastIndex)
        x = 0
    }

    /** `split`：在第 [at] 格切開；游標在切開的地方或後面就跟著到下一行。回傳下一行是第幾列。 */
    private fun split(at: Int): Int {
        val row = rows[y]
        val lower = y + 1
        rows[y] = row.take(at)
        rows.add(lower, row.drop(at))
        if (at <= x) {
            x -= at
            y = lower
        }
        return lower
    }

    /** `raw_insert_char`：先放進去，滿了才切。 */
    private fun insertByte(c: Char) {
        rows[y] = rows[y].substring(0, x) + c + rows[y].substring(x)
        x++
        val row = rows[y]
        if (row.length < WRAP) return
        val at = afterLastSpace(row, row.length)?.takeIf { row.length - it < WRAP - 1 }
        val lower = split(at ?: wideStart(row, row.length - 1))
        if (at != null) padEnd(lower, 0)
    }

    /** `insert_dchar`：放進去會滿就先切再放。 */
    private fun insertWide(c: Char) {
        val row = rows[y]
        if (row.length + 2 >= WRAP) {
            val end = if (x == row.length) row.length else WRAP - 1 - 2
            val space = afterLastSpace(row, end)
            val extra = if (x >= (space ?: 1)) 2 else 0
            val at = space?.takeIf { row.length - it + 1 + extra < WRAP }
            val lower = split(at ?: if (x == row.length) row.length else wideStart(row, end))
            if (at != null) padEnd(lower, extra)
        }
        insertByte(c)
        insertByte(HALF)
    }

    /** 從空白後面切開的話，下一行的行尾補一個空白（游標就在那個行尾、或已經是空白就不補）。 */
    private fun padEnd(row: Int, extra: Int) {
        val text = rows[row]
        if (text.isEmpty() || text.length + 1 + extra >= WRAP || text.last() == ' ' || (y == row && x == text.length)) return
        rows[row] = "$text "
    }

    /** 前 [end] 格裡最後一個空白的後面（行尾的空白不算）；沒有就 null。 */
    private fun afterLastSpace(row: String, end: Int): Int? {
        var i = end - 1
        while (i > 0 && row[i] == ' ') i--
        while (i > 0 && row[i] != ' ') i--
        return if (i > 0) i + 1 else null
    }

    /** 第 [at] 格要是全形字的後半，退到它前面。 */
    private fun wideStart(row: String, at: Int): Int = if (at in 1 until row.length && row[at] == HALF) at - 1 else at

    private companion object {
        const val WRAP = 511
        const val SHOWN = 79
        const val HALF = '\uFFFF'

        fun cells(row: String): String = buildString {
            for (c in row) {
                append(c)
                if (c.code >= 0x80) append(HALF)
            }
        }
    }
}
