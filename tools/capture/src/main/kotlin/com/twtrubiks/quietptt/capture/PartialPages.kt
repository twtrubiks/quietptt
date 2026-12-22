package com.twtrubiks.quietptt.capture

import com.twtrubiks.quietptt.core.ptt.ArticleSummary
import com.twtrubiks.quietptt.core.ptt.Page
import com.twtrubiks.quietptt.core.ptt.ScreenParser
import com.twtrubiks.quietptt.core.record.Recording
import com.twtrubiks.quietptt.core.terminal.Terminal
import java.io.File

/**
 * `capture --partial 錄影檔`：離線。每一次回應的 bytes 在每一個位置切開，看前半段到了、後半段還沒到的時候，
 * 畫面會不會已經被認成最後那種文章列表、內容卻不對（`Session` 安靜 80 ms 就會把它當成畫完）。
 */
fun partialPages(file: String) {
    val recording = Recording.parse(File(file).readText())
    val responses = ArrayList<Triple<String, ByteArray, Int>>()
    var label = "（連上）"
    var bytes = ByteArray(0)
    var chunks = 0
    for (e in recording.events) when (e) {
        is Recording.Sent -> { responses += Triple(label, bytes, chunks); label = e.label + " " + (e.bytes?.let { String(it, Charsets.ISO_8859_1).map { c -> if (c < ' ') "^" + (c + 64) else c.toString() }.joinToString("") } ?: ""); bytes = ByteArray(0); chunks = 0 }
        is Recording.Received -> { bytes += e.bytes; chunks++ }
        is Recording.Note -> Unit
    }
    responses += Triple(label, bytes, chunks)

    val all = responses.fold(ByteArray(0)) { a, r -> a + r.second }
    println("回應 ${responses.size} 次，共 ${all.size} bytes")
    var offset = 0
    var total = 0
    var wrong = 0
    var wrongTaken = 0
    val terminal = Terminal()
    for ((name, data, count) in responses) {
        val before = ScreenParser.parse(terminal.snapshot()) as? Page.ArticleList
        val states = ArrayList<Page.ArticleList?>()
        for (b in data) {
            terminal.feed(byteArrayOf(b))
            states += ScreenParser.parse(terminal.snapshot()) as? Page.ArticleList
        }
        offset += data.size
        val final = states.lastOrNull() ?: continue
        val right = final.articles.toSet()
        // 認成最後那種列表（同一板、同樣是不是搜尋結果），內容卻不一樣
        val early = states.dropLast(1).withIndex().filter { (_, p) -> p != null && p.isBoard(final.board) && p.filtered == final.filtered && p.articles != final.articles }
        // 照 [Page.Drawing] 會被當成畫完了的：App 會拿去用
        val taken = early.filter { (_, p) -> p!!.drawing == Page.Drawing.DONE }
        total += data.size
        wrong += early.size
        wrongTaken += taken.size
        if (final.drawing == Page.Drawing.PARTIAL) println("    !! 整段都到了還是當成沒畫完：${name.take(60)}，游標在 (${final.screen.cursorRow}, ${final.screen.cursorCol})「${final.screen.text(final.screen.cursorRow, 0, 30)}」，最下面一列「${final.screen.lines.last().trim().take(12)}」")
        if (taken.isNotEmpty()) println("    !! 內容不對卻當成畫完：${taken.size} 個位置（第 ${taken.first().index + 1}～${taken.last().index + 1} byte，共 ${data.size}）")
        // 最後的狀態跟按之前不同模式（看板↔搜尋結果）的才算：標題列先換了、內容還是舊的
        val switched = before != null && before.filtered != final.filtered
        val old = before?.articles?.toSet().orEmpty()
        val foreign = early.filter { (_, p) -> p!!.articles.any { it in old && it !in right } }
        // 一列裡新舊混在一起：不是按之前的、也不是最後的
        val mixed = early.filter { (_, p) -> p!!.articles.any { it !in old && it !in right } }
        fun pct(n: Int) = "%.0f%%".format(n * 100.0 / data.size)
        println("${name.take(60).padEnd(60)} ${data.size} bytes、$count 段${if (switched) "（換模式）" else ""}：切在 ${pct(early.size)} 的位置會認成列表但內容不對；含舊列表的列 ${pct(foreign.size)}；有新舊混在同一列的 ${pct(mixed.size)}")
        fun show(p: List<ArticleSummary>) = p.joinToString("\n") { "      ${it.index} ${it.pushCount} ${it.date} ${it.author} ${it.title.take(20)}" }
        if (switched && early.isNotEmpty()) early[early.size / 2].let { (i, p) -> println("    例：第 ${i + 1} byte 時，標題列「${p!!.screen.lines[0].trim().takeLast(20)}」\n" + show(p.articles.take(3)) + "\n      …\n" + show(p.articles.takeLast(2))) }
        mixed.firstOrNull()?.let { (i, p) -> println("    混列例（第 ${i + 1} byte）：" + show(p!!.articles.filter { it !in old && it !in right }.take(2)).trim()) }
    }
    println("列表的回應共 $total 個位置：切在那裡會認成列表但內容不對的 $wrong 個，其中被當成畫完了的 $wrongTaken 個")
}
