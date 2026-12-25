package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.terminal.ColorSpan
import com.twtrubiks.quietptt.core.terminal.Screen

/**
 * 文章頁上被折成好幾列的長行。
 *
 * PTT 的閱讀器（pttbbs `pmore.c` `mf_display`）把超過 80 欄的一行在第 78 欄折到下一列（全形字只放得下一半就整個到下一列，
 * 那列剩 77 欄），畫面上沒有記號；進度列的「第 a~b 行」與翻頁算的是**檔案的行**，折出來的列不算。
 * 所以一頁有折行的時候列數比行數多，要把折出來的列接回上一列，行號才對得上，不然每折一列，那頁最後就有一行被下一頁蓋掉。
 *
 * 折了幾列是算出來的（畫面用掉的列數減進度列說的行數），是哪幾列照寬度挑（[continuedRows]）。
 * 剛好 78 欄、沒有折的行也很多，光看一頁分不出來；隔壁頁也讀到的話兩頁重疊的列對得出來（[linesAbove]）。
 */
internal object LineWrap {
    /** 折行的列最多幾欄（`dispw`：80 欄扣掉最後兩欄）。 */
    private const val COLUMNS = 78

    /** 畫一行最多用到幾欄：到這裡都是整行畫完，超過才折。 */
    private const val FULL_COLUMNS = 80

    /** 折行的列去掉列尾空白之後通常至少這麼寬：斷在空白上的英文會短一兩欄。 */
    private const val LIKELY_COLUMNS = 76

    /** 自己斷行的人多寫了一兩個字、折下來的那一小截最多這麼寬。 */
    private const val SHORT_COLUMNS = 8

    // [score] 加的分。寬度都剛好的看前後（[paragraph]）：折完就是一段的結尾、折完後面還有字、折下來的又寫滿；
    // 再來是這列差一欄才滿、下一列是空的（行尾一長串空白折下去的）、看起來是另外一行、這列根本不夠寬
    private const val PARAGRAPH_ENDS = 1
    private const val PARAGRAPH_GOES_ON = 2
    private const val JUST_FULL = 3
    private const val COLUMN_MISSING = 10
    private const val NEXT_IS_BLANK = 1_000
    private const val NEXT_IS_ANOTHER_LINE = 2_000
    private const val TOO_NARROW = 10_000

    /**
     * [body] 裡哪幾列是接續上一列的（列號）。[first] 是第一個可能被折的列（標頭與分隔線不會折），
     * [count] 是這頁折出了幾列；只知道一個範圍的話，寬度剛好的都算、不超過範圍。
     */
    fun continuedRows(body: List<String>, first: Int, count: IntRange): Set<Int> {
        val likely = candidates(body, first).count { it.second < COLUMN_MISSING }
        return pick(body, first, likely.coerceIn(count)).rows
    }

    /**
     * [rows] 這幾列是 [lines] 行，折出了幾列。[last]（文章到底了）的話最下面空的列可能是文章結尾的空行、也可能沒有東西，
     * 畫面上分不出來，只知道一個範圍；[full]（不是從第一行開始的最後一頁，PTT 會排到滿）時才有可能差到那麼多。
     */
    fun folds(rows: List<String>, lines: Int, last: Boolean, full: Boolean): IntRange {
        val most = maxOf(rows.size - lines, 0)
        if (!last) return most..most
        val least = rows.indexOfLast { it.isNotBlank() } + 1 - lines
        // 行數比有字的列還多：結尾一定有空行
        return maxOf(least, 0)..(if (full || least < 0) most else maxOf(least, 0))
    }

