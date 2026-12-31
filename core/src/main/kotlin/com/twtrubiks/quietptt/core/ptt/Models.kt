package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.terminal.Attr
import com.twtrubiks.quietptt.core.terminal.Big5Uao
import com.twtrubiks.quietptt.core.terminal.ColorSpan
import java.util.TreeMap
import kotlin.math.abs

/**
 * 我的最愛或看板列表上的一個看板。[category] 是「綜合」「八卦」這種分類；目錄（資料夾）的 [isFolder] 為 true。
 * [popularity] 是最右邊那欄的人氣（板裡現在有多少人），欄位空白（沒人、目錄）是 null。
 */
data class Board(
    val index: Int,
    val name: String,
    val category: String,
    val title: String,
    val unread: Boolean = false,
    val isFolder: Boolean = false,
    val popularity: Popularity? = null,
)

/**
 * 看板列表的人氣欄（pttbbs `mbbsd/board.c` 的 `col_nuser`，照原始碼寫的）。[text] 是 PTT 印的字，「爆!」拿掉「!」：
 * 1～99 人印人數，100 人以上「HOT」，1000 人以上「爆」；冷靜中是「靜」，沒人是空白（投票中標在敘述右邊，見 `ScreenParser`）。
 * [fg]、[bold] 是那幾個字在 PTT 上的顏色（ANSI 0～7，[bold] 是 `1;3x` 的亮色）：PTT 靠顏色分級，只看字分不出是哪一級——
 * 11～50 人亮黃、51～99 人亮紅；HOT 是粗體預設色；爆照 `hot_count_color`：1000 人以上亮白、2000 亮紅、5000 亮藍、
 * 一萬亮青、三萬亮綠、六萬亮黃、十萬亮紫。
 */
data class Popularity(val text: String, val fg: Int = Attr.DEFAULT_FG, val bold: Boolean = false)

/**
 * 分組討論區（主選單 `C`，【分類看板】）根目錄的一項：[index] 序號、[title] 中文敘述（根目錄不印板名）、[unread] 有新文章「ˇ」。
 * 線上最後一項（第 14 項）是「--> 即時熱門看板 <--」（pttbbs 的 `BRD_TOP` 群組，進去是人氣排名；真機）。
 */
data class ClassEntry(val index: Int, val title: String, val unread: Boolean = false) {
    /** 是不是「即時熱門看板」那一項。 */
    val isHot: Boolean get() = title.contains("即時熱門看板")

    /** 敘述的前半是名稱、兩個以上空白之後是說明（「國家研究院  專業區」→「國家研究院」）。 */
    val name: String get() = title.split(TWO_SPACES, limit = 2)[0]
    val description: String get() = title.split(TWO_SPACES, limit = 2).getOrElse(1) { "" }.trim()

    private companion object {
        val TWO_SPACES = Regex("""\s{2,}""")
    }
}

/**
 * 信箱（主選單 `M` → `R`，【郵件選單】）的一封信：[index] 序號、[state] 狀態字元（`+` 未讀、空白已讀、`M`/`m` 標記、`R`/`r` 已回信、`D` 選取），
 * [date]「11/08」、[author] 寄件人、[title] 標題（前面的「◇」拿掉；回信是「R: 」、轉寄是「轉 」留著）。
 */
data class MailSummary(val index: Int, val state: Char, val date: String, val author: String, val title: String) {
    val unread: Boolean get() = state == '+' || state == 'M' || state == 'R'
}

