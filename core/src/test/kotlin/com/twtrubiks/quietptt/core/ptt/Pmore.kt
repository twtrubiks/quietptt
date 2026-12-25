package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.terminal.Keys
import com.twtrubiks.quietptt.core.terminal.Screen
import com.twtrubiks.quietptt.core.transport.FakePtt

/**
 * 照原始碼寫的 PTT 文章閱讀器（pttbbs `mbbsd/pmore.c`）：[file] 是整個檔案，一個元素一行，前三行是標頭（作者、標題、時間）。
 * 只做跟行號有關的：太長的行折成幾列（`mf_display`）、最後一頁停在哪（`maxdisps`）、進度列的頁數、百分比與行號、翻頁的鍵。
 */
class Pmore(private val file: List<String>) {
    private val bytes = file.map { widthOf(it) + 1 }

    /** 這頁從第幾行開始（0 起，`mf.lineno`）、最多能從第幾行開始（`mf.maxdisps`）。 */
    private var top = 0
    private var maxTop = maxOf(0, file.size - 23)
    private var lastPageLines = minOf(22, file.size - 1)

    /** 這頁露出幾行（`mf.dispedlines`：開頭有畫出來的都算）、畫到檔案的第幾個 byte（`mf.dispe`）。 */
    private var shown = 0
    private var drawnTo = 0
    private var rows: List<String> = emptyList()

    init {
        if (maxTop in 1..HEADERS) extend(1)
        display()
    }

    /** 整個檔案都露出來了（`mf_viewedAll`）。 */
    private val viewedAll get() = drawnTo >= bytes.sum()

    /** 這頁的 24 列。 */
    fun screen(): String = (rows + List(23 - rows.size) { "" } + footer()).joinToString("\n")

    fun press(key: String) {
        val goto = GOTO.find(key)
        when {
            key == Keys.PAGE_DOWN -> if (!viewedAll) top = minOf(top + maxOf(1, shown - 1), maxTop)
            key == Keys.END -> top = maxTop
            key == Keys.HOME -> top = 0
            goto != null -> top = minOf(goto.groupValues[1].toInt() - 1, maxTop)
            else -> return
        }
        display()
    }

    private fun display() {
        val out = ArrayList<String>()
        var wraps = 0
        shown = 0
        drawnTo = bytes.take(top).sum()
        for (line in top until file.size) {
            if (out.size == 23) break
            shown++
            // 標頭下面的分隔線：畫在第 4 行前面，佔一列、不是檔案的一行，也算進 `mf.wraplines`（`MFDISP_SEP_WRAP`）
            if (line == HEADERS) { out += "─".repeat(39); wraps++ }
            val pieces = wrap(file[line])
            val fits = pieces.take(23 - out.size)
            out += fits
            wraps += if (fits.size < pieces.size) fits.size else pieces.size - 1
            drawnTo += if (fits.size < pieces.size) fits.sumOf(::widthOf) else bytes[line]
        }
        rows = out
        // 停在最後一頁的位置、後面卻還有沒露出來的：最後一頁往後挪（折行佔掉幾列就挪幾行）
        if (top == maxTop && !viewedAll) extend(if (wraps == 1 && top < HEADERS) 1 else wraps)
    }

    private fun extend(lines: Int) {
        maxTop = minOf(maxTop + lines, file.size - 1)
        lastPageLines -= lines
    }

    private fun footer(): String {
        val pages = (maxTop + lastPageLines) / 22 + 1
        val page = ((top + shown / 2) / 22 + 1).let { if (top >= maxTop || it > pages) pages else it }
        val percent = (drawnTo.toLong() * 100 / bytes.sum()).toInt()
        val left = "  瀏覽 第 %d/%d 頁 (%3d%%)  目前顯示: 第 %02d~%02d 行".format(page, pages, percent, top + 1, top + shown)
        // 整列不會超過畫面（`vbarlr`）：行號、頁數的位數多就少印一個提示
        return listOf("  (y)回應(X%)推文(h)說明(←)離開 ", "  (y)回應(h)說明(←)離開 ", "  (←)離開 ").map { left + it }.first { widthOf(it) < 80 }
    }

    companion object {
        private const val HEADERS = 3
        private val GOTO = Regex(""":(\d+)\r""")

        /** 一行畫成幾列：80 欄以內整行畫完，超過的在第 78 欄折（全形字只放得下一半的話整個到下一列）。 */
        fun wrap(line: String): List<String> {
            val out = ArrayList<String>()
            var rest = line
            while (widthOf(rest) > 80) {
                var width = 0
                val cut = rest.indexOfFirst { width += if (Screen.isWide(it)) 2 else 1; width > 78 }
                out += rest.take(cut)
                rest = rest.drop(cut)
            }
            return out + rest
        }

        /** 開著 [file] 這篇文章的假 PTT：列表上 Enter 打開（[list] 是列表的畫面），文章裡左鍵退回列表。 */
        fun ptt(list: String, file: () -> List<String>): FakePtt {
            var reader: Pmore? = null
            return FakePtt(list) { text ->
                var rest = text
                while (rest.isNotEmpty()) {
                    val key = listOf(Keys.PAGE_DOWN, Keys.END, Keys.HOME, Keys.LEFT).firstOrNull { rest.startsWith(it) }
                        ?: GOTO.find(rest)?.value?.takeIf { rest.startsWith(it) } ?: rest.take(1)
                    rest = rest.drop(key.length)
                    when {
                        key == Keys.LEFT -> reader = null
                        key == "\r" && reader == null -> reader = Pmore(file())
                        else -> reader?.press(key)
                    }
                }
                show(reader?.screen() ?: list)
            }
        }
    }
}