    /**
     * [upper] 與往下一點的 [lower] 兩頁有重疊的話（pmore 翻頁會從上一頁最下面那行重新畫起），
     * [upper] 在 [lower] 第一行之前的有幾列、裡面哪幾列是接續上一列的；對不起來（沒有重疊、文章改過了）是 null。
     * [lower] 的第一行是第幾行是進度列寫的，它在 [upper] 的哪一列照字對，那之前折了幾列就確定了。
     */
    fun linesAbove(upper: ArticleRows, lower: ArticleRows): Above? {
        val lines = lower.firstLine - upper.firstLine
        // 到底的那頁下面不會再有沒到底的（文章改過了）
        if (lines <= 0 || upper.isLast && !lower.isLast || lower.body.size != upper.body.size) return null
        if (upper.bottomLine != null && lower.firstLine > upper.bottomLine) return null
        // 標頭下面的分隔線佔一列、不是一行；它上面的標頭不會折
        val first = upper.separator?.plus(1) ?: 0
        fun separators(rows: IntRange) = if (upper.separator in rows) 1 else 0
        // [upper] 的最下面是第幾行沒寫（被警告蓋住）的話當作翻了一頁：從它最下面那行開始
        val below = (upper.bottomLine ?: lower.firstLine) - lower.firstLine
        return upper.body.indices.drop(1).mapNotNull { start ->
            if ((start until upper.body.size).any { upper.body[it] != lower.body[it - start] }) return@mapNotNull null
            val folds = start - lines - separators(0 until start)
            // [upper] 自己跟更上面那頁重疊的部分已經對過了：照用，只挑後面的
            val above = if (upper.shared in 1..start) {
                val picked = pick(upper.body.take(start), maxOf(first, upper.shared - 1), folds - upper.sharedContinued.size)
                Picked(picked.rows + upper.sharedContinued, picked.cost)
            } else {
                pick(upper.body.take(start), first, folds)
            }
            // 兩頁都到底（End 停的地方跟翻到的最後一頁不同行）：重疊的部分沒有比較準，用 [lower] 自己挑的
            if (upper.isLast) return@mapNotNull above.cost?.let { Above(start, above.rows, lower.continued) to it }
            val rest = pick(upper.body, maxOf(first, start), upper.body.size - start - 1 - below - separators(start until upper.body.size))
            if (above.cost == null || rest.cost == null) return@mapNotNull null
            Above(start, above.rows, rest.rows.mapTo(HashSet()) { it - start }) to above.cost + rest.cost
        }.minByOrNull { it.second }?.first
    }

    /** 上面那頁的前 [rows] 列，[continued] 是裡面接續上一列的；[shared] 是後面跟下面那頁重疊的部分裡接續上一列的（下面那頁的列號）。 */
    class Above(val rows: Int, val continued: Set<Int>, val shared: Set<Int>)

    /**
     * 跟 [upper] 對過（[above]）的 [lower]：重疊的部分折了幾列 [upper] 那邊數得準，剩下的另外數。
     * [lower] 是最後一頁、結尾有空行的時候自己數不準（[folds]）；不是的話也少猜一點。
     */
    fun aligned(lower: ArticleRows, upper: ArticleRows, above: Above): ArticleRows {
        if (upper.isLast) return lower
        val shared = upper.body.size - above.rows
        val rest = if (upper.bottomLine == null || lower.bottomLine == null) {
            lower.continued.filter { it >= shared }
        } else {
            val count = folds(lower.body.drop(shared), lines = lower.bottomLine - upper.bottomLine, last = lower.isLast, full = true)
            // 重疊的最後一列可能折到後面去：從它開始挑
            continuedRows(lower.body, shared - 1, count)
        }
        return lower.copy(continued = above.shared + rest, shared = shared, sharedContinued = above.shared)
    }

    /** 挑出來的列；[cost] 是有多不像（[score] 的和），湊不到那麼多列是 null。 */
    private class Picked(val rows: Set<Int>, val cost: Int?)

    /** 從 [body] 的第 [first] 列起挑最像的 [count] 個。 */
    private fun pick(body: List<String>, first: Int, count: Int): Picked {
        if (count <= 0) return Picked(emptySet(), if (count == 0) 0 else null)
        val picked = candidates(body, first).sortedBy { it.second }.take(count)
        return Picked(picked.mapTo(HashSet()) { it.first }, if (picked.size < count) null else picked.sumOf { it.second })
    }

    /** 可能接續上一列的列，和有多不像（[score]）。 */
    private fun candidates(body: List<String>, first: Int): List<Pair<Int, Int>> =
        (first until body.lastIndex).mapNotNull { row -> score(body[row], body[row + 1])?.let { row + 1 to it + paragraph(body, row + 1) } }