/** 文章列表上的一行。[index] 是序號（置底文是 null）；[pushCount] 是推文數字（「爆」是 100、「X1」是 -10，類推）。 */
data class ArticleSummary(
    val index: Int?,
    val mark: Char?,
    val pushCount: Int?,
    val date: String,
    val author: String,
    val title: String,
) {
    /**
     * 被刪掉的文章：作者欄是「-」，標題是「(本文已被刪除) [代號]」之類（**真機**：MobileComm 153906）。
     * 打不開：游標移到它上面按 Enter，畫面不會變（**真機**），等畫面變會等到逾時。
     */
    val deleted: Boolean get() = author == "-"

    /**
     * 被隱藏的文章：作者還在，標題換成「隱 [已隱藏]」（pttbbs `readdoent` 的 `SUBJECT_HIDDEN`；照原始碼寫的，沒有真機畫面）。
     * 跟被刪的一樣打不開：按 Enter 畫面不會變（`read_post` 的 `READ_SKIP`）。
     */
    val hidden: Boolean get() = title == HIDDEN_TITLE

    /**
     * 標題拿掉列表上的回文、轉錄記號（pttbbs `readdoent`：回文「R: 」、轉錄「轉 」、隱藏「隱 」（站方也用過「鎖 」）、連署「ˇ 」；一般文章的「□」解析時就拿掉了）：
     * 剩下的是 pttbbs `subject()` 去掉「Re: 」「Fw: 」的那段，原文跟回文都有。看板長按「尋找同標題文章」拿它搜標題（PTT 的標題搜尋是找子字串）。
     * 列表太窄被切掉的（[cut]）也還是完整標題的一段，一樣搜得到（最後的「…」不算）。
     */
    val subject: String get() = title.replaceFirst(SUBJECT_MARK, "").trim().let { if (cut) it.removeSuffix("…").trim() else it }

    /**
     * 列表放不下、被 PTT 切掉的標題：看到的只有前面一段。發文的標題最多 45 欄，放得下；回文的新標題、改過的標題可以到 63 欄。
     * 認最後的「…」（切掉的一定會補，**真機**）與長度（[CUT_COLUMNS]，短標題自己用「…」結尾的不算）。
     */
    val cut: Boolean get() = title.endsWith("…") && Big5Uao.encode(title.replaceFirst(SUBJECT_MARK, "")).size >= CUT_COLUMNS

    /**
     * 讀過之後 PTT 會怎麼列這一篇（pttbbs `readdoent`）：未讀「+」、讀過又有更新「~」變空白，
     * 板主標記的「M」「=」變「m」，處理過的「S」變「s」。推文數不動。
     */
    fun asRead(): ArticleSummary = copy(
        mark = when (mark) {
            '+', '~' -> null
            'M', '=' -> 'm'
            'S' -> 's'
            else -> mark
        },
    )
}

/** 隱藏的文章在列表上的標題（[ArticleSummary.hidden]）。 */
private const val HIDDEN_TITLE = "隱 [已隱藏]"

/** 使用者在 PTT 封鎖的作者，他的文章在列表上的標題（pttbbs `readdoent` 的 `SUBJECT_BLOCKED`；前面可能有「鎖 」）：打得開，文章裡的標題還在。 */
private const val BLOCKED_TITLE = "[已封鎖]"

/** 列表上標題前面的記號（[ArticleSummary.subject]）。後面一定接空白：「轉職…」這種標題不是轉錄。 */
private val SUBJECT_MARK = Regex("""^(R:|轉|鎖|隱|ˇ)\s+""")

/**
 * 被切掉的標題（不含前面的「□ 」，含最後的「…」）至少佔幾欄：列表放得下 46 欄（pttbbs `bbs_coldefs`），放不下就留 44 欄再補「…」（`vs_col_render`），
 * 切在中文字中間少一欄（**真機**：46 欄的完整，47 欄的剩 43 欄加「…」，63 欄的剩 44 欄加「…」）。
 */
private const val CUT_COLUMNS = 45

/** 文章現在的標題（[currentTitle]）。[cut]：完整的不知道，[text] 是列表上看得到的那段，後面還有。 */
data class CurrentTitle(val text: String, val cut: Boolean = false) {
    /** 給人看的：後面還有的補「…」。 */
    val shown: String get() = if (cut) "$text…" else text
}

/**
 * 列表上這一列的文章現在的標題。改標題只改列表（pttbbs `edit_title` 只動 `.DIR`），文章裡「標題」那一行還是發文時的（**真機**），
 * 所以標頭的標題不一定是現在的。[known] 是知道的完整標題（剛在 App 改的、標頭的），拿第一個跟這一列對得上的；
 * 都對不上就是改過，用這一列的，前面的「R: 」「轉 」換回「Re: 」「Fw: 」。沒有這一列、文章被刪了、標題被 PTT 換掉（[ArticleSummary.hidden]、[BLOCKED_TITLE]）就拿第一個知道的。
 */
fun ArticleSummary?.currentTitle(vararg known: String?): CurrentTitle? {
    val titles = known.filterNotNull()
    if (this == null || deleted || hidden || subject == BLOCKED_TITLE) return titles.firstOrNull()?.let { CurrentTitle(it) }
    titles.firstOrNull(::isTitled)?.let { return CurrentTitle(it) }
    val mark = when (SUBJECT_MARK.find(title)?.groupValues?.get(1)) {
        "R:" -> "Re: "
        "轉" -> "Fw: "
        else -> ""
    }
    return CurrentTitle(mark + subject, cut)
}

/** 完整的標題 [whole] 在列表上是不是這一列這樣：不含前面的記號要一樣，列表切掉的（[ArticleSummary.cut]）開頭一樣就算。空白不比。 */
private fun ArticleSummary.isTitled(whole: String): Boolean {
    fun plain(text: String) = text.replace(TITLE_MARKS, "").filterNot { it.isWhitespace() }
    val listed = plain(subject)
    return if (cut) plain(whole).startsWith(listed) else plain(whole) == listed
}

