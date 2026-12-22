package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.terminal.Big5Uao
import com.twtrubiks.quietptt.core.terminal.Keys
import com.twtrubiks.quietptt.core.transport.FakePtt

/**
 * 序號會位移的假看板：人少的板刪文不留「-」那列（pttbbs `SAFE_ARTICLE_DELETE_NUSER`），後面的往前移一號。
 * 照原始碼會的鍵：序號 Enter（比最後一篇大的不動）、Enter、左鍵、PgUp、End、Ctrl-L、`d`、`X`、`T`，作者搜尋（`a`）。
 * 測試在兩次按鍵之間改 [posts]，就是別人刪文、發文；列表每按一個鍵重讀一次。
 */
class ShiftingBoard(posts: List<Post>, private val board: String = "Test") {
    data class Post(val author: String, val title: String, val date: String = "12/22", val headerTitle: String = title, val pushes: List<String> = emptyList())

    /** 看板上現在的文章，第 1 篇起。 */
    @Volatile var posts: List<Post> = posts

    /** 搜尋的作者；null 是整個列表。 */
    @Volatile private var author: String? = null
    private var cursor = posts.size
    private var opened: Post? = null

    /** 最下面一列的提示：輸入到哪一步。 */
    private var prompt: String? = null

    /** 有給的話列表的回應切成兩段：前面這個比例先到，隔 [GAP_MS] 後半段才到（手機網路卡一下）。 */
    @Volatile var splitAt: Double? = null

    val ptt = FakePtt(screen()) { text -> onKeys(text) }

    private val listed: List<Post> get() = posts.filter { author == null || it.author == author }

    private fun FakePtt.onKeys(text: String) {
        var rest = text
        while (rest.isNotEmpty()) {
            val key = listOf(Keys.LEFT, Keys.UP, Keys.END, Keys.HOME, Keys.PAGE_UP, Keys.PAGE_DOWN).firstOrNull { rest.startsWith(it) }
                ?: Regex("""^\d+\r""").find(rest)?.value?.takeIf { opened == null && prompt == null }
                ?: Regex("""^[^\r]+\r""").find(rest)?.value?.takeIf { prompt != null }
                ?: rest.take(1)
            rest = rest.drop(key.length)
            press(key)
        }
        val bytes = FakePtt.render(screen()) + cursorMove()
        val cut = splitAt?.takeIf { opened == null && prompt == null }
        if (cut == null) return sendRaw(bytes)
        // 跟真的一樣只重畫、不先清畫面：前半段到了，下面還是舊的
        val redraw = Big5Uao.encode(screen().lines().mapIndexed { row, line -> "\u001b[${row + 1};1H$line\u001b[K" }.joinToString("")) + cursorMove()
        val at = (redraw.size * cut).toInt()
        sendRaw(redraw.copyOfRange(0, at))
        Thread.sleep(GAP_MS)
        sendRaw(redraw.copyOfRange(at, redraw.size))
    }

    private fun press(key: String) {
        val asked = prompt
        val post = opened
        when {
            asked == "作者" -> { author = key.trim().ifEmpty { null }; prompt = null; cursor = listed.size }
            asked == "刪除" -> { if (key == "y\r") posts = posts - listed[cursor - 1]; prompt = null }
            asked == "標題" -> { retitle = key.removePrefix(Keys.ctrl('Y')).trim(); prompt = "確定" }
            asked == "確定" -> { replace(listed[cursor - 1]) { it.copy(title = retitle) }; prompt = null }
            asked == "推文類型" -> prompt = "推文"
            asked == "推文" -> { typed += key; if (typed.endsWith("\r")) prompt = "推文確定" }
            asked == "推文確定" -> { replace(post!!) { it.copy(pushes = it.pushes + typed.trim()) }; opened = null; prompt = null; typed = "" }
            post != null -> when (key) {
                Keys.LEFT -> opened = null
                "X" -> prompt = "推文類型"
            }
            key == Keys.LEFT -> if (author != null) { author = null; cursor = cursor.coerceAtMost(listed.size) }
            key == Keys.END -> cursor = listed.size
            key == Keys.UP -> cursor = (cursor - 1).coerceAtLeast(1)
            key == Keys.PAGE_UP -> cursor = (cursor - ROWS).coerceAtLeast(1)
            // 被刪的那列按 Enter 沒反應
            key == "\r" -> opened = listed.getOrNull(cursor - 1)?.takeIf { it.author != "-" }
            key == "a" -> prompt = "作者"
            key == "d" && author == null -> prompt = "刪除"
            key == "T" && author == null -> prompt = "標題"
            key.endsWith("\r") -> key.trim().toInt().let { if (it in 1..listed.size) cursor = it }
        }
        // 列表變短了，游標停在最後一篇
        cursor = cursor.coerceIn(1, listed.size.coerceAtLeast(1))
    }

