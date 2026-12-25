package com.twtrubiks.quietptt.core.ptt

import org.junit.Assert.assertEquals
import org.junit.Test

/** 往下捲載入的那頁併進列表：照序號排、重複的用新的、置底文在最後。 */
class ArticleMergeTest {
    private fun row(index: Int?, push: Int? = null, title: String = "第 $index 篇", author: String = "someone", date: String = "11/07") =
        ArticleSummary(index, null, push, date, author, title)

    private fun List<ArticleSummary>?.shown() = this?.map { it.index to it.title }

    @Test
    fun aRowTakenOutOfTheBoardShiftsTheNumbers() {
        // 刪文沒留「-」那列（pttbbs `SAFE_ARTICLE_DELETE_NUSER`）：後面的往前移一號，那頁以外的也跟著改
        val listed = (1..9).map { row(it) }
        val page = listOf(row(4, title = "第 4 篇"), row(5, title = "第 6 篇"), row(6, title = "第 7 篇"))
        val expected = listOf(1, 2, 3, 4, 6, 7, 8, 9).mapIndexed { i, n -> i + 1 to "第 $n 篇" }
        assertEquals(expected, listed.updatedWith(page).shown())
        // 刪的那篇在這頁前面：看不出是哪一篇，這頁起照移的號數改，更早的下次讀到再對
        val later = listOf(row(6, title = "第 7 篇"), row(7, title = "第 8 篇"), row(8, title = "第 9 篇"))
        val rebased = listed.updatedWith(later)!!
        assertEquals((1..8).toList(), rebased.map { it.index })
        assertEquals(listOf("第 6 篇", "第 7 篇", "第 8 篇", "第 9 篇"), rebased.takeLast(4).map { it.title })
    }

    @Test
    fun rowsInsertedIntoSearchResultsShiftTheNumbers() {
        // 推文數的搜尋：中間多了一篇，後面的往後移
        val listed = (1..6).map { row(it) }
        val page = listOf(row(2, title = "第 2 篇"), row(3, title = "新來的"), row(4, title = "第 3 篇"))
        assertEquals(
            listOf(1 to "第 1 篇", 2 to "第 2 篇", 3 to "新來的", 4 to "第 3 篇", 5 to "第 4 篇", 6 to "第 5 篇", 7 to "第 6 篇"),
            listed.updatedWith(page).shown(),
        )
    }

    @Test
    fun whatWasSeenElsewhereUpdatesMarksAndPushCounts() {
        val board = listOf(row(100, push = 1).copy(mark = '+'), row(101, push = 2).copy(mark = '+'), row(null, push = 3, title = "第 100 篇").copy(mark = 'M'))
        // 搜尋結果的序號是第幾筆；同一篇的置底文是分開的一份
        val seen = listOf(row(1, push = 9, title = "第 100 篇").copy(mark = '+'), row(1, push = 9, title = "第 100 篇"), row(2, title = "R: 第 101 篇"))
        assertEquals(listOf(null to 9, '+' to 2, 'M' to 3), board.withStateOf(seen).map { it.mark to it.pushCount })
        assertEquals(listOf(100, 101, null), board.withStateOf(seen).map { it.index })
        // 同一個人同一天兩篇標題一樣：分不出讀的是哪篇
        val twins = listOf(row(5, title = "一樣"), row(6, title = "一樣")).map { it.copy(mark = '+') }
        assertEquals(twins, twins.withStateOf(listOf(row(1, title = "一樣"))))
    }

    @Test
    fun aReadArticleKeepsTheModeratorsMark() {
        // pttbbs `readdoent`
        val read = mapOf('+' to null, '~' to null, null to null, 'M' to 'm', '=' to 'm', 'm' to 'm', 'S' to 's', '!' to '!', 'D' to 'D')
        for ((mark, after) in read) assertEquals("$mark", after, row(1).copy(mark = mark).asRead().mark)
    }

    @Test
    fun aRetitledOrDeletedRowDoesNotShiftAnything() {
        val listed = listOf(row(5), row(6), row(7), row(8))
        val page = listOf(row(6, author = "-", title = "(本文已被刪除) [someone]"), row(7, push = 9, title = "改過"))
        assertEquals(listOf(5 to "第 5 篇", 6 to "(本文已被刪除) [someone]", 7 to "改過", 8 to "第 8 篇"), listed.updatedWith(page).shown())
    }

    @Test
    fun theNewestPageDropsWhatIsNoLongerThere() {
        // 甲乙丙丁刪了甲，同一個人同一天發的：只有標題看得出來
        val listed = listOf("甲", "乙", "丙", "丁").mapIndexed { i, t -> row(i + 1, title = t) }
        val fresh = listOf("乙", "丙", "丁").mapIndexed { i, t -> row(i + 1, title = t) }
        assertEquals(listOf(1 to "乙", 2 to "丙", 3 to "丁"), listed.updatedWith(fresh, newest = true).shown())
        // 最後一篇被刪了：前面的都沒動，只有最後那頁看得出來少了一篇
        assertEquals(3, listed.updatedWith(listed.take(3), newest = true)!!.size)
        assertEquals(4, listed.updatedWith(listed.take(3))!!.size)
        // 只有置底文的那頁不算少了文章
        assertEquals(5, listed.updatedWith(listOf(row(null)), newest = true)!!.size)
    }