/** 標題開頭的回文、轉錄記號，可能疊好幾個，大小寫都有（pttbbs `subject()`，「[轉錄]」是舊的轉錄文）。 */
private val TITLE_MARKS = Regex("""^((Re:|Fw:|\[轉錄])\s*)+""", RegexOption.IGNORE_CASE)

/**
 * 把另一頁的文章 [more] 併進目前列出來的這些：照序號排、同一個序號用 [more] 的（推文數比較新），
 * 置底文（沒有序號）放最後面——[more] 有置底文就用它的（只有最後面有置底文，它就是最新的那一份）。
 * [allPinned] 是 false（[Page.ArticleList.showsAllPinned]：那頁最下面只露出前幾篇置底文）時，後面沒露出來的留著目前列的。
 */
fun List<ArticleSummary>.mergedWith(more: List<ArticleSummary>, allPinned: Boolean = true): List<ArticleSummary> {
    val numbered = (filter { it.index != null } + more.filter { it.index != null })
        .associateBy { it.index!! } // 後面的（more）蓋掉前面的
        .toSortedMap()
        .values
    val known = filter { it.index == null }
    val shown = more.filter { it.index == null }
    val hidden = when {
        shown.isEmpty() -> known
        allPinned -> emptyList()
        else -> {
            val last = known.indices.filter { known[it].isSameArticle(shown.last()) }.minByOrNull { abs(it - shown.lastIndex) } ?: shown.lastIndex
            known.drop(last + 1)
        }
    }
    return numbered + shown + hidden
}

/**
 * [more] 跟目前列出來的接不接得上：序號重疊或剛好相鄰。接不上的併進來中間會缺一段，而往下捲只從最舊的那篇往前載，缺的永遠補不回來。
 * 真機：搜尋結果按左鍵退出來，終端停在結果裡選的那篇所在的頁（MobileComm 的 153787，App 列的是 153871 起），不一定是最新的那頁。
 * 目前沒有一般文章、或 [more] 只有置底文，就算接得上。
 */
fun List<ArticleSummary>.connectsWith(more: List<ArticleSummary>): Boolean {
    val mine = mapNotNull { it.index }
    val theirs = more.mapNotNull { it.index }
    if (mine.isEmpty() || theirs.isEmpty()) return true
    return theirs.min() <= mine.max() + 1 && theirs.max() >= mine.min() - 1
}

/**
 * 兩列是不是同一篇：作者、日期、標題（不含前面的記號，[ArticleSummary.subject]）都一樣。序號會變、推文數與未讀記號會變，不比。
 * 被刪的（作者「-」）認不出原本是哪篇，不算。同一個人同一天發兩篇標題一樣的分不出來。
 */
fun ArticleSummary.isSameArticle(other: ArticleSummary): Boolean = sameWriting(other) && subject == other.subject

/** 作者與日期一樣、都沒被刪：標題不一樣的話，可能是改過標題，也可能是同一個人同一天的另一篇。 */
internal fun ArticleSummary.sameWriting(other: ArticleSummary): Boolean =
    !deleted && !other.deleted && author.equals(other.author, ignoreCase = true) && date == other.date

/**
 * 在別的地方看到的這個板的文章（[seen]：搜尋結果列的、剛讀過的）比較新：同一篇的記號（讀過了沒）與推文數換成那邊的。
 * 搜尋結果的序號是結果裡的第幾筆，所以不比序號，比作者、日期、標題；一般文章對一般文章、置底文對置底文（記號與推文數是分開的兩份）。
 * 列表上有兩篇都對得上（同一個人同一天發了兩篇標題一樣的）分不出是哪篇，不動。
 */
fun List<ArticleSummary>.withStateOf(seen: List<ArticleSummary>): List<ArticleSummary> {
    fun ArticleSummary.isListedAs(other: ArticleSummary) =
        (index == null) == (other.index == null) && sameWriting(other) && title == other.title
    return map { article ->
        val latest = seen.lastOrNull { it.isListedAs(article) }
        if (latest == null || count { it.isListedAs(article) } > 1) article else article.copy(mark = latest.mark, pushCount = latest.pushCount)
    }
}