    private var retitle = ""
    private var typed = ""

    private fun replace(post: Post, change: (Post) -> Post) {
        val at = posts.indexOf(post)
        posts = posts.toMutableList().also { it[at] = change(post) }
    }

    private fun cursorMove(): ByteArray =
        if (opened == null && prompt == null) Big5Uao.encode("\u001b[${3 + (cursor - 1) % ROWS + 1};1H") else ByteArray(0)

    private fun screen(): String {
        val post = opened
        if (post != null) return article(post)
        val first = (cursor - 1) / ROWS * ROWS
        val rows = (0 until ROWS).map { i ->
            listed.getOrNull(first + i)?.let {
                Fixtures.articleRow(
                    first + i + 1, push = if (it.pushes.isEmpty()) "  " else "%2d".format(it.pushes.size),
                    date = it.date, author = it.author, title = it.title, cursor = if (first + i + 1 == cursor) ">" else " ",
                )
            }.orEmpty()
        }
        val name = if (author == null) "看板《$board》" else "系列《$board》"
        val lines = listOf("【板主:nobody】                 [測試] 測試                       $name", "[←]離開 [→]閱讀", "   編號    日 期 作  者       文  章  標  題                           人氣:9") + rows
        val footer = if (author == null) " 文章列表  (^P)發表 (y)回應 (X)推文" else " 系列文章  (^P)發表 (y)回應 (X)推文"
        return when (prompt) {
            "作者" -> lines + "搜尋作者: "
            "刪除" -> listOf(lines[0], "請確定刪除(Y/N)?[N] ") + lines.drop(2) + footer
            "標題" -> lines.dropLast(1) + "標題：${listed[cursor - 1].title}" + footer
            "確定" -> lines.dropLast(1) + "確定(Y/N)?[n] " + footer
            else -> lines + footer
        }.joinToString("\n")
    }

    private fun article(post: Post): String {
        val (month, day) = post.date.split("/").map { it.trim().toInt() }
        val header = listOf(
            " 作者  ${post.author} (nick)                                        看板  $board",
            " 標題  ${post.headerTitle}",
            " 時間  Tue ${listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")[month - 1]} ${day.toString().padStart(2)} 09:19:28 2026",
            "─".repeat(39),
            "這是「${post.title}」的內文",
        )
        val body = (header + post.pushes.map { "推 someone: $it" }).let { it + List(23 - it.size) { "" } }
        val bottom = when (prompt) {
            "推文類型" -> "您覺得這篇文章 1.值得推薦 2.給它噓聲 3.只加→註解 [1]? "
            "推文" -> "推 someone:${typed.trim()}"
            "推文確定" -> "推 someone:${typed.trim()}  確定[y/N]:"
            else -> "  瀏覽 第 1/1 頁 (100%)  目前顯示: 第 01~22 行  (y)回應(X)推文 (←)離開"
        }
        return (body + bottom).joinToString("\n")
    }

    private companion object {
        const val ROWS = 20

        /** 比 `Session.QUIET_MS` 長，比 `Session.LIST_STALL_MS` 短。 */
        const val GAP_MS = 300L
    }
}