    @Test
    fun aPageThatCannotBeLinedUpIsRefused() {
        val listed = (20..40).map { row(it) }
        assertEquals(null, listed.updatedWith((1..10).map { row(it) }))
        assertEquals(null, listed.updatedWith((35..45).map { row(it, title = "都不認得 $it", author = "x") }))
        assertEquals((15..40).toList(), listed.updatedWith((15..21).map { row(it) })!!.map { it.index })
    }

    @Test
    fun theHeaderTellsWhichRowItIs() {
        val header = ArticleHeader("chanifa", title = "Re: [討論] s24u 綠線案例與後續", time = "Fri Nov  6 09:19:28 2026")
        val listed = row(1, title = "R: [討論] s24u 綠線案例", author = "chanifa", date = "11/06")
        assertEquals(true, header.matches(listed))
        assertEquals(false, header.matches(listed.copy(date = "11/07")))
        assertEquals(false, header.matches(listed.copy(author = "someone")))
        assertEquals(false, header.matches(listed.copy(title = "[討論] 別篇")))
        assertEquals(true, header.copy(time = null).matches(listed))
    }

    @Test
    fun olderPageGoesInFrontAndPinnedStayLast() {
        val listed = listOf(row(21), row(22), row(null, title = "置底"))
        val merged = listed.mergedWith(listOf(row(19), row(20), row(21)))
        assertEquals(listOf(19, 20, 21, 22, null), merged.map { it.index })
        assertEquals("置底", merged.last().title)
    }

    @Test
    fun theNewerCopyOfTheSameArticleWins() {
        val merged = listOf(row(5, push = 1)).mergedWith(listOf(row(5, push = 7)))
        assertEquals(listOf(7), merged.map { it.pushCount })
    }

    @Test
    fun pinnedComeFromTheNewerPageWhenItHasThem() {
        val merged = listOf(row(1), row(null, title = "舊的置底")).mergedWith(listOf(row(2), row(null, title = "新的置底")))
        assertEquals(listOf("第 1 篇", "第 2 篇", "新的置底"), merged.map { it.title })
    }

    @Test
    fun aPageShowingOnlySomePinnedKeepsTheRest() {
        // 看過離最後面十來篇的那篇，退回來那頁最下面只露出前幾篇置底文：後面沒露出來的還在，露出來的更新推文數
        val pinned = listOf(row(null, push = 1, title = "閒聊"), row(null, title = "板規"), row(null, title = "公告"))
        val listed = (1..30).map { row(it) } + pinned
        val page = (12..29).map { row(it) } + row(30) + row(null, push = 2, title = "閒聊")
        val merged = listed.updatedWith(page, newest = true, allPinned = false)!!
        assertEquals((1..30).toList(), merged.mapNotNull { it.index })
        assertEquals(listOf("閒聊" to 2, "板規" to null, "公告" to null), merged.filter { it.index == null }.map { it.title to it.pushCount })
        // 露出兩篇
        assertEquals(listOf("閒聊", "板規", "公告"), listed.mergedWith(page + row(null, title = "板規"), allPinned = false).takeLast(3).map { it.title })
        // 第一篇換成別篇了：照位置換掉那篇
        assertEquals(listOf("新的閒聊", "板規", "公告"), listed.mergedWith(listOf(row(null, title = "新的閒聊")), allPinned = false).takeLast(3).map { it.title })
        // 全部看得到的那頁：整份照它的
        assertEquals(listOf("閒聊"), listed.updatedWith(page, newest = true)!!.filter { it.index == null }.map { it.title })
    }

    @Test
    fun aPageFarAwayDoesNotConnect() {
        // 真機：搜尋結果按左鍵退出來，終端停在結果裡選的那篇所在的頁（153768～153787），App 列的是 153871 起：併進來中間會缺一段
        val listed = (153871..153910).map { row(it) } + row(null)
        assertEquals(false, listed.connectsWith((153768..153787).map { row(it) }))
        // 重疊、剛好接在前面或後面（新文章）都接得上
        assertEquals(true, listed.connectsWith((153860..153880).map { row(it) }))
        assertEquals(true, listed.connectsWith((153851..153870).map { row(it) }))
        assertEquals(true, listed.connectsWith((153895..153915).map { row(it) } + row(null)))
        // 還沒列任何一般文章、或那頁只有置底文
        assertEquals(true, listOf(row(null)).connectsWith((1..20).map { row(it) }))
        assertEquals(true, listed.connectsWith(listOf(row(null))))
    }
}