/**
 * 終端上那一頁 [more] 併進目前列出來的（App 的列表：進板、從文章退回來、重整、載入更早的都用它）。併不進來回 null：
 * 中間會缺一段（[connectsWith]），或有重疊卻一篇都對不上。
 *
 * 序號會位移：看板上的人少時刪文不留「-」那列（pttbbs `SAFE_ARTICLE_DELETE_NUSER`）、搜尋結果重算過，後面的都往前（或往後）移。
 * 同一個序號變成別篇，就拿兩邊都有的那幾篇對出移了幾號：[more] 的範圍照它的，比它舊的、比它新的照最近那篇移的號數跟著改。
 * 只有標題不一樣、那兩篇又都沒有出現在別的序號，是改了標題，不是位移。
 *
 * [newest]：[more] 有最新的文章（[Page.ArticleList.showsEnd]）。比它的最後一篇還後面的序號 PTT 上已經沒有了，拿掉。
 * [allPinned]：[more] 的置底文是全部的（見 [mergedWith]）。
 */
fun List<ArticleSummary>.updatedWith(more: List<ArticleSummary>, newest: Boolean = false, allPinned: Boolean = true): List<ArticleSummary>? {
    val mine = filter { it.index != null }.associateBy { it.index!! }
    val theirs = more.filter { it.index != null }.associateBy { it.index!! }
    if (mine.isEmpty() || theirs.isEmpty()) return mergedWith(more, allPinned)
    if (!connectsWith(more)) return null

    // 他們那篇在我這邊是幾號（有好幾篇一樣的取最近的）
    val moved = theirs.mapNotNull { (index, article) ->
        if (mine[index]?.isSameArticle(article) == true) return@mapNotNull index to index
        mine.filterValues { it.isSameArticle(article) }.keys.minByOrNull { abs(it - index) }?.let { it to index }
    }.sortedBy { it.second }
    val renumbered = theirs.any { (index, article) ->
        val known = mine[index] ?: return@any false
        when {
            known.deleted || article.deleted || known.isSameArticle(article) -> false
            !known.sameWriting(article) -> true
            // 標題不一樣：這兩篇有沒有哪一篇其實在別的序號
            else -> moved.any { it.second == index } || theirs.values.any { it.isSameArticle(known) }
        }
    }
    val last = theirs.keys.max()
    val rows = if (renumbered) {
        val (oldestMine, oldestTheirs) = moved.firstOrNull() ?: return null
        val (newestMine, newestTheirs) = moved.last()
        val older = mine.filterKeys { it < oldestMine }.values.map { it.copy(index = it.index!! + oldestTheirs - oldestMine) }
        val newer = mine.filterKeys { it > newestMine }.values.map { it.copy(index = it.index!! + newestTheirs - newestMine) }
        older.filter { it.index!! in 1 until theirs.keys.min() } + newer.filter { it.index!! > last } + filter { it.index == null }
    } else {
        this
    }
    return rows.filter { !newest || it.index == null || it.index <= last }.mergedWith(more, allPinned)
}

/** 要打開文章列表上的哪一篇：一般文章看序號；置底文沒有序號，看它是倒數第幾個。 */
sealed interface ArticleRef {
    /** 序號 [index] 的那篇：打序號跳過去。 */
    data class Numbered(val index: Int) : ArticleRef

    /** 置底文：列表最後一筆往上數 [fromBottom] 筆（最後一筆是 0）。 */
    data class Pinned(val fromBottom: Int) : ArticleRef
}

/**
 * 文章頁最下面那一列的進度：「瀏覽 第 2/7 頁 ( 11%)  目前顯示: 第 22~44 行」。
 * 很長的文章一開始不知道總頁數（真機：「瀏覽 第 1 頁 (  1%)」），[pages] 是 null。
 * 行號從 1 起，是 PTT 算的：標頭的分隔線不算一行，太長的行折成幾列還是一行（[LineWrap]）。
 * [lastLine] 是這頁讀得到整行的最後一行：最下面那行可能被切在頁尾、下半在下一頁的話不算它（下一頁從它開始）。
 */
data class ArticleProgress(
    val page: Int,
    val pages: Int?,
    val percent: Int,
    val firstLine: Int,
    val lastLine: Int,
) {
    /**
     * 整篇都露出來了：100%（pmore 畫到檔案的第幾個 byte）。不能看頁數：有折行的時候已經是「第 7/7 頁」、
     * 下面還有幾行沒露出來（「( 98%)」），再翻一頁才到底。
     */
    val isLast: Boolean get() = percent >= 100
}

