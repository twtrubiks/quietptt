package com.twtrubiks.quietptt

import com.twtrubiks.quietptt.core.terminal.Big5Uao
import com.twtrubiks.quietptt.core.transport.Transport
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

private const val ESC = "\u001b"
private const val LEFT = "$ESC[D"
private const val RIGHT = "$ESC[C"
private const val UP = "$ESC[A"
private const val DOWN = "$ESC[B"
private const val HOME = "$ESC[1~"
private const val END = "$ESC[4~"
private const val PAGE_UP = "$ESC[5~"
private const val PAGE_DOWN = "$ESC[6~"

/** 清空打到一半的那一格（Ctrl-Y）、放棄（Ctrl-C）、存檔（Ctrl-X）、發文（Ctrl-P）、到最後一行（Ctrl-T）、到行尾（Ctrl-E）。 */
private fun ctrl(letter: Char) = (letter - '@').toChar().toString()

/**
 * [GestureTest] 用的假 PTT：有狀態、不連網路，照 pttbbs 的流程一步一步問（登入、我的最愛、查詢網友、Test 板、讀文、推文、
 * 發文、回文、編輯、改標題、刪文、信箱列表、寄信）。底圖是 core 的畫面 fixture，文章與信是自編的。只做測試走得到的那幾頁。
 */
class MiniPtt(private val account: String) {
    class Entry(val author: String, @Volatile var title: String, @Volatile var file: List<String>)

    /** Test 板上的文章，最後一篇是自己的（[MINE]）。 */
    val posts = CopyOnWriteArrayList<Entry>().apply {
        for (i in 1..5) add(entry("someone$i", "[測試] 第 $i 篇文章", listOf("第 $i 篇的內文")))
        add(entry(account, "[測試] $MINE", listOf("第一行", "第二行")))
    }
    val mails = CopyOnWriteArrayList<Entry>().apply { add(entry("someone1", "以前的信", listOf("舊信"))) }

    /** 每一張畫面慢多久才送到（毫秒）：拖長「送出途中」，讓測試有時間在途中做手勢。 */
    @Volatile
    var delayMs = 0L

    /** 不給推文、改標題、刪文，說這一句、等任意鍵；null 就給做。 */
    @Volatile
    var refusal: String? = null

    fun connect(): Transport = Line()

    private fun entry(author: String, title: String, body: List<String>) = Entry(
        author,
        title,
        listOf("作者: $author (nick) 看板: Test", "標題: $title", "時間: Thu Jan  1 10:00:00 2026", "") + body +
            listOf("", "--", "※ 發信站: 批踢踢實業坊(ptt.cc), 來自: 192.0.2.1 (臺灣)", "※ 文章網址: https://www.ptt.cc/bbs/Test/M.1.A.html"),
    )

