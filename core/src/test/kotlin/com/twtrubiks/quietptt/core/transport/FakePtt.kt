package com.twtrubiks.quietptt.core.transport

import com.twtrubiks.quietptt.core.terminal.Big5Uao
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * 假的 ws.ptt.cc：MockWebServer 開一個 WebSocket，連上就送 [firstScreen]，之後每收到一個 frame 就交給 [onInput] 決定換什麼畫面。
 *
 * 畫面是 24 列文字（跟 fixture 一樣），送出去前用跳脫序列清畫面、一列一列定位，再編成 Big5-UAO 的 binary frame，
 * 跟真的 PTT 一樣是 bytes。`Session.send` 一次寫一個 frame，所以 [received] 的每一筆就是 App 送出的一次按鍵或文字。
 *
 * 輸入框（[INPUT_ROW]）照 pttbbs `vgetstring`：打的字先畫在那一列、收到 Enter 才算數。App 打完會先看畫面對不對、再按 Enter，
 * 所以字先留著，等 Enter 來了才連著一起記成一筆、交給 [onInput]。畫面已經被 [onInput] 換掉就不留。
 */
class FakePtt(
    private val firstScreen: String,
    private val onInput: FakePtt.(String) -> Unit = {},
) : WebSocketListener(), Closeable {
    private val server = MockWebServer()

    @Volatile
    private var socket: WebSocket? = null

    /** App 送來的每一個 frame（解成文字）。 */
    val received: MutableList<String> = CopyOnWriteArrayList()

    /** 現在的畫面（[show] 的；用 [sendRaw] 畫的自己記），與輸入框裡打到一半、還沒交給 [onInput] 的字。 */
    var shown = ""
        set(value) {
            field = value
            typing = ""
        }
    private var typing = ""

    /** 收到了幾個 frame。輸入框裡一次打完的字與 Enter 是兩個 frame，在 [received] 裡是一筆。 */
    @Volatile
    var frames = 0
        private set

    /** 再收到幾個 frame 水球會搶在前面到（[ballBeforeFrame]）；0 是沒有水球。 */
    @Volatile
    private var framesToBall = 0

    /** [ballBeforeFrame] 的水球畫出來了沒。 */
    @Volatile
    var ballShown = false
        private set

    /**
     * 水球搶在 App 接下來送的第 [n] 個 frame 之前到 PTT（App 送的時候還沒看到）：先畫出水球，那個 frame 的第一個 byte 被拿去收掉它
     * （pttbbs `chat_on_msg_deliver` 等一個 `vkey`，跳脫序列算一個鍵）。編輯器與存檔的提示不跳水球（`can_pop_msg_ui` 不包括 `EDITING`），留到離開之後。
     */
    fun ballBeforeFrame(n: Int) {
        framesToBall = n
    }

    /** 再收到幾個 frame 連線會斷（[hangUpAtFrame]）；0 是不會。 */
    @Volatile
    private var framesToHangUp = 0

    /** App 接下來送的第 [n] 個 frame 有收到、照樣生效，但是還沒回畫面連線就斷了。 */
    fun hangUpAtFrame(n: Int) {
        framesToHangUp = n
    }

    /** 給 `WebSocketTransport` 的網址（ws://，不是 wss://）。 */
    val url: String get() = server.url("/bbs").toString().replaceFirst("http", "ws")

    fun start(): FakePtt {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(this).build())
        server.start()
        return this
    }

    /** 連線時的 HTTP 請求（看 Origin）。 */
    fun takeRequest(): RecordedRequest = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "沒有收到連線" }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        socket = webSocket
        show(firstScreen)
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        frames++
        if (framesToHangUp > 0 && --framesToHangUp == 0) {
            silent = true
            onKeys(bytes.toByteArray())
            hangUp()
        } else {
            onKeys(bytes.toByteArray())
        }
    }

    private fun onKeys(bytes: ByteArray) {
        var raw = bytes
        if (framesToBall > 1) {
            framesToBall--
        } else if (framesToBall == 1 && !EDITING.containsMatchIn(shown)) {
            framesToBall = 0
            ballShown = true
            showBall("嗨")
            raw = raw.drop(if (raw.first() == ESC) Big5Uao.decode(raw).let { s -> Regex("^\u001b(\\[[0-9;]*.|O.|.)").find(s)!!.value.length } else 1).toByteArray()
            if (raw.isEmpty()) return
        }
        val text = Big5Uao.decode(raw)
        val row = inputRow()
        // 空白不留：看板名稱打空白是要 PTT 補完，馬上就有反應
        if (row != null && '\r' !in text && !text.endsWith(' ') && (text.first() >= ' ' || text.first() == CTRL_Y)) {
            typing = if (text.first() == CTRL_Y) text else typing + text
            echo(row)
            return
        }
        // 沒有預填的輸入框，Ctrl-Y 清掉的只有剛剛打錯的，重打的跟第一次就打對一樣
        val prefilled = row != null && PREFILLED.containsMatchIn(shown.lines()[row])
        val whole = (if (prefilled) typing else typing.removePrefix("$CTRL_Y")) + text
        typing = ""
        received += whole
        onInput(whole)
    }

    /** 輸入框在第幾列；現在的畫面沒有開著輸入框是 null。 */
    private fun inputRow(): Int? = shown.lines().takeUnless { it.first().contains("聊天訊息") }.orEmpty().indexOfLast { INPUT_ROW.containsMatchIn(it.trimEnd()) }.takeIf { it >= 0 }

    private fun echo(row: Int) {
        val line = shown.lines()[row].trimEnd()
        val label = Regex("^\\s*新?標題：").find(line)?.value
        val before = if (label != null && typing.first() == CTRL_Y) label else if (label != null && line.endsWith("]")) "$line " else line
        sendRaw(Big5Uao.encode("\u001b[${row + 1};1H\u001b[K") + Big5Uao.encode(before + typing.removePrefix("$CTRL_Y")))
    }

    /** 水球畫在最下面一列；那一列是輸入框的話在它上面一列（pttbbs `outmsg` 的 `b_lines - msg_occupied`）。 */
    private fun showBall(text: String) {
        val row = if (inputRow() == 23) 23 else 24
        sendRaw(Big5Uao.encode("\u001b[s\u001b[$row;1H\u001b[K\u001b[1;33;46m★friend\u001b[37;45m $text \u001b[m\u001b[u"))
    }

    /**
     * 整個畫面換成 [screen]；[cursorRow] 是畫完之後游標停在第幾列（0 起，行首）。不給的話跟真的 PTT 一樣：文章列表停在「>」那一列
     * （pttbbs `cursor_show`，`Page.Drawing` 靠它看畫完了沒），其他的停在最後寫的地方。
     */
    fun show(screen: String, cursorRow: Int? = null) {
        shown = screen
        sendRaw(render(screen) + ((cursorRow ?: listCursor(screen))?.let { Big5Uao.encode("\u001b[${it + 1};1H") } ?: ByteArray(0)))
    }

    private fun listCursor(screen: String): Int? {
        val lines = screen.lines()
        if (lines.getOrNull(23)?.trimStart()?.let { it.startsWith("文章列表") || it.startsWith("系列文章") } != true) return null
        return (3 until 23).firstOrNull { lines[it].startsWith(">") }
    }

    /** 連線要斷了，畫面不送出去（[hangUpAtFrame]）。 */
    @Volatile
    private var silent = false

    /** 原樣送出 bytes（測一個字被拆在兩個 frame 之類的）。 */
    fun sendRaw(bytes: ByteArray) {
        if (silent) return
        checkNotNull(socket) { "還沒有連線" }.send(bytes.toByteString())
    }

    /** 站方把連線關掉。 */
    fun hangUp() {
        socket?.close(1000, "bye")
    }

    override fun close() {
        // 伺服器端的 WebSocket 沒有 call，不能 cancel()
        runCatching { socket?.close(1001, null) }
        server.close()
    }

    companion object {
        private const val ESC: Byte = 0x1b
        private const val CTRL_Y = '\u0019'

        private val EDITING = Regex("║插入│|║取代│|確定要儲存檔案|請選擇簽名檔")

        private val PREFILLED = Regex("標題：\\S")

        /**
         * 開著的輸入框：答 y/n 的、「標題：」「種類：」「主題：」「代號: 」「傳給代號:」「文章代碼…: #」這些。
         * 推文的輸入框（「推 代號:」）與 Ctrl-R 的訊息視窗不在這裡，各個測試的腳本自己回顯。
         */
        private val INPUT_ROW = Regex(
            """(\[([Yy]/[Nn]|[Nn]/[Yy])]\??:?|\([Yy]/[Nn]\)\?\s*\[[nNyY]]|^\s*新?標題：.*|種類：.*|^主題：|代號:|^傳給\S+:|看板名稱.*[:：]|新次序:|[?？]\s*\[[A-Za-z]]|#)$""",
        )

        /** 清畫面，然後每一列用 CUP 定位再寫字（不靠換行，滿 80 欄的列也不會捲動）。 */
        fun render(screen: String): ByteArray = Big5Uao.encode(
            buildString {
                append("\u001b[H\u001b[2J")
                screen.lines().take(24).forEachIndexed { row, line ->
                    if (line.isNotBlank()) append("\u001b[${row + 1};1H").append(line.trimEnd())
                }
            },
        )

        /** 把 [screen] 第 [row] 列換成 [text]（不足 24 列的補空列）。 */
        fun replaceRow(screen: String, row: Int, text: String): String {
            val lines = screen.lines().toMutableList()
            while (lines.size < 24) lines += ""
            lines[row] = text
            return lines.joinToString("\n")
        }
    }
}