/**
 * 一篇文章到目前為止讀到的內容。[lines] 一列一行、照行號排（第一頁照畫面原樣，含標頭下面那條分隔線）；
 * [numbers] 跟 [lines] 一列對一列，是那列是 PTT 的第幾行（1 起；分隔線不算一行，跟它上面那行同號）。
 * PTT 折成好幾列的長行在這裡接回一行（[LineWrap]）：哪幾列是折下來的，一頁看不準，跟重疊的隔壁頁（[pages]）對過就確定。
 * 中間可以缺一段（「到底」直接跳到最後一頁、「檢查新推文」只重讀頭尾：[gaps]），缺的那段在 App 上是一列「載入中間的 N 行」。
 * [lastLine] 是從第 1 行起連著讀到第幾行；[end] 是文章的最後一行（看過最後一頁才知道，不然 null）；
 * [complete] 是整篇都有了（看過最後一頁、中間也不缺）。
 *
 * 每讀一頁用 [plus] 併進來：照行號放，同一行新讀的蓋掉舊的（真機：相鄰兩頁重疊一行，「01~22」「22~44」「44~66」；
 * 最後一頁對齊文章結尾，重疊更多，「110~132」之後是「116~138」）。讀到最後一頁時，比它的最後一行還後面的丟掉（文章被改短了）；
 * 讀到比 [end] 還後面的行，[end] 作廢（文章變長了：有新推文）。
 */
data class ArticleText(
    val lines: List<String>,
    val lastLine: Int,
    val complete: Boolean,
    /** 跟 [lines] 一列對一列：那列有顏色的幾段（[Page.ArticleView.colors]）；fixture 或純文字的文章全是空的。 */
    val colors: List<List<ColorSpan>> = lines.map { emptyList() },
    val numbers: List<Int> = lines.indices.map { it + 1 },
    val end: Int? = if (complete) lastLine else null,
) {
    /** 中間缺的行（不含最後一頁之後還沒讀的：那個看 [end]）。 */
    val gaps: List<IntRange>
        get() = buildList {
            var previous = 0
            for (number in numbers) {
                if (number > previous + 1) add(previous + 1..number - 1)
                previous = maxOf(previous, number)
            }
        }

    /** 有沒有讀過第 [line] 行。 */
    fun has(line: Int): Boolean = numbers.binarySearch(line) >= 0

    /** 讀過的頁（從第幾行開始 → 那頁），[plus] 拿來跟新的一頁對。只是線索，不算內容（不比較）。 */
    private var pages: TreeMap<Int, ArticleRows> = TreeMap()

    operator fun plus(view: Page.ArticleView): ArticleText {
        var page = ArticleRows(view)
        // 排序用的鍵：第 n 行是 2n，分隔線是 2×3＋1（排在第 3 行後面、第 4 行前面）
        val rows = TreeMap<Int, Row>()
        for (i in lines.indices) rows[sortKey(i)] = Row(numbers[i], lines[i], colors.getOrElse(i) { emptyList() })
        // 上面那頁跟這頁有重疊：這頁的第一行在它的哪一列對得出來
        val upper = pages.lowerEntry(page.firstLine)?.value
        val aboveThis = upper?.let { LineWrap.linesAbove(it, page) }
        if (aboveThis != null) page = LineWrap.aligned(page, upper, aboveThis)
        // 下面那頁已經讀過、也對得起來：這頁只放到它的第一行之前；它是最後一頁的話折了哪幾列現在才數得準，重放一次
        val below = pages.higherEntry(page.firstLine)?.value
        val above = below?.let { LineWrap.linesAbove(page, it) }
        val lower = if (above != null) LineWrap.aligned(below, page, above) else null
        if (aboveThis != null) {
            // 上面那頁在這頁第一行之前的行重放一次，後面的換成這頁的（下面那頁的行留著：這頁不會放到那裡）
            val replaced = minOf(upper.lastLine, lower?.let { it.firstLine - 1 } ?: upper.lastLine)
            for (line in page.firstLine..replaced) rows.remove(line * 2)
            rows.put(upper, aboveThis.rows, aboveThis.continued, page.firstLine - 1)
        }
        if (above != null && lower != null) {
            rows.put(page, above.rows, above.continued, lower.firstLine - 1)
            if (lower.isLast) rows.put(lower, lower.body.size, lower.continued, lower.lastLine)
        } else {
            rows.put(page, page.body.size, page.continued, page.lastLine)
        }
        val newEnd = when {
            page.isLast -> page.lastLine
            end != null && page.lastLine > end -> null
            else -> end
        }
        val kept = if (newEnd == null) rows.values.toList() else rows.values.filter { it.number <= newEnd }
        var contiguous = 0
        for (row in kept) {
            if (row.number == contiguous + 1) contiguous++ else if (row.number > contiguous) break
        }
        return ArticleText(
            lines = kept.map { it.text },
            lastLine = contiguous,
            complete = newEnd != null && contiguous >= newEnd,
            colors = kept.map { it.colors },
            numbers = kept.map { it.number },
            end = newEnd,
        ).also { next ->
            next.pages = TreeMap(pages)
            next.pages[page.firstLine] = page
            if (lower != null) next.pages[lower.firstLine] = lower
        }
    }

    /** 把 [page] 的前 [count] 列照行號放進去，到第 [lastLine] 行為止；[continued] 的列接回上一列那行，不算新的一行。 */
    private fun TreeMap<Int, Row>.put(page: ArticleRows, count: Int, continued: Set<Int>, lastLine: Int) {
        var line = page.firstLine - 1
        for (row in 0 until count) {
            val text = page.body[row]
            val spans = page.colors.getOrElse(row) { emptyList() }
            if (row == page.separator) {
                this[SEPARATOR_KEY] = Row(SEPARATOR_ROW, text, spans)
                continue
            }
            val head = if (row in continued) this[line * 2] else null
            if (head != null) {
                val before = head.text + " ".repeat(LineWrap.padding(page.body[row - 1], text))
                this[line * 2] = Row(line, before + text, head.colors + LineWrap.shift(spans, before.length))
                continue
            }
            if (++line > lastLine) break
            this[line * 2] = Row(line, text, spans)
        }
    }

    /** 第 [index] 列的排序鍵（[plus]）：跟上一列同號的是分隔線。 */
    private fun sortKey(index: Int): Int =
        if (index > 0 && numbers[index] == numbers[index - 1]) numbers[index] * 2 + 1 else numbers[index] * 2

    private class Row(val number: Int, val text: String, val colors: List<ColorSpan>)

    /**
     * 複製全文用的純文字：一列一行，列尾的空白去掉（標頭三列在 PTT 上是藍底一路畫到右邊，[lines] 為了上色把有底色的空白留著，
     * 複製出去就是一長串空白）。
     */
    fun plainText(): String = lines.joinToString("\n") { it.trimEnd() }

    companion object {
        val EMPTY = ArticleText(emptyList(), 0, complete = false, colors = emptyList())

        /** 標頭三行，分隔線畫在第 3 行與第 4 行中間。 */
        private const val SEPARATOR_ROW = 3
        private const val SEPARATOR_KEY = SEPARATOR_ROW * 2 + 1

        /** 標頭下面的分隔線在 [body] 的哪一列，沒有是 null。第一頁在第 3 列；很短的文章，最後一頁可能從第 2～4 行開始，也看得到它。 */
        internal fun separatorRow(firstLine: Int, body: List<String>): Int? =
            (SEPARATOR_ROW - (firstLine - 1)).takeIf { it >= 0 && body.getOrNull(it)?.let(::isSeparator) == true }

        private fun isSeparator(text: String) = text.isNotBlank() && text.trim().all { it == '─' }
    }
}