    /** 一條連線：一個執行緒照著畫面走，等鍵時才把畫面送出去（跟 PTT 一樣，還有沒吃完的鍵就不畫）。 */
    private inner class Line : Transport {
        private val out = Channel<ByteArray>(Channel.UNLIMITED)
        private val keys = LinkedBlockingQueue<String>()
        private val rows = Array(24) { "" }
        private var row = 0
        private var column = 0
        private var sent = List(24) { "" } to (0 to 0)

        override suspend fun connect() {
            thread(name = "mini-ptt", isDaemon = true) {
                try {
                    login()
                } catch (_: HungUp) {
                } finally {
                    close()
                }
            }
        }

        override suspend fun read(): ByteArray? = out.receiveCatching().getOrNull()

        override suspend fun write(bytes: ByteArray) {
            val text = Big5Uao.decode(bytes)
            synchronized(keys) { KEY.findAll(text).forEach { keys.add(it.value) } }
        }

        override fun close() {
            keys.add(HANG_UP)
            out.close()
        }

        // ---- 畫面與輸入

        private fun load(name: String) {
            val lines = checkNotNull(MiniPtt::class.java.getResource("/screens/$name.txt")) { "沒有 fixture $name" }.readText().lines()
            for (i in rows.indices) rows[i] = lines.getOrElse(i) { "" }
        }

        private fun clear() = rows.fill("")

        private fun flush() {
            val now = rows.toList() to (row to column)
            if (now == sent) return // 畫面沒變：一個字都不回
            val changed = rows.indices.filter { rows[it] != sent.first[it] }
            sent = now
            if (delayMs > 0) Thread.sleep(delayMs)
            val text = "$ESC[?2026h" + changed.joinToString("") { "$ESC[${it + 1};1H${rows[it]}$ESC[m$ESC[K" } +
                "$ESC[${row + 1};${column + 1}H$ESC[?2026l"
            if (out.trySend(Big5Uao.encode(text)).isFailure) throw HungUp()
        }

        private fun key(): String {
            if (synchronized(keys) { keys.isEmpty() }) flush()
            return keys.take().also { if (it == HANG_UP) throw HungUp() }
        }

        private fun cursor(row: Int, column: Int) {
            this.row = row
            this.column = column.coerceAtMost(79)
        }

        private fun show(row: Int, text: String) {
            rows[row] = text
            cursor(row, width(text))
        }

        /** `getdata`：在第 [row] 列問，Enter 回打的字，Ctrl-C 回 null。 */
        private fun ask(row: Int, prompt: String, first: String = ""): String? {
            var typed = first
            while (true) {
                show(row, prompt + typed)
                val k = key()
                when {
                    k == "\r" -> return typed
                    k == ctrl('C') -> return null
                    k == ctrl('Y') -> typed = ""
                    k == "\b" || k == "\u007f" -> typed = typed.dropLast(1)
                    k.length == 1 && k[0] >= ' ' -> typed += k
                }
            }
        }

        private fun anyKey() {
            show(23, " ▄▄▄▄▄▄▄▄▄▄▄▄▄▄▄ 請按任意鍵繼續 ▄▄▄▄▄▄▄▄▄▄▄▄▄▄▄")
            key()
        }

        /** 不給做（[refusal]）：最下面一列說原因、等任意鍵（`vmsg`），回 true。 */
        private fun refused(): Boolean {
            val reason = refusal ?: return false
            show(23, pad(" ◆ $reason", 62) + "[按任意鍵繼續]")
            key()
            return true
        }

        /** 按上下、Home、End、PgUp、PgDn 之後的游標；不是這些鍵就不動。 */
        private fun moved(at: Int, size: Int, k: String) = when (k) {
            UP -> at - 1
            DOWN -> at + 1
            HOME, PAGE_UP -> 0
            END, PAGE_DOWN -> size - 1
            else -> at
        }.coerceIn(0, (size - 1).coerceAtLeast(0))

        /** 打了數字：「跳至第幾項」，回新的游標。 */
        private fun jump(at: Int, size: Int, digit: String): Int {
            val to = ask(22, " 跳至第幾項: ", digit)?.toIntOrNull() ?: return at
            return if (to in 1..size) to - 1 else at
        }

        // ---- 登入、主選單、我的最愛

        private fun login() {
            load("login")
            ask(20, "請輸入代號，或以 guest 參觀，或以 new 註冊: ")
            show(21, "請輸入您的密碼: ")
            while (key() != "\r") Unit
            load("login-welcome")
            anyKey()
            menu("main-menu", "AFCMTUXPNG", start = 2) {
                when (it) {
                    'F' -> favorites()
                    'T' -> menu(null, "UPQ", start = 0) { item -> if (item == 'Q') queryUser() }
                    'M' -> menu("mail-menu", "RSMFZSC", start = 0) { item ->
                        when (item) {
                            'R' -> mailbox()
                            'S' -> newMail()
                        }
                    }
                }
            }
        }

        /** 選單：[fixture] 是底圖，null 是【休閒聊天區】（沒有 fixture，自己畫）。 */
        private fun menu(fixture: String?, items: String, start: Int, open: (Char) -> Unit) {
            var at = start
            while (true) {
                if (fixture != null) load(fixture) else talkMenu()
                for (i in items.indices) rows[12 + i] = (if (i == at) "                    > " else "                      ") + rows[12 + i].drop(22)
                cursor(12 + at, 20)
                val k = key()
                when {
                    k == LEFT -> if (fixture == "main-menu") at = items.length - 1 else return
                    k == RIGHT || k == "\r" -> open(items[at])
                    k.uppercase() in items.map { it.toString() } -> at = items.indexOf(k.uppercase())
                    else -> at = moved(at, items.length, k)
                }
            }
        }

        private fun talkMenu() {
            clear()
            rows[0] = pad("【休閒聊天區】", 32) + "批踢踢實業坊"
            listOf("(U)sers         線上使用者列表", "(P)ager         切換呼叫器", "(Q)uery         查詢網友").forEachIndexed { i, item ->
                rows[12 + i] = " ".repeat(22) + item
            }
            rows[23] = " 休閒聊天  [ 獅子時 ]     1/01 週四 10:00 | $account    (←)回到上層 (h)說明"
        }

        /** 查詢網友（寄信之前 App 先查收信人）：打什麼代號都查得到。 */
        private fun queryUser() {
            clear()
            rows[0] = "【查詢網友】"
            val id = ask(1, "請輸入使用者代號: ").orEmpty()
            if (id.isEmpty()) return
            clear()
            rows[1] = "《ＩＤ暱稱》$id (測試)            《經濟狀況》小康"
            rows[2] = "《登入次數》100 次 (同天內只計一次) 《有效文章》10 篇"
            rows[5] = "《個人名片》 目前沒有名片"
            anyKey()
        }

        private fun favorites() {
            while (true) {
                load("favorites")
                for (i in 3..22) rows[i] = ""
                rows[3] = ">     1   Test         測試 ◎[測試] 每週定期清除本板文章          10 nobody"
                cursor(3, 0)
                val k = key()
                when {
                    k == LEFT -> return
                    k == RIGHT || k == "\r" -> board()
                    k[0].isDigit() -> jump(0, 1, k)
                }
            }
        }

        // ---- 看板與文章

        private fun board() {
            var at = posts.size - 1
            while (true) {
                at = at.coerceAtMost(posts.size - 1)
                load("article-list")
                rows[0] = pad("【板主:nobody】", 30) + pad("[測試] 每週定期清除", 30) + "看板《Test》"
                for (i in 0 until 20) {
                    rows[3 + i] = posts.getOrNull(i)?.let { post ->
                        val title = if (post.title.startsWith("Re: ")) "R: ${post.title.removePrefix("Re: ")}" else "□ ${post.title}"
                        (if (i == at) ">" else " ") + "%6d    ".format(i + 1) + " 1/01 " + pad(post.author, 13) + title
                    }.orEmpty()
                }
                cursor(3 + at, 0)
                val k = key()
                val post = posts[at]
                when {
                    k == LEFT -> return
                    k == RIGHT || k == "\r" -> read(post)
                    k[0].isDigit() -> at = jump(at, posts.size, k)
                    k == ctrl('P') -> post(null)
                    k == "y" -> if (ask(22, "▲ 回應至 (F)看板 (M)作者信箱 (B)二者皆是 (Q)取消？[F] ")?.lowercase() in listOf("", "f")) post(post)
                    k == "X" -> push(post)
                    k == "E" && post.author == account -> edit(post.file)?.let {
                        post.file = it + "※ 編輯: $account (192.0.2.1 臺灣), 01/01/2026 10:01:00"
                    }
                    k == "T" && post.author == account -> retitle(post)
                    k == "d" && post.author == account -> delete(post, at)
                    else -> at = moved(at, posts.size, k)
                }
            }
        }

        /** 讀文章（pmore）：第一頁是三列標頭、一條線、19 行內文，之後一頁翻 22 行。 */
        private fun read(post: Entry) {
            var top = 0
            while (true) {
                val file = post.file.mapIndexed { i, line ->
                    when (i) {
                        0 -> " " + line.replace("作者: ", "作者  ").replace(" 看板: ", "                 看板  ")
                        1, 2 -> " " + line.replaceFirst(": ", "  ")
                        else -> line
                    }
                }
                clear()
                (if (top == 0) file.take(3) + "─".repeat(39) + file.drop(3).take(19) else file.drop(top).take(23)).forEachIndexed { i, line -> rows[i] = line }
                val end = (if (top == 0) 22 else top + 23).coerceAtMost(file.size)
                val pages = (file.size + 21) / 22
                val last = (file.size - 23).coerceAtLeast(0)
                val left = "  瀏覽 第 ${top / 22 + 1}/$pages 頁 (%3d%%)  目前顯示: 第 %02d~%02d 行 ".format(end * 100 / file.size, top + 1, end)
                show(23, left + "(y)回應(X)推文(←)離開(h)說明 ")
                when (val k = key()) {
                    LEFT -> return
                    PAGE_DOWN, " " -> if (end < file.size) top = (top + 22).coerceAtMost(last) else return
                    PAGE_UP -> top = (top - 22).coerceAtLeast(0)
                    HOME -> top = 0
                    END -> top = last
                    ":" -> ask(23, "跳至此頁(若要跳至指定行數請在結尾加.): ")?.toIntOrNull()?.let { top = (it - 1).coerceIn(0, last) }
                    "X" -> {
                        push(post)
                        return
                    }
                }
            }
        }

        /** 改標題只改列表上的，文章裡「標題」那一行不動（`edit_title`）。 */
        private fun retitle(post: Entry) {
            if (refused()) return
            val title = ask(22, "標題：", post.title)?.trim().orEmpty()
            if (title.isEmpty() || title == post.title) return
            if (ask(22, "確定(Y/N)?[n] ")?.lowercase() == "y") post.title = title
        }

        private fun push(post: Entry) {
            if (refused()) return
            val type = if (post.author == account) {
                "→"
            } else {
                show(23, "您覺得這篇文章 1.值得推薦 2.給它噓聲 3.只加→註解 [1]? ")
                when (key()) {
                    "2" -> "噓"
                    "3" -> "→"
                    else -> "推"
                }
            }
            val text = ask(23, "$type $account:")?.trim().orEmpty()
            if (text.isEmpty()) return
            val sure = ask(23, pad("$type $account:$text", 66) + "確定[y/N]:")
            if (sure?.lowercase() == "y") post.file += pad("$type $account: $text", 66) + " 01/01 10:00"
        }

        private fun delete(post: Entry, at: Int) {
            if (refused()) return
            clear()
            rows[0] = " 刪除文章  Test"
            rows[2] = "    ${at + 1}  1/01 ${post.author}  ${post.title}"
            if (ask(4, "請確定刪除(Y/N)?[N] ")?.lowercase() != "y") return
            posts -= post
            rows[4] = "已刪除文章。"
            anyKey()
        }

        /** 發文；[to] 是回哪一篇。 */
        private fun post(to: Entry?) {
            load("post-form")
            for (i in 20..23) rows[i] = ""
            val title = if (to == null) {
                ask(21, "種類：1.測試 2.色彩 3.控制 (1-3或不選) ") ?: return
                ask(22, "標題：")?.ifBlank { null } ?: return
            } else {
                rows[20] = "原標題: ${re(to.title)}"
                ask(21, "採用原標題[Y/n]? ") ?: return
                re(to.title)
            }
            val quoted = to != null && ask(22, "請問要引用原文嗎(Y/N/All/Repost)？[Y] ")?.lowercase() != "n"
            val body = edit(if (quoted) quote(to!!) else emptyList()) ?: return
            clear()
            ask(0, "請選擇簽名檔 (1-9, 0=不加 x=隨機)[0]: ")
            posts += entry(account, title, body)
            clear()
            rows[1] = "順利貼出佈告，本篇文章不列入記錄，敬請包涵。"
            anyKey()
        }

        private fun re(title: String) = if (title.startsWith("Re: ")) title else "Re: $title"

        private fun quote(entry: Entry) =
            listOf("※ 引述《${entry.author} (nick)》之銘言：") + entry.file.drop(4).takeWhile { it != "--" }.filter { it.isNotEmpty() }.map { ": $it" }

        /** 編輯器（插入模式）；存檔回改好的內容，放棄回 null。測試打的行都短，不折行。 */
        private fun edit(from: List<String>): List<String>? {
            val file = (from + "").toMutableList() // 檔案結尾的換行：編輯器最後多一行空的
            var y = 0
            var x = 0
            while (true) {
                val top = (y - 22).coerceAtLeast(0)
                for (i in 0..22) rows[i] = file.getOrElse(top + i) { "~" }
                rows[23] = " 編輯文章  (^X)存檔 (^C)色碼         (Esc-h)按鍵 (^Z)說明║插入│aipr║%3d:%3d".format(y + 1, x + 1)
                cursor(y - top, width(file[y].take(x)))
                val k = key()
                when {
                    k == "\r" -> {
                        file.add(y + 1, file[y].drop(x))
                        file[y] = file[y].take(x)
                        y++
                        x = 0
                    }
                    k == UP || k == DOWN -> {
                        y = moved(y, file.size, k)
                        x = x.coerceAtMost(file[y].length)
                    }
                    k == ctrl('T') -> {
                        y = file.size - 1
                        x = 0
                    }
                    k == ctrl('E') -> x = file[y].length
                    k == ctrl('Y') -> {
                        file.removeAt(y)
                        if (file.isEmpty()) file += ""
                        y = y.coerceAtMost(file.size - 1)
                        x = 0
                    }
                    k == "${ESC}L" -> {
                        y = ((ask(22, "跳至第幾行:")?.toIntOrNull() ?: (y + 1)) - 1).coerceIn(0, file.size - 1)
                        x = 0
                    }
                    k == ctrl('X') -> {
                        clear()
                        rows[0] = "【檔案處理】"
                        rows[1] = "[S]發文 (T)改標題 (A)放棄 (E)繼續 (R/W/D)讀寫刪暫存檔"
                        when (ask(2, "確定要儲存檔案嗎？ ")?.lowercase()) {
                            "", "s" -> return file.dropLastWhile { it.isEmpty() }
                            "a" -> return null
                        }
                    }
                    k.length == 1 && k[0] >= ' ' -> {
                        file[y] = file[y].take(x) + k + file[y].drop(x)
                        x++
                    }
                }
            }
        }

        // ---- 信箱

        private fun mailbox() {
            var at = mails.size - 1
            while (true) {
                load("mail-list")
                for (i in 0 until 20) {
                    rows[3 + i] = mails.getOrNull(i)?.let { (if (i == at) ">" else " ") + "%5d    1/01 ".format(i + 1) + pad(it.author, 15) + "◇ ${it.title}" }.orEmpty()
                }
                cursor(3 + at, 0)
                val k = key()
                when {
                    k == LEFT -> return
                    k[0].isDigit() -> at = jump(at, mails.size, k)
                    else -> at = moved(at, mails.size, k)
                }
            }
        }

        private fun newMail() {
            clear()
            rows[0] = "【站內寄信】"
            val to = ask(1, "請輸入使用者代號: ").orEmpty()
            if (to.isEmpty()) return
            val title = ask(2, "主題：") ?: return
            val body = edit(emptyList()) ?: return
            clear()
            ask(0, "請選擇簽名檔 (1-9, 0=不加 x=隨機)[0]: ")
            mails += entry(account, title, body)
            ask(22, "已順利寄出，是否自存底稿(Y/N)？[N] ")
            clear()
            anyKey()
        }
    }

    private class HungUp : Exception()

    companion object {
        /** 自己的那篇文章（標題前面還有分類「[測試]」，App 分開畫）。 */
        const val MINE = "自己的文章"

        private const val HANG_UP = "\u0000"
        private val KEY = Regex("$ESC(\\[[0-9]*[~A-D]|.)|[\\s\\S]")

        /** 終端上佔幾格：中文算 2。 */
        private fun width(text: String) = text.sumOf { if (it.code < 0x80) 1L else 2L }.toInt()
        private fun pad(text: String, columns: Int) = text + " ".repeat((columns - width(text)).coerceAtLeast(0))
    }
}