    /**
     * 從 [row]（折下來的列）前後看，越小越像折的：
     * - 英文字或網址從中間斷開
     * - 很短、後面還有字：自己斷行的人一行寫到 78 欄左右，只有多寫了一兩個字的那行會折，剩一小截夾在段落中間
     * - 折完就是空行：整段寫成一行的人
     * - 折下來的又剛好寫滿：多半是另外一行
     */
    private fun paragraph(body: List<String>, row: Int): Int {
        // 折成三列以上：看最後那列
        var end = row
        while (end < body.lastIndex && widthOf(body[end]) in COLUMNS - 1..COLUMNS) end++
        val goesOn = body.getOrNull(end + 1)?.isNotBlank() == true
        return when {
            splitsWord(body[row - 1], body[row]) -> 0
            widthOf(body[end]) >= COLUMNS - 1 -> JUST_FULL
            goesOn && end == row && widthOf(body[row]) <= SHORT_COLUMNS -> 0
            goesOn -> PARAGRAPH_GOES_ON
            else -> PARAGRAPH_ENDS
        }
    }

    /** 英文字、網址從中間斷開（「- 」是下一項，不算）。 */
    private fun splitsWord(row: String, next: String): Boolean =
        widthOf(row) == COLUMNS && row.last() in '!'..'~' && next.length > 1 && next[0] in '!'..'~' && next[1] in '!'..'~'

    /** [row] 折到 [next] 有多不像：0 是寬度剛好，越大越不像；null 是不可能（空的、超過 78 欄、推文）。 */
    private fun score(row: String, next: String): Int? {
        val width = widthOf(row)
        if (row.isBlank() || width > COLUMNS || isPush(row) || isPush(next)) return null
        var score = missing(row, next) * COLUMN_MISSING
        if (width < LIKELY_COLUMNS) score += TOO_NARROW
        if (next.isBlank()) score += NEXT_IS_BLANK
        // 兩列加起來整行放得下，就不會折（除非行尾有看不到的空白）
        if (width + widthOf(next.trimEnd()) <= FULL_COLUMNS) score += NEXT_IS_ANOTHER_LINE
        val quoted = QUOTES.any { row.startsWith(it) && next.startsWith(it) }
        if (quoted || next.startsWith("※ ") || next.trimEnd() == "--" || row.toSet().size == 1) score += NEXT_IS_ANOTHER_LINE
        return score
    }

    /** 一頁最下面的 [row] 會不會還有下半在下一頁：夠寬、不是推文。 */
    fun mayContinue(row: String): Boolean = widthOf(row) in LIKELY_COLUMNS..COLUMNS && !isPush(row)

    /** 這一行前面接好的字 [head] 後面要接上折出來的 [next]，中間先補幾個空白；[row] 是 [next] 的上一列。 */
    fun padding(row: String, next: String): Int = if (next.isBlank()) 0 else missing(row, next)

    /** [colors] 的每一段往後挪 [offset] 個字。 */
    fun shift(colors: List<ColorSpan>, offset: Int): List<ColorSpan> = colors.map { it.copy(start = it.start + offset, end = it.end + offset) }

    /**
     * [row] 折到 [next] 的話列尾少了幾個空白（列尾的空白在畫面上看不出來，不到 78 欄就是有）：
     * 只差一欄、下一個字是全形的，是那個字放不下，不是空白。
     */
    private fun missing(row: String, next: String): Int {
        val missing = COLUMNS - widthOf(row)
        return if (missing == 1 && next.firstOrNull()?.let(Screen::isWide) == true) 0 else missing
    }

    /** 一則推文：「推 代號: 內容 12/19 12:09」（很舊的只有日期），最多 78 欄，不會被折。 */
    private fun isPush(row: String): Boolean = PUSH.containsMatchIn(row)

    // 「推」「噓」「→」、代號、「:」開頭，日期或時間結尾
    private val PUSH = Regex("""^[推噓→] [A-Za-z0-9]+ *:.* \d\d/\d\d( \d\d:\d\d)?\s*$""")

    // 引言：「: 」是 PTT 的，「> 」是舊的寫法。折下來的列不會又從引言記號開始
    private val QUOTES = listOf(": ", "> ")
}