/**
 * [Page.ArticleView] 裡 [ArticleText] 要記著的部分：字、顏色、行號。不留 [Page.ArticleView.screen]（一格一格的畫面很大，一篇可以有好幾百頁）。
 * [continued] 是接續上一列的列；前 [shared] 列跟上面那頁重疊、已經對過了，裡面接續上一列的是 [sharedContinued]（[LineWrap.aligned]）。
 */
internal data class ArticleRows(
    val body: List<String>,
    val colors: List<List<ColorSpan>>,
    val firstLine: Int,
    val lastLine: Int,
    val isLast: Boolean,
    val bottomLine: Int?,
    val continued: Set<Int>,
    val shared: Int = 0,
    val sharedContinued: Set<Int> = emptySet(),
) {
    constructor(view: Page.ArticleView) : this(
        view.body, view.colors, view.progress.firstLine, view.progress.lastLine, view.progress.isLast, view.bottomLine, view.continued,
    )

    /** 標頭下面的分隔線「───」在 [body] 的哪一列（它不是文章的一行），沒有是 null。 */
    val separator: Int? = ArticleText.separatorRow(firstLine, body)
}

/**
 * 查詢使用者的結果（pttbbs `my_query`）：[id] 與 [nickname] 是「《ＩＤ暱稱》id (暱稱)」，[fields] 是其他的「《標籤》值」照畫面的順序
 * （經濟狀況、登入次數、有效文章、目前動態、私人信箱、上次上站、上次故鄉、五子棋、象棋戰績……，站方加了欄位也照抄），
 * [plan] 是下面的名片檔（沒有就空的）。
 */
data class UserInfo(
    val id: String,
    val nickname: String?,
    val fields: List<Pair<String, String>>,
    val plan: List<String>,
)

