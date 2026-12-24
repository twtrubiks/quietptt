package com.twtrubiks.quietptt

import com.twtrubiks.quietptt.core.ptt.ArticleSummary

/**
 * 看板上次列過的文章（[BoardScreen]：再進同一個板先列這份，PTT 走到最新那頁再併進來或換掉）。
 * **只在記憶體**，不存檔：App 的 process 結束就沒了。跟著帳號（未讀的「+」每個帳號不一樣）；
 * 最多記 [MAX_BOARDS] 個板（最久沒用的先丟），每個板留最新的 [MAX_ARTICLES] 篇一般文章與全部置底文。
 * 另外記每個板發文、回文了幾次（[wrote]），和離開看板列表之後在別處看到的文章（[saw]）。
 * 搜尋結果不記（序號是結果裡的第幾筆，下次搜的不一定一樣）。主執行緒與背景都可能叫，所以加鎖。
 */
class BoardLists {
    private class PerBoard : LinkedHashMap<String, List<ArticleSummary>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<ArticleSummary>>): Boolean = size > MAX_BOARDS
    }

    private val lists = PerBoard()
    private val seen = PerBoard()

    /** [account] 上次列過的 [board]（板名不分大小寫）；沒列過回 null。 */
    @Synchronized
    fun get(account: String, board: String): List<ArticleSummary>? = lists[key(account, board)]

    /** 記下 [articles]（PTT 的順序：序號由小到大、置底文在最後，跟 `mergedWith` 一樣）。空的不記。 */
    @Synchronized
    fun put(account: String, board: String, articles: List<ArticleSummary>) {
        val numbered = articles.filter { it.index != null }.takeLast(MAX_ARTICLES)
        val pinned = articles.filter { it.index == null }
        if (numbered.isEmpty() && pinned.isEmpty()) return
        lists[key(account, board)] = numbered + pinned
    }

    /**
     * 在搜尋結果或文章頁看到 [board] 的 [articles] 現在的樣子（讀過了沒、推文數）：回到看板列表時套上去（[seen]、`withStateOf`）。
     * 看板列表自己只會更新 PTT 停的那一頁，在搜尋結果裡讀的那篇常常不在那頁。最多記最後看到的 [MAX_ARTICLES] 篇。
     */
    @Synchronized
    fun saw(account: String, board: String, articles: List<ArticleSummary>) {
        if (articles.isEmpty()) return
        fun ArticleSummary.identity() = listOf(index == null, date, author, title)
        val replaced = articles.mapTo(HashSet()) { it.identity() }
        val before = seen[key(account, board)].orEmpty().filterNot { it.identity() in replaced }
        seen[key(account, board)] = (before + articles).takeLast(MAX_ARTICLES)
    }

    /** [saw] 記下來的，舊的在前面。[forget]：套到整個列表上了，不用再留（之後以 PTT 列的為準）。 */
    @Synchronized
    fun seen(account: String, board: String, forget: Boolean): List<ArticleSummary> =
        (if (forget) seen.remove(key(account, board)) else seen[key(account, board)]).orEmpty()

    /**
     * 忘掉 [board] 列過的與看到的（板名不分大小寫）：整個板設成已讀或未讀（`Session.markFavoriteRead`）之前叫。
     * 記著的「+」全都不準了，而再進板時 PTT 只列最新那頁，比它舊的不會更新；忘掉就整份照 PTT 現在列的。
     */
    @Synchronized
    fun forget(account: String, board: String) {
        lists.remove(key(account, board))
        seen.remove(key(account, board))
    }

    private val writes = HashMap<String, Int>()

    /** 在 [board] 發了文或回了文（板名不分大小寫）：[BoardScreen] 回到畫面上時看 [writes] 變了，就走到最新那頁。 */
    @Synchronized
    fun wrote(board: String) {
        writes.merge(board.lowercase(), 1, Int::plus)
    }

    /** 在 [board] 發文、回文了幾次（只在記憶體）。 */
    @Synchronized
    fun writes(board: String): Int = writes[board.lowercase()] ?: 0

    private fun key(account: String, board: String) = account.lowercase() + "\n" + board.lowercase()

    companion object {
        const val MAX_BOARDS = 30
        const val MAX_ARTICLES = 100
    }
}