/**
 * 呼叫器的狀態（pttbbs `include/modes.h` 的 `CHATMSG_ON`、`CHATMSG_FRIENDONLY`、`CHATMSG_OFF`）：誰可以丟水球、找你聊天（水球與聊天同一個規則，`CHATMSG_ACCEPTS`）。
 * [mark] 是使用者名單上代號前面那格的記號（`talk.c` `userlist_renderer` 的 `pagerchar`「* **f」：打開是空白、好友是「f」、關閉是「*」），
 * [label] 是 PTT 的叫法，[blocksWaterballs] 是這個狀態下誰都丟不進來：關閉（`chatmsg_writable_stat` 不給按 `w`、`chatmsg_is_rejected` 說拒收）。
 * 「好友」是丟的人不是好友才不收。在使用者名單按 `p` 照 打開 → 好友 → 關閉 的順序輪（`chat_toggle_mode` 的 `CHATMSG_NEXT`）。
 */
enum class PagerMode(val mark: Char, val label: String, val blocksWaterballs: Boolean = false) {
    ON(' ', "打開"),
    FRIENDS('f', "好友"),
    OFF('*', "關閉", blocksWaterballs = true),
}

/**
 * 別人丟來的一顆水球（pttbbs `format_msg_alert` 畫在最下面一列的「★代號 內容」）：[from] 是誰丟的，[text] 是內容。
 */
data class WaterBall(val from: String, val text: String)

/** 丟水球（[Session.throwWaterBall]）的結果。 */
enum class WaterBallResult {
    /** PTT 說「訊息送出去了」「再補上一粒」。 */
    SENT,

    /** 確認之後 PTT 回到原來的畫面，沒有看到成功或失敗的訊息（訊息一閃就被重畫蓋掉；用 Ctrl-R 回的多半是這個）：應該丟出去了。 */
    PROBABLY_SENT,

    /** PTT 說對方不在站上（「對方已不在站上了。」「對方已落跑了(不在站上)」），名單上那個代號的每一列都試過了。 */
    OFFLINE,

    /** PTT 的使用者名單上沒有對方（下站了、隱身了、把你設成壞人，或剛上站、名單的快照還沒有他），Ctrl-R 也回不了他。**不等於下站**。 */
    NOT_FOUND,

    /** 對方不收：呼叫器是關閉，或只收好友而你不是，或把你設成壞人（「對方拒收了」；按 `w` 沒反應也算）。 */
    REJECTED,

    /** 對方收到太多水球還沒看（「對方不行了」）。 */
    FULL,

    /** PTT 說沒丟到（「沒送到」、系統異常）。 */
    FAILED,

    /** 小天使、小主人丟來的水球：不在這裡回（PTT 回它們的問法不一樣；從名單回小主人會露出自己的代號），沒有丟。 */
    ANGEL,

    /**
     * 自己的呼叫器是關閉（對方回不了），PTT 問「您的呼叫器目前設定為關閉。要打開它嗎」（pttbbs `chatmsg_check_own_pager`）；
     * App 答不要、不替使用者改設定，沒有丟。
     */
    PAGER_OFF,

    /**
     * 從名單丟完，到訊息視窗看紀錄沒有這一句：PTT 沒有收下（被拒收、對方收不了、沒打中；名單重畫把 PTT 說的原因蓋掉了，看不到是哪一種）。
     */
    NOT_DELIVERED,

    /** 確認之後畫面不對、等不到結果：不知道丟出去了沒，不會自動再丟一次。 */
    UNKNOWN,
}

/**
 * 自己的一個簽名檔（[Session.signatures]，pttbbs `showsignature` 印在畫面上的）：[number] 是 1～9，[lines] 是內容（最多 6 列，後面的空列去掉了），
 * [colors] 跟 [lines] 一列對一列，是那列有顏色的幾段。
 */
data class SignatureFile(
    val number: Int,
    val lines: List<String>,
    val colors: List<List<ColorSpan>> = lines.map { emptyList() },
)

/**
 * 文章資訊（文章列表按 `Q`，pttbbs `bbs.c` `view_postinfo`）：[aid] 是文章代碼（不含「#」，8 個字），[url] 是網頁版的網址，
 * [notes] 是框裡其他的列照抄（「這一篇文章值 N Ptt幣」「特殊文章，無價格記錄」「匿名管理編號: …」之類，站方加了也照抄）。
 * 讀不到的是 null。
 */
data class ArticleInfo(val aid: String?, val url: String?, val notes: List<String>)

/**
 * 看板裡搜尋文章的三種方式（pttbbs `mbbsd/read.c` 的 `read_nav_cmds`）：[key] 是在文章列表按的鍵，
 * [prompt] 是按了之後最下面一列出現的提示（`ask_filter_predicate`：「搜尋標題: 」「搜尋作者: 」「搜尋推文數高於多少 (<0則搜噓文數) 的文章: 」）。
 */
enum class SearchKind(val key: String, val label: String, val prompt: String) {
    TITLE("/", "標題", "搜尋標題"),
    AUTHOR("a", "作者", "搜尋作者"),
    /** 推文數高於多少；負數是噓文數。0 在 PTT 等於取消。 */
    PUSH_COUNT("Z", "推文數", "搜尋推文數"),
}

/** 一次搜尋：怎麼搜、搜什麼（[query] 已去掉前後空白）。 */
data class ArticleSearch(val kind: SearchKind, val query: String)

/**
 * 要發的一篇文章（`Session.post`）。[category] 是看板分類裡的第幾個（0 起；null 是「不選」，標題前不加「[分類]」），
 * [title] 不含分類（PTT 自己會加在前面），[signature] 是簽名檔：'0' 不加、'1'～'9' 第幾個、'x' 隨機（pttbbs 的「請選擇簽名檔」）。
 * [footer] 是接在內文最後面的字（App 的「Sent from QuietPTT」；空的就不加），跟內文之間空一行。
 */
data class NewPost(val category: Int?, val title: String, val body: String, val signature: Char = '0', val footer: String = "") {
    init {
        require(signature == 'x' || signature in '0'..'9') { "簽名檔只能是 0～9 或 x" }
    }
}

/**
 * 要寄的一封站內信（`Session.sendMail`）：[to] 收信人的代號、[title] 主題、[body] 內文；[signature] 跟發文一樣（'0' 不加、'1'～'9'、'x' 隨機），
 * [backup] 是「是否自存底稿」答 y（自己的信箱留一份）。
 */
data class NewMail(val to: String, val title: String, val body: String, val signature: Char = '0', val backup: Boolean = false) {
    init {
        require(signature == 'x' || signature in '0'..'9') { "簽名檔只能是 0～9 或 x" }
    }
}

/**
 * 回一封信（`Session.replyMail`）：[title] 是 null 就用 PTT 給的標題（「Re: 原標題」，「採用原標題」答 y），不然換成這個；
 * [quote] 是「請問要引用原文嗎」答 y（引言放在內文下面）；[signature]、[backup] 同 [NewMail]。
 */
data class MailReply(
    val body: String,
    val title: String? = null,
    val quote: Boolean = true,
    val signature: Char = '0',
    val backup: Boolean = false,
) {
    init {
        require(signature == 'x' || signature in '0'..'9') { "簽名檔只能是 0～9 或 x" }
    }
}

/**
 * 編輯自己的文章時，插在某則推文下面的回應（`Session.editArticle`）：[fromEnd]、[push] 是那則推文的 [PushAnchor]
 * （最後一列離文章最後一行幾行、那一列的文字），[text] 是要插進去的字（可以好幾列）。
 */
data class PushReply(val fromEnd: Int, val push: String, val text: String)

/**
 * 回一篇文章到看板（`Session.replyPost`）：[title] 是 null 就用 PTT 給的標題（「Re: 原標題」，「採用原標題」答 y），不然換成這個；
 * [quote] 是「請問要引用原文嗎」答 y（引言放在內文下面）；[signature]、[footer] 同 [NewPost]（有引言的話 [footer] 接在引言後面，整篇的最後）。
 */
data class PostReply(
    val body: String,
    val title: String? = null,
    val quote: Boolean = true,
    val signature: Char = '0',
    val footer: String = "",
) {
    init {
        require(signature == 'x' || signature in '0'..'9') { "簽名檔只能是 0～9 或 x" }
    }
}

/** 發文表單上的選項（Ctrl-P 之後 PTT 列的「種類」）：[categories] 是看板的分類（最多 8 個；沒設定的板是 pttbbs 預設的 8 個）。 */
data class PostOptions(val categories: List<String>)

/** 找看板（`Session.searchBoards`）的結果：[truncated] 是板名補完的清單太長、PTT 只列了一頁（最後一格「...」），要多打幾個字。 */
data class BoardSearchResult(val boards: List<Board>, val truncated: Boolean = false)

/**
 * 整頁的「使用限制」提示（[ScreenParser.activityAlert]）。[slow] 是「限速中」：activity.svc 要你慢一點，按掉之後 PTT 照做原本的事；
 * 不是的話是拒絕（「未搜尋」「查詢」「未寄出」「未轉錄」），按掉之後回到原來的畫面、不做。[reason] 是 PTT 寫的原因（什麼、為什麼、到什麼時候）。
 */
data class ActivityAlert(val slow: Boolean, val reason: String)
