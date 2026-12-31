package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.terminal.Big5Uao
import com.twtrubiks.quietptt.core.terminal.Keys
import com.twtrubiks.quietptt.core.terminal.Screen
import com.twtrubiks.quietptt.core.terminal.Terminal
import com.twtrubiks.quietptt.core.transport.Transport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.math.abs
import kotlin.time.TimeSource

/** 登入的結果。 */
sealed interface LoginResult {
    data object Success : LoginResult

    /** 密碼不對或無此帳號。 */
    data class BadCredentials(val message: String) : LoginResult

    /**
     * 重複登入答了「不刪除」，PTT 把連線關掉：這個帳號在別的地方已經有 3 條連線（pttbbs `multi_user_check` 答 n 時
     * 其他連線還有 3 條就 `abort_bbs`，不說原因）。要登入得答「刪除」。[screen] 是斷線前的畫面。
     */
    data class TooManyLogins(val screen: Screen) : LoginResult

    /** 其他：系統過載、登入太頻繁、等不到主選單、連線被關掉。[screen] 給終端畫面顯示。 */
    data class Failed(val message: String, val screen: Screen) : LoginResult
}

/** 連線已經結束（對方關掉、網路斷了、[Session.close]），不會再有畫面。 */
class SessionClosedException(cause: Throwable? = null) : IOException("連線已經中斷", cause)

/** 等不到預期的畫面：逾時、畫面認不出來、按了沒反應。[screen] 是當時的畫面，給終端畫面或錯誤訊息用。 */
open class UnexpectedScreenException(message: String, val screen: Screen) : Exception(message)

/**
 * PTT 明白說了不行或沒有（進不了看板、不能發文、找不到符合條件的文章、信箱是空的、文章被刪了）：訊息已經按掉，終端停在認得的畫面，
 * **不是卡住**。App 只顯示原因，不給「重新連線」「放棄編輯」（那是給走不到用的）；重試、重新連線都不會變。
 */
class RefusedException(message: String, screen: Screen) : UnexpectedScreenException(message, screen)

/** 推文太長：PTT 的輸入框只收得下 [maxBytes] 個 byte（中文算 2，[pushRoom]），App 清掉沒送（[Session.push]）。 */
class PushTooLongException(val maxBytes: Int, screen: Screen) :
    UnexpectedScreenException("太長了，這個板的推文最多 $maxBytes 個字元（中文算 2 個），沒有送出", screen)

/**
 * 存檔被 PTT 擋下、**沒有存**（pttbbs `edit.c` 的 `content_check_saved`：內容檢查不給過，回到編輯器讓人改）：App 放棄那次編輯、回到列表。
 * [message] 是 PTT 說的原因。發文、回文不包成 [PostUnconfirmedException]：確定沒發出去，可以改了再發。
 */
class NotSavedException(message: String, screen: Screen) : UnexpectedScreenException(message, screen)

/**
 * 發文已經答了「s」存檔之後才出錯（認不出後面的畫面、連線斷了…）：文章**可能已經發出去了**。
 * App 不能直接給「重試」（會發兩篇），要請使用者回看板確認。
 */
class PostUnconfirmedException(cause: Throwable) :
    Exception("文章可能已經發出去了，請回看板確認（${cause.message ?: cause::class.simpleName}）", cause)

/**
 * 寄信、回信已經答了「s」存檔，還沒看到「已順利寄出」就出錯（認不出後面的畫面、連線斷了…）：信**可能已經寄出去了**。
 * App 不能直接給「重試」（會寄兩封）。
 */
class MailUnconfirmedException(cause: Throwable) :
    Exception("信可能已經寄出去了，不要直接再寄一次（${cause.message ?: cause::class.simpleName}）", cause)

/**
 * 推文、刪文、改標題的最後確認（「確定[y/N]」這種）按了 Enter 之後才出錯（連線斷了、等不到結果）：**可能已經做成了**，不能說成失敗。
 * App 在前面接上做的是什麼事（「推文不確定有沒有成功…」）。
 */
class UnconfirmedException(cause: Throwable) :
    Exception("不確定有沒有成功（${cause.message ?: cause::class.simpleName}），請重新整理看看", cause)

/**
 * 一條連線上的操作流程：送按鍵、等預期的畫面出現。
 *
 * 一個 [Session] 對應一條 [Transport]，連線關了就丟掉、重開一個。
 * 收資料、解析畫面、等畫面都在 [dispatcher]（預設 `Dispatchers.Default`），從主執行緒呼叫也不會在主執行緒解析。
 * 每收到一段就更新 [screens]，[page] 是最新畫面辨識的結果。
 *
 * 等畫面的規則：送出按鍵之後，先等畫面**變了**（不拿按之前的畫面當答案），再等它 [QUIET_MS] 內不再變（畫面是一段一段送來的）。
 * 一次更新還沒收完的畫面（[Terminal.drawing]）不發出來，所以看到的都是 PTT 畫完的，不會是半新半舊的。
 * 進我的最愛、進看板、開文章這些「走到某一頁」的操作一次只跑一個（[navigation]），而且從現在的畫面出發，
 * 已經在那一頁就不按鍵，所以重進同一頁、轉螢幕都不會多按。做到一半被取消（使用者返回、點了別的）時鍵可能已經送出去了：
 * 下一個操作先等那個鍵的回應（[navigate]），不從按之前的畫面出發。
 */
class Session(
    private val transport: Transport,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val terminal = Terminal()
    private val _screens = MutableStateFlow(terminal.snapshot())
    private val _closed = MutableStateFlow(false)
    private val _newMail = MutableStateFlow<Boolean?>(null)
    private val _waterBalls = MutableSharedFlow<WaterBall>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val waterBallWatch = WaterBallWatch()
    private val navigation = Mutex()

    /** [send] 一次一個：收到水球之後的試送（[sendPastWaterBall]）要等 PTT 回，中間不能插別的鍵進來。 */
    private val sending = Mutex()
    private var reader: Job? = null

    /** 上一次等到的畫面（已經確定畫完了）；畫面還是它的話，[awaitPage] 不用再等一次安靜。 */
    @Volatile private var settled: Screen? = null

    /** 送出去的鍵，還沒有人等到它的回應：[screen] 是送之前的畫面。 */
    private class Sent(val screen: Screen) {
        private val at = System.nanoTime()
        val elapsedMs: Long get() = (System.nanoTime() - at) / 1_000_000
    }

    /** 最後一次送的鍵，等到畫面（[awaitPageLoop]）就清掉。操作做到一半被取消、終端畫面打的字會留著：下一個 [navigate] 先等它（[awaitAnswer]）。 */
    @Volatile private var unanswered: Sent? = null

    /** 登入用的代號（[login] 記下來）：在使用者名單上找自己那一列用（[pager]）。 */
    @Volatile private var account: String? = null

    /** 收到過幾顆新的水球（[publish] 加）。 */
    private val _balls = MutableStateFlow(0L)

    /** 最後一次送鍵（[send]）那時的 [_balls]：現在比它多，就是送了之後又來了水球（[ballSinceSend]）。 */
    @Volatile private var ballsAtSend = 0L

    /** 現在這個操作從頭再做一次沒關係（[navigate] 設）：還沒按會改到 PTT 上的東西的鍵（[noRepeat]）。 */
    @Volatile private var repeatable = false

    /** 一串鍵的第一個被水球吃掉、走到別的地方去了：[navigate] 收拾好從頭再做一次。不是 [UnexpectedScreenException]：中間接那個的人不能把它吃掉。 */
    private class EatenKeyException : Exception()

    /**
     * 收到新的水球之後還沒送過鍵（收資料的那段設、[send] 清）：PTT 畫完水球可能停下來等一個鍵，等到的那個鍵只拿來收掉水球、不給底下那一頁
     * （pttbbs `chat.c` 的 `chat_on_msg_deliver` 畫完水球叫 `vkey()`：`can_pop_msg_ui` 過了才等，不在編輯器、聊天、發呆這幾種狀態裡的時候）。
     * 停下來等跟不等，PTT 送來的畫面一模一樣，所以 [send] 下一次送鍵先只送第一個鍵試試（[sendPastWaterBall]）。
     */
    @Volatile private var waterBallWaiting = false

    /** 使用者名單往下翻著找人最多翻多久（[pageDownTo]）；測試調短。 */
    internal var userListScanMs = USER_LIST_SCAN_MS

    /** 正在用 Ctrl-R 的訊息視窗（[replyWithCtrlR]、[confirmInChatWindow]）：這時畫出來的水球不算新的（[publish]）。 */
    @Volatile private var replaying = false

    /** 最新收到的畫面上有沒有水球（[screens] 看不到，已經換回去了）。 */
    @Volatile private var ballShowing = false

    /** 這次連線跟誰有過水球（小寫；丟來的、丟出去的）：PTT 的 Ctrl-R 找得到他們，不用走名單（[replyWithCtrlR]）。 */
    private val ballPeers: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** 用小主人的身分丟水球來的人（小寫；[ScreenParser.waterBallToAngel]）：不能從名單用自己的代號回他，那樣他就知道小天使是誰了。 */
    private val masters: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** 收到過幾段資料（每收一段加一）：[sendPastWaterBall] 看送了第一個鍵之後 PTT 有沒有回東西。 */
    private val _received = MutableStateFlow(0L)

    /** 終端現在停著的搜尋結果是哪一次搜的（只有這裡會按鍵搜尋）；在整個列表上就是 null。 */
    @Volatile private var currentSearch: ArticleSearch? = null

    /**
     * 現在開著的文章對過是列表上哪一列（[goToArticle]）：標題改過的，標頭對不上；翻到後面的頁看不到標頭。
     * 離開文章就清掉（[awaitPageLoop]）；使用者自己在終端畫面打了字，開著的可能換成別篇了，也清掉（[typeInTerminal]）。
     */
    @Volatile private var verified: ArticleSummary? = null

    /** 最新的畫面；畫面每變一次就發一次（每次都是新的物件，`!==` 就是變了）。 */
    val screens: StateFlow<Screen> get() = _screens

    val page: Page get() = ScreenParser.parse(_screens.value)

    /** 連線已經結束（對方關掉、網路斷了、[close]）。 */
    val closed: StateFlow<Boolean> get() = _closed

    /**
     * PTT 說有沒有新信：標題列中間那格的「你有新信件」（[ScreenParser.newMail]）。連上之後還沒等到有標題列的畫面是 null。
     * 不另外按鍵：每次等到畫面（[awaitPage]）順便看第 0 列，文章內文、提示這些沒有標題列的畫面不動它。
     * 信寄來時 PTT 不會主動送畫面（`sendalert` 只打開一個旗標），要等下一次重畫標題列，所以 App 也是換頁時才知道。
     * PTT 登入時看最新 5 封有沒有沒讀的（`load_mailalert`），離開信箱時再看一次（`setmailalert`）：都讀過了才不寫。
     */
    val newMail: StateFlow<Boolean?> get() = _newMail

    /**
     * 別人丟來的水球：PTT 一畫上來就發一顆（[ScreenParser.waterBall]）。不用問、不用輪詢，是 PTT 自己送來的；
     * 沒有人在收的時候最多留 64 顆。[screens] 與 [page] 看到的畫面已經把水球那一列換回原來的樣子。
     * PTT 畫完水球可能在等一個鍵收掉它：[send] 自己處理（見 [waterBallWaiting]），呼叫的人不用管。
     */
    val waterBalls: SharedFlow<WaterBall> get() = _waterBalls

    suspend fun connect() {
        transport.connect()
        reader = scope.launch(dispatcher) {
            try {
                while (true) {
                    val bytes = transport.read() ?: break
                    terminal.feed(bytes)
                    // 一次更新拆成好幾段到：等收完才換畫面。後面一直沒來的話，連線關掉時（下面的 finally）才發出去
                    val ball = if (terminal.drawing) null else publish(terminal.snapshot())
                    // 順序：先記「剛收到水球」（[publish]）、再加收到幾段、最後才發水球。[sendPastWaterBall] 看到「有回東西」時，回的是不是新的水球已經記好了；
                    // 收水球的人一拿到水球就送鍵的話，這一段也已經算進去了，不會被當成 PTT 對那個鍵的回應
                    _received.value++
                    if (ball != null) _waterBalls.tryEmit(ball)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 網路斷了：跟對方關掉一樣處理。不往外丟，App 的 scope 沒有例外處理器，丟出去會閃退
            } finally {
                _closed.value = true
                // 換一個新的快照，讓正在等畫面的人醒來、發現連線關了
                _screens.value = terminal.snapshot()
            }
        }
    }

    /**
     * 收到一段資料之後的畫面：先把水球遮掉（[WaterBallWatch]）再發出去；回傳新出現的水球（呼叫的人發到 [waterBalls]）。
     * 新的水球先記下來（[waterBallWaiting]、[_balls]）才換畫面：等畫面的人看到畫面變了，中間有沒有來過水球已經查得到（[ballSinceSend]）。
     * 只是水球蓋上來、遮掉之後跟現在的畫面一樣：不換畫面（換了，正在等「按鍵之後畫面變了」的人會把按鍵之前的畫面當成答案）。
     */
    private fun publish(raw: Screen): WaterBall? {
        val (screen, ball) = waterBallWatch.pass(raw)
        ballShowing = screen !== raw
        // 開著 Ctrl-R 的訊息視窗時（[replyWithCtrlR]、[confirmInChatWindow]）：離開視窗 PTT 把原來的畫面連同還沒收掉的水球畫回來（`vscr_restore`），
        // 那顆不是新的。這一兩秒裡真的新來的也分不出來，不記
        val fresh = ball.takeUnless { replaying }
        if (fresh != null) {
            waterBallWaiting = true
            _balls.value++
        }
        if (screen === raw || screen.lines != _screens.value.lines) _screens.value = screen
        if (ball != null) {
            ballPeers += ball.from.lowercase()
            if (ScreenParser.waterBallToAngel(raw)) masters += ball.from.lowercase() else masters -= ball.from.lowercase()
        }
        return fresh
    }

    /**
     * 送一段文字（會轉成 Big5-UAO）或按鍵（[Keys]）。連線已經關了丟 [SessionClosedException]。
     * 剛收到水球的話第一個鍵可能被 PTT 拿去收掉水球，這裡補送（[sendPastWaterBall]）；一次只有一個人在送，順序不會亂。
     */
    suspend fun send(text: String) {
        if (_closed.value) throw SessionClosedException()
        sending.withLock {
            ballsAtSend = _balls.value
            val rest = if (waterBallWaiting) sendPastWaterBall(text) else text
            if (rest.isNotEmpty()) write(rest)
        }
    }

    private suspend fun write(text: String) {
        if (_closed.value) throw SessionClosedException()
        unanswered = Sent(_screens.value)
        try {
            transport.write(Big5Uao.encode(text))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SessionClosedException(e)
        }
    }

    /** 使用者在終端畫面打的鍵：之後開著的可能是別篇文章、別的搜尋結果，下次要重新對過（[verified]）、重搜一次（[currentSearch]）。 */
    suspend fun typeInTerminal(keys: String) {
        verified = null
        currentSearch = null
        send(keys)
    }

    /**
     * 收到水球之後第一次送鍵（[waterBallWaiting]）：先只送 [text] 的第一個鍵（[firstKey]），等 PTT 回東西。
     * - [WATER_BALL_KEY_MS] 內一個 byte 都沒回：那個鍵被拿去收掉水球了（PTT 收掉水球不重畫），整段 [text] 照送
     * - 回的是又一顆新的水球：那個鍵也是被吃掉了，再試一次
     * - 回了別的：底下那一頁收到第一個鍵了（PTT 沒在等），回傳剩下的
     *
     * 回傳還要送的。沒收到水球的時候不會走到這裡，送法跟平常一樣。
     * 例外：PTT 慢到超過 [WATER_BALL_KEY_MS] 才回、或試的那一瞬間剛好又來一顆水球，第一個鍵會多送一次；只有剛收到水球之後的那一次會這樣。
     */
    private suspend fun sendPastWaterBall(text: String): String {
        repeat(MAX_STEPS) {
            if (!waterBallWaiting || text.isEmpty()) return text
            waterBallWaiting = false
            ballsAtSend = _balls.value
            val first = firstKey(text)
            val before = _received.value
            write(first)
            val answered = withTimeoutOrNull(WATER_BALL_KEY_MS) { _received.first { it != before } } != null
            if (answered && !waterBallWaiting) return text.substring(first.length)
        }
        return text
    }

    /** 最後一次送鍵之後來過水球：水球要是比鍵先到 PTT，第一個 byte 就被拿去收掉水球了（後面的照樣生效）。 */
    private fun ballSinceSend(): Boolean = _balls.value != ballsAtSend

    /**
     * 送出 [keys]，等畫面從 [from] 變了回 true；[timeoutMs] 內一點都沒變回 false。
     * 畫面還沒變就先收到水球：水球比鍵先到 PTT，第一個鍵被拿去收掉它了（PTT 收掉水球不重畫）。
     * 再等 [WATER_BALL_KEY_MS] 都沒有變（只送一個鍵、或剩下的鍵沒有作用）就整段再送一次。
     * 編輯器與存檔的提示不吃鍵（`can_pop_msg_ui` 不包括 `EDITING`），不再送。
     */
    private suspend fun sendUntilChanged(keys: String, from: Page, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        val editing = from is Page.Editor || from is Page.SavePrompt || from is Page.SignaturePrompt || from is Page.AnonymousPrompt
        repeat(MAX_STEPS) {
            send(keys)
            val changed = withTimeoutOrNull(timeoutMs) {
                if (!editing) combine(_screens, _balls) { screen, _ -> screen !== from.screen }.first { it || ballSinceSend() } else nextScreen(from.screen).let { true }
            } ?: return false
            if (changed || withTimeoutOrNull(WATER_BALL_KEY_MS) { nextScreen(from.screen) } != null) return true
        }
        return false
    }

    /** 送出 [keys] 之後畫面一直沒變：跟 [awaitPage] 等太久同一句。 */
    private suspend fun sendOrTimeout(keys: String, from: Page) {
        if (!sendUntilChanged(keys, from)) throw UnexpectedScreenException(timedOut(DEFAULT_TIMEOUT_MS), _screens.value)
    }

    private fun timedOut(timeoutMs: Long): String = "等了 ${timeoutMs / 1000} 秒還沒等到預期的畫面"

    /**
     * 等到畫面符合 [predicate]，而且之後 [quietMs] 內沒有再變。
     * 文章列表畫到一半停住（回應分好幾段到，[Page.Drawing.PARTIAL]）的話等久一點（[LIST_STALL_MS]），不把半新半舊的列表當成畫完了。
     * 有給 [after] 的話，先等畫面從 [after] 變成別的再開始看（送出按鍵之後用，免得拿按之前的畫面當答案）。
     * 超過 [timeoutMs] 丟 [UnexpectedScreenException]；連線關了丟 [SessionClosedException]。
     */
    suspend fun awaitPage(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        quietMs: Long = QUIET_MS,
        after: Screen? = null,
        predicate: (Page) -> Boolean,
    ): Page = awaitPageWith(timeoutMs, { if (it is Page.ArticleList && it.drawing == Page.Drawing.PARTIAL) maxOf(quietMs, LIST_STALL_MS) else quietMs }, after, predicate)

    /**
     * 同 [awaitPage]，安靜要等多久看認出來的是哪一頁（[quietFor] 回 0 就不等）。
     * 沒給 [after]、畫面也還是上一次等到的那個（[settled]）：它已經畫完了，符合就直接回傳，不再等一次安靜。
     */
    private suspend fun awaitPageWith(
        timeoutMs: Long,
        quietFor: (Page) -> Long,
        after: Screen?,
        predicate: (Page) -> Boolean,
    ): Page = withContext(dispatcher) {
        withTimeoutOrNull(timeoutMs) {
            if (after != null) {
                nextScreen(after)
            } else {
                val now = _screens.value
                if (now === settled && !_closed.value) ScreenParser.parse(now).let { if (predicate(it)) return@withTimeoutOrNull it }
            }
            awaitPageLoop(quietFor, predicate)
        } ?: throw UnexpectedScreenException(timedOut(timeoutMs), _screens.value)
    }

    /** 等畫面安靜下來（[quietMs] 內沒變），回傳當時的頁面。不管是哪一頁。 */
    suspend fun awaitQuiet(timeoutMs: Long = DEFAULT_TIMEOUT_MS, quietMs: Long = QUIET_MS, after: Screen? = null): Page =
        awaitPage(timeoutMs, quietMs, after) { true }

    private suspend fun awaitPageLoop(quietFor: (Page) -> Long, predicate: (Page) -> Boolean): Page {
        while (true) {
            val current = _screens.value
            if (_closed.value) throw SessionClosedException()
            val page = ScreenParser.parse(current)
            if (predicate(page)) {
                val quietMs = quietFor(page)
                if (quietMs <= 0 || withTimeoutOrNull(quietMs) { nextScreen(current) } == null) {
                    settled = current
                    unanswered = null
                    if (page !is Page.ArticleView) verified = null
                    ScreenParser.newMail(page)?.let { _newMail.value = it }
                    return page
                }
            } else if (withTimeoutOrNull(WATER_BALL_KEY_MS) { nextScreen(current) } == null) {
                // 停在別的畫面不動了，而送鍵之後來過水球：一串鍵的第一個被吃掉、剩下的走到別的地方去了。整個重做（[navigate]）
                rerunIfBall()
                nextScreen(current)
            }
        }
    }

    /** 等畫面從 [from] 變成別的（連線關掉時也會變一次）。 */
    private suspend fun nextScreen(from: Screen): Screen = _screens.first { it !== from }

    /**
     * 登入：輸入代號、密碼，然後把中間會跳出來的問題都答掉（重複登入照 [kickOthers]、錯誤嘗試紀錄刪掉、沒寫完的文章丟掉、任意鍵），直到主選單。
     * 重複登入（「您想刪除其他重複登入的連線嗎」）：[kickOthers] 答 y、不然答 n。答 n 之後 PTT 把連線關掉是 [LoginResult.TooManyLogins]。
     * 不會丟例外：等太久、連線被關掉、畫面不對都回 [LoginResult.Failed] 並附上畫面。
     */
    suspend fun login(
        account: String,
        password: String,
        kickOthers: Boolean = true,
        timeoutMs: Long = LOGIN_TIMEOUT_MS,
    ): LoginResult =
        withContext(dispatcher) {
            try {
                withTimeoutOrNull(timeoutMs) { loginFlow(account, password, kickOthers) }
                    ?: LoginResult.Failed(withScreenText("登入等太久", _screens.value), _screens.value)
            } catch (e: SessionClosedException) {
                LoginResult.Failed(withScreenText("PTT 把連線關掉了", _screens.value), _screens.value)
            } catch (e: UnexpectedScreenException) {
                LoginResult.Failed(withScreenText(e.message ?: "登入的畫面跟預期的不一樣", e.screen), e.screen)
            }
        }

    /**
     * 登入失敗的 [message] 後面接著畫面上的字：停在認不出來的畫面時，那些字常常就是原因
     * （登入被 activity.svc 拒絕：pttbbs logind 的 `activity_resume` 清掉畫面、印出原因，連線留一下就關，不收鍵）。認得出來的畫面不接。
     */
    private fun withScreenText(message: String, screen: Screen): String {
        val lines = when (ScreenParser.parse(screen)) {
            is Page.Unknown -> screen.lines
            // 還在登入頁：代號那列下面的字（logind 的「抱歉，部份系統正在維護中」「系統過載」「由於人數過多」…）
            is Page.Login -> screen.lines.drop(screen.lines.indexOfLast { it.contains("請輸入代號") } + 1)
            else -> return message
        }
        val text = lines.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ").take(SCREEN_TEXT_CHARS)
        return if (text.isEmpty()) message else "$message：$text"
    }

    /**
     * 登入途中 PTT 要使用者自己看、自己決定、自己打字的畫面，App 不替使用者答，停下來說原因；不是這種畫面回 null：
     * - 使用者條款更新（pttbbs `register.c` 的 `ensure_user_agreement_version`：「使用者條款已經更新, 請重新檢視.」、
     *   「請問您接受這份使用者條款嗎? (yes/no)」）
     * - 沒有聯絡信箱、或要更新聯絡信箱（`check_register` → `change_contact_email`：標題「【 驗證聯絡信箱 】」要打信箱）
     * - 太久沒登入、成為閒置帳號（`check_register` → `unlock_inactive_account`：標題「【 閒置帳號 】」，要寄驗證碼到聯絡信箱）
     * - 異常發文確認的問卷（`check_bad_clients`：標題「安全系統 / 異常發文確認」）
     * - 信箱遠超出上限（`check_mailbox_quota` 的 `chkmailbox_tidy_limit`：「您保存信件數目 N 遠超出上限 M, 請整理」，整理到上限以下才放行）
     * - 登入太多次被暫停（「[PTT DDoS/BOT 偵測系統] 帳號 … 暫停連線，約 57 分鐘後恢復。」，真機；logind 的 `activity_resume` 清掉畫面印出來，
     *   不收鍵，過一陣子才關連線）：把那段字接在後面，裡面有要等多久。認「偵測系統」
     * - 帳號服務不給登入（logind 的 `ACCOUNT_LOCKED_MSG`「密碼錯誤次數過多，帳號暫時鎖定，請稍後再試。」、`PERSON_FAIL_MSG`「帳號系統維護中，暫時無法登入，
     *   請稍後再試。」，畫在代號下面那列、又回去問代號）：把那一列接在後面。認「帳號暫時鎖定」「帳號系統維護中」
     */
    private fun loginBlocker(screen: Screen): String? {
        val first = screen.lines.first().trim()
        return when {
            screen.lines.any { it.contains("使用者條款已經更新") || it.contains("接受這份使用者條款") } -> LOGIN_NEEDS_AGREEMENT
            first.startsWith("【") && first.contains("驗證聯絡信箱") -> LOGIN_NEEDS_EMAIL
            first.startsWith("【") && first.contains("閒置帳號") -> LOGIN_IDLE_ACCOUNT
            first.contains("異常發文確認") -> LOGIN_NEEDS_ANSWERS
            screen.lines.any { it.contains("遠超出上限") } -> MAILBOX_OVER_LIMIT
            screen.lines.any { it.contains("偵測系統") } -> withScreenText(LOGIN_SUSPENDED, screen)
            else -> screen.lines.firstOrNull { it.contains("帳號暫時鎖定") || it.contains("帳號系統維護中") }?.let { "$LOGIN_REFUSED：${it.trim()}" }
        }
    }

    private suspend fun loginFlow(account: String, password: String, kickOthers: Boolean): LoginResult {
        this.account = account.trim()
        val accountPrompt = awaitPage { it is Page.Login }
        send(account + Keys.ENTER)
        // 代號送出之後，同一個畫面在代號下面多出「請輸入您的密碼」；在那之前最下面的提示還是代號那列（多了回顯）
        val passwordPrompt = awaitPage(after = accountPrompt.screen) { it is Page.PasswordPrompt }
        send(password + Keys.ENTER)
        var answered = passwordPrompt.screen
        var duplicateAnswered = false
        try {
            while (true) {
                val page = awaitQuiet(after = answered)
                answered = page.screen
                loginBlocker(page.screen)?.let { return LoginResult.Failed(it, page.screen) }
                when (page) {
                    is Page.MainMenu -> return LoginResult.Success
                    // 信箱超過上限（pttbbs `check_mailbox_quota`）：「您保存信件數目 N 超出上限 M, 請整理」之後直接打開信箱列表（`m_read`）。
                    // 不在列表上按 Enter（那是讀信）：左鍵離開，登入接著走
                    is Page.MailList -> send(Keys.LEFT)
                    is Page.Login -> {
                        // 密碼錯：第 21 列「密碼不對或無此帳號…」（pttbbs logind 的 `ERR_PASSWD`）
                        page.error?.let { return LoginResult.BadCredentials(it) }
                        // 開了兩步驟驗證：第 21 列「請輸入兩步驟驗證碼(6位限時數字 或8位救援碼):」（logind 的 `TFA_PROMPT_MSG`），App 不支援
                        if (page.screen.lines.any { it.contains("兩步驟驗證碼") }) return LoginResult.Failed(TWO_FACTOR, page.screen)
                        // 其他是 PTT 還在處理：第 21 列「正在檢查帳號與密碼...」（`draw_check_passwd`，帳密對了還要等 activity.svc 判定）、
                        // 「密碼正確！ 開始登入系統...」（`draw_auth_success`，之後才換到 mbbsd 清畫面），等下一次畫面變化
                    }
                    is Page.PasswordPrompt -> Unit // 伺服器還在處理密碼，等下一次畫面變化
                    // 照 [kickOthers] 答 y／n（pttbbs `multi_user_check`）。只答一次：答完先睡 0～5 秒才往下走，
                    // 這段時間畫面只多了回顯的 y／n、還是這個提示，再答一次的「y Enter」會被下一個畫面吃掉
                    is Page.DuplicateLoginPrompt -> if (!duplicateAnswered) {
                        send((if (kickOthers) "y" else "n") + Keys.ENTER)
                        duplicateAnswered = true
                    }
                    is Page.DeleteFailedLoginsPrompt -> send("y" + Keys.ENTER)
                    // 上次在編輯器裡斷線留下的備份（pttbbs `restore_backup`）：答 q 丟掉。預設的 S 會再問寫進哪個暫存檔、
                    // 暫存檔有東西又不覆蓋的話會一直問同一題，登不進去
                    is Page.UnfinishedPostPrompt -> send("q" + Keys.ENTER)
                    is Page.PressAnyKey -> send(Keys.ENTER)
                    else -> {
                        // 認不出來的畫面（歡迎畫面、公告、「正在更新…」）：多等一下，還停在這裡才按 Enter 看會不會往下走。
                        // 太早按的話這個 Enter 會被下一個畫面吃掉，例如主選單，就會跑進某個選單裡
                        if (withTimeoutOrNull(NUDGE_MS) { nextScreen(page.screen) } == null) send(Keys.ENTER)
                    }
                }
            }
        } catch (e: SessionClosedException) {
            // 答了 n 之後被關掉：其他連線已經有 3 條，PTT 不給登入（不說原因、直接斷線）
            if (duplicateAnswered && !kickOthers) return LoginResult.TooManyLogins(_screens.value)
            throw e
        }
    }

    /** 走到我的最愛：主選單按 `f` Enter；在看板或文章裡就按左鍵一層一層退出來。已經在我的最愛就什麼都不按。 */
    suspend fun showFavorites(): Page.Favorites = navigate { goToFavorites() }

    /**
     * 整份我的最愛（App 的首頁用這個）：走到我的最愛，超過一頁的話一頁一頁翻完，照序號回傳全部的看板（含目錄）。
     * 只有一頁（最後一列是空的，而且是第 1 頁）就不按鍵。不然先按 Home 回到第 1 頁（從看板退回來時游標停在剛剛那個板，可能在後面幾頁），
     * PgDn 翻到最後一頁，再按 Home 回第 1 頁，終端畫面也從第一個開始。
     * 翻頁照 pttbbs `board_cmd_pgdn`／`psb.c`：游標往下一頁；最後一頁再按，游標先移到最後一筆（同一頁），在最後一筆上再按才繞回第 1 頁。
     */
    suspend fun allFavorites(): List<Board> = navigate { readFavorites(goToFavorites()) }

    /** 從我的最愛的某一頁開始把整份讀完（[allFavorites] 的本體，刪除、移動之後也用它重讀）。 */
    private suspend fun readFavorites(start: Page.Favorites): List<Board> {
        var page = start
        // 空的、或第一列讀不出序號（按了 c 切成顯示文章數）：分不出第幾頁，只給這一頁（Home 在第 1 頁按畫面不會變，會等到逾時）
        val first = page.firstNumber() ?: return page.boards
        if (first == 1 && !page.full()) return page.boards
        if (first != 1) page = press(Keys.HOME, page) { it is Page.Favorites } as Page.Favorites
        val (boards, end) = readBoardPages(page, MAX_FAVORITE_PAGES)
        if ((end.firstNumber() ?: 1) != 1) press(Keys.HOME, end) { it is Page.Favorites }
        return boards
    }

    /**
     * 把 [board]（看板或目錄，用它在我的最愛裡的序號）從我的最愛移除（pttbbs `fav_cmd_toggle_or_del`）：
     * 走到我的最愛、打序號 Enter 把游標移過去、按 `d`，最下面那列問「你確定刪除嗎? [N/y]」（`vans`），答 `y` Enter。
     * PTT 重畫列表、游標留在同一個位置（最後一筆被刪就往上一格），沒有成功訊息。回傳刪完重讀的整份我的最愛。
     * 列表上還看得到同名的那筆就丟例外。PTT 要等登出（或按 `w`）才寫進檔案，App 不用管。
     */
    suspend fun removeFavorite(board: Board): List<Board> = navigate {
        val list = favoriteCursorAt(board)
        noRepeat()
        val confirm = press("d", list) { it is Page.ConfirmPrompt && it.text.startsWith("你確定刪除嗎") }
        val after = answer("y", confirm) { it is Page.Favorites } as Page.Favorites
        if (after.boards.any { it.index == board.index && it.name == board.name }) {
            throw UnexpectedScreenException("PTT 沒有把 ${board.name} 從我的最愛移除", after.screen)
        }
        readFavorites(after)
    }

    /**
     * 把我的最愛裡的 [board] 移到第 [to] 個位置（1 起，序號算法跟列表一樣：分隔線也佔一個；pttbbs `fav_cmd_move`／`imovefav`）：
     * 游標移過去、按大寫 `M`（小寫 m 是刪除！），第 22 列問「請輸入新次序:」，打數字 Enter。
     * 超出範圍 PTT 說「輸入範圍有誤!」（任意鍵），按掉、丟例外。回傳移完重讀的整份我的最愛。
     */
    suspend fun moveFavorite(board: Board, to: Int): List<Board> = navigate {
        require(to >= 1) { "新位置要從 1 起" }
        val list = favoriteCursorAt(board)
        if (board.index == to) return@navigate readFavorites(list)
        noRepeat()
        val prompt = press("M", list) { it is Page.MoveFavoritePrompt }
        val after = answer(to.toString(), prompt) { it is Page.Favorites || it is Page.PressAnyKey }
        if (after is Page.PressAnyKey) {
            val message = anyKeyMessage(after.screen)
            press(Keys.ENTER, after) { it is Page.Favorites }
            throw UnexpectedScreenException(message.ifEmpty { "PTT 不讓移動" }, after.screen)
        }
        readFavorites(after as Page.Favorites)
    }

    /**
     * 把我的最愛裡的看板 [board] 整個板設成已讀（[read]）或未讀（pttbbs `board_cmd_mark_read`）：游標移過去，按小寫 `v` 已讀、大寫 `V` 未讀。
     * PTT 把這個板的閱讀紀錄整份換掉（`brc_toggle_all_read`：已讀是現在以前的文章都算讀過、未讀是全部算沒讀過，文章列表的「+」跟著變），
     * 重畫列表、板名前的「ˇ」拿掉或加上，沒有確認、沒有訊息。PTT 上已經是那個樣子就不按鍵（畫面不會變，會等到逾時）。
     * 回傳重讀的整份我的最愛。
     */
    suspend fun markFavoriteRead(board: Board, read: Boolean): List<Board> = navigate {
        require(!board.isFolder) { "目錄沒有已讀、未讀" }
        val index = board.index
        val list = favoriteCursorAt(board)
        if (list.boards.any { it.index == index && it.unread != read }) return@navigate readFavorites(list)
        noRepeat()
        val after = press(if (read) "v" else "V", list) { page ->
            page is Page.Favorites && page.boards.any { it.index == index && it.unread != read }
        } as Page.Favorites
        readFavorites(after)
    }

    /**
     * 走到我的最愛、把游標停在 [board] 的序號上（打序號 Enter，pttbbs `psb_cmd_num`）；已經在上面就不按鍵。
     * 停好之後確認那一列還是 [board]：App 列的可能是舊的（還沒更新完、在終端或別的地方改過），序號對到的是別的板，
     * 照按就刪錯、搬錯，而且事後看不出來。對不上就丟例外，什麼都不按。
     */
    private suspend fun favoriteCursorAt(board: Board): Page.Favorites {
        val index = board.index
        val start = goToFavorites()
        val list = if (start.cursor == index) start else press(index.toString() + Keys.ENTER, start) { it is Page.Favorites && it.cursor == index } as Page.Favorites
        val here = list.boards.firstOrNull { it.index == index }
        if (here == null || here.name != board.name || here.isFolder != board.isFolder) {
            throw UnexpectedScreenException(
                "我的最愛跟 App 列的不一樣了（第 $index 個現在是 ${here?.name ?: "分隔線或空的"}，不是 ${board.name}），先重新整理再試",
                list.screen,
            )
        }
        return list
    }

    /**
     * 分組討論區的根目錄（主選單 `C`，【分類看板】）：每個分類一項，超過一頁翻完（pttbbs PgDn 到最後一筆再按會繞回第一筆）。
     * 線上 14 項、一頁放得下，最後一項是「--> 即時熱門看板 <--」（[ClassEntry.isHot]）（真機）。
     */
    suspend fun showClasses(): List<ClassEntry> = navigate {
        var page = goToClassRoot()
        if ((page.entries.firstOrNull()?.index ?: 1) != 1) page = press(Keys.HOME, page) { it is Page.ClassRoot } as Page.ClassRoot
        val found = LinkedHashMap<Int, ClassEntry>()
        for (i in 1..MAX_CLASS_PAGES) {
            page.entries.forEach { found.putIfAbsent(it.index, it) }
            val last = page.entries.lastOrNull()?.index ?: break
            if (page.screen.lines[page.screen.rows - 2].isBlank() || i == MAX_CLASS_PAGES) break
            val next = press(Keys.PAGE_DOWN, page) { it is Page.ClassRoot } as Page.ClassRoot
            if ((next.entries.firstOrNull()?.index ?: 0) <= last) break
            page = next
        }
        if ((page.entries.firstOrNull()?.index ?: 1) != 1) press(Keys.HOME, page) { it is Page.ClassRoot }
        found.values.sortedBy { it.index }
    }

    /**
     * 分類 [path] 裡的看板（含子分類「Σ」；即時熱門看板也是走這裡）。[path] 是從【分類看板】一層一層點進去的序號：
     * 回到根目錄，每一層打序號 Enter 把游標移過去（已經在就不動）、再按 Enter 進去（分類也可能有進板畫面，任意鍵按掉），
     * 最後那層的列表超過一頁翻完。版面跟我的最愛一樣（[Page.Favorites.inClass]）。只有一個看板的分類 PTT 直接進那個板（回那一個）。
     * 空的分類（「--- 本目錄目前尚無看板 ---」）回空的。做完留在那個列表（App 點看板時 [showBoard] 從這裡用 `s` 換過去）。
     */
    suspend fun showClass(path: List<Int>): List<Board> = navigate {
        require(path.isNotEmpty())
        var page: Page = goToClassRoot()
        for (index in path) {
            val cursor = when (val p = page) {
                is Page.ClassRoot -> p.cursor
                is Page.Favorites -> p.cursor
                else -> throw UnexpectedScreenException("分類 $path 走到一半畫面跟預期的不一樣", p.screen)
            }
            if (cursor != index) {
                page = press(index.toString() + Keys.ENTER, page) {
                    (it is Page.ClassRoot && it.cursor == index) || (it is Page.Favorites && it.cursor == index)
                }
            }
            page = press(Keys.ENTER, page) { (it is Page.Favorites && it.inClass) || it is Page.PressAnyKey || it is Page.ArticleList }
            if (page is Page.PressAnyKey) page = press(Keys.ENTER, page) { (it is Page.Favorites && it.inClass) || it is Page.ArticleList }
            // 只有一個看板的分類 PTT 直接進那個板（BePTT 也處理這個）：就回那一個
            if (page is Page.ArticleList) return@navigate listOf(Board(index = 1, name = page.board, category = "", title = ""))
        }
        readBoardPages(page as Page.Favorites, MAX_FAVORITE_PAGES).first
    }

    /**
     * 即時熱門看板：【分類看板】裡敘述有「即時熱門看板」的那一項（真機是最後一項、第 14 項，不是第 1 項），進去列出來（人氣排名）。
     * 找不到那一項就丟例外。
     */
    suspend fun hotBoards(): List<Board> {
        val hot = showClasses().firstOrNull { it.isHot }
            ?: throw UnexpectedScreenException("分類看板裡找不到「即時熱門看板」", _screens.value)
        return showClass(listOf(hot.index))
    }

    /**
     * 信箱裡的信（主選單 `M` Enter → `R` Enter，【郵件選單】）：從最新的那頁（[goToNewestMail]）往前翻 [MAX_MAIL_PAGES] 頁，序號由小到大回傳；
     * 沒有信（pttbbs `m_read` 說「您沒有來信」，不開列表）回空的。做完留在信箱列表。
     * 「您沒有來信」照原始碼寫的，真機沒遇過。
     */
    suspend fun showMails(): List<MailSummary> = navigate {
        var page = goToNewestMail(goToMailList() ?: return@navigate emptyList())
        val found = LinkedHashMap<Int, MailSummary>()
        for (i in 1..MAX_MAIL_PAGES) {
            page.mails.forEach { found.putIfAbsent(it.index, it) }
            val first = page.mails.firstOrNull()?.index ?: break
            if (first <= 1 || i == MAX_MAIL_PAGES) break
            val prev = press(Keys.PAGE_UP, page) { it is Page.MailList } as Page.MailList
            if ((prev.mails.firstOrNull()?.index ?: first) >= first) break
            page = prev
        }
        found.values.sortedBy { it.index }
    }

    /**
     * 從信箱列表 [list] 走到最後一頁（最新的信）。跟看板的 [goToNewest] 一樣：游標已經在最後一封時按 End，PTT 一個字都不回（會等到逾時）；
     * 進信箱時游標就停在最新那封，信滿一頁（20 封）以上時一進來就是這樣。所以：
     * - 最下面那列是空的：最後一封就在這頁，不按
     * - 游標在這頁最後一列（可能已經是最後一封）：先上移一列（畫面一定變），再 End（從上一列移過去，畫面也一定變）
     * - 其他：End（後面還有，畫面一定變）
     * 找不到游標就不動（不知道會不會變）。
     */
    private suspend fun goToNewestMail(list: Page.MailList): Page.MailList {
        val cursor = list.cursor
        if (list.screen.lines[list.screen.rows - 2].isBlank() || cursor == null) return list
        val from = if (cursor == list.mails.lastOrNull()?.index && cursor > 1) press(Keys.UP, list) { it is Page.MailList } else list
        return press(Keys.END, from) { it is Page.MailList } as Page.MailList
    }

    /**
     * 讀第 [index] 封信、整封接起來（跟 [wholeArticle] 一樣一頁一頁 PgDn，讀完按左鍵退回信箱列表；信是同一個閱讀器 `more`）。
     * PTT 讀過就把「+」拿掉（變已讀）。
     */
    suspend fun wholeMail(index: Int): ArticleText = navigate {
        var list = goToMailList() ?: throw RefusedException("信箱是空的", _screens.value)
        if (list.cursor != index) {
            list = press(index.toString() + Keys.ENTER, list) { it is Page.MailList && it.cursor == index } as Page.MailList
        }
        var opened = press(Keys.ENTER, list) { it is Page.ArticleView || it is Page.PressAnyKey }
        if (opened is Page.PressAnyKey) opened = press(Keys.ENTER, opened) { it is Page.ArticleView }
        var page = opened as Page.ArticleView
        if (page.progress.firstLine > 1) page = pressPage(Keys.HOME, page) { it.progress.firstLine <= 1 }
        var text = ArticleText.EMPTY + page
        var pages = 1
        while (!text.complete && pages < MAX_ARTICLE_PAGES) {
            val from = page
            page = pressPage(Keys.PAGE_DOWN, from) { it.progress.firstLine > from.progress.firstLine }
            text += page
            pages++
        }
        press(Keys.LEFT, page) { it is Page.MailList }
        text
    }

    /**
     * 寄一封站內信（pttbbs `m_send` → `mail_ui_send` → `do_innersend` → `vedit2`），回傳 PTT 上的代號（大小寫照 PTT）。
     *
     * 先查一次收信人（[queryUser] 那幾步）：PTT 的代號補完（`usercomplete`）在打的代號不存在、但只有一個代號以它開頭時會換成那一個，
     * 不先查的話打錯一個字可能寄給別人。查不到、或查到的代號跟打的不一樣（不分大小寫）就不寄。
     * 接著主選單 `M` Enter 進【私人信件區】，上下鍵把游標移到「站內寄信」那項 Enter（真機的選單有兩項是 S 開頭：Send 與 Savemail，不按快捷鍵）→
     * 第 1 列「請輸入使用者代號:」打代號 Enter →（今日免費額度用完：「確定繼續？[y/N]」答 n，不代使用者花 Ptt 幣，不寄）→
     * 第 2 列「主題：」打標題 Enter → 編輯器打內文 → [finishMail]（存檔、簽名檔、自存底稿、任意鍵）→ 回到【私人信件區】。
     * 代號、標題都是看到打對了才按 Enter（[answer]）。
     * 寄不出去（「使用者 [x] 無法收信」「信箱已滿，無法收信」「對方拒收」…）把 PTT 的話丟出來。
     */
    suspend fun sendMail(mail: NewMail): String = navigate {
        val to = clean(mail.to).trim()
        val user = lookUpUser(to) ?: throw UnexpectedScreenException("PTT 上沒有 $to 這個帳號，沒有寄", _screens.value)
        if (!user.id.equals(to, ignoreCase = true)) {
            throw UnexpectedScreenException("PTT 上沒有 $to 這個帳號（PTT 會把它補成 ${user.id}），沒有寄", _screens.value)
        }
        val back: (Page) -> Boolean = { it is Page.MailMenu && !it.noMail }
        val form = pressMenuItem(goToMailMenu(), "私人信件區", "站內寄信") { it.isMailStep(Page.MailForm.Step.RECIPIENT) }
        noRepeat()
        val page = answer(user.id, form) {
            it.isMailStep(Page.MailForm.Step.SUBJECT) || it.isMailStep(Page.MailForm.Step.QUOTA) || it is Page.PressAnyKey || back(it)
        }
        when {
            page is Page.PressAnyKey -> failMail(page, user.id, back)
            page is Page.MailForm && page.step == Page.MailForm.Step.QUOTA -> declineQuota(page, back)
            back(page) -> throw UnexpectedScreenException("PTT 沒有收下收信人 ${user.id}，沒有寄", page.screen)
        }
        val editor = answer(clean(mail.title).trim(), page) { it is Page.Editor || it is Page.PressAnyKey }
        if (editor is Page.PressAnyKey) failMail(editor, user.id, back)
        finishMail(editor as Page.Editor, cleanBody(mail.body), mail.signature, mail.backup, back)
        user.id
    }

    /**
     * 回信箱裡第 [index] 封信（pttbbs 信箱列表的 `y` → `multi_reply` → `mail_reply` → `mail_ui_send`）。
     * 列表上游標移到那封（打序號 Enter）；[original] 有給的話先對那一列的寄件人與標題，對不上（信箱變了）就不回，免得回錯封 → 按 `y` →
     * 群組信件「請問要回信給原發信者(r)還是全部的人(a)」答 r → 寄件人的帳號被重新註冊過（「確定仍然要寄信給對方嗎[y/N]」）答 n、不寄 →
     * 「採用原標題[Y/n]?」：[MailReply.title] 是 null 答 y，不然答 n、「新標題：」Ctrl-Y 清掉預填的再打 →
     * （今日免費額度用完答 n、不寄）→「請問要引用原文嗎」答 [MailReply.quote] → 編輯器打內文 → [finishMail] → 回到信箱列表。
     * 有引言時游標在引言第一行的行首（`vedit2`：不管有沒有引用，游標都從 (0,0) 開始）：內文打在引言上面、中間空一行（[above]）。
     * 系統信、匿名信 PTT 說「無法回信。」；`y` 沒反應（沒有權限）也丟例外。
     */
    suspend fun replyMail(index: Int, original: MailSummary?, reply: MailReply): Unit = navigate {
        var list = goToMailList() ?: throw RefusedException("信箱是空的", _screens.value)
        if (list.cursor != index) {
            list = press(index.toString() + Keys.ENTER, list) { it is Page.MailList && it.cursor == index } as Page.MailList
        }
        val row = list.mails.firstOrNull { it.index == index }
        if (original != null && (row == null || !row.author.equals(original.author, ignoreCase = true) || row.title != original.title)) {
            throw UnexpectedScreenException("信箱變了：第 $index 封不是要回的那封，回信箱重新整理再回", list.screen)
        }
        val back: (Page) -> Boolean = { it is Page.MailList }
        noRepeat()
        var page = pressOrNothing("y", list) { it is Page.MailForm || it is Page.PressAnyKey || it is Page.Editor }
            ?: throw UnexpectedScreenException("PTT 沒有反應：不能回這封信", list.screen)
        repeat(MAX_STEPS + 2) {
            page = when (val p = page) {
                is Page.Editor -> {
                    val body = cleanBody(reply.body)
                    finishMail(p, if (reply.quote) above(body, blankRows = 1) else body, reply.signature, reply.backup, back)
                    return@navigate
                }
                // 「已找不到此使用者。」印在第 2 列，任意鍵的訊息只是「放棄寄信。」
                is Page.PressAnyKey -> if (p.screen.lines.any { it.contains("已找不到此使用者") }) {
                    dismissMessages(p, back)
                    throw UnexpectedScreenException("PTT 上已經找不到寄件人的帳號，沒有寄", p.screen)
                } else {
                    failMail(p, null, back)
                }
                is Page.MailForm -> when (p.step) {
                    Page.MailForm.Step.GROUP_REPLY -> answer("r", p) { !it.isMailStep(Page.MailForm.Step.GROUP_REPLY) }
                    Page.MailForm.Step.REREGISTERED -> {
                        dismissMessages(press("n" + Keys.ENTER, p) { !it.isMailStep(Page.MailForm.Step.REREGISTERED) }, back)
                        throw UnexpectedScreenException("寄件人的帳號被重新註冊過，收信的可能已經不是當初寄信的人：沒有寄", p.screen)
                    }
                    Page.MailForm.Step.KEEP_TITLE ->
                        answer(if (reply.title == null) "y" else "n", p) { !it.isMailStep(Page.MailForm.Step.KEEP_TITLE) }
                    Page.MailForm.Step.NEW_TITLE ->
                        answer(clean(reply.title.orEmpty()).trim(), p, NEW_TITLE_LABEL) { !it.isMailStep(Page.MailForm.Step.NEW_TITLE) }
                    Page.MailForm.Step.QUOTA -> declineQuota(p, back)
                    Page.MailForm.Step.QUOTE ->
                        answer(if (reply.quote) "y" else "n", p) { it is Page.Editor || it is Page.PressAnyKey }
                    // 正在印收信人、標題（或認錯了）：等下一個畫面
                    else -> settleFrom(p)
                }
                else -> settleFrom(p)
            }
        }
        throw UnexpectedScreenException("按了 ${MAX_STEPS + 2} 次還沒進編輯器", page.screen)
    }

    private fun Page.isMailStep(step: Page.MailForm.Step): Boolean = this is Page.MailForm && this.step == step

    /**
     * 編輯器裡把信打完、寄出去（`vedit2` → `write_file` → `hold_mail`）：確定是插入模式、不自動縮排，打 [body]（已經換成按鍵）→
     * Ctrl-X 等「確定要儲存檔案嗎？」答 s → 之後的提示照問題答：簽名檔答 [signature]、「已順利寄出，是否自存底稿」答 [backup]（y／n）、
     * 任意鍵按 Enter（訊息收起來），直到回到 [done] 那一頁。
     * 存檔前的內容檢查不給過時 PTT 把人丟回編輯器：Ctrl-X、a 放棄。
     * 回到 [done] 之前沒看到「已順利寄出」就是沒寄出去，把第一個訊息丟出來（「使用者 [x] 信箱已滿，無法收信」「取消。」…）。
     * 答了 s 之後、看到「已順利寄出」之前出別的錯丟 [MailUnconfirmedException]；看到之後才出錯算寄出去了（PTT 停在任意鍵，下一次走頁面會按掉）。
     */
    private suspend fun finishMail(editor: Page.Editor, body: String, signature: Char, backup: Boolean, done: (Page) -> Boolean) {
        var page: Page = typeBody(editorReady(editor), body)
        page = press(Keys.ctrl('X'), page) { it is Page.SavePrompt }
        val messages = ArrayList<String>()
        var sent = false
        try {
            page = press("s" + Keys.ENTER, page) { it !is Page.SavePrompt }
            var steps = 0
            while (!done(page)) {
                if (++steps > MAX_STEPS * 2) throw UnexpectedScreenException("存檔之後按了 ${MAX_STEPS * 2} 次還沒回到信箱", page.screen)
                page = when (val p = page) {
                    is Page.SignaturePrompt -> press(signature + Keys.ENTER, p) { it !is Page.SignaturePrompt }
                    is Page.BackupPrompt -> {
                        sent = true
                        answer(if (backup) "y" else "n", p) { it !is Page.BackupPrompt }
                    }
                    is Page.PressAnyKey -> {
                        messages += noticeAboveAnyKey(p.screen)
                        press(Keys.ENTER, p) { true }
                    }
                    is Page.Editor -> {
                        val prompt = press(Keys.ctrl('X'), p) { it is Page.SavePrompt }
                        press("a" + Keys.ENTER, prompt) { it !is Page.SavePrompt }
                    }
                    else -> settleFrom(p)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (sent) return
            throw MailUnconfirmedException(e)
        }
        if (!sent) {
            val reason = messages.map { mailNotice(it, null) }.firstOrNull { it.isNotEmpty() }
            throw UnexpectedScreenException(reason ?: "信沒有寄出去", page.screen)
        }
    }

    /** 寄信途中 PTT 用任意鍵的訊息擋下來：一路按掉（後面常接著一個「取消。」），回到 [done] 那一頁，把第一個訊息丟出來。[id] 是打過的收信人。 */
    private suspend fun failMail(page: Page.PressAnyKey, id: String?, done: (Page) -> Boolean): Nothing {
        val reason = dismissMessages(page, done).map { mailNotice(it, id) }.firstOrNull { it.isNotEmpty() }
        throw UnexpectedScreenException(reason ?: "PTT 沒有讓這封信寄出去", page.screen)
    }

    /** 今日免費寄信額度用完了（「…確定繼續？[y/N]」）：答 n（不代使用者花 Ptt 幣），按掉後面的訊息回到 [done]，把原因丟出來。 */
    private suspend fun declineQuota(page: Page.MailForm, done: (Page) -> Boolean): Nothing {
        val text = page.screen.lines[page.screen.rows - 2].trim().substringBefore("，確定")
        dismissMessages(press("n" + Keys.ENTER, page) { !it.isMailStep(Page.MailForm.Step.QUOTA) }, done)
        throw UnexpectedScreenException("$text：App 不替你花 Ptt 幣，沒有寄", page.screen)
    }

    /**
     * 寄信畫面上的訊息拿掉前面的「請輸入使用者代號: 代號」：`m_send` 的錯誤（「這裡沒有這個人啦！」「使用者 [x] 無法收信」）
     * 直接印在代號後面，同一列（照原始碼推的）。
     */
    private fun mailNotice(message: String, id: String?): String {
        if (!message.startsWith("請輸入使用者代號")) return message.trim()
        val rest = message.removePrefix("請輸入使用者代號").trimStart(':', '：', ' ')
        return (if (id != null && rest.startsWith(id, ignoreCase = true)) rest.drop(id.length) else rest).trim()
    }

    /** 一路按掉任意鍵的訊息（收起來回傳，[noticeAboveAnyKey]）直到畫面是 [done]；過場畫面等它變。 */
    private suspend fun dismissMessages(from: Page, done: (Page) -> Boolean): List<String> {
        val messages = ArrayList<String>()
        var page = from
        repeat(MAX_STEPS) {
            if (done(page)) return messages
            page = when (val p = page) {
                is Page.PressAnyKey -> {
                    messages += noticeAboveAnyKey(p.screen)
                    press(Keys.ENTER, p) { true }
                }
                else -> settleFrom(p)
            }
        }
        if (done(page)) return messages
        throw UnexpectedScreenException("按了 $MAX_STEPS 次還沒回到信箱", page.screen)
    }

    /** 過場的畫面（還在畫、或在等 PTT 做事）：等它變了再等安靜；[NUDGE_MS] 的兩倍都沒變就丟例外。 */
    private suspend fun settleFrom(page: Page): Page {
        if (withTimeoutOrNull(NUDGE_MS * 2) { nextScreen(page.screen) } == null) {
            throw UnexpectedScreenException("停在認不出來的畫面", page.screen)
        }
        return awaitQuiet()
    }

    /** 走到【私人信件區】（主選單 `M` Enter）：信箱列表、看板、文章這些按左鍵退出來；「您沒有來信」的訊息按掉。 */
    private suspend fun goToMailMenu(): Page.MailMenu {
        var page = awaitQuiet()
        repeat(MAX_STEPS) {
            page = when (val p = page) {
                is Page.MailMenu -> if (p.noMail) press(Keys.ENTER, p) { it is Page.MailMenu && !it.noMail } else return p
                is Page.MainMenu -> press("M" + Keys.ENTER, p) { it is Page.MailMenu }
                is Page.BoardNamePrompt -> press(Keys.BACKSPACE.repeat(p.typed.length) + Keys.ENTER, p) { it !is Page.BoardNamePrompt }
                is Page.BoardKeywordPrompt -> press(Keys.ENTER, p) { it !is Page.BoardKeywordPrompt }
                is Page.PressAnyKey -> press(Keys.ENTER, p) { it !is Page.Unknown }
                is Page.Favorites, is Page.ArticleList, is Page.ArticleView, is Page.ClassRoot, is Page.MailList, is Page.TalkMenu, is Page.UserList, is Page.UserMenu ->
                    press(Keys.LEFT, p) { it !is Page.Unknown }
                else -> leaveStray(p) ?: throw UnexpectedScreenException("認不出現在的畫面，走不到私人信件區", p.screen)
            }
        }
        throw UnexpectedScreenException("按了 $MAX_STEPS 次還沒到私人信件區", page.screen)
    }

    /** 走到【分類看板】：主選單按 `C` Enter；在分類的列表、看板、文章、信箱裡按左鍵一層一層退出來。 */
    private suspend fun goToClassRoot(): Page.ClassRoot {
        var page = awaitQuiet()
        repeat(MAX_STEPS) {
            page = when (val p = page) {
                is Page.ClassRoot -> return p
                is Page.MainMenu -> press("C" + Keys.ENTER, p) { it is Page.ClassRoot }
                is Page.BoardNamePrompt -> press(Keys.BACKSPACE.repeat(p.typed.length) + Keys.ENTER, p) { it !is Page.BoardNamePrompt }
                is Page.BoardKeywordPrompt -> press(Keys.ENTER, p) { it !is Page.BoardKeywordPrompt }
                is Page.PressAnyKey -> dismissOnTheWay(p)
                is Page.Favorites, is Page.ArticleList, is Page.ArticleView, is Page.MailMenu, is Page.MailList, is Page.TalkMenu, is Page.UserList, is Page.UserMenu ->
                    press(Keys.LEFT, p) { it !is Page.Unknown }
                else -> leaveStray(p) ?: throw UnexpectedScreenException("認不出現在的畫面，走不到分類看板", p.screen)
            }
        }
        throw UnexpectedScreenException("按了 $MAX_STEPS 次還沒到分類看板", page.screen)
    }

    /**
     * 走到信箱的列表：主選單按 `M` Enter 進私人信件區、再 `R` Enter；其他畫面左鍵退出來。
     * 沒有信回 null、停在私人信件區：「 ◆ 您沒有來信 … [按任意鍵繼續]」是 `vmsg`，PTT 停在那裡等一個鍵，
     * 不按掉的話下一個鍵會被它吃掉（照原始碼寫的）：按 Enter 等選單的最下面那列畫回來。
     */
    private suspend fun goToMailList(): Page.MailList? {
        var page = awaitQuiet()
        repeat(MAX_STEPS) {
            page = when (val p = page) {
                is Page.MailList -> return p
                is Page.MailMenu -> {
                    val next = press("R" + Keys.ENTER, p) { it is Page.MailList || (it is Page.MailMenu && it.noMail) }
                    if (next is Page.MailMenu) {
                        press(Keys.ENTER, next) { it is Page.MailMenu && !it.noMail }
                        return null
                    }
                    next
                }
                is Page.MainMenu -> press("M" + Keys.ENTER, p) { it is Page.MailMenu }
                is Page.BoardNamePrompt -> press(Keys.BACKSPACE.repeat(p.typed.length) + Keys.ENTER, p) { it !is Page.BoardNamePrompt }
                is Page.BoardKeywordPrompt -> press(Keys.ENTER, p) { it !is Page.BoardKeywordPrompt }
                is Page.PressAnyKey -> press(Keys.ENTER, p) { it !is Page.Unknown }
                is Page.Favorites, is Page.ArticleList, is Page.ArticleView, is Page.ClassRoot, is Page.TalkMenu, is Page.UserList, is Page.UserMenu -> press(Keys.LEFT, p) { it !is Page.Unknown }
                else -> leaveStray(p) ?: throw UnexpectedScreenException("認不出現在的畫面，走不到信箱", p.screen)
            }
        }
        throw UnexpectedScreenException("按了 $MAX_STEPS 次還沒到信箱", page.screen)
    }

    /**
     * 走到 [name] 的文章列表：在文章裡先按左鍵退回列表；不在這個板就把進板的鍵一次送出去（[goToBoard]：我的最愛這頁看得到那個板用列表的 `s`、
     * 在別的看板用看板裡的 `s`、其他用主選單的 `s`），進板一律按 End 到最後面。停在搜尋結果（[Page.ArticleList.filtered]）的話按左鍵退回整個列表。
     * [newest]：確定走到列表最後面（最新的文章與置底文，[goToNewest]）。App 第一次列這個板（列表還是空的、或先列的是上次記下來的）時要：
     * 同一條連線第二次進同一個板，PTT 停在上次游標的位置，不是最新的那頁（進板畫面比一頁長時，進板送的 End 會被它吃掉）。
     * 從文章退回來不用（列出來的都還在）。
     */
    suspend fun showBoard(name: String, newest: Boolean = false): Page.ArticleList = navigate {
        val list = goToList(name, search = null)!!
        if (newest) goToNewest(list) else list
    }

    /**
     * 在 [board] 裡搜尋文章（pttbbs `read.c` 的 `select_read`）：先走到整個列表（已經在別的搜尋結果裡就按左鍵退出來），
     * 按 [SearchKind.key] 等最下面一列出現提示（[SearchKind.prompt]），再打關鍵字 Enter。
     * 有結果就是「系列文章」的列表（序號是結果裡的第幾筆、停在最後一頁，也就是最新的）；找不到時 PTT 說「找不到符合條件的文章。」，
     * 按掉它、回傳 null。同一次搜尋再叫一次（轉螢幕、從文章退回來）不會重搜。
     */
    suspend fun searchArticles(board: String, search: ArticleSearch): Page.ArticleList? = navigate { goToList(board, search) }

    /**
     * 打開 [board] 裡的 [article]，停在第一頁：先走到文章列表，一般文章打序號 Enter 跳過去（「跳至第幾項」），等游標移過去再按 Enter；
     * 置底文按 End 到最後一筆、往上數 [ArticleRef.Pinned.fromBottom] 筆再按 Enter。
     * 現在已經在文章頁就用它（重進同一頁、轉螢幕不會再走一次）；不在第一頁的話按 Home 回到開頭（真機確認 Home 回到「01~22」）。
     * 有 [search] 的話 [article] 是搜尋結果裡的第幾筆：先確定終端還停在那個搜尋結果（不是就重搜一次）再跳。
     * [row] 是使用者點的那一列：開到的不是它（序號位移了）就在附近找，找不到丟 [RefusedException]（[goToArticle]）。
     * 這裡以下對一篇文章做事的都有 [row]，意思一樣。
     */
    suspend fun openArticle(board: String, article: ArticleRef, search: ArticleSearch? = null, row: ArticleSummary? = null): Page.ArticleView = navigate {
        val page = goToArticle(board, article, search, row)
        if (page.progress.firstLine <= 1) page
        else pressPage(Keys.HOME, page) { it.progress.firstLine <= 1 }
    }

    /**
     * 文章往下翻一頁（PgDn），回傳翻過去的那頁；用 [ArticleText.plus] 接起來。已經是最後一頁就不按鍵、回傳現在這頁。
     * 現在不在文章頁（例如切到終端畫面亂按過）就先打開 [article]（從第一頁開始，所以呼叫的人要從頭接）。
     */
    suspend fun nextArticlePage(board: String, article: ArticleRef, search: ArticleSearch? = null, row: ArticleSummary? = null): Page.ArticleView = navigate {
        val page = goToArticle(board, article, search, row)
        if (page.progress.isLast) page
        else pressPage(Keys.PAGE_DOWN, page) { it.progress.firstLine > page.progress.firstLine }
    }

    /**
     * [article] 裡有第 [line] 行的那一頁（App 往下捲接下一頁、捲到中間缺的那段）：現在那頁就有的話不按鍵；
     * 是下一頁的（從現在這頁最後一行之後的 22 行內）按 PgDn（真機確認的翻法）；其他的用 pmore 的「跳至此行」：`:` 行號 Enter
     * （pttbbs `pmore_cmd_goto_line`，那一行排在第一列；BePTT 讀文章也這樣跳），第 1 行按 Home。
     * 最後幾頁對齊文章結尾，所以回傳的那頁可能從更前面開始；[line] 超過文章結尾的話回傳最後一頁。
     * 太長的行折成好幾列的時候一頁露出的行比較少，翻一次可能還沒露出那行：往下翻到有為止（[pageDownTo]）。
     * 不在文章裡（終端畫面亂按過、查詢使用者回來）先打開 [article]（停在第一頁），再跳過去。
     */
    suspend fun articlePage(board: String, article: ArticleRef, search: ArticleSearch? = null, line: Int, row: ArticleSummary? = null): Page.ArticleView = navigate {
        val page = goToArticle(board, article, search, row)
        when {
            page.covers(line) -> page
            line <= 1 -> pressPage(Keys.HOME, page) { it.progress.firstLine <= 1 }
            line > page.progress.lastLine && line <= page.progress.lastLine + PAGE_LINES -> pageDownTo(page) { it.reaches(line) }
            else -> pageDownTo(pressPage(":" + line + Keys.ENTER, page) { it.progress != page.progress && it.progress.firstLine <= line }) { it.reaches(line) }
        }
    }

    /** 從 [page] 起按 PgDn，翻到 [reached] 的那頁或最後一頁；[page] 就是的話不按鍵。一頁一頁都往前，一定會停。 */
    private suspend fun pageDownTo(page: Page.ArticleView, reached: (Page.ArticleView) -> Boolean): Page.ArticleView {
        var now = page
        while (!reached(now) && !now.progress.isLast) {
            val from = now
            now = pressPage(Keys.PAGE_DOWN, from) { it.progress.firstLine > from.progress.firstLine }
        }
        return now
    }

    /**
     * [article] 的最後一頁（App 的「到底」：不用一頁一頁翻過去）：End（pmore `pmore_cmd_end`，照原始碼寫的）。
     * 最後那頁有折行的話 End 停的地方還沒到底（pmore 照行數算、畫了才知道放不下），再按 PgDn 到 100%。
     * 已經在最後一頁就不按鍵。
     */
    suspend fun articleEnd(board: String, article: ArticleRef, search: ArticleSearch? = null, row: ArticleSummary? = null): Page.ArticleView = navigate {
        val page = goToArticle(board, article, search, row)
        if (page.progress.isLast) return@navigate page
        pageDownTo(pressPage(Keys.END, page) { it.progress.isLast || it.progress != page.progress }) { it.progress.isLast }
    }

    /** 這頁有第 [line] 行（最後一頁的話，[line] 在結尾之後也算）。 */
    private fun Page.ArticleView.covers(line: Int): Boolean =
        progress.firstLine <= line && (line <= progress.lastLine || progress.isLast)

    /** 翻到第 [line] 行了：這頁有，或已經從它後面開始。 */
    private fun Page.ArticleView.reaches(line: Int): Boolean = covers(line) || progress.firstLine >= line

    /**
     * 整篇 [article]（看板長按的「複製全文」）：打開、從第一頁一頁一頁翻到最後接成整篇，再按左鍵退回列表。
     * **整個在一次 [navigate] 裡做完**，中間不讓別的導覽插進來：分成 [openArticle]、[nextArticlePage] 一次一次叫的話，
     * App 在複製途中點了另一篇，那篇的 [openArticle] 會排在兩頁中間，[goToArticle] 看到終端上開著文章就當成是它（文章頁認不出是哪一篇），
     * 結果打開的是正在複製的這篇。現在別的導覽等這裡退回列表才開始。
     * 翻了 [MAX_ARTICLE_PAGES] 頁還沒到底就停，回傳的 [ArticleText.complete] 是 false。
     */
    suspend fun wholeArticle(board: String, article: ArticleRef, search: ArticleSearch? = null, row: ArticleSummary? = null): ArticleText = navigate {
        var page = goToArticle(board, article, search, row)
        if (page.progress.firstLine > 1) page = pressPage(Keys.HOME, page) { it.progress.firstLine <= 1 }
        var text = ArticleText.EMPTY + page
        var pages = 1
        while (!text.complete && pages < MAX_ARTICLE_PAGES) {
            val from = page
            page = pressPage(Keys.PAGE_DOWN, from) { it.progress.firstLine > from.progress.firstLine }
            text += page
            pages++
        }
        press(Keys.LEFT, page) { it is Page.ArticleList }
        text
    }

    /**
     * [article] 的文章資訊（看板長按的「查詢文章資訊」，BePTT 也有）：走到列表（在文章裡先按左鍵退回來），游標移到那篇
     * （跟 [goToArticle] 一樣：一般文章打序號 Enter、已經在那篇上就不打；置底文 End、往上數），按 `Q`（pttbbs `bbs.c` `view_postinfo`），
     * 移游標跟 `Q` 一次送出。等框畫完（最下面出現任意鍵）讀出來（[ScreenParser.articleInfo]），再按 Enter 回到列表
     * （不能按 `Q` 按掉：框裡再按一次 `Q` 是切換列表顯示文章價格）。有 [search] 的話是搜尋結果裡的第幾筆，回到的也是搜尋結果。
     * 被刪的文章不會叫到這裡（列表上被刪的那列不能長按）。
     */
    suspend fun articleInfo(board: String, article: ArticleRef, search: ArticleSearch? = null, row: ArticleSummary? = null): ArticleInfo = navigate {
        var now = awaitQuiet()
        if (now is Page.ArticleView) now = press(Keys.LEFT, now) { it is Page.ArticleList }
        val list = goToList(board, search, from = now) ?: throw RefusedException(NO_RESULTS, _screens.value)
        // 有 [row] 就先移過去看是不是那篇，再按 Q：框裡沒有標題，拿錯了看不出來
        val at = when {
            row == null -> list
            article is ArticleRef.Numbered -> moveTo(list, article.index, row, retitled = search?.kind != SearchKind.AUTHOR)
            else -> goToNewest(list)
        }
        val move = when (article) {
            is ArticleRef.Numbered -> if (row == null && list.cursor != article.index) article.index.toString() + Keys.ENTER else ""
            is ArticleRef.Pinned -> pinnedKeys(at, article, row)
        }
        val box = press(move + "Q", at) { it is Page.PressAnyKey && ScreenParser.articleInfo(it.screen) != null }
        if (move.isNotEmpty()) rerunIfBall() // 移動的鍵可能被吃掉，看到的是別篇的
        val info = ScreenParser.articleInfo(box.screen)!!
        press(Keys.ENTER, box) { it is Page.ArticleList }
        info
    }

    /**
     * 重新讀一次 [article]（App 的「檢查新推文」）：現在在文章裡就先按左鍵退回列表再打開，回傳第一頁。
     * 不能只按 Home：pttbbs 的閱讀器（`more`）開文章時讀一次檔，在裡面翻來翻去不會再讀，新的推文要退出來重進才看得到。
     */
    suspend fun reloadArticle(board: String, article: ArticleRef, search: ArticleSearch? = null, row: ArticleSummary? = null): Page.ArticleView = navigate {
        (awaitQuiet() as? Page.ArticleView)?.let { press(Keys.LEFT, it) { p -> p is Page.ArticleList } }
        goToArticle(board, article, search, row)
    }

    /**
     * 重新讀一次 [board] 的列表（App 的「重整」，BePTT 看板頁下面那顆）：現在停在這個板就退出去再進一次，
     * 再走到列表最後面（[goToNewest]），回傳最新的那一頁。退出重進是為了讓 pttbbs 重讀目錄（新文章、推文數）、畫面也一定會變；
     * 重進停在上次游標的位置（真機），所以還要走到最後面。退出、重進一次送出去：左鍵退出看板、再退到主選單，用主選單的 `s` 進來
     * （[enterBoard] 接的 End 走到最後面；剛剛就在這個板，不會有進板畫面）。在文章裡先退回列表。
     * 有 [search] 是重搜一次：先退出系列文章模式（跟換條件一樣）再搜；找不到回 null。
     */
    suspend fun reloadBoard(board: String, search: ArticleSearch? = null): Page.ArticleList? = navigate {
        var page = awaitQuiet()
        if (page is Page.ArticleView) page = press(Keys.LEFT, page) { it !is Page.Unknown }
        if (page is Page.ArticleList && page.isBoard(board)) {
            if (page.filtered) page = pressList(Keys.LEFT, page) { it.isBoard(board) && !it.filtered }
            currentSearch = null
            if (search == null) page = enterBoard(Keys.LEFT + selectFromMainMenu(board), page)
        }
        val list = goToList(board, search, from = page)
        if (search == null && list != null) goToNewest(list) else list
    }

    /**
     * 從 [list] 走到列表最後面（最新的文章與置底文）。pttbbs 每個列表記得游標上次停在哪（`getkeep`），同一條連線再進同一個板
     * 會回到那裡（真機：在 #153870 退出重進，列的是 153860～153879，最新的是 153882），不是第一次進板時的最新那頁。
     * End 把游標移到最後一筆，但游標已經在最後一筆時 PTT 一個字都不回（會等到逾時），所以：
     * - 最下面那列是空的、或游標在置底文上（[Page.ArticleList.showsAllPinned]）：列表的最後一筆就在這頁，不按。
     *   只看得到置底文不算：最下面可能只露出前幾篇
     * - 游標在這頁最後一列（可能已經是最後一筆）：先上移一列（畫面一定變），再 End（從上一列移過去，畫面也一定變）
     * - 其他：End（後面還有，畫面一定變）
     * 找不到游標就不動（不知道會不會變）。
     */
    private suspend fun goToNewest(list: Page.ArticleList): Page.ArticleList {
        val cursor = list.cursor
        if (list.showsAllPinned || cursor == null) return list
        val from = if (cursor == list.articles.lastOrNull()?.index && cursor > 1) pressList(Keys.UP, list) else list
        return pressList(Keys.END, from)
    }

    /**
     * 走到 [article]：已經在文章頁就是它（[row] 對不上標頭的話不是，見下面）；不然走到列表，
     * 一般文章打序號 Enter（「跳至第幾項」）再 Enter 開文章，置底文 End、往上數、Enter，**一次送出去**：
     * PTT 照順序吃先打的字，中間的列表不會畫出來（pfterm 有先打的字就不更新畫面，BePTT 也是一次送整串）。
     * 游標已經在那篇上就不打序號（PTT 對跳到原地一個字都不回，真機）。後面加 Ctrl-L，看到進度列畫完就是整頁到了（[pressPage]）。
     *
     * [row] 是列表上那一列：序號會位移（搜尋結果重算、人少的板刪文不留那列），照舊序號開會開到別篇。所以打開之後拿標頭對
     * （[ArticleHeader.matches]，不用多一次來回），對不上就退回列表看那一列（[moveTo]）：是那篇就再進去（改過標題的，標頭還是舊的），
     * 不是就在附近找。已經開著的文章也對（上一頁還沒退出去就點了另一篇、在終端畫面自己開了別篇）；不在第一頁看不到標頭，
     * 沒對過（[verified]）的先按 Home 回到開頭再對。
     */
    private suspend fun goToArticle(board: String, article: ArticleRef, search: ArticleSearch?, row: ArticleSummary?): Page.ArticleView {
        var now = awaitQuiet()
        if (now is Page.ArticleView) {
            if (row == null || verified?.isSameArticle(row) == true) return now
            if (now.progress.firstLine > 1) now = pressPage(Keys.HOME, now) { it.progress.firstLine <= 1 }
            if (now.isOf(row)) {
                verified = row
                return now
            }
            now = press(Keys.LEFT, now) { it !is Page.Unknown }
        }
        // 剛剛等過畫面安靜了，進板不用再等一次（省 QUIET_MS）
        val list = goToList(board, search, from = now) ?: throw RefusedException(NO_RESULTS, _screens.value)
        // 游標已經在那篇上：看過那一列了，不用對標頭
        val seen = article is ArticleRef.Numbered && list.cursor == article.index && row != null && list.atCursor?.isSameArticle(row) == true
        val move = when (article) {
            is ArticleRef.Numbered -> if (list.cursor != article.index) article.index.toString() + Keys.ENTER else ""
            is ArticleRef.Pinned -> Keys.END + Keys.UP.repeat(article.fromBottom)
        }
        var page = enterArticle(list, move, article)
        if (row == null && move.isNotEmpty() && repeatable && ballSinceSend()) {
            // 序號的第一個數字可能被水球吃掉，開到別篇；沒有 [row] 可以對，退回列表重來（[navigate]）
            pressList(Keys.LEFT, page)
            throw EatenKeyException()
        }
        if (row != null && !seen && !page.isOf(row)) {
            val back = pressList(Keys.LEFT, page)
            page = when (article) {
                // 作者的搜尋結果每一篇作者都一樣，標題不一樣就不能當成是改過標題
                is ArticleRef.Numbered -> enterArticle(moveTo(back, article.index, row, retitled = search?.kind != SearchKind.AUTHOR), "", article)
                is ArticleRef.Pinned -> goToNewest(back).let { enterArticle(it, pinnedKeys(it, article, row), article) }
            }
        }
        verified = row
        return page
    }

    /** 在列表 [list] 上按 [move] 移到那篇、Enter 打開。那篇被刪了、被隱藏了（按 Enter PTT 不理，只有 Ctrl-L 重畫的列表）丟 [RefusedException]。 */
    private suspend fun enterArticle(list: Page.ArticleList, move: String, article: ArticleRef): Page.ArticleView {
        sendOrTimeout(move + Keys.ENTER + Keys.CTRL_L, list)
        var page = awaitPageWith(DEFAULT_TIMEOUT_MS, ::pageQuiet, list.screen) {
            it is Page.ArticleView || it is Page.PressAnyKey ||
                (it is Page.ArticleList && it.drawing == Page.Drawing.DONE && it.cursor == (article as? ArticleRef.Numbered)?.index && it.atCursor?.let { row -> row.deleted || row.hidden } == true)
        }
        if (page is Page.ArticleList) throw RefusedException(if (page.atCursor?.hidden == true) "這篇文章被隱藏了，打不開" else "這篇文章已經被刪了", page.screen)
        if (page is Page.PressAnyKey) page = pressPage(Keys.ENTER, page) { true }
        return page as Page.ArticleView
    }

    /** 這一頁的標頭是不是 [row] 那篇（[ArticleHeader.matches]）；沒有標頭的回 false。 */
    private fun Page.ArticleView.isOf(row: ArticleSummary): Boolean = (ArticleText.EMPTY + this).header?.matches(row) == true

    /**
     * 從列表移到置底文要按的鍵：End、往上數。有 [row] 就照它現在倒數第幾筆（[list] 要先走到最後面，[goToNewest]：置底文要全部看得到才數得對）；
     * 找不到（置底文換過了）丟 [RefusedException]。
     */
    private fun pinnedKeys(list: Page.ArticleList, article: ArticleRef.Pinned, row: ArticleSummary?): String {
        if (row == null) return Keys.END + Keys.UP.repeat(article.fromBottom)
        val pinned = list.articles.filter { it.index == null }.asReversed()
        val same = pinned.indices.filter { pinned[it].isSameArticle(row) }.minByOrNull { abs(it - article.fromBottom) }
            ?: article.fromBottom.takeIf { pinned.getOrNull(it)?.sameWriting(row) == true }
            ?: throw RefusedException(ARTICLE_GONE, _screens.value)
        return Keys.END + Keys.UP.repeat(same)
    }

    /**
     * 列表 [from] 上把游標移到序號 [index] 的那篇（已經在那篇上就不動）。
     *
     * [row] 有給的話要是那一篇（[isSameArticle]）才算：不是就看這頁、前一頁、後一頁有沒有，移過去再對一次（每按一個鍵 PTT 都可能重算搜尋結果）；
     * 找不到丟 [RefusedException]，**什麼都不做**，免得推文、刪文落到別篇。
     * [retitled]：附近都找不到、而 [index] 那一列作者與日期一樣只有標題不同，就當成是改過標題的那篇。只給讀文章用，刪改自己的文章不能這樣猜。
     */
    private suspend fun moveTo(from: Page.ArticleList, index: Int, row: ArticleSummary?, retitled: Boolean = false): Page.ArticleList {
        if (row == null) {
            return if (from.cursor == index) from else pressList(index.toString() + Keys.ENTER, from) { it.cursor == index }
        }
        var list = from
        var target = index
        repeat(MAX_MOVES) {
            list = jump(list, target)
            if (list.atCursor?.isSameArticle(row) == true) return list
            val shown = list.articles.mapNotNull { it.index }
            // 前一頁、後一頁（這頁已經是列表的尾巴就沒有後一頁）
            val neighbors = listOfNotNull((shown.minOrNull() ?: 1) - 1, ((shown.maxOrNull() ?: 0) + 1).takeUnless { list.showsEnd })
            var found = list.nearest(row, index)
            for (next in neighbors) {
                if (found != null || next < 1) continue
                list = jump(list, next)
                found = list.nearest(row, index)
            }
            if (found == null) {
                if (retitled) list = jump(list, index)
                if (retitled && list.cursor == index && list.atCursor?.sameWriting(row) == true) return list
                throw RefusedException(ARTICLE_GONE, list.screen)
            }
            target = found
        }
        throw RefusedException(ARTICLE_GONE, list.screen)
    }

    /** 這頁上 [row] 那篇的序號；有好幾篇一樣的取離 [index] 最近的。 */
    private fun Page.ArticleList.nearest(row: ArticleSummary, index: Int): Int? =
        articles.filter { it.isSameArticle(row) }.mapNotNull { it.index }.minByOrNull { abs(it - index) }

    /**
     * 打 [index] Enter 跳過去。比最後一篇還大的 PTT 不動（pttbbs `search_num`）、一個字都不回，所以後面加 Ctrl-L，一定會重畫；
     * 回傳的游標不一定在 [index]，呼叫的人自己看。序號的第一個數字被水球吃掉就跳到別的地方去了：再跳一次。
     */
    private suspend fun jump(list: Page.ArticleList, index: Int): Page.ArticleList {
        if (list.cursor == index) return list
        val keys = index.toString() + Keys.ENTER + Keys.CTRL_L
        val here = { p: Page.ArticleList -> p.isBoard(list.board) && p.filtered == list.filtered }
        val landed = pressList(keys, list, here)
        return if (landed.cursor != index && ballSinceSend()) pressList(keys, landed, here) else landed
    }

    /**
     * [board] 裡序號比 [before] 小的文章（App 往下捲到底載入更舊的）：回傳畫面上看到的那些，至少大半頁（到第 1 篇為止）。
     *
     * 不靠 PgUp 從終端現在停的那頁往前翻：從文章退回來時終端停在那篇所在的頁，不一定是 App 列出來最舊的那頁。
     * 也不直接收終端現在那頁裡序號比 [before] 小的：搜尋結果按左鍵退出來，終端停在結果裡游標那篇所在的頁，可能是很久以前的，
     * 跟列出來的不相鄰，收下來中間會缺一段。
     * 所以終端現在那頁沒有 `before - 1` 那篇就打 `before - 1` Enter 跳到那篇（跳至第幾項），列表會換到有那篇的頁
     * （已經有就不打：跳到原地 PTT 一個字都不回）；那篇如果在頁首，只多了一兩篇，再按 PgUp 往前一頁。
     * 第 1 篇已經在畫面上就不按 PgUp（翻到最前面再往前可能會繞到最後一頁）。
     * 有 [search] 的話是搜尋結果裡更前面的幾筆（序號是結果裡的第幾筆，跳序號、PgUp 在結果裡一樣能用）。
     */
    suspend fun olderArticles(board: String, before: Int, search: ArticleSearch? = null): List<ArticleSummary> = navigate {
        val found = sortedMapOf<Int, ArticleSummary>()
        fun collect(list: Page.ArticleList) = list.articles.forEach { a -> a.index?.takeIf { it < before }?.let { found[it] = a } }
        fun Page.ArticleList.isListOf(predicate: (List<ArticleSummary>) -> Boolean) =
            isBoard(board) && filtered == (search != null) && predicate(articles)

        var list = goToList(board, search) ?: throw RefusedException(NO_RESULTS, _screens.value)
        // 終端現在那頁有 before - 1 那篇才直接用；沒有就跳過去，就算那頁的序號都比 before 小
        // （搜尋結果按左鍵退出來停在很久以前的頁：直接收下來，跟列出來的中間會缺一段）
        val target = before - 1
        if (before > 1 && list.articles.none { it.index == target }) {
            list = pressList(target.toString() + Keys.ENTER, list) { p -> p.isListOf { it.any { a -> a.index == target } } }
        }
        collect(list)
        val oldest = if (found.isEmpty()) null else found.firstKey()
        if (oldest != null && oldest > 1 && found.size < list.articles.size / 2) {
            list = pressList(Keys.PAGE_UP, list) { p -> p.isListOf { it.any { a -> (a.index ?: Int.MAX_VALUE) < oldest } } }
            collect(list)
        }
        found.values.toList()
    }

    /**
     * 發文表單上的選項（App 的發文頁一進來叫）：走到 [board] 的列表按 Ctrl-P，等「種類：」那列（[Page.PostForm]）讀出分類，
     * 然後 Enter（不選）、Enter（空標題）取消掉（pttbbs `do_general`：標題空的就不發）。BePTT 也是這樣拿分類的。
     * 不能發文（「無法發文: …」「未達看板發文限制: …」的訊息）就按掉它、把原因丟出來。
     */
    suspend fun postOptions(board: String): PostOptions = navigate {
        val form = openPostForm(board)
        val titlePrompt = press(Keys.ENTER, form) { it is Page.PostForm && it.titleAsked }
        press(Keys.ENTER, titlePrompt) { it is Page.ArticleList }
        PostOptions(form.categories)
    }

    /**
     * 在 [board] 發一篇文章（pttbbs `do_general` → `vedit` → `write_file`）：
     * 列表按 Ctrl-P → 種類打分類的號碼（不選就只按 Enter）→ 標題 Enter（都是看到打對了才按，[answer]；
     * 選了分類的話標題欄先有「[分類] 」，接在它後面打）→ 進編輯器（確定是插入模式、關掉自動縮排）→
     * 板主設的發文範本清掉（[clearTemplate]）→ 打內文 →
     * Ctrl-X 等「確定要儲存檔案嗎？」答 s → 之後的提示照問題答：簽名檔答 [NewPost.signature]、匿名板的名稱答 r（用真名）、「確定[y/N]」答 y、
     * 任意鍵按 Enter，直到回到文章列表。不能發文時的訊息按掉、原因丟出來。
     */
    suspend fun post(board: String, post: NewPost): Page.ArticleList = navigate {
        val form = openPostForm(board)
        val category = post.category?.takeIf { it in form.categories.indices }?.let { (it + 1).toString() } ?: ""
        noRepeat()
        val titlePrompt = answer(category, form) { it is Page.PostForm && it.titleAsked }
        var page = answer(clean(post.title).trim(), titlePrompt, TITLE_LABEL, keepPrefill = true) { it is Page.Editor || it is Page.PressAnyKey }
        if (page is Page.PressAnyKey) failPost(page)
        page = typeBody(clearTemplate(editorReady(page as Page.Editor)), cleanBody(withFooter(post.body, post.footer)))
        page = press(Keys.ctrl('X'), page) { it is Page.SavePrompt }
        // 答了 s 之後 PTT 就存了：後面出錯也可能已經發出去，丟 PostUnconfirmedException，App 不給直接重試
        try {
            page = press("s" + Keys.ENTER, page) { it !is Page.SavePrompt }
            afterSave(page, ArrayList(), signature = post.signature)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotSavedException) {
            throw e
        } catch (e: Exception) {
            throw PostUnconfirmedException(e)
        }
    }

    /**
     * 回一篇文章到看板（pttbbs 列表的 `y` → `do_reply` → `do_generalboardreply` → `do_post_article`）。
     * 列表上游標移到序號 [index] 的那篇（[search] 有給的話是那次搜尋的結果裡的第幾筆）；[original] 是列表上的原文那一列，有給的話先對過、
     * 位移了就在附近找，找不到就不回（[moveTo]），免得回錯篇 → 按 `y` →「▲ 回應至 (F)看板 …」答 f（只回到看板，不寄給作者）→
     * 「採用原標題[Y/n]?」：[PostReply.title] 是 null 答 y，不然答 n、「新標題：」Ctrl-Y 清掉預填的再打 →
     * 「請問要引用原文嗎」答 [PostReply.quote]（這幾個都是看到打對了才按 Enter，[answer]）→ 編輯器打內文 → Ctrl-X、s → 簽名檔這些照 [post] 答完，回到列表。
     * 有引言時游標在引言第一行的行首（`vedit2`：不管有沒有引用，游標都從 (0,0) 開始）：內文打在引言上面、中間空一行（[above]）。
     *
     * 擋下來的情況：PTT 對 `y` 沒反應（不能在這個板發文，`CheckPostPerm`）、「無法回應至看板」（答 q）、「本板不開放回覆文章，要改回信給作者嗎」
     * （答 n）、已結案的文章（`vmsg` 按掉就是不回）、「無法發文」「未達看板發文限制」的訊息。
     * 存檔時「引言比例超過 80%」（`check_quote`）：還沒存，答 e 回編輯器再放棄（Ctrl-X、a），不替使用者強制寫入。
     * 答了 s 之後才出錯丟 [PostUnconfirmedException]（可能已經發出去了）。
     */
    suspend fun replyPost(
        board: String,
        index: Int,
        original: ArticleSummary?,
        reply: PostReply,
        search: ArticleSearch? = null,
    ): Page.ArticleList = navigate {
        val list = cursorOn(board, index, search, original)
        if (list.atCursor?.deleted == true) throw RefusedException("這篇文章已經被刪了", list.screen)
        val back: (Page) -> Boolean = { it is Page.ArticleList }
        noRepeat()
        var page = pressOrNothing("y", list) { it is Page.ReplyPrompt || it is Page.PressAnyKey }
            ?: throw UnexpectedScreenException("PTT 沒有反應：你在這個板不能發文（或這篇不能回）", list.screen)
        repeat(MAX_STEPS + 2) {
            page = when (val p = page) {
                is Page.ReplyPrompt -> when {
                    p.noReply -> {
                        dismissMessages(press("n" + Keys.ENTER, p) { it !is Page.ReplyPrompt }, back)
                        throw UnexpectedScreenException("這個板不開放回文", p.screen)
                    }
                    p.toBoard -> answer("f", p) { it.isReplyForm() || it is Page.PressAnyKey || it is Page.Editor }
                    else -> {
                        dismissMessages(press("q" + Keys.ENTER, p) { it !is Page.ReplyPrompt }, back)
                        throw UnexpectedScreenException("PTT 說無法回應至看板（你在這個板不能發文）", p.screen)
                    }
                }
                is Page.PressAnyKey -> {
                    val reason = dismissMessages(p, back).firstOrNull { it.isNotEmpty() }
                    throw UnexpectedScreenException(
                        when {
                            reason == null -> "PTT 沒有讓你回文"
                            // `vmsg("此篇文章已結案, 是否真的要回應?(y/N)")`：按 Enter 就是不回
                            reason.contains("是否真的要回應") -> "這篇文章已經結案了：App 不回，真的要回請到終端畫面"
                            else -> reason
                        },
                        p.screen,
                    )
                }
                is Page.ReplyForm -> when (p.step) {
                    Page.ReplyForm.Step.KEEP_TITLE ->
                        answer(if (reply.title == null) "y" else "n", p) { !it.isReplyStep(Page.ReplyForm.Step.KEEP_TITLE) }
                    Page.ReplyForm.Step.NEW_TITLE ->
                        answer(clean(reply.title.orEmpty()).trim(), p, NEW_TITLE_LABEL) { !it.isReplyStep(Page.ReplyForm.Step.NEW_TITLE) }
                    Page.ReplyForm.Step.QUOTE ->
                        answer(if (reply.quote) "y" else "n", p) { it is Page.Editor || it is Page.PressAnyKey }
                    // 正在印板規、標題：等下一個畫面
                    Page.ReplyForm.Step.OTHER -> settleFrom(p)
                }
                is Page.Editor -> return@navigate finishReply(p, reply)
                // 標題空的、標題不合（`content_check`）PTT 直接回列表
                is Page.ArticleList -> throw UnexpectedScreenException("PTT 沒有讓你回文（回到列表了）", p.screen)
                else -> settleFrom(p)
            }
        }
        throw UnexpectedScreenException("按了 ${MAX_STEPS + 2} 次還沒進編輯器", page.screen)
    }

    private fun Page.isReplyForm(): Boolean = this is Page.ReplyForm && step != Page.ReplyForm.Step.OTHER

    private fun Page.isReplyStep(step: Page.ReplyForm.Step): Boolean = this is Page.ReplyForm && this.step == step

    /**
     * 回文的編輯器裡打內文、存檔（[replyPost] 的後半）：插入模式、不自動縮排，打 [PostReply.body]（有引言的話打在引言上面、中間空一行，[above]）→
     * [PostReply.footer]（沒引言就接在內文後面；有引言就 Ctrl-T 到檔案最後一行、Ctrl-E 到行尾，Enter 一下再打）→ Ctrl-X、s →
     * 引言太多（[Page.QuoteRatioPrompt]）就 e 回編輯器、放棄、把原因丟出來 → 其他的提示照 [afterSave] 答完，回到列表。
     */
    private suspend fun finishReply(editor: Page.Editor, reply: PostReply): Page.ArticleList {
        var page: Page = if (reply.quote) {
            val body = cleanBody(reply.body)
            val typed = typeBody(editorReady(editor), above(body, blankRows = 1))
            val footer = cleanBody(reply.footer)
            // 引言在游標下面：到檔案最後一行的行尾（Ctrl-T、Ctrl-E）。引言每一列都帶換行（`do_quote`），
            // 最後一行本來就是空的，Enter 一下就空出一行
            if (footer.isEmpty()) typed else typeBody(typed, Keys.ctrl('T') + Keys.ctrl('E') + Keys.ENTER + footer)
        } else {
            typeBody(editorReady(editor), cleanBody(withFooter(reply.body, reply.footer)))
        }
        page = press(Keys.ctrl('X'), page) { it is Page.SavePrompt }
        // 答了 s 之後 PTT 就可能存了：後面出錯丟 PostUnconfirmedException，App 不給直接重試
        try {
            page = press("s" + Keys.ENTER, page) { it !is Page.SavePrompt }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw PostUnconfirmedException(e)
        }
        if (page is Page.QuoteRatioPrompt) {
            // 還沒存（`check_quote` 在寫檔之前）：回編輯器、放棄，PTT 不會留下文章
            val back = press("e" + Keys.ENTER, page) { it is Page.Editor } as Page.Editor
            abortEditor(back)
            throw UnexpectedScreenException("引言太多：PTT 規定引言不能超過八成，沒有發出去。多寫一點，或不要引用原文", page.screen)
        }
        try {
            return afterSave(page, ArrayList(), signature = reply.signature)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotSavedException) {
            throw e
        } catch (e: Exception) {
            throw PostUnconfirmedException(e)
        }
    }


    /**
     * 把 [board] 加進我的最愛（pttbbs `choose_board_add_favorite`）：走到我的最愛按 `a`，
     * 等「請輸入欲加入的看板名稱」，打板名 Enter。已經在裡面就不加，回 false；加進去之後回 true。
     * 有沒有在裡面看整份（[readFavorites]，超過一頁才翻）：已經有的再加一次 PTT 什麼都不說，只把游標移過去，看起來跟加好了一樣。
     * 板名要完全對得上（`CompleteBoard` 只收存在的板名，對不上就什麼都不加）：加完列表上看不到那個板就丟例外。
     * 「你的最愛太多了啦 真花心」這種訊息按掉、原因丟出來。
     */
    suspend fun addFavorite(board: String): Boolean = navigate {
        if (readFavorites(goToFavorites()).any { it.name.equals(board, ignoreCase = true) }) return@navigate false
        val favorites = goToFavorites()
        noRepeat()
        val prompt = press("a", favorites) { it is Page.BoardNamePrompt && it.adding }
        val page = answer(board, prompt) { it is Page.Favorites || it is Page.PressAnyKey }
        if (page is Page.PressAnyKey) {
            val message = anyKeyMessage(page.screen)
            press(Keys.ENTER, page) { it is Page.Favorites }
            throw UnexpectedScreenException(message.ifEmpty { "PTT 不讓加進我的最愛" }, page.screen)
        }
        val list = page as Page.Favorites
        if (list.boards.none { it.name.equals(board, ignoreCase = true) }) {
            throw UnexpectedScreenException("PTT 沒有把 $board 加進我的最愛（可能沒有這個看板）", list.screen)
        }
        true
    }

    /**
     * 找看板（App 的「搜尋看板」，照 BePTT：英文找板名、中文找標題）。
     * - [query] 是板名的字（英數、底線、減號）：在我的最愛按 `s`，打這幾個字再按空白鍵，PTT 列出所有這樣開頭的板名
     *   （pttbbs `CompleteBoard`，**真機確認**）。一頁列不完時 PTT 最後一格印「...」、再按空白鍵也不翻頁（真機），
     *   結果的 [BoardSearchResult.truncated] 為 true，請使用者多打幾個字；最下面若出現「按空白鍵可列出更多項目」才按空白鍵翻，最多 [MAX_COMPLETION_PAGES] 頁。
     *   列完把打的字用 Backspace 刪掉再 Enter（空的就是取消），回到我的最愛。結果只有板名，沒有分類與標題。
     * - 其他字：按 `y` 列出全部看板，`/` 打關鍵字 Enter，PTT 只留標題有這個關鍵字的板（`board_cmd_search_keyword`），
     *   一頁 20 個，最多翻 [MAX_BOARD_PAGES] 頁；找不到時 PTT 說「沒有任何看板標題有此關鍵字」，按掉。
     *   最後按左鍵取消關鍵字（`board_cmd_quit`：有關鍵字時第一下只清掉關鍵字）、再按 `y` 回到我的最愛。
     * PTT 打字的那一下沒反應（沒有板名以這個字開頭時 PTT 不收那個字）就當成沒有結果。
     */
    suspend fun searchBoards(query: String): BoardSearchResult = navigate {
        val q = query.trim()
        if (q.isEmpty()) return@navigate BoardSearchResult(emptyList())
        if (BOARD_NAME_CHARS.matches(q)) completeBoardNames(q) else BoardSearchResult(boardsByKeyword(q))
    }

    private suspend fun completeBoardNames(prefix: String): BoardSearchResult {
        val favorites = goToFavorites()
        val prompt = press("s", favorites) { it is Page.BoardNamePrompt && !it.adding } as Page.BoardNamePrompt
        val names = LinkedHashSet<String>()
        var truncated = false
        var page: Page.BoardNamePrompt = prompt
        try {
            page = press(prefix + " ", prompt) { it is Page.BoardNamePrompt && it.candidates != null } as Page.BoardNamePrompt
            rerunIfBall()
            repeat(MAX_COMPLETION_PAGES) {
                names += page.candidates.orEmpty()
                truncated = page.truncated
                if (!page.more) return@repeat
                page = press(" ", page) { it is Page.BoardNamePrompt && it.candidates != null } as Page.BoardNamePrompt
            }
        } catch (e: UnexpectedScreenException) {
            // 打的字 PTT 不收（沒有板名這樣開頭）、或清單翻不動：下面照樣取消，回空的
            page = (awaitQuiet() as? Page.BoardNamePrompt) ?: throw e
        }
        // 把打的字刪掉（可能被自動補成更長的共同前綴）再 Enter：空的就是取消，回到列表
        press(Keys.BACKSPACE.repeat(page.typed.length) + Keys.ENTER, page) { it is Page.Favorites }
        val boards = names.filter { it.startsWith(prefix, ignoreCase = true) }.map { Board(index = 0, name = it, category = "", title = "") }
        return BoardSearchResult(boards, truncated)
    }

    private suspend fun boardsByKeyword(keyword: String): List<Board> {
        var favorites = goToFavorites()
        val all = press("y", favorites) { it is Page.Favorites && it.allBoards } as Page.Favorites
        val prompt = press("/", all) { it is Page.BoardKeywordPrompt }
        var page = press(clean(keyword) + Keys.ENTER, prompt) { (it is Page.Favorites && it.allBoards) || it is Page.PressAnyKey }
        rerunIfBall()
        if (page is Page.PressAnyKey) {
            // 「沒有任何看板標題有此關鍵字」（`board_reload_and_check_empty`，按掉就清掉關鍵字、列回全部）
            val message = anyKeyMessage(page.screen)
            val back = press(Keys.ENTER, page) { it is Page.Favorites }
            press("y", back) { it is Page.Favorites && !it.allBoards }
            if (message.contains("沒有任何看板")) return emptyList()
            throw UnexpectedScreenException(message.ifEmpty { "找看板的畫面跟預期的不一樣" }, page.screen)
        }
        val (boards, list) = readBoardPages(page as Page.Favorites, MAX_BOARD_PAGES)
        // 左鍵清掉關鍵字（列回全部看板）、y 回到我的最愛
        favorites = press(Keys.LEFT, list) { it is Page.Favorites && it.allBoards } as Page.Favorites
        press("y", favorites) { it is Page.Favorites && !it.allBoards }
        return boards.filter { !it.isFolder }.distinctBy { it.name }
    }

    /**
     * 從 [first]（看板列表的某一頁）按 PgDn 一頁一頁讀到最後一頁，最多 [maxPages] 頁。回傳讀到的看板（照序號、不重複）與最後停在的畫面。
     * 這一頁沒填滿（最後一列是空的）就是最後一頁，不按；填滿的話按了之後第一個序號沒有變大
     * （最後一頁：游標移到最後一筆、或繞回第 1 頁，pttbbs `board_cmd_pgdn`）也是最後一頁。
     */
    private suspend fun readBoardPages(first: Page.Favorites, maxPages: Int): Pair<List<Board>, Page.Favorites> {
        val found = LinkedHashMap<Int, Board>()
        var page = first
        var end = first
        for (i in 1..maxPages) {
            page.boards.forEach { found.putIfAbsent(it.index, it) }
            val last = page.boards.lastOrNull()?.index ?: break
            if (!page.full() || i == maxPages) break
            val next = press(Keys.PAGE_DOWN, page) { it is Page.Favorites } as Page.Favorites
            end = next
            if ((next.boards.firstOrNull()?.index ?: 0) <= last) break
            page = next
        }
        return found.values.sortedBy { it.index } to end
    }

    /** 看板列表這一頁第一列的序號（分隔線也有序號，`brdlist_separator`）；讀不出來是 null。 */
    private fun Page.Favorites.firstNumber(): Int? = screen.text(BOARD_LIST_FIRST_ROW, 0, 7).filter(Char::isDigit).toIntOrNull()

    /** 看板列表這一頁填滿了（最後一列不是空的）：後面可能還有。不能數看板：分隔線不算看板。 */
    private fun Page.Favorites.full(): Boolean = screen.lines[screen.rows - 2].isNotBlank()

    /**
     * 推文（pttbbs `comment`）：在 [board] 的 [article] 裡按 `X`，
     * 「您覺得這篇文章 1.值得推薦 2.給它噓聲 3.只加→註解」答 [type] 的號碼（作者本人、或 90 秒內推過的 PTT 不問，直接用 →），
     * 等「推 代號:」打 [text]，「確定[y/N]:」答 y。推完 PTT 回到文章或列表；要看到新推文請再 [reloadArticle]。
     * 不給推（「未達看板發文限制」「本板禁止快速連續推文，請再等 N 秒」…）的訊息按掉、原因丟出來。
     * 字與 y 都是看到打對了才按 Enter（[fill]、[answer]）：剛好收到水球、被吃掉一個字時不會推出少字的、也不會默默沒推。
     * [text] 太長 PTT 把放不下的字丟掉、不說（`getdata` 的長度，[pushMaxBytes]）：
     * 輸入框沒有全部收下就 Ctrl-C 清掉、不推，丟 [PushTooLongException]（照 PTT 問的「推 代號:」算出這個板的上限，[pushRoom]）。
     */
    suspend fun push(
        board: String,
        article: ArticleRef,
        type: PushType,
        text: String,
        search: ArticleSearch? = null,
        row: ArticleSummary? = null,
    ): Unit = navigate {
        val view = goToArticle(board, article, search, row)
        noRepeat()
        var page = press("X", view) { it is Page.PushPrompt || it is Page.CommentPrompt || it is Page.PressAnyKey || isForcedPushQuestion(it.screen) }
        if (isForcedPushQuestion(page.screen)) {
            // 板主在禁止推文的板：PTT 問要不要以管理身份強制推文。不替使用者用管理身份推，答預設的不要（Enter），PTT 回到文章
            press(Keys.ENTER, page) { it is Page.ArticleView || it is Page.ArticleList }
            throw RefusedException("此板目前禁止推文；要以管理身份強制推文請到終端畫面", page.screen)
        }
        if (page is Page.PressAnyKey) failWith(page, "PTT 不讓推文")
        if (page is Page.PushPrompt) {
            // 板上不給噓（pttbbs `BRD_NO_DOWNVOTE`）：選單沒有「2.給它噓聲」，答 2 PTT 會默默換成 →。
            // 這個選單取消不了（`vkey` 讀一個鍵，不是數字就當成預設的推），所以答 1 進到輸入框、再 Ctrl-C 清掉，什麼都不推
            if (type == PushType.BOO && !page.screen.lines.last().contains("給它噓聲")) {
                val input = press("1", page) { it is Page.CommentPrompt || it is Page.PressAnyKey }
                if (input is Page.PressAnyKey) failWith(input, "PTT 不讓推文")
                press(Keys.ctrl('C'), input) { it is Page.ArticleView || it is Page.ArticleList }
                throw RefusedException("這個板不能噓，只能推或 →", page.screen)
            }
            page = press((type.ordinal + 1).toString(), page) { it is Page.CommentPrompt || it is Page.PressAnyKey }
            if (page is Page.PressAnyKey) failWith(page, "PTT 不讓推文")
        }
        // 照 PTT 會畫回來的字比：編不成 Big5-UAO 的字送出去就換了
        val content = Big5Uao.decode(Big5Uao.encode(clean(text).trim()))
        require(content.isNotEmpty()) { "推文沒有內容" }
        val prompt = page.screen.lines.last().trimEnd()
        val typed = fill(content, page, label = prompt)
        if (typed.garbled || typed.text.isNullOrEmpty()) failGarbled()
        if (typed.cut) {
            press(Keys.ctrl('C'), typed.page) { it is Page.ArticleView || it is Page.ArticleList }
            throw PushTooLongException(pushRoom(prompt, Big5Uao.encode(typed.text).size), typed.page.screen)
        }
        page = press(Keys.ENTER, typed.page) { it is Page.ConfirmPrompt || it is Page.PressAnyKey }
        if (page is Page.PressAnyKey) failWith(page, "PTT 不讓推文")
        page = answer("y", page, last = true) { it !is Page.ConfirmPrompt }
        if (page is Page.PressAnyKey) failWith(page, "推文沒有送出")
        if (page !is Page.ArticleView && page !is Page.ArticleList) {
            throw UnexpectedScreenException("推文之後停在認不出來的畫面", page.screen)
        }
    }

    /**
     * 板主在禁止推文的板按 `X`：最下面一列「此板目前禁止推文，要以管理身份強制推文嗎？ [y/N]: 」
     * （pttbbs `comment` 的 `BRD_NO_COMMENTS`：板主、小組長、群組長才問，一般人是「抱歉, 禁止推文」）。
     */
    private fun isForcedPushQuestion(screen: Screen): Boolean = screen.lines.last().contains("要以管理身份強制")

    /**
     * 刪掉自己的文章（pttbbs `del_post`）：列表上游標移到序號 [index] 的那篇按 `d`，
     * 等「請確定刪除(Y/N)?[N]」（[Page.DeletePrompt]）答 y，列表上那篇的作者變成「-」、標題「(本文已被刪除) [代號]」。
     * 看板上的人少的時候 PTT 不留那一列（pttbbs `SAFE_ARTICLE_DELETE_NUSER`）：那篇直接不見、後面的序號往前移一號，原序號換成別篇或沒了。
     * 真機答 y 之後是「請按任意鍵繼續」（同一張表單印「已刪除文章。」，或疊在列表上）：按掉它，看那篇是不是真的刪了
     * （變成「-」、或不見了），刪了就算成功、沒刪掉就丟例外；沒有任意鍵、直接回到列表的也一樣看。記著的列表序號可能都位移了：併列表時 [updatedWith] 會對出來。
     * 不是自己的文章、或這個板不給刪時 PTT 一個字都不回（`DONOTHING`）：等 [SHORT_TIMEOUT_MS] 沒反應就丟例外。
     * [search] 有給的話 [index] 是那次搜尋結果裡的第幾筆（[cursorInBoard]）。
     */
    suspend fun deleteArticle(board: String, index: Int, search: ArticleSearch? = null, row: ArticleSummary? = null): Page.ArticleList = navigate {
        val list = cursorInBoard(board, index, search, row)
        val at = list.cursor ?: index
        val target = list.articles.firstOrNull { it.index == at }
        noRepeat()
        val prompt = pressOrNothing("d", list) { it is Page.DeletePrompt || it is Page.PressAnyKey }
            ?: throw UnexpectedScreenException("PTT 沒有反應：只能刪自己的文章，有些板也不給自刪", list.screen)
        if (prompt is Page.PressAnyKey) failWith(prompt, "PTT 不讓刪")
        val after = answer("y", prompt, last = true) { it is Page.ArticleList || it is Page.PressAnyKey }
        val message = if (after is Page.PressAnyKey) noticeAboveAnyKey(after.screen) else ""
        val back = (if (after is Page.PressAnyKey) unconfirmed { press(Keys.ENTER, after) { it is Page.ArticleList } } else after) as Page.ArticleList
        val now = back.articles.firstOrNull { it.index == at }
        // 留著那列是「-」；沒留的話那個序號換成了別篇、或是最後一篇就沒了
        val removed = target != null && (now == null || (!now.deleted && !now.isSameArticle(target)))
        if (now?.deleted != true && !removed) {
            throw UnexpectedScreenException(message.ifEmpty { "文章沒有刪掉" }, after.screen)
        }
        back
    }

    /**
     * 疊在列表上面的「請按任意鍵繼續」（`pressanykey`，列表上半沒清掉）上的訊息：最下面那列上面、最後一列有字的。
     * 真機（刪文）：第 13 列起清掉、第 14 列「正在刪除文章: [測試] …」；整個畫面的表單是第 4 列「已刪除文章。」。（[anyKeyMessage] 拿第 1 列起第一段字，這種畫面拿到的會是列表。）
     */
    private fun noticeAboveAnyKey(screen: Screen): String {
        val bottom = screen.lines.last().trim()
        if (bottom.startsWith("◆")) return anyKeyMessage(screen)
        return screen.lines.dropLast(1).lastOrNull { it.isNotBlank() }?.trim() ?: anyKeyMessage(screen)
    }

    /**
     * 改自己文章的標題（pttbbs `edit_title`）：游標移到那篇按 `T`，第 22 列「標題：舊標題」，
     * Ctrl-Y 把舊的清掉、打 [title]，看到打對了才 Enter（[answer]），「確定(Y/N)?[n]」答 y。
     * 要扣稿費的（「修改此標題需扣除全部稿費」）答 n、原因丟出來，不代使用者花錢。不給改的 PTT 沒反應或說「無法修改標題: …」。
     * [search] 有給的話 [index] 是那次搜尋結果裡的第幾筆（[cursorInBoard]）。
     */
    suspend fun editTitle(board: String, index: Int, title: String, search: ArticleSearch? = null, row: ArticleSummary? = null): Page.ArticleList = navigate {
        val list = cursorInBoard(board, index, search, row)
        noRepeat()
        val prompt = pressOrNothing("T", list) { it is Page.TitlePrompt || it is Page.PressAnyKey }
            ?: throw UnexpectedScreenException("PTT 沒有反應：只能改自己文章的標題", list.screen)
        if (prompt is Page.PressAnyKey) failWith(prompt, "PTT 不讓改標題")
        val confirm = answer(clean(title).trim(), prompt, TITLE_LABEL) {
            it is Page.ConfirmPrompt || it is Page.ArticleList || it is Page.PressAnyKey
        }
        when (confirm) {
            // 標題沒變：PTT 不問，直接重畫
            is Page.ArticleList -> return@navigate confirm
            is Page.PressAnyKey -> failWith(confirm, "PTT 不讓改標題")
            is Page.ConfirmPrompt -> if (confirm.text.contains("稿費")) {
                press("n" + Keys.ENTER, confirm) { it !is Page.ConfirmPrompt }
                throw UnexpectedScreenException(confirm.text.substringBefore("，確定").ifEmpty { "改這個標題要扣稿費" }, confirm.screen)
            }
            else -> Unit
        }
        val after = answer("y", confirm, last = true) { it is Page.ArticleList || it is Page.PressAnyKey }
        if (after is Page.PressAnyKey) failWith(after, "標題沒有改成")
        after as Page.ArticleList
    }

    /**
     * 改自己文章的內文（pttbbs `edit_post`→`vedit2`）。
     * [oldBody] 是文章現在的本文（[ArticleText.editableBody]：標頭與分隔線之後、「--」簽名檔之前那些列，App 整篇讀完才有），
     * [afterBody] 是本文後面緊接著的那列（[ArticleText.lineAfterBody]；null 是本文後面沒有東西了），[newBody] 是改好的。
     * 做法：列表上游標移到那篇按 `E` 進編輯器（檔案是標頭三列、空一列、本文、「--」、「※ 發信站」…），
     * 在前 23 列裡找到 [oldBody] 第一列是檔案的第幾行（找不到就當第 5 行），游標往下移到那裡，Ctrl-Y 一行一行刪掉舊本文
     * （太長的一行在編輯器裡是好幾行，[editorRows]），確認游標那一列已經是 [afterBody] 才在它上面打新本文（[above]），然後 Ctrl-X、s 存檔。
     * 按 Ctrl-X 存檔之前哪一步對不上，就 Ctrl-X、a 放棄（PTT 不會動到原文），把原因丟出來：終端回到列表，可以再試一次。
     * 原文裡的顏色會不見（App 看到的是純文字）；太長的一行存檔後會被編輯器切成幾行。
     * 本文沒改（[newBody] 跟 [oldBody] 一樣）就不碰它，顏色留著。
     *
     * [replies] 是要插在推文下面的回應（[insertReplies]）：本文弄完之後才插，只插入、不刪任何一列。
     * [search] 有給的話 [index] 是那次搜尋結果裡的第幾筆（[cursorInBoard]）。
     */
    suspend fun editArticle(
        board: String,
        index: Int,
        oldBody: List<String>,
        afterBody: String?,
        newBody: String,
        replies: List<PushReply> = emptyList(),
        search: ArticleSearch? = null,
        row: ArticleSummary? = null,
    ): Page.ArticleList = navigate {
        val list = cursorInBoard(board, index, search, row)
        noRepeat()
        var editor = pressOrNothing("E", list) { it is Page.Editor || it is Page.PressAnyKey }
            ?: throw UnexpectedScreenException("PTT 沒有反應：只能編輯自己的文章", list.screen)
        if (editor is Page.PressAnyKey) failWith(editor, "PTT 不讓編輯")
        try {
            editor = editorReady(editor as Page.Editor)
            if (newBody.lines() != oldBody) editor = replaceBody(editor, oldBody, afterBody, newBody)
            if (replies.isNotEmpty()) editor = insertReplies(editor, replies)
        } catch (e: UnexpectedScreenException) {
            // 還在編輯器裡：放棄，不存（放棄不了就留在編輯器，App 會給「放棄編輯」）
            runCatching { (awaitQuiet() as? Page.Editor)?.let { abortEditor(it) } }.onFailure { if (it is CancellationException) throw it }
            throw e
        }
        var page: Page = press(Keys.ctrl('X'), editor) { it is Page.SavePrompt }
        page = press("s" + Keys.ENTER, page) { it !is Page.SavePrompt }
        val messages = ArrayList<String>()
        page = afterSave(page, messages)
        messages.firstOrNull { it.contains("無法寫入") || it.contains("修改過") }?.let {
            throw UnexpectedScreenException(it, page.screen)
        }
        page
    }

    /** 編輯器裡（游標在第 1 行）把本文 [oldBody] 換成 [newBody]；做完游標停在新本文的最後一列（新本文是空的就停在 [afterBody]）。對不上就丟例外（由 [editArticle] 放棄）。 */
    private suspend fun replaceBody(from: Page.Editor, oldBody: List<String>, afterBody: String?, newBody: String): Page.Editor {
        var editor = from
        val rows = editor.screen.lines.dropLast(1).map { it.trimEnd() }
        val first = oldBody.firstOrNull()?.trimEnd()
        // 本文從檔案第幾行開始：畫面上（檔案前 23 行）跟本文第一列一樣的那列；本文是空的或找不到就看第 4 行是不是空的（標頭後空一行）
        val bodyRow = rows.withIndex().firstOrNull { (row, text) -> row >= HEADER_LINES && first != null && text == first }?.index
            ?: if (rows.getOrNull(HEADER_LINES).isNullOrBlank()) HEADER_LINES + 1 else HEADER_LINES
        if (bodyRow > 0) {
            editor = press(Keys.DOWN.repeat(bodyRow), editor) { it is Page.Editor && it.line == bodyRow + 1 } as Page.Editor
        }
        // 刪完游標那一列該是本文後面的那列；後面沒有東西的話，游標以下全空
        fun bodyIsGone(page: Page): Boolean = page is Page.Editor && page.line == bodyRow + 1 && page.screen.lines.drop(bodyRow).dropLast(1).let { left ->
            if (afterBody != null) editorRowIsAfterBody(left.first(), afterBody) else left.all(::isEmptyEditorRow)
        }
        if (oldBody.isNotEmpty()) {
            send(Keys.ctrl('Y').repeat(oldBody.sumOf(::editorRows)))
            var page = awaitQuiet(quietMs = BODY_QUIET_MS, after = editor.screen)
            // 安靜了還不是：可能是網路頓了一下，再等一會兒
            if (!bodyIsGone(page)) {
                page = try {
                    awaitPage(SHORT_TIMEOUT_MS, quietMs = BODY_QUIET_MS, predicate = ::bodyIsGone)
                } catch (_: UnexpectedScreenException) {
                    awaitQuiet()
                }
            }
            editor = page as? Page.Editor ?: throw UnexpectedScreenException("刪舊內文的時候離開了編輯器", page.screen)
        }
        if (!bodyIsGone(editor)) {
            val row = editor.screen.lines[editor.screen.cursorRow.coerceIn(0, editor.screen.lines.size - 2)].trim()
            throw UnexpectedScreenException("編輯器裡的內容跟 App 看到的對不上，沒有存檔（游標停在「${row.take(20)}」）", editor.screen)
        }
        return typeBody(editor, above(cleanBody(newBody)))
    }

    /**
     * 編輯器裡把 [replies] 一則一則插在它的推文下面（pttbbs `edit.c`）。只插入、不刪。
     * 1. Ctrl-T 到檔尾（`edit_cmd_eof`），狀態列的「行」就是檔案總共幾行
     * 2. 由下往上做（先插下面的，上面的行號不會被推走）。每一則：Esc-L（`prompt_goto_line`，第 22 列「跳至第幾行:」）跳到
     *    「總行數－[PushReply.fromEnd]」，游標在行首、那一行在畫面中間（`goto_line`→`edit_window_adjust_middle`）
     * 3. 那則推文該在游標那一列；進編輯器之前有人又推了文、或檔尾多一列空的，它會差幾列：在整個畫面找長得一樣的列
     *    （[editorRowShows]），挑離游標最近的。找不到就放棄
     * 4. 游標移到它的下一行行首（看狀態列的「行:欄」確認），在它上面打回應（[above]）：回應插在推文與下一列之間。
     *    推文是檔案最後一行（下面沒有行）就到行尾（Ctrl-E）先 Enter 再打
     * 哪一步對不上就丟例外（由 [editArticle] 放棄）。
     */
    private suspend fun insertReplies(from: Page.Editor, replies: List<PushReply>): Page.Editor {
        var editor = from
        editor = press(Keys.ctrl('T'), editor) { it is Page.Editor && it.line > from.line } as Page.Editor
        val total = editor.line
        for (reply in replies.sortedBy { it.fromEnd }) {
            val text = cleanBody(reply.text)
            if (text.isBlank()) continue
            val guess = (total - reply.fromEnd).coerceIn(1, total)
            val prompt = press(Keys.ESC + "L", editor) { page -> page.screen.lines.any { it.contains(GOTO_LINE_PROMPT) } }
            editor = press("$guess" + Keys.ENTER, prompt) { page ->
                page is Page.Editor && page.line == guess && page.screen.lines.none { it.contains(GOTO_LINE_PROMPT) }
            } as Page.Editor
            val cursor = editor.screen.cursorRow
            val row = editor.screen.lines.indices.toList().dropLast(1)
                .filter { editorRowShows(editor.screen.lines[it], reply.push) }
                .minByOrNull { abs(it - cursor) }
                ?: throw UnexpectedScreenException("在編輯器裡找不到「${reply.push.trim().take(20)}」這則推文，沒有存檔", editor.screen)
            val pushLine = guess + row - cursor
            if (pushLine >= total) {
                // 下面沒有行了：到那一行的行尾，先換行再打
                val at = editor
                if (pushLine != at.line) {
                    val move = if (pushLine > at.line) Keys.DOWN.repeat(pushLine - at.line) else Keys.UP.repeat(at.line - pushLine)
                    editor = press(move, at) { it is Page.Editor && it.line == pushLine } as Page.Editor
                }
                editor = typeBody(editor, Keys.ctrl('E') + Keys.ENTER + text)
            } else {
                val at = editor
                val target = pushLine + 1
                if (target != at.line) {
                    val move = if (target > at.line) Keys.DOWN.repeat(target - at.line) else Keys.UP.repeat(at.line - target)
                    editor = press(move, at) { it is Page.Editor && it.line == target && it.column == 1 } as Page.Editor
                }
                editor = typeBody(editor, above(text))
            }
        }
        return editor
    }

    /** 編輯器開起來是插入模式、不自動縮排（pttbbs 預設）；不是的話切過去（Ctrl-O 插入／取代、Esc-I 自動縮排），不然打出來的字會歪。 */
    private suspend fun editorReady(editor: Page.Editor): Page.Editor {
        var page = editor
        if (!page.insertMode) page = press(Keys.ctrl('O'), page) { it is Page.Editor && it.insertMode } as Page.Editor
        if (page.indentMode) page = press(Keys.ESC + "I", page) { it is Page.Editor && !it.indentMode } as Page.Editor
        return page
    }

    /**
     * 發新文章時編輯器裡已經有東西：那是板主設的發文範本（pttbbs `do_general` 把那個分類的 `postsample` 複製進來），清掉它，
     * 不然會跟著內文一起貼出去。游標在第 1 行，Ctrl-Y（`delete_line`）一次送 [TEMPLATE_ROWS] 個：刪到只剩一行時是把那行清空，多按沒事。
     * 畫面上（最下面的狀態列以外）還有字就再送一輪；[TEMPLATE_ROUNDS] 輪還清不完就 Ctrl-X、a 放棄，丟例外。
     * 只看畫面有沒有字：範本尾巴的空行超出這幾輪刪的範圍會留著。
     * 空的編輯器不是整片空白：檔案結尾之後的每一列畫一個「~」（pttbbs `edit.c` 的 `display_buffer`），那些列也算空的（[editorIsEmpty]）。
     */
    private suspend fun clearTemplate(from: Page.Editor): Page.Editor {
        var editor = from
        repeat(TEMPLATE_ROUNDS) {
            if (editorIsEmpty(editor)) return editor
            send(Keys.ctrl('Y').repeat(TEMPLATE_ROWS))
            val page = awaitQuiet(quietMs = BODY_QUIET_MS, after = editor.screen)
            editor = page as? Page.Editor ?: throw UnexpectedScreenException("清發文範本的時候離開了編輯器", page.screen)
        }
        if (editorIsEmpty(editor)) return editor
        val screen = editor.screen
        runCatching { abortEditor(editor) }.onFailure { if (it is CancellationException) throw it }
        throw UnexpectedScreenException("這個板的發文範本清不掉，沒有發文", screen)
    }

    /** 編輯器裡沒有內容：狀態列以外的每一列不是空白就是只有一個「~」（檔案結尾之後的列）。 */
    private fun editorIsEmpty(editor: Page.Editor): Boolean =
        editor.screen.lines.dropLast(1).all(::isEmptyEditorRow)

    private fun isEmptyEditorRow(row: String): Boolean = row.isBlank() || row.trimEnd() == "~"

    /**
     * 在編輯器裡一次送出 [text]（空的就不送），等編輯器把字畫完：內文長的話回應會分好幾段來，安靜 [BODY_QUIET_MS] 才算畫完。
     * 畫完不是編輯器就丟例外。
     */
    private suspend fun typeBody(editor: Page.Editor, text: String): Page.Editor {
        if (text.isEmpty()) return editor
        send(text)
        val page = awaitQuiet(quietMs = BODY_QUIET_MS, after = editor.screen)
        if (page !is Page.Editor) throw UnexpectedScreenException("打內文的時候離開了編輯器", page.screen)
        return page
    }

    /**
     * 游標在一列的行首時，把 [text]（已經換成按鍵，空的就不打）打在那一列的上面、中間空 [blankRows] 列：先 Enter 空出要用的列，
     * 游標移上去再打，打完停在 [text] 的最後。不直接在那一列前面打：編輯器一行滿 511 byte 就切，看的是整行，
     * 切的是最後一個空白（pttbbs `edit.c` 的 `insert_dchar`、`raw_insert_char`）——打一段長的，下面那則推文、「※ 引述」就被切碎了。
     */
    private fun above(text: String, blankRows: Int = 0): String =
        if (text.isEmpty()) "" else Keys.ENTER.repeat(blankRows + 1) + Keys.UP.repeat(blankRows + 1) + text

    /** 多行的內文換成編輯器的按鍵：每一列拿掉控制字元（[clean]），列之間按 Enter。 */
    private fun cleanBody(body: String): String = body.lines().joinToString(Keys.ENTER) { clean(it) }

    /** 內文後面空一行接 [footer]（空的就不加；內文是空的就只有 [footer]）。 */
    private fun withFooter(body: String, footer: String): String = when {
        footer.isEmpty() -> body
        body.isBlank() -> footer
        else -> body.trimEnd() + "\n\n" + footer
    }

    /** 編輯器裡放棄：Ctrl-X、a（「文章 沒有 存入」），等回到列表。 */
    private suspend fun abortEditor(editor: Page.Editor) {
        val prompt = press(Keys.ctrl('X'), editor) { it is Page.SavePrompt }
        val page = press("a" + Keys.ENTER, prompt) { it !is Page.SavePrompt }
        afterSave(page, ArrayList())
    }

    /**
     * 存檔（或放棄）之後把提示答完、回到文章列表：簽名檔答 [signature]、匿名板的名稱答 r、「確定[y/N]」答 y、任意鍵按 Enter
     * （訊息收進 [messages]）；過場畫面等它變。
     */
    private suspend fun afterSave(from: Page, messages: MutableList<String>, signature: Char = '0'): Page.ArticleList {
        var page = from
        repeat(MAX_STEPS) {
            page = when (val p = page) {
                is Page.ArticleList -> return p
                is Page.SignaturePrompt -> press(signature + Keys.ENTER, p) { it !is Page.SignaturePrompt }
                is Page.AnonymousPrompt -> press("r" + Keys.ENTER, p) { it !is Page.AnonymousPrompt }
                is Page.ConfirmPrompt -> answer("y", p) { it !is Page.ConfirmPrompt }
                is Page.PressAnyKey -> {
                    messages += anyKeyMessage(p.screen)
                    press(Keys.ENTER, p) { it !is Page.PressAnyKey }
                }
                // 存檔被內容檢查擋下（pttbbs `content_check_saved`：整頁「內容檢查 / 未送出」、任意鍵，然後回到編輯器讓人改）：
                // 沒有存。放棄（Ctrl-X、a）回到列表，把 PTT 說的原因丟出來
                is Page.Editor -> {
                    val reason = messages.lastOrNull { it.isNotEmpty() }
                    abortEditor(p)
                    throw NotSavedException("PTT 沒有收下" + (reason?.let { "：$it" } ?: "，回到了編輯器") + "（沒有發出去）", p.screen)
                }
                // 過場（「文章 沒有 存入」之類的訊息、pttbbs 存檔前 sleep 一秒、「正在檢查檔案是否被修改過」）：等它變，不亂按
                else -> if (withTimeoutOrNull(NUDGE_MS * 2) { nextScreen(p.screen) } == null) {
                    throw UnexpectedScreenException("存檔之後停在認不出來的畫面", p.screen)
                } else {
                    awaitQuiet()
                }
            }
        }
        throw UnexpectedScreenException("存檔之後按了 $MAX_STEPS 次還沒回到文章列表", page.screen)
    }

    /**
     * 走到 [board] 的整個列表（[search] 有給的話是那次搜尋的結果）、游標移到序號 [index] 的那篇，要是 [row] 那篇才算（[moveTo]）。
     * 在文章裡先退回列表。
     */
    private suspend fun cursorOn(board: String, index: Int, search: ArticleSearch?, row: ArticleSummary?): Page.ArticleList {
        (awaitQuiet() as? Page.ArticleView)?.let { press(Keys.LEFT, it) { p -> p is Page.ArticleList } }
        val list = goToList(board, search) ?: throw RefusedException(NO_RESULTS, _screens.value)
        return moveTo(list, index, row)
    }

    /**
     * 走到 [board] 的**整個列表**、游標移到要改／刪的那篇。[search] 是 null 的話 [index] 就是看板的序號（[cursorOn]）。
     * 有 [search] 的話 [index] 是搜尋結果裡的第幾筆，而 pttbbs 在搜尋模式不給編輯、改標題、刪文（`edit_post`、`edit_title`、`del_post`
     * 都擋 `MODE_SELECT`），所以：在結果裡游標移到那筆按 `Q` 讀文章代碼（AID）、Enter 關掉，左鍵退出搜尋，
     * 在整個列表按 `#`（pttbbs `read.c` `select_by_aid`，最下面一列「搜尋文章代碼(AID): #」）打代碼 Enter，游標就跳到那篇。
     * 找不到（第 22 列「找不到這個文章代碼(AID)…」加任意鍵）就按掉、丟例外。
     * [row] 有給的話兩邊都要是那一篇（[moveTo]），對不上就丟例外、不動它。
     */
    private suspend fun cursorInBoard(board: String, index: Int, search: ArticleSearch?, row: ArticleSummary?): Page.ArticleList {
        if (search == null) return cursorOn(board, index, null, row)
        val results = cursorOn(board, index, search, row)
        val box = press("Q", results) { it is Page.PressAnyKey && ScreenParser.articleInfo(it.screen) != null }
        val aid = ScreenParser.articleInfo(box.screen)?.aid
        press(Keys.ENTER, box) { it is Page.ArticleList }
        if (aid == null) throw UnexpectedScreenException("讀不到這篇的文章代碼", box.screen)
        val list = goToList(board, null) ?: throw UnexpectedScreenException("回不到 $board 的文章列表", _screens.value)
        val prompt = press("#", list) { it.screen.lines.last().contains(AID_PROMPT) }
        val jumped = { p: Page ->
            (p is Page.ArticleList && p.isBoard(board) && !p.filtered && !p.screen.lines.last().contains(AID_PROMPT)) || p is Page.PressAnyKey
        }
        val found = passSlowAlerts(answer(aid, prompt, expect = jumped), jumped)
        if (found is Page.PressAnyKey) {
            val refused = ScreenParser.activityAlert(found.screen)
            press(Keys.ENTER, found) { it is Page.ArticleList }
            // 「使用限制 / 未搜尋」：PTT 不給找，說了原因
            if (refused != null) throw RefusedException(refused.reason.ifEmpty { "PTT 現在不讓你找文章代碼" }, found.screen)
            throw UnexpectedScreenException("在看板裡找不到這篇，可能已經被刪了", found.screen)
        }
        found as Page.ArticleList
        if (found.cursor == null) throw UnexpectedScreenException("在看板裡找不到這篇", found.screen)
        if (row != null && found.atCursor?.isSameArticle(row) != true) throw RefusedException(ARTICLE_GONE, found.screen)
        return found
    }

    /** 送出 [keys]，等畫面變成 [expect] 的樣子；[SHORT_TIMEOUT_MS] 內畫面一點都沒變就回 null（PTT 對不給做的事常常一個字都不回）。 */
    private suspend fun pressOrNothing(keys: String, from: Page, expect: (Page) -> Boolean): Page? {
        if (!sendUntilChanged(keys, from, SHORT_TIMEOUT_MS)) return null
        return awaitPage(predicate = expect)
    }

    /**
     * [page] 是「使用限制」的「限速中」（[ScreenParser.activityAlert]，pttbbs `activity_slow_alert`）就按掉、接著等 [expect]：
     * PTT 把原來的畫面畫回來，再照做原本的事（搜尋、查詢、進板、開文章）。按之前先打好的鍵會被它丟掉（`vkey_purge`），所以只在等的地方處理。
     * 一次動作可能跳好幾次，最多 [MAX_STEPS] 次。不是的話原樣回傳；被拒絕的提示（其他狀態）交給呼叫的人。
     */
    private suspend fun passSlowAlerts(page: Page, expect: (Page) -> Boolean): Page {
        var current = page
        repeat(MAX_STEPS) {
            if (current !is Page.PressAnyKey || ScreenParser.activityAlert(current.screen)?.slow != true) return current
            current = press(Keys.ENTER, current, expect)
        }
        return current
    }

    /** 「[按任意鍵繼續]」的訊息擋下來：按掉它，把訊息（沒有就 [fallback]）丟出來。 */
    private suspend fun failWith(page: Page.PressAnyKey, fallback: String): Nothing {
        val message = anyKeyMessage(page.screen)
        press(Keys.ENTER, page) { it !is Page.PressAnyKey }
        throw RefusedException(message.ifEmpty { fallback }, page.screen)
    }

    /** 走到 [board] 的整個列表按 Ctrl-P，回傳發文的表單；PTT 不給發（任意鍵的訊息）就按掉、把原因丟出來。 */
    private suspend fun openPostForm(board: String): Page.PostForm {
        val list = goToList(board, search = null)!!
        val page = press(Keys.ctrl('P'), list) { it is Page.PostForm || it is Page.PressAnyKey }
        if (page is Page.PressAnyKey) failPost(page)
        return page as Page.PostForm
    }

    /** 發文途中 PTT 用「[按任意鍵繼續]」的訊息擋下來（無法發文、未達發文限制、標題不合）：按掉它，把訊息丟出來。 */
    private suspend fun failPost(page: Page.PressAnyKey): Nothing = failWith(page, "PTT 不讓發文")

    /** 拿掉送給 PTT 會出事的控制字元（Esc 會被當成按鍵、Ctrl 字母是編輯器的指令）；只留 Tab。 */
    private fun clean(text: String): String = text.filterNot { it < ' ' && it != '\t' }

    /**
     * 一次只跑一個操作。上一個做到一半被取消的話，先收拾好（[awaitAnswer]、[cancelSearchPrompt]）再開始。
     * [block] 途中一串鍵的第一個被水球吃掉（[EatenKeyException]）：退回認得的畫面（[backOut]）從頭再做，最多 [MAX_RERUNS] 次；
     * 最後一次與按了 [noRepeat] 之後的不再重做，照看到的畫面處理。
     */
    private suspend fun <T> navigate(block: suspend () -> T): T = withContext(dispatcher) {
        navigation.withLock {
            var reruns = 0
            var done: Result<T>? = null
            while (done == null) {
                awaitAnswer()
                cancelSearchPrompt()
                repeatable = reruns < MAX_RERUNS
                try {
                    done = Result.success(block())
                } catch (_: EatenKeyException) {
                    reruns++
                    repeatable = false
                    backOut()
                } finally {
                    repeatable = false
                }
            }
            done.getOrThrow()
        }
    }

    /** 接下來要按會改到 PTT 上的東西的鍵（推文、發文、刪除…）：之後不再整個重做（[navigate]），改成每一步核對過才確認（[answer]）。 */
    private fun noRepeat() {
        repeatable = false
    }

    /** 剛剛送的一串字，第一個可能被水球吃掉、看起來有結果但不是要的那個（搜到別的關鍵字、查到別人）：重做。不能重做的時候照舊往下走。 */
    private fun rerunIfBall() {
        if (repeatable && ballSinceSend()) throw EatenKeyException()
    }

    /**
     * 鍵被水球吃掉、後面的字打到別的地方去了：退回認得的一頁。只取消、不確認任何東西：任意鍵按掉，編輯器放棄，
     * 其他（輸入框、確認提示、認不得的畫面）按 Ctrl-C（pttbbs `vgetstring` 清掉打的字、當成沒有回答）。按了沒反應就停。
     */
    private suspend fun backOut() {
        repeat(MAX_STEPS) {
            val page = awaitQuiet()
            when {
                page is Page.PressAnyKey -> pressOrNothing(Keys.ENTER, page) { true } ?: return
                page is Page.Editor || page is Page.SavePrompt -> return abandonEditor(page)
                isResting(page) -> return
                else -> pressOrNothing(Keys.ctrl('C'), page) { true } ?: return
            }
        }
    }

    /** 沒有開著提示、可以從那裡走到別頁的畫面。文章列表最下面一列還是提示（[Page.Drawing.COVERED]）的不算。 */
    private fun isResting(page: Page): Boolean = when (page) {
        is Page.ArticleList -> page.drawing != Page.Drawing.COVERED
        is Page.MainMenu, is Page.Favorites, is Page.ClassRoot, is Page.ArticleView, is Page.MailMenu, is Page.MailList,
        is Page.TalkMenu, is Page.UserList, is Page.UserMenu -> true
        else -> false
    }

    /**
     * [fill] 之後：[page] 是現在的畫面，[text] 是輸入框裡的字；輸入框不見了（那個字自己就生效了）是 null。
     * [garbled] 是打進去的不對；只是少了幾個字（PTT 的輸入框收不下，[isPartOf]）不算，看 [cut]。
     */
    private class Filled(val page: Page, val text: String?, private val wanted: String, val garbled: Boolean = false) {
        val cut: Boolean get() = text != null && !text.equals(wanted, ignoreCase = true)
    }

    /** [text] 送到 PTT 再畫回來會是什麼樣子：Big5 沒有的字會換掉、控制字元不收、頭尾的空白看不出來。 */
    private fun echoed(text: String): String = Big5Uao.decode(Big5Uao.encode(text.filterNot { it < ' ' })).trim()

    /**
     * [now] 上輸入框裡打了什麼（pttbbs `vgetstring` 打一個字畫一個字）。[prompt] 是還沒打字的畫面。
     * 有 [label]（「標題：」這種前面固定、後面可能預填的）就看那一列 [label] 後面的字；
     * 沒有的話找從 [prompt] 多了字的那一列（提示的字沒變、後面多出來的）。都沒變是空字串，提示不見了是 null。
     */
    private fun typedIn(now: Screen, prompt: Screen, label: String?): String? {
        if (label != null) {
            val row = prompt.lines.indexOfLast { it.trimStart().startsWith(label) }
            if (row >= 0) return now.lines[row].trimStart().takeIf { it.startsWith(label) }?.removePrefix(label)?.trim()
        }
        val changed = now.lines.indices.filter { now.lines[it].trimEnd() != prompt.lines[it].trimEnd() }
        if (changed.isEmpty()) return ""
        return changed.firstNotNullOfOrNull { row ->
            prompt.lines[row].trimEnd().takeIf { it.isNotEmpty() && now.lines[row].startsWith(it) }?.let { now.lines[row].removePrefix(it).trim() }
        }
    }

    /** [typed] 是不是 [wanted] 丟掉幾個字之後的樣子（剩一格時中文放不下、後面的英數字還放得下，所以不一定是前面一段）。大小寫不管。 */
    private fun isPartOf(typed: String, wanted: String): Boolean {
        var at = 0
        return typed.all { c -> wanted.indexOf(c, at, ignoreCase = true).also { at = it + 1 } >= 0 }
    }

    /**
     * 在 [prompt] 的輸入框打 [text]，**不按 Enter**，看畫面上打進去的對不對（[typedIn]）：第一個 byte 被水球吃掉時少一個字，
     * 中文只剩半個字、後面全部亂掉。不對就 Ctrl-Y 清掉重打。
     * 有 [label] 而裡面有預填的字：先清掉；[keepPrefill]（選了分類的「[分類] 」）就接在它後面打，重打時一起補回去。
     * 大小寫不管：有的輸入框會自己轉小寫（`LCECHO`）。
     * 沒有水球而收下的少了幾個字（PTT 的輸入框只收得下那麼多，放不下的丟掉）、或重打還是一樣：就是這樣了，回傳給呼叫的人決定。
     */
    private suspend fun fill(text: String, prompt: Page, label: String? = null, keepPrefill: Boolean = false): Filled {
        val prefill = if (label != null) typedIn(prompt.screen, prompt.screen, label).orEmpty() else ""
        val whole = if (keepPrefill && prefill.isNotEmpty()) "$prefill $text" else text
        val wanted = echoed(whole)
        if (label != null && prefill == wanted) return Filled(prompt, prefill, wanted)
        var keys = if (prefill.isNotEmpty() && !keepPrefill) Keys.ctrl('Y') + text else text
        var page = prompt
        var last: String? = null
        repeat(MAX_STEPS) {
            val ballWaiting = waterBallWaiting
            if (sendUntilChanged(keys, page, SHORT_TIMEOUT_MS)) {
                val quiet = { p: Page -> if (typedIn(p.screen, prompt.screen, label).equals(wanted, ignoreCase = true)) QUIET_MS else BODY_QUIET_MS }
                page = awaitPageWith(DEFAULT_TIMEOUT_MS, quiet, page.screen) { true }
            }
            val typed = typedIn(page.screen, prompt.screen, label)
            if (typed == null || typed.equals(wanted, ignoreCase = true)) return Filled(page, typed, wanted)
            val short = typed.isNotEmpty() && !ballWaiting && !ballSinceSend() && isPartOf(typed, wanted)
            if (short || typed == last) return Filled(page, typed, wanted, garbled = !short)
            last = typed
            keys = Keys.ctrl('Y') + whole
        }
        return Filled(page, last, wanted, garbled = true)
    }

    /**
     * 回答 [prompt]：打 [text]、看到打對了才按 Enter（[fill]），等 [expect]。最後會改到 PTT 上的東西的那一步都用這個：
     * 被水球吃掉的字不會默默變成「沒有確認」或別的標題。打不對就取消（[backOut]）、丟出來，**沒有送出**。
     * [last]：按了這個 Enter 就做下去了，之後才出錯的丟 [UnconfirmedException]。
     */
    private suspend fun answer(
        text: String,
        prompt: Page,
        label: String? = null,
        keepPrefill: Boolean = false,
        last: Boolean = false,
        expect: (Page) -> Boolean,
    ): Page {
        if (text.isEmpty() && label == null) return press(Keys.ENTER, prompt, expect)
        val filled = fill(text, prompt, label, keepPrefill)
        if (filled.garbled) failGarbled()
        val confirm: suspend () -> Page = { if (filled.text == null) awaitPage(predicate = expect) else press(Keys.ENTER, filled.page, expect) }
        return if (last) unconfirmed(confirm) else confirm()
    }

    /** 最後的確認送出去之後的 [block]：連線斷了、等不到結果都不知道做成了沒有，丟 [UnconfirmedException]。 */
    private suspend fun <T> unconfirmed(block: suspend () -> T): T = try {
        block()
    } catch (e: SessionClosedException) {
        throw UnconfirmedException(e)
    } catch (e: UnexpectedScreenException) {
        throw UnconfirmedException(e)
    }

    /** 打進輸入框的字不對：取消掉，說沒有送出。 */
    private suspend fun failGarbled(): Nothing {
        backOut()
        throw UnexpectedScreenException("打字的時候剛好收到水球，字沒有打對，沒有送出。請再試一次", _screens.value)
    }

    /**
     * 鍵送出去了、還沒等到回應（上一個操作被取消，或使用者剛在終端畫面打了字）：等畫面變了才往下走。
     * 不等的話會從按之前的畫面出發：左鍵還沒回來又送一個左鍵，就多退一層、退出看板，後面的「序號 Enter」打進主選單。
     * 有些鍵 PTT 一個字都不回，所以從送出去起最多等 [SHORT_TIMEOUT_MS]。
     */
    private suspend fun awaitAnswer() {
        val sent = unanswered ?: return
        val left = SHORT_TIMEOUT_MS - sent.elapsedMs
        if (left > 0) withTimeoutOrNull(left) { nextScreen(sent.screen) }
    }

    /**
     * 停在文章列表的搜尋輸入框（按了搜尋、還沒打關鍵字就被取消）：Ctrl-C 取消（pttbbs `vtuikit.c` 的 `vgetstring` 清掉打了的字、
     * `ask_filter_predicate` 看到是空的就重畫列表）。不取消的話，之後的「序號 Enter」、左鍵都打進輸入框。
     */
    private suspend fun cancelSearchPrompt() {
        val page = awaitQuiet()
        if (page is Page.ArticleList && page.asksSearch()) press(Keys.ctrl('C'), page) { it is Page.ArticleList && !it.asksSearch() }
    }

    /** 最下面一列是搜尋的提示：[SearchKind.prompt]，在搜尋結果裡再搜是「增加條件 …: 」（`ask_filter_predicate`）。 */
    private fun Page.ArticleList.asksSearch(): Boolean {
        val bottom = screen.lines.last()
        return bottom.startsWith("增加條件") || SearchKind.entries.any { bottom.startsWith(it.prompt) }
    }

    private suspend fun goToFavorites(): Page.Favorites {
        var page = awaitQuiet()
        repeat(MAX_STEPS) {
            page = when (val p = page) {
                // 分類（或即時熱門看板）裡的看板列表：左鍵退回【分類看板】，下一輪再退到主選單。
                // 要先看這個：分類的列表第 1 列也是「[y]只列最愛」（[Page.Favorites.allBoards]），而分類裡按 y 什麼都不做
                // （pttbbs `fav_cmd_yank` 的 `IN_CLASS()`，真機），按了就等到逾時
                // 我的最愛按了 y 列出全部看板（在終端畫面按的，或找看板用 `/` 留下的）：再按一次 y 回到我的最愛
                is Page.Favorites -> when {
                    p.inClass -> press(Keys.LEFT, p) { it !is Page.Unknown }
                    p.allBoards -> press("y", p) { it is Page.Favorites && !it.allBoards }
                    else -> return p
                }
                is Page.MainMenu -> press("f" + Keys.ENTER, p) { it is Page.Favorites && !it.inClass }
                // 找看板打到一半（搜尋被中途取消）：把字刪掉、Enter 取消
                is Page.BoardNamePrompt -> press(Keys.BACKSPACE.repeat(p.typed.length) + Keys.ENTER, p) { it !is Page.BoardNamePrompt }
                is Page.BoardKeywordPrompt -> press(Keys.ENTER, p) { it !is Page.BoardKeywordPrompt }
                // 移動位置問到一半：空的 Enter，PTT 說「輸入範圍有誤!」（任意鍵），下一輪按掉
                is Page.MoveFavoritePrompt -> press(Keys.ENTER, p) { it !is Page.MoveFavoritePrompt }
                // 刪除問到一半（「你確定刪除嗎? [N/y]」）：答 n，什麼都不刪。其他的確認不知道答了會怎樣，照樣交給使用者
                is Page.ConfirmPrompt -> if (p.text.startsWith("你確定刪除嗎")) {
                    press("n" + Keys.ENTER, p) { it !is Page.ConfirmPrompt }
                } else {
                    throw UnexpectedScreenException("認不出現在的畫面，走不到我的最愛", p.screen)
                }
                // 停在搜尋結果的話左鍵先退回整個列表，再按一次才離開看板：迴圈會多走一輪
                is Page.ArticleList, is Page.ArticleView -> press(Keys.LEFT, p) { it !is Page.Unknown }
                is Page.PressAnyKey -> dismissOnTheWay(p)
                // 分組討論區、信箱：左鍵一層一層退回主選單
                is Page.ClassRoot, is Page.MailMenu, is Page.MailList, is Page.TalkMenu, is Page.UserList, is Page.UserMenu -> press(Keys.LEFT, p) { it !is Page.Unknown }
                // 投票的畫面知道怎麼退（[leaveStray]）；其他認不出來的畫面不知道按了會怎樣：交給使用者在終端畫面處理
                else -> leaveStray(p) ?: throw UnexpectedScreenException("認不出現在的畫面，走不到我的最愛", p.screen)
            }
        }
        throw UnexpectedScreenException("按了 $MAX_STEPS 次還沒到我的最愛", page.screen)
    }

    /**
     * 走到 [board] 的列表：[search] 是 null 要的是整個列表，不然是那次搜尋的結果。
     * 停在搜尋結果而那不是要的（要整個列表，或是別的搜尋）就按左鍵退出來（pttbbs `read_cmd_quit`：第一下只離開搜尋）；
     * 要搜尋而現在是整個列表就搜一次。找不到回 null（這時終端已經按掉訊息、回到整個列表）。
     *
     * 哪個搜尋還留在終端上只記在 [currentSearch]（畫面上看不出搜的是什麼）：看到整個列表就清掉。
     * 使用者在終端畫面打過字也清掉（[typeInTerminal]）：可能自己搜了別的，退出來重搜一次。
     */
    private suspend fun goToList(board: String, search: ArticleSearch?, from: Page? = null): Page.ArticleList? {
        var list = goToBoard(board, from)
        if (list.filtered && (search == null || search != currentSearch)) {
            list = pressList(Keys.LEFT, list) { it.isBoard(board) && !it.filtered }
        }
        if (!list.filtered) currentSearch = null
        if (search == null || list.filtered) return list
        return runSearch(board, search, list)
    }

    /** 在整個列表 [from] 上搜一次：按鍵、等提示、打關鍵字 Enter。回傳結果；找不到按掉訊息、回 null；別的訊息（搜尋服務異常之類）丟出來。 */
    private suspend fun runSearch(board: String, search: ArticleSearch, from: Page.ArticleList): Page.ArticleList? {
        val prompt = press(search.kind.key, from) { it.screen.lines.last().contains(search.kind.prompt) }
        val searched = { p: Page -> (p is Page.ArticleList && p.isBoard(board) && p.filtered) || p is Page.PressAnyKey }
        sendOrTimeout(search.query + Keys.ENTER, prompt)
        val answered = awaitPageWith(DEFAULT_TIMEOUT_MS, ::listQuiet, prompt.screen, searched)
        rerunIfBall() // 關鍵字的第一個字可能被吃掉，搜的是別的字
        val result = passSlowAlerts(answered, searched)
        if (result is Page.PressAnyKey) {
            // 「 ◆ 找不到符合條件的文章。 [按任意鍵繼續]」（`vshowmsg`，真機確認）：按掉它就回到整個列表
            val message = anyKeyMessage(result.screen)
            press(Keys.ENTER, result) { it is Page.ArticleList && it.isBoard(board) && !it.filtered }
            if (message.contains(NO_RESULTS)) return null
            // PTT 說了原因（「搜尋太頻繁…」）是拒絕；沒有訊息的任意鍵是認不出來的畫面
            if (message.isNotEmpty()) throw RefusedException(message, result.screen)
            throw UnexpectedScreenException("搜尋的畫面跟預期的不一樣", result.screen)
        }
        currentSearch = search
        return result as Page.ArticleList
    }

    /**
     * 走到 [name] 的文章列表。[from] 是呼叫的人剛剛等到的安靜畫面（有的話就從它出發，不再等一次）。
     *
     * 進板的鍵**一次送出去**（[enterBoard]，BePTT 也是一次送整串）：PTT 照順序吃先打的字（pttbbs 只有搜太頻繁的 `wait_penalty`
     * 會清掉先打的字），中間的畫面不畫，一次來回就到，不用每一步都等畫面、等安靜。照現在停的地方挑一種送法：
     * - 別的看板（文章列表）：看板裡的 `s`（「選擇看板」）板名 Enter，直接換過去
     * - 看板列表（我的最愛、分類、即時熱門）的這頁上有那個板：`s`（「搜尋全站看板」）板名 Enter 把游標移過去，再 Enter 進去
     *   （之後左鍵退回這個列表）。pttbbs `board_cmd_search_global`：板在列表裡（整份，不只這頁）只移游標，**不在列表裡就直接進板**，
     *   這時多的那個 Enter 會在板裡開文章，所以只有這頁看得到那個板才這樣送
     * - 其他（這頁看不到那個板的看板列表、【分類看板】、主選單）：左鍵退回主選單，用主選單的 `s`（`menu_cmd_select_board` →
     *   `do_select`：找全站、直接進去，之後左鍵退回主選單）。左鍵一律送 [MAX_LIST_DEPTH] 個：主選單上多的左鍵只把游標移到
     *   「(G)oodbye」（`menu_cmd_left` 的 `default_exit`），不會問要不要離開（BePTT 從哪裡都先送十幾個左鍵）
     *
     * 進不去的板（打錯、隱板、沒有權限）pttbbs 什麼都不說、留在原地（`do_select`、`select_board_to_read`）：
     * 送過之後又回到主選單或原來的看板就丟 [UnexpectedScreenException]，不再試。
     * 進板畫面比一頁長、文章頁、信箱、聊天區照舊一步一步走。
     */
    private suspend fun goToBoard(name: String, from: Page? = null): Page.ArticleList {
        var page = from ?: awaitQuiet()
        var tries = 0
        var message = ""
        // 送出進板的鍵。途中來過水球的不算試過：板名前面的 s 可能被吃掉，板名打到別的地方去了，收拾好再送
        suspend fun enter(keys: String, p: Page): Page {
            val after = enterBoard(keys, p)
            if (!ballSinceSend()) {
                tries++
                return after
            }
            backOut()
            return awaitQuiet()
        }
        repeat(MAX_STEPS) {
            page = when (val p = page) {
                is Page.ArticleList -> when {
                    p.isBoard(name) -> return p
                    tries > 0 -> cannotEnter(name, message, p)
                    else -> enter("s" + name + Keys.ENTER, p)
                }
                is Page.Favorites -> when {
                    tries >= MAX_ENTER_TRIES -> cannotEnter(name, message, p)
                    tries == 0 && p.boards.any { !it.isFolder && it.name.equals(name, ignoreCase = true) } ->
                        enter("s" + name + Keys.ENTER + Keys.ENTER, p)
                    else -> enter(selectFromMainMenu(name), p)
                }
                is Page.ClassRoot ->
                    if (tries >= MAX_ENTER_TRIES) cannotEnter(name, message, p) else enter(selectFromMainMenu(name), p)
                is Page.MainMenu ->
                    if (tries > 0) cannotEnter(name, message, p) else enter("s" + name + Keys.ENTER, p)
                is Page.ArticleView -> press(Keys.LEFT, p) { it !is Page.Unknown }
                // 比一頁長的進板畫面（兩個 End 都被它吃掉）、進板時的訊息（pttbbs `say_enter_failed`：「您沒有進入此看板的權限！」）
                is Page.PressAnyKey -> {
                    if (p.screen.lines.last().trim().startsWith("◆")) message = anyKeyMessage(p.screen)
                    dismissOnTheWay(p)
                }
                // 信箱、休閒聊天區：左鍵退回主選單，下一輪用主選單的 s
                is Page.MailMenu, is Page.MailList, is Page.TalkMenu, is Page.UserList, is Page.UserMenu -> press(Keys.LEFT, p) { it !is Page.Unknown }
                // 找看板的輸入框（找到一半使用者就切走）：清掉打的字、空的 Enter 就是取消，回到原來那一頁
                is Page.BoardNamePrompt -> press(Keys.BACKSPACE.repeat(p.typed.length) + Keys.ENTER, p) { it !is Page.BoardNamePrompt }
                is Page.BoardKeywordPrompt -> press(Keys.ENTER, p) { it !is Page.BoardKeywordPrompt }
                else -> leaveStray(p) ?: throw UnexpectedScreenException("認不出現在的畫面，進不了 $name", p.screen)
            }
        }
        throw UnexpectedScreenException("按了 $MAX_STEPS 次還沒進到 $name", page.screen)
    }

    /** 退回主選單（左鍵 [MAX_LIST_DEPTH] 個，多的只移游標）再用主選單的 `s` 找 [name]、Enter 進去。後面接的 End 與 Ctrl-L 由 [enterBoard] 加。 */
    private fun selectFromMainMenu(name: String): String = Keys.LEFT.repeat(MAX_LIST_DEPTH) + "s" + name + Keys.ENTER

    /**
     * 送出進板的 [keys]，後面接 End 兩下與 Ctrl-L，一次送出去，等畫面變了、認得出來。
     * 換到別的板時 PTT 先秀進板畫面（pttbbs `Read()`：`more` 印一頁、`pressanykey`）：第一個 End 按掉它、第二個到列表最後面
     * （最新的文章與置底文）；沒有進板畫面（沒設、或剛剛就在這個板）的話第一個就到最後面，第二個什麼都不做。
     * 結尾的 Ctrl-L 整頁重畫（不算一個鍵，不會被進板畫面吃掉），PTT 一定會回東西：游標已經在最後一筆時 End 一個字都不回。
     * 進板畫面比一頁長的話兩個 End 都被它吃掉（翻到最後、再按掉任意鍵），列表停在 PTT 記得的位置，要最新的那頁時 [goToNewest] 再走過去。
     * 不收找看板的輸入框（[Page.BoardNamePrompt]）：那是還沒吃完先打的字的中間畫面。
     */
    private suspend fun enterBoard(keys: String, from: Page): Page {
        sendOrTimeout(keys + Keys.END + Keys.END + Keys.CTRL_L, from)
        return awaitPage(after = from.screen) { it !is Page.Unknown && it !is Page.BoardNamePrompt }
    }

    /** 送過進板的鍵又回到原地（主選單、原來的看板、看板列表）：PTT 不說原因（[message] 是途中看到的訊息，沒有就是空的），丟出來。 */
    private fun cannotEnter(name: String, message: String, page: Page): Nothing =
        throw RefusedException("進不了 $name：" + message.ifEmpty { "找不到這個看板，或沒有權限進去" }, page.screen)

    /**
     * 「按任意鍵繼續」畫面上的訊息：最下面一列「 ◆ 訊息 [按任意鍵繼續]」（pttbbs `vshowmsg`，真機確認）就是那句；
     * 不然是整頁的提示（例如搜太頻繁的「使用限制」，`alert_screen`，照原始碼寫的）：第 2 列起第一段不空的字，最下面「請按任意鍵繼續」。
     * 拿原因給人看，不然只看得到「請按任意鍵繼續」。
     */
    private fun anyKeyMessage(screen: Screen): String {
        val bottom = screen.lines.last().trim()
        return if (bottom.startsWith("◆")) {
            bottom.removePrefix("◆").substringBefore("[按任意鍵繼續]").trim()
        } else {
            screen.lines.drop(1).dropLast(1).map { it.trim() }.dropWhile { it.isEmpty() }.takeWhile { it.isNotEmpty() }.joinToString(" ")
        }
    }

    /** 送出 [keys]，等畫面從 [from] 變了、而且符合 [expect]。 */
    private suspend fun press(keys: String, from: Page, expect: (Page) -> Boolean): Page {
        sendOrTimeout(keys, from)
        return awaitPage(after = from.screen, predicate = expect)
    }

    /**
     * 送出 [keys]，等一頁符合 [expect] 的文章列表**畫完**（[Page.Drawing]）。跟 [press] 差在最下面一列還是提示（[Page.Drawing.COVERED]）也多等：
     * 搜尋打完關鍵字，標題列先變「系列《》」，最下面那列「搜尋作者: …」要到最後才換掉，中間是搜尋之前的列表。
     */
    private suspend fun pressList(keys: String, from: Page, expect: (Page.ArticleList) -> Boolean = { true }): Page.ArticleList {
        sendOrTimeout(keys, from)
        return awaitPageWith(DEFAULT_TIMEOUT_MS, ::listQuiet, from.screen) { it is Page.ArticleList && expect(it) } as Page.ArticleList
    }

    private fun listQuiet(page: Page): Long =
        if (page is Page.ArticleList && page.drawing != Page.Drawing.DONE) LIST_STALL_MS else QUIET_MS

    /**
     * 文章（或信）裡按 [keys]，後面加 Ctrl-L（[Keys.CTRL_L]）：PTT 清掉畫面、由上往下整頁重畫，進度列最後才畫
     * （pttbbs `system_key_hook` → `redrawwin`、pfterm `doupdate` 一列一列由上往下），所以進度列畫到「離開」（[Page.ArticleView.footerDone]）
     * 就是整頁都到了，不用再等安靜 [QUIET_MS]（BePTT 也是看進度列完整就往下）。沒畫到「離開」的照舊等安靜。
     * [keys] 被水球吃掉時只剩 Ctrl-L 有作用，重畫的還是同一頁（不符合 [expect]）：再按一次。
     */
    private suspend fun pressPage(keys: String, from: Page, expect: (Page.ArticleView) -> Boolean): Page.ArticleView {
        var before = from
        repeat(MAX_STEPS) {
            sendOrTimeout(keys + Keys.CTRL_L, before)
            val quiet = { p: Page -> if (p is Page.ArticleView && !expect(p)) BODY_QUIET_MS else pageQuiet(p) }
            val page = awaitPageWith(DEFAULT_TIMEOUT_MS, quiet, before.screen) { it is Page.ArticleView && (expect(it) || ballSinceSend()) } as Page.ArticleView
            if (expect(page)) return page
            before = page
        }
        throw UnexpectedScreenException("按了 $MAX_STEPS 次還沒翻到要的那頁", before.screen)
    }

    private fun pageQuiet(page: Page): Long = if (page is Page.ArticleView && page.footerDone) 0L else QUIET_MS

    /**
     * 查詢使用者 [id]（App 點推文的「查詢這個使用者」、看板長按的「查詢作者資料」，BePTT 也有）：走到主選單，`t` Enter 進【休閒聊天區】，
     * 游標移到「查詢網友」那列 Enter（「請輸入使用者代號: 」，pttbbs `t_query`），打代號 Enter；
     * pttbbs `my_query` 從第 1 列起印「《ＩＤ暱稱》…」那幾列、下面是名片檔，最下面「請按任意鍵繼續」。讀完按 Enter、左鍵退回主選單。
     * 沒有這個人回 null（`my_query` 什麼都不印，回到選單）。
     * 在【休閒聊天區】用上下鍵移游標、不按「Q」：pttbbs 新版的選單把 q、Q 當成「回到上一層」（`menu_nav_cmds`）。
     */
    suspend fun queryUser(id: String): UserInfo? = navigate { lookUpUser(id) }

    /** [queryUser] 的那幾步（不另外拿 [navigation] 的鎖：[sendMail] 寄信前也要查一次）。做完停在主選單。 */
    private suspend fun lookUpUser(id: String): UserInfo? {
        val menu = goToMainMenu()
        val talk = press("t" + Keys.ENTER, menu, ::isTalkMenu)
        val prompt = pressMenuItem(talk, "休閒聊天區", "查詢網友") { p -> p.screen.lines.any { it.contains("請輸入使用者代號") } }
        val answered = { p: Page -> isTalkMenu(p) || p is Page.PressAnyKey || p.screen.lines.any { it.contains("《ＩＤ暱稱》") } }
        val first = press(clean(id) + Keys.ENTER, prompt, answered)
        rerunIfBall() // 代號的第一個字可能被吃掉，查到的是別人、或查無此人
        val result = passSlowAlerts(first, answered)
        // 「使用限制 / 查詢」：PTT 不給查（查太頻繁），說了原因、不印資料。按掉回到選單，把原因丟出來，不當成查無此人
        ScreenParser.activityAlert(result.screen)?.let { refused ->
            val back = press(Keys.ENTER, result) { isTalkMenu(it) || it is Page.PressAnyKey }
            press(Keys.LEFT, if (isTalkMenu(back)) back else press(Keys.ENTER, back, ::isTalkMenu)) { it is Page.MainMenu }
            throw RefusedException(refused.reason.ifEmpty { "PTT 現在不讓你查詢網友" }, result.screen)
        }
        val info = if (result.screen.lines.any { it.contains("《ＩＤ暱稱》") }) {
            // 印完才等任意鍵：等最下面那列出現提示，資料才齊（名片檔在後面）
            val done = if (result is Page.PressAnyKey) result else awaitPage(after = result.screen) { it is Page.PressAnyKey }
            parseUserInfo(done.screen)
        } else {
            null
        }
        var page = awaitQuiet()
        if (!isTalkMenu(page)) page = press(Keys.ENTER, page, ::isTalkMenu)
        press(Keys.LEFT, page) { it is Page.MainMenu }
        return info
    }

    /**
     * 選單（【休閒聊天區】、【私人信件區】）裡用上下鍵把游標（「>」或「●」）移到有 [item] 的那一項、Enter，等畫面變成 [expect]。
     * 不按快捷鍵：站方的選單可能改（新版 q 是回上一層；私人信件區有兩項是 S 開頭）。[menuName] 只用在找不到時的訊息。
     */
    private suspend fun pressMenuItem(menu: Page, menuName: String, item: String, expect: (Page) -> Boolean): Page {
        val lines = menu.screen.lines
        val target = lines.indexOfFirst { it.contains(item) }
        val cursor = lines.indexOfFirst { MENU_CURSOR.containsMatchIn(it) }
        if (target < 0 || cursor < 0) throw UnexpectedScreenException("${menuName}裡找不到「$item」", menu.screen)
        val move = if (target >= cursor) Keys.DOWN.repeat(target - cursor) else Keys.UP.repeat(cursor - target)
        return press(move + Keys.ENTER, menu, expect)
    }

    /** 【休閒聊天區】：標題認得出來，或畫面上有「(Q)uery … 查詢網友」那一項（標題的字跟原始碼推的不一樣時也走得下去）。 */
    private fun isTalkMenu(page: Page): Boolean =
        page is Page.TalkMenu || page.screen.lines.any { it.contains("uery") && it.contains("查詢網友") }

    /** `my_query` 的畫面：第 1 列起每個「《標籤》值」照抄，「《ＩＤ暱稱》id (暱稱)」拆開；最後一個有《》的列之後、最下面那列之前不空的是名片檔。 */
    private fun parseUserInfo(screen: Screen): UserInfo? {
        val rows = screen.lines.drop(1).dropLast(1)
        val fields = ArrayList<Pair<String, String>>()
        var lastField = -1
        rows.forEachIndexed { index, line ->
            val found = USER_FIELD.findAll(line).map { it.groupValues[1].trim() to it.groupValues[2].trim() }.toList()
            if (found.isNotEmpty()) {
                fields += found
                lastField = index
            }
        }
        val idField = fields.firstOrNull { it.first == "ＩＤ暱稱" } ?: return null
        val idMatch = USER_ID.matchEntire(idField.second)
        val id = idMatch?.groupValues?.get(1) ?: idField.second.substringBefore(' ')
        val nickname = idMatch?.groupValues?.get(2)?.ifBlank { null }
        val plan = rows.drop(lastField + 1).map { it.trimEnd() }.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
        return UserInfo(id, nickname, fields.filter { it !== idField }, plan)
    }

    /**
     * 自己的呼叫器現在是哪個狀態（App 設定頁「呼叫器」）：走到主選單，`t` Enter 進【休閒聊天區】，游標移到「線上使用者列表」那項 Enter
     * （pttbbs `t_users` → `userlist`），在名單上找自己那一列、看代號前面的記號（[ScreenParser.pagerOf]）；讀完左鍵兩次退回主選單。
     * 名單上沒有自己（人多，自己不在這一頁）：列全部的名單按 `s`（「請輸入使用者代號:」）打自己的代號 Enter 跳過去；
     * 只列好友的名單不能搜尋，先按 `f` 換成列全部、讀完再按 `f` 換回來（`f` 改的是存在 PTT 上的設定）。
     * **照原始碼與 BePTT 寫的，沒有真機畫面**；找不到自己就丟 [UnexpectedScreenException]。
     */
    suspend fun pager(): PagerMode = navigate { inUserList(myId()) { list -> myPager(list) } }

    /**
     * 把自己的呼叫器切到 [target]（BePTT 的「切換呼叫器」）：同 [pager] 走到使用者名單、找到自己，還不是 [target] 就按 `p`
     * （pttbbs `userlist_cmd_pager` → `chat_toggle_mode`：打開 → 好友 → 關閉 輪一圈），每按一次重讀自己那一列，最多按 [PAGER_PRESSES] 次。
     * 回傳最後讀到的狀態（按完還到不了 [target]：PTT 不給這個帳號用那個狀態，回傳停下來的那個，呼叫的人自己比）。
     * 狀態存在 PTT 上，別的地方登入也是這個。
     */
    suspend fun setPager(target: PagerMode): PagerMode = navigate {
        inUserList(myId()) { list ->
            var mode = myPager(list)
            var page = list ?: throw UnexpectedScreenException("在使用者名單上找不到自己", _screens.value)
            for (turn in 0 until PAGER_PRESSES) {
                if (mode == target) break
                page = press("p", page) { it is Page.UserList } as Page.UserList
                mode = ScreenParser.pagerOf(page.screen, myId())
                    ?: throw UnexpectedScreenException("按了 p 之後在使用者名單上找不到自己，不知道呼叫器切到哪了", page.screen)
            }
            mode
        }
    }

    private fun myId(): String =
        account?.takeIf { it.isNotEmpty() } ?: throw UnexpectedScreenException("還沒登入，不知道自己的代號", _screens.value)

    private fun myPager(list: Page.UserList?): PagerMode =
        list?.let { ScreenParser.pagerOf(it.screen, myId()) }
            ?: throw UnexpectedScreenException("在使用者名單上找不到自己，讀不到呼叫器的狀態", list?.screen ?: _screens.value)

    /**
     * 丟一顆水球給 [id]（App 的水球對話頁；pttbbs `userlist` 的 `w` → `call_in` → `chatmsg_write`，BePTT 也是從使用者名單丟）：
     * 走到使用者名單、找到對方那一列（同 [pager] 找自己的方法；找不到回 [WaterBallResult.NOT_FOUND]），游標用上下鍵移過去，按 `w`：
     * 1. 沒反應：對方不收（`chatmsg_writable_stat` 的 `CHATMSG_ACCEPTS`：關閉，或只收好友而你不是）。名單上記號是關閉的不按，直接算不收
     * 2. 最下面一列「您的呼叫器目前設定為關閉。要打開它嗎?[Y/n]:」（自己的呼叫器是關閉時才問，`chatmsg_check_own_pager`）：
     *    答 n（不替使用者改呼叫器）；之後沒有問內容就是沒丟（[WaterBallResult.PAGER_OFF]）
     * 3. 第 0 列「傳給代號:」：先對代號（對不上就 Ctrl-C 取消、報錯，不丟給別人），打內容、看到打對了才 Enter（[answer]）
     * 4. 第 0 列「傳給代號: 內容 [Y/n]: 」：答 y
     * 5. 結果畫在最下面一列（pttbbs `chat.c` 的 `chatmsg_write`、`chat_msg_deliver`）：「訊息送出去了」「對方拒收了」「對方不行了」「沒送到」，或任意鍵的「對方已不在站上了。」（按掉）。
     *    「再補上一粒」「對方已落跑了(不在站上)」原始碼沒有、BePTT 有認，也認。
     *    名單重畫會把它蓋掉，所以從答 y 起每個畫面的最下面一列都看；什麼都沒看到、已經回到名單就當成丟出去了（[WaterBallResult.PROBABLY_SENT]）。
     *    答 y 之後出錯（等不到、畫面不對）回 [WaterBallResult.UNKNOWN]，不丟例外：可能已經丟出去了，呼叫的人不要自動再丟
     *
     * 對方同時登入好幾個：名單上每個連線一列，`chatmsg_write` 照那一列的連線找人（`search_ulist_userid_pid`），名單的快照裡那個連線可能已經下站了，
     * 說「對方已不在站上了。」（可能打完內容才說，不問要不要丟）。所以說不在站上就按掉、換名單上同一個代號的下一列再丟，最多 [USER_LIST_SAME_ID_ROWS] 列；
     * 都說不在站上才是 [WaterBallResult.OFFLINE]。跳出認不得的任意鍵訊息把 PTT 的話丟出來。
     * 這次連線跟 [id] 有過水球（[ballPeers]）：不走名單，先在主選單用 Ctrl-R 回他（[replyWithCtrlR]，快，隱身的人也回得了）；
     * 回不了、PTT 說不在站上才照上面走名單。其他人名單上找不到（[WaterBallResult.NOT_FOUND]）：退回主選單後也試一次 Ctrl-R，那也不行才是找不到。
     * 小天使、小主人丟來的不在這裡回（[WaterBallResult.ANGEL]）：[id] 不是代號（小天使的是「暱稱小天使」）、是用小主人的身分丟來的人，一個鍵都不按；
     * Ctrl-R 的訊息視窗裡他那頁是小主人的分頁也是（[replyInChatWindow]）。
     * 做完左鍵兩次退回主選單。[text] 只有一列，控制字元拿掉，最多 [WATER_BALL_MAX_BYTES] 個 byte（中文算 2）。
     * **照原始碼與 BePTT 寫的，沒有真機畫面**。
     */
    suspend fun throwWaterBall(id: String, text: String): WaterBallResult = navigate {
        val target = clean(id).trim()
        val message = clean(text).replace('\t', ' ').trim()
        require(target.isNotEmpty()) { "沒有收件人" }
        require(message.isNotEmpty()) { "水球沒有內容" }
        require(Big5Uao.encode(message).size <= WATER_BALL_MAX_BYTES) { "水球太長了（最多 $WATER_BALL_MAX_BYTES 個 byte，中文算 2）" }
        require(!target.equals(account, ignoreCase = true)) { "不能丟水球給自己" }
        // 小天使丟來的（「暱稱小天使」不是代號，名單上沒有）、小主人丟來的（從名單丟會露出自己的代號）：不碰 PTT
        if (!BARE_USER_ID.matches(target) || target.lowercase() in masters) return@navigate WaterBallResult.ANGEL
        // 跟他有過水球：先試 Ctrl-R（不用走名單，快很多）。回不了、PTT 說落跑（那個連線下站了，他可能還有別的連線）才走名單
        val known = target.lowercase() in ballPeers
        if (known) {
            val replied = try {
                replyWithCtrlR(target, message)
            } catch (_: UnexpectedScreenException) {
                null // 還沒送出就認不得畫面：沒丟，照名單的走法
            }
            if (replied != null && replied != WaterBallResult.OFFLINE) return@navigate replied
        }
        var viaList = inUserList<WaterBallResult>(target) { found ->
            var list = found ?: return@inUserList WaterBallResult.NOT_FOUND
            var result = WaterBallResult.OFFLINE
            // 對方同時登入好幾個時名單上有好幾列，有的連線可能已經下站了：說不在站上就換下一列
            for (nth in 0 until USER_LIST_SAME_ID_ROWS) {
                val row = ScreenParser.userRows(list.screen, target).getOrNull(nth) ?: break
                result = throwAtRow(list, target, row, message)
                if (result != WaterBallResult.OFFLINE) break
                var back = awaitQuiet()
                if (back is Page.PressAnyKey) back = press(Keys.ENTER, back) { it !is Page.PressAnyKey }
                list = back as? Page.UserList ?: break
            }
            result
        }
        // 名單上丟完 PTT 馬上重畫名單，成功、失敗的那一列都到不了 App（PROBABLY_SENT；答 y 之後畫面不對是 UNKNOWN）：到訊息視窗看紀錄確認
        if (viaList == WaterBallResult.PROBABLY_SENT || viaList == WaterBallResult.UNKNOWN) {
            when (confirmInChatWindow(target, message)) {
                true -> viaList = WaterBallResult.SENT
                false -> viaList = WaterBallResult.NOT_DELIVERED
                null -> Unit
            }
        }
        if (viaList == WaterBallResult.SENT || viaList == WaterBallResult.PROBABLY_SENT) ballPeers += target.lowercase()
        // 名單上找不到：還沒試過 Ctrl-R 的話試一次（這裡沒看到的水球，PTT 那邊可能有他的；是小天使那一類的就不是他的）
        if (viaList != WaterBallResult.NOT_FOUND || known) {
            viaList
        } else {
            replyWithCtrlR(target, message)?.takeIf { it != WaterBallResult.ANGEL } ?: WaterBallResult.NOT_FOUND
        }
    }

    /**
     * 用 Ctrl-R 回水球（這次連線跟 [target] 有過水球時先走這條；名單上找不到他時也走：隱身的人名單上看不到，卻丟得了水球給你）
     * （PTT 照那顆水球記的連線找人，不看隱身）。在主選單按 Ctrl-R，開的是蓋滿畫面的訊息視窗（pttbbs `chat.c` 的 `chat_global_key_hook` → `chat_ui_message`），
     * 在裡面丟照 [replyInChatWindow]。沒反應：這次連線一則水球紀錄都沒有（`chat_global_key_hook` 不開視窗），回不了（回 null）。
     * 跳出任意鍵的訊息照 [waterBallFailure]，認不得的丟例外；做完 [leaveCtrlR]。
     */
    private suspend fun replyWithCtrlR(target: String, message: String): WaterBallResult? {
        val main = goToMainMenu()
        var inWindow = false
        replaying = true
        try {
            val page = pressOrNothing(Keys.ctrl('R'), main) { isChatReady(it.screen) || it is Page.PressAnyKey } ?: return null
            if (!isChatWindow(page.screen)) return waterBallFailure(page.screen.lines.last()) ?: unexpectedAnyKey(page)
            inWindow = true
            return replyInChatWindow(page, target, message)
        } finally {
            leaveCtrlR(inWindow)
        }
    }

    /**
     * Ctrl-R 開出來的畫面都收掉、回到主選單（[replyWithCtrlR]、[confirmInChatWindow] 做完一定叫，取消了也要做）：訊息視窗 Ctrl-C 離開、
     * 任意鍵按掉；認不出來的先 Ctrl-C 一次再左鍵。
     * 開過訊息視窗（[inWindow]）而它是在「等一個鍵收掉水球」裡面開的話，離開之後 PTT 把水球畫回來、還在等那個鍵：下一個鍵先試送。
     */
    private suspend fun leaveCtrlR(inWindow: Boolean) {
        withContext(NonCancellable) {
            try {
                var page = awaitQuiet()
                var cancelled = false
                repeat(MAX_STEPS) {
                    val screen = page.screen
                    page = when {
                        page is Page.MainMenu -> return@withContext
                        // 訊息視窗：Ctrl-C 離開（跳著任意鍵的訊息時先收掉訊息，下一圈再離開）
                        isChatWindow(screen) -> press(Keys.ctrl('C'), page) { true }
                        page is Page.PressAnyKey -> press(Keys.ENTER, page) { true }
                        // 認不出來：可能是沒見過的輸入框（左鍵在裡面沒有用），先 Ctrl-C 取消一次，再左鍵離開；都沒反應就算了
                        page is Page.Unknown && !cancelled -> {
                            cancelled = true
                            pressOrNothing(Keys.ctrl('C'), page) { true } ?: pressOrNothing(Keys.LEFT, page) { true } ?: return@withContext
                        }
                        page is Page.Unknown -> pressOrNothing(Keys.LEFT, page) { true } ?: return@withContext
                        else -> return@withContext
                    }
                }
            } catch (_: UnexpectedScreenException) {
            } catch (_: SessionClosedException) {
            } finally {
                // 訊息視窗是在「等一個鍵收掉水球」裡面開的話，離開視窗 PTT 把水球畫回來、還在等那個鍵：下一個鍵先試送
                if (inWindow && ballShowing) waterBallWaiting = true
                replaying = false
            }
        }
    }

    /**
     * 在 Ctrl-R 開的訊息視窗（[opened]）裡丟 [message] 給 [target]（pttbbs `chat.c` 的 `chat_ui_message`、`msg_ui_on_input`）：
     * 第 0 列「聊天訊息  自己 → 代號」是現在這一頁的對象，第 1 列是分頁，中間是紀錄，倒數第 3 列分隔線，倒數第 2 列是輸入列「傳給代號: 」。
     * 1. 開在別人那頁就按 Tab 一頁一頁換，標題與輸入列都是 [target] 才算；繞一圈都沒有回 null。
     *    「全部」那頁不用：它的對象是最近一個有動靜的人，打字途中別人丟來就換人了
     * 2. 打內容，等它出現在輸入列，再按 Enter：視窗不再問要不要丟，直接送
     * 3. 輸入列清空就是處理完了（結果先印、輸入列後畫）。看紀錄裡最後一則「自己丟的或系統訊息」（[chatOutcomes]）：
     *    自己丟的是 [WaterBallResult.SENT]，系統訊息照 [waterBallFailure]；連列號都跟按 Enter 之前一樣就是不知道
     * 按了 Enter 之後不丟例外（可能已經丟出去了）。離開視窗由 [replyWithCtrlR] 做。
     * 開著視窗的時候別人丟來的水球 PTT 只印在視窗裡，App 不會提醒。
     * **照原始碼寫的，沒有真機畫面**。
     */
    private suspend fun replyInChatWindow(opened: Page, target: String, message: String): WaterBallResult? {
        var page = opened
        val seen = HashSet<String>()
        while (!isChatWith(page.screen, target)) {
            val lines = page.screen.lines
            // 他是小主人（標題列「小天使 → 小主人 代號」、輸入列「回答小主人: 」，pttbbs `angel.c` 的 `angel_chatmsg_title`）：不回，也不能走名單（會露出自己的代號）
            if (chatPeer(page.screen).equals("小主人 $target", ignoreCase = true)) return WaterBallResult.ANGEL
            if (seen.size >= MAX_CHAT_TABS || !seen.add(chatTabKey(page.screen))) return null
            page = pressOrNothing(Keys.TAB, page) { isChatReady(it.screen) } ?: return null
        }
        noRepeat()
        val typed = press(message, page) { isChatWith(it.screen, target) && chatInput(it.screen, target).isNotEmpty() }
        val before = chatOutcomes(typed.screen)
        send(Keys.ENTER)
        val after = try {
            awaitPage(after = typed.screen) {
                (isChatWith(it.screen, target) && chatInput(it.screen, target).isEmpty()) || it.screen.lines.last().contains("任意鍵")
            }
        } catch (_: UnexpectedScreenException) {
            return WaterBallResult.UNKNOWN
        }
        // 任意鍵的訊息都是送出之前擋下來的（內容檢查、系統異常）
        if (after.screen.lines.last().contains("任意鍵")) return waterBallFailure(after.screen.lines.last()) ?: WaterBallResult.FAILED
        val outcomes = chatOutcomes(after.screen)
        val last = outcomes.lastOrNull()?.second
        return when {
            last == null || outcomes == before -> WaterBallResult.UNKNOWN
            CHAT_SYSTEM.containsMatchIn(last) -> waterBallFailure(last) ?: WaterBallResult.FAILED
            else -> WaterBallResult.SENT
        }
    }

    /** 訊息視窗的這一頁是哪一頁：同一個人有好幾個連線就有好幾頁，標題一樣，所以連分頁那列一起比；看過的那頁「*」（沒看的）會不見，不比。 */
    private fun chatTabKey(screen: Screen): String = (screen.lines[0] + screen.lines[1]).replace("*", "").filterNot { it.isWhitespace() }

    /** 訊息視窗這一頁的紀錄裡自己丟的那幾則的內容（[chatOutcomes] 裡靠右、時間在最後面的，拿掉時間）。 */
    private fun chatSent(screen: Screen): List<String> =
        chatOutcomes(screen).map { it.second }.filter { CHAT_OUTGOING.containsMatchIn(it) }.map { it.trim().replace(TRAILING_TIME, "").trim() }

    /**
     * 從名單丟完之後到 Ctrl-R 的訊息視窗確認有沒有丟出去（[throwWaterBall]）：名單上丟成功時 PTT 把那句記進視窗的紀錄
     * （pttbbs `chat.c` 的 `chat_msg_deliver` → `record_outgoing_msg`，那個人也排到分頁最前面），失敗（拒收、對方不行了、沒送到）不記；
     * 結果那一列（「訊息送出去了!」「糟糕! …」，`outmsg`）卻在送出畫面之前就被重畫的名單蓋掉，到不了 App。
     * 在主選單按 Ctrl-R，Tab 一頁一頁看標題是 [target] 的頁，紀錄裡有自己丟的 [message]：true；每一頁都看過了沒有：false。
     * Ctrl-R 沒反應也是 false：視窗一個對象、一則紀錄都沒有時 PTT 不開（`chat_global_key_hook`），丟成功的話一定有他。
     * 開出來的不是訊息視窗、Tab 沒反應、畫面認不得：null（不知道）。做完 [leaveCtrlR]。
     */
    private suspend fun confirmInChatWindow(target: String, message: String): Boolean? {
        val sent = Big5Uao.decode(Big5Uao.encode(message)).trim()
        var inWindow = false
        try {
            val main = goToMainMenu()
            replaying = true
            var page = pressOrNothing(Keys.ctrl('R'), main) { isChatReady(it.screen) || it is Page.PressAnyKey } ?: return false
            if (!isChatWindow(page.screen)) return null
            inWindow = true
            val seen = HashSet<String>()
            while (seen.size < MAX_CHAT_TABS && seen.add(chatTabKey(page.screen))) {
                if (chatPeer(page.screen).equals(target, ignoreCase = true) && sent in chatSent(page.screen)) return true
                page = pressOrNothing(Keys.TAB, page) { isChatReady(it.screen) } ?: return null
            }
            return false
        } catch (_: UnexpectedScreenException) {
            return null
        } finally {
            leaveCtrlR(inWindow)
        }
    }

    /** Ctrl-R 的訊息視窗：第 0 列是「 聊天訊息  自己 → 對象」（pttbbs `CHAT_CAP_MESSAGE`，`vs_draw_hdr2` 沒有【】）。 */
    private fun isChatWindow(screen: Screen): Boolean = screen.lines.first().trimStart().startsWith(CHAT_TITLE)

    /** 訊息視窗畫到輸入列了（倒數第 2 列「傳給代號: 」「回答小主人: 」「無對話對象: 」…，最後才畫）。 */
    private fun isChatReady(screen: Screen): Boolean = isChatWindow(screen) && screen.lines[screen.rows - 2].contains(":")

    /** 訊息視窗現在這一頁的對象：標題列「自己 → 對象」的箭頭後面（pttbbs `msg_ui_header`；「全部 (N 位對象)」、小主人是「小主人 代號」）。 */
    private fun chatPeer(screen: Screen): String = screen.lines.first().substringAfter('→', "").trim()

    /** 訊息視窗停在 [target] 那頁：標題列與輸入列「傳給代號: 」都是他。 */
    private fun isChatWith(screen: Screen, target: String): Boolean =
        isChatWindow(screen) && chatPeer(screen).equals(target, ignoreCase = true) &&
            screen.lines[screen.rows - 2].trimStart().startsWith("$WATER_PROMPT$target:", ignoreCase = true)

    /** 訊息視窗輸入列上打到一半的字（[isChatWith] 才能叫）。 */
    private fun chatInput(screen: Screen, target: String): String = screen.lines[screen.rows - 2].trim().drop("$WATER_PROMPT$target:".length).trim()

    /**
     * 訊息視窗的紀錄（第 2 列到分隔線前）裡自己丟的與系統訊息，連列號照畫面的順序；別人丟來的「時間 代號: 內容」不算。
     * 自己丟的靠右、時間在最後面（「      內容 12:34」）；系統訊息時間在前面（[CHAT_SYSTEM]；pttbbs `chat_ui_default_render_rec`）。
     * 連列號一起比：紀錄滿了 PTT 整個往上捲一列（`chat_ui_redraw_history`），同一分鐘丟一樣的內容，字一樣、列號不一樣
     */
    private fun chatOutcomes(screen: Screen): List<Pair<Int, String>> =
        (2 until screen.rows - 3).map { it to screen.lines[it].trimEnd() }
            .filter { (_, line) -> CHAT_SYSTEM.containsMatchIn(line) || CHAT_OUTGOING.containsMatchIn(line) }

    /** 使用者名單 [list] 上對第 [row] 列的 [target] 按 `w` 丟 [message]（[throwWaterBall] 的第 1 步起）。 */
    private suspend fun throwAtRow(list: Page.UserList, target: String, row: Int, message: String): WaterBallResult {
        if (ScreenParser.pagerOf(list.screen, target, row)?.blocksWaterballs == true) return WaterBallResult.REJECTED
        val onTarget = cursorOnUser(list, target, row)
        noRepeat()
        var page = pressOrNothing("w", onTarget) { isWaterPrompt(it.screen) || isPagerQuestion(it.screen) || it is Page.PressAnyKey }
            ?: return WaterBallResult.REJECTED
        if (isPagerQuestion(page.screen)) {
            // 預設是要打開：n 被水球吃掉、只剩 Enter 就替使用者改了呼叫器，所以看到打對了才按
            page = answer("n", page) { !isPagerQuestion(it.screen) }
            if (!isWaterPrompt(page.screen)) return WaterBallResult.PAGER_OFF
        }
        if (page is Page.PressAnyKey && !isWaterPrompt(page.screen)) return waterBallFailure(page.screen.lines.last()) ?: unexpectedAnyKey(page)
        // 「傳給代號:」：整個代號都要對（只看有沒有包含的話，代號是別人代號的一部分也會過）
        if (!page.screen.lines.first().trimStart().startsWith("$WATER_PROMPT$target:", ignoreCase = true)) {
            throw UnexpectedScreenException("PTT 問的不是丟給 $target 的水球，沒有丟", page.screen)
        }
        val confirm = answer(message, page) { isWaterConfirm(it.screen) || it is Page.PressAnyKey || it is Page.UserList }
        if (!isWaterConfirm(confirm.screen)) {
            return waterBallFailure(confirm.screen.lines.last())
                ?: if (confirm is Page.PressAnyKey) unexpectedAnyKey(confirm) else throw UnexpectedScreenException("PTT 沒有問要不要丟，沒有丟", confirm.screen)
        }
        // 從這裡開始可能已經丟出去了：出錯不丟例外
        val bottoms = LinkedHashSet<String>()
        try {
            send("y" + Keys.ENTER)
            awaitPage(after = confirm.screen) { p ->
                bottoms += p.screen.lines.last()
                !isWaterConfirm(p.screen) && !isWaterPrompt(p.screen)
            }
        } catch (e: UnexpectedScreenException) {
            return bottoms.firstNotNullOfOrNull(::waterBallFailure) ?: WaterBallResult.UNKNOWN
        }
        return bottoms.firstNotNullOfOrNull(::waterBallFailure)
            // 「訊息送出去了! 」；「再補上一粒! 」原始碼沒有、BePTT 有認，也認
            ?: if (bottoms.any { it.contains("送出去了") || it.contains("再補上一粒") }) WaterBallResult.SENT else WaterBallResult.PROBABLY_SENT
    }

    /** 還沒問要不要丟就跳出認不得的任意鍵訊息：沒有丟，把 PTT 的話丟出來（不猜成對方不在站上）。 */
    private fun unexpectedAnyKey(page: Page): Nothing {
        val said = page.screen.lines.last().replace("[按任意鍵繼續]", "").replace("◆", "").trim()
        throw UnexpectedScreenException(if (said.isEmpty()) "PTT 沒有問水球的內容，沒有丟" else "PTT 說：$said", page.screen)
    }

    /** 最下面一列是不是丟不出去的訊息（pttbbs `chatmsg_write` 的 `outmsg`／`vmsg`）；不是回 null。 */
    private fun waterBallFailure(bottom: String): WaterBallResult? = when {
        // 「對方已不在站上了。」「糟糕! 對方已落跑了(不在站上)! 」；BePTT 還認「不在線上」
        bottom.contains("落跑") || bottom.contains("不在站上") || bottom.contains("不在線上") -> WaterBallResult.OFFLINE
        // 「糟糕! 對方拒收了! 」（對方是關閉，或只收好友而你不是，或把你設成壞人）；BePTT 還認「防水」
        bottom.contains("拒收") || bottom.contains("防水") -> WaterBallResult.REJECTED
        // 「糟糕! 對方不行了! (收到太多訊息) 」
        bottom.contains("不行了") -> WaterBallResult.FULL
        // 「糟糕! 沒送到! 」「系統連線服務異常，請稍候再試。」「抱歉，目前系統異常，暫時無法傳送資料。」
        bottom.contains("沒送到") || bottom.contains("異常") -> WaterBallResult.FAILED
        else -> null
    }

    /** 第 0 列在問水球的內容：「傳給代號:」（pttbbs `call_in` 的 `PROMPT_STD`），沒有「[Y/n]」。 */
    private fun isWaterPrompt(screen: Screen): Boolean = screen.lines.first().trimStart().let { it.startsWith(WATER_PROMPT) && !it.contains("[Y/n]") }

    /** 第 0 列在問要不要丟：「傳給代號: 內容 [Y/n]: 」（pttbbs `chatmsg_confirm_send` 的 `PROMPT_VERIFY`）。 */
    private fun isWaterConfirm(screen: Screen): Boolean = screen.lines.first().trimStart().let { it.startsWith(WATER_PROMPT) && it.contains("[Y/n]") }

    /** 最下面一列「您的呼叫器目前設定為關閉。要打開它嗎?[Y/n]:」（pttbbs `chatmsg_check_own_pager`：自己是關閉時問；BePTT 也認這幾個字）。 */
    private fun isPagerQuestion(screen: Screen): Boolean = screen.lines.last().contains("呼叫器目前設定為關閉")

    /**
     * 從 [from]（按 `s` 跳到的那頁，[searchUserList]）按 PgDn 一頁一頁往下找 [id]：翻到有他的那頁就回那頁，找不到回最後翻到的那頁。
     * 跳到的那頁只會在他前面，差幾頁看排在他前面、名單上不畫的人有多少（見 [inUserList]），所以不限頁數，翻到下面兩種情況才停：
     * - 翻過最後一頁，PTT 繞回第一頁（第一列的編號變小，pttbbs `userlist_cmd_pgdn`）：名單每 10 秒換一份快照
     *   （`USERLIST_SNAPSHOT_EXPIRE_SECS`），翻的途中他可能往前移到翻過的頁，所以重搜一次、從新跳到的那頁再翻，最多 [USER_LIST_SCAN_ROUNDS] 輪
     * - 翻了 [userListScanMs] 還沒找到
     */
    private suspend fun pageDownTo(from: Page.UserList, id: String): Page.UserList {
        val started = TimeSource.Monotonic.markNow()
        var page = from
        var round = 1
        while (ScreenParser.userRow(page.screen, id) == null) {
            if (started.elapsedNow().inWholeMilliseconds >= userListScanMs) return page
            val first = ScreenParser.userListFirstNumber(page.screen)
            val next = pressOrNothing(Keys.PAGE_DOWN, page) { it is Page.UserList } as? Page.UserList ?: return page
            val wrapped = first != null && (ScreenParser.userListFirstNumber(next.screen) ?: Int.MAX_VALUE) <= first
            page = when {
                !wrapped || ScreenParser.userRow(next.screen, id) != null -> next
                ++round > USER_LIST_SCAN_ROUNDS -> return next
                else -> searchUserList(next, id).takeIf { it.second }?.first ?: return next
            }
        }
        return page
    }

    /**
     * 使用者名單 [list] 上按 `s`（「請輸入使用者代號:」）打 [id] Enter（pttbbs `userlist_search_online_user`）：回搜尋之後的名單，
     * 與 PTT 有沒有跳（[ScreenParser.userListHeads] 跟按 `s` 之前不一樣：換了頁或游標動了）。
     * 沒有這個人時輸入框可能不收、一直停在那裡（等一下還在就 Ctrl-C 取消），或跳一個任意鍵的訊息（按掉）。
     */
    private suspend fun searchUserList(list: Page.UserList, id: String): Pair<Page.UserList, Boolean> {
        val before = ScreenParser.userListHeads(list.screen)
        val prompt = press("s", list) { isUserIdPrompt(it.screen) }
        send(clean(id) + Keys.ENTER)
        var after = withTimeoutOrNull(SHORT_TIMEOUT_MS) { awaitPage(after = prompt.screen) { !isUserIdPrompt(it.screen) } }
            ?: run {
                rerunIfBall()
                press(Keys.ctrl('C'), awaitQuiet()) { !isUserIdPrompt(it.screen) }
            }
        rerunIfBall() // 代號的第一個字可能被吃掉，跳到別人那裡
        if (after is Page.PressAnyKey) after = press(Keys.ENTER, after) { it !is Page.PressAnyKey }
        val found = after as? Page.UserList ?: throw UnexpectedScreenException("搜尋之後沒有回到使用者名單", after.screen)
        return found to (ScreenParser.userListHeads(found.screen) != before)
    }

    /** 使用者名單上把游標用上下鍵移到 [id] 在的第 [target] 列；游標認不出來就用終端的游標那一列。 */
    private suspend fun cursorOnUser(list: Page.UserList, id: String, target: Int): Page.UserList {
        val cursor = ScreenParser.userListCursor(list.screen) ?: list.screen.cursorRow
        if (cursor == target) return list
        val move = if (target > cursor) Keys.DOWN.repeat(target - cursor) else Keys.UP.repeat(cursor - target)
        return (press(move, list) { it is Page.UserList && ScreenParser.userRow(it.screen, id) != null } as Page.UserList)
            .also { rerunIfBall() } // 少按一下就停在別人那列
    }

    /**
     * 走到使用者名單、讓 [id] 那一列出現在畫面上，把名單交給 [block]（[id] 不在站上、找不到是 null；它可以繼續在名單上按鍵）。
     * 畫面上沒有 [id]：列全部的名單按 `s`（「請輸入使用者代號:」）打代號 Enter 跳過去，輸入框沒有收（還停在那裡）就 Ctrl-C 取消；
     * 只列好友的名單不能搜尋，先按 `f` 換成列全部。做完（或 [block] 失敗）把問到一半的取消掉、換過的「只列好友」換回來、左鍵退回主選單。
     *
     * 搜尋（[searchUserList]）跳到的那一頁不一定有他：pttbbs `userlist_search_online_user` 算第幾頁時只數排在他前面、名單上會畫出來的人，
     * `pickup` 畫一頁時卻從快照裡的原始位置算起，沒畫出來的人（隱身、紫隱、把你設成壞人的、自己、畫在最上面朋友區與板友區的人）也佔位置，
     * 所以只會跳到他前面、不會跳過頭。名單的一般區照連線在 utmp 的位置排（不是照代號），差幾頁看他前面有多少隱身的人，可以差很多頁。
     * 搜尋有跳、畫面上還沒有他，就按 PgDn 往下翻著找（[pageDownTo]）。沒跳是 PTT 不認這個代號：補完只列得出名單上看得到的人
     * （`complete_online_user`：不在站上、隱身、把你設成壞人），或他剛上站、名單的快照還沒有他，不翻。
     */
    private suspend fun <T> inUserList(id: String, block: suspend (Page.UserList?) -> T): T {
        val main = goToMainMenu()
        val talk = press("t" + Keys.ENTER, main, ::isTalkMenu)
        var list = pressMenuItem(talk, "休閒聊天區", USER_LIST_ITEM) { it is Page.UserList } as Page.UserList
        var switched = false
        try {
            if (ScreenParser.userRow(list.screen, id) == null && list.friendsOnly) {
                list = press("f", list) { it is Page.UserList && !it.friendsOnly } as Page.UserList
                switched = true
            }
            if (ScreenParser.userRow(list.screen, id) == null) {
                val (found, jumped) = searchUserList(list, id)
                list = if (jumped) pageDownTo(found, id) else found
            }
            return block(list.takeIf { ScreenParser.userRow(it.screen, id) != null })
        } finally {
            // 盡量退回主選單；這裡再出錯就算了（下一個操作自己會從現在的畫面走）
            withContext(NonCancellable) {
                try {
                    var page = awaitQuiet()
                    repeat(MAX_STEPS) {
                        val screen = page.screen
                        page = when {
                            page is Page.MainMenu -> return@withContext
                            isWaterConfirm(screen) || isPagerQuestion(screen) -> press("n" + Keys.ENTER, page) { true }
                            isWaterPrompt(screen) || isUserIdPrompt(screen) -> press(Keys.ctrl('C'), page) { true }
                            page is Page.PressAnyKey -> press(Keys.ENTER, page) { true }
                            page is Page.UserList && switched && !(page as Page.UserList).friendsOnly -> {
                                switched = false
                                press("f", page) { it is Page.UserList }
                            }
                            page is Page.UserList || isTalkMenu(page) -> press(Keys.LEFT, page) { it !is Page.Unknown }
                            else -> return@withContext
                        }
                    }
                } catch (_: UnexpectedScreenException) {
                } catch (_: SessionClosedException) {
                }
            }
        }
    }

    /** 使用者名單按 `s` 的輸入框（pttbbs `CompleteOnlineUser`：第 1 列「請輸入使用者代號:」）。 */
    private fun isUserIdPrompt(screen: Screen): Boolean = screen.lines.any { it.contains("請輸入使用者代號") }

    /**
     * 讀自己的簽名檔（App 設定頁「預設簽名檔」的預覽）：走到主選單，`u` Enter 進【個人設定區】，游標移到「【個人檔案】」那項 Enter，
     * 再移到「編輯簽名檔」那項 Enter（pttbbs `u_editsig`）：PTT 清掉畫面，第 2 列起印每一個簽名檔（`showsignature`：
     * 一列青色的「【 簽名檔.N 】」，下面最多 6 列內容），第 0 列問「簽名檔 (E)編輯 (D)刪除 (Q)取消？[Q] 」。
     * 一頁放不下時問句多一個「(N)翻頁」：答 n 換下一批，翻過最後一批會繞回第一批，看到沒有更後面的號碼就停。
     * 讀完答 Enter（預設 Q，取消）、左鍵兩次退回主選單。**只答 n 與 Enter**：e 是編輯、d 是刪除，不碰。
     * 一個簽名檔都沒有回空的。照號碼排。
     */
    suspend fun signatures(): List<SignatureFile> = navigate {
        val main = goToMainMenu()
        val user = press("u" + Keys.ENTER, main) { it is Page.UserMenu || it.hasMenuItem(MY_FILES_ITEM) }
        val files = pressMenuItem(user, "個人設定區", MY_FILES_ITEM) { it.hasMenuItem(EDIT_SIGNATURE_ITEM) }
        var page = pressMenuItem(files, "個人檔案", EDIT_SIGNATURE_ITEM, ::isSignatureList)
        val found = sortedMapOf<Int, SignatureFile>()
        for (turn in 0 until MAX_SIGNATURE_PAGES) {
            val seen = found.keys.maxOrNull() ?: 0
            val shown = ScreenParser.signatures(page.screen)
            // 上一批最後一個可能只印了一半、這一批重印一次完整的：留列數多的
            for (file in shown) if (file.lines.size >= (found[file.number]?.lines?.size ?: 0)) found[file.number] = file
            // 這一批沒有更後面的號碼：全部看過了（已經繞回第一批）
            if (turn > 0 && shown.none { it.number > seen }) break
            if (!page.screen.lines.first().contains("(N)翻頁")) break
            page = press("n" + Keys.ENTER, page, ::isSignatureList)
        }
        val back = press(Keys.ENTER, page) { it.hasMenuItem(EDIT_SIGNATURE_ITEM) }
        val up = press(Keys.LEFT, back) { it is Page.MainMenu || (it !is Page.Unknown && !it.hasMenuItem(EDIT_SIGNATURE_ITEM)) }
        if (up !is Page.MainMenu) press(Keys.LEFT, up) { it is Page.MainMenu }
        found.values.toList()
    }

    /** 選單上有一項的字裡有 [item]（「(M)y Files 【個人檔案】」「(S)ignature 編輯簽名檔」）；標題列不算。 */
    private fun Page.hasMenuItem(item: String): Boolean = screen.lines.drop(1).any { it.contains(item) && MENU_ITEM.containsMatchIn(it) }

    /**
     * 編輯簽名檔的畫面在等答案：第 0 列是「簽名檔 (E)編輯 (D)刪除 …？[Q]」，後面還沒有打字
     * （答 n 換下一批時，字先印在問句後面、之後才整個重畫：列尾不是「[Q]」的是重畫之前的畫面）。
     */
    private fun isSignatureList(page: Page): Boolean =
        page.screen.lines.first().let { it.startsWith("簽名檔 (E)編輯") && it.trimEnd().endsWith("[Q]") }

    /**
     * 不是 App 要去的、但知道怎麼不動任何東西就退出來的畫面（各個「走到某一頁」認不出畫面時先問這裡）：退出來、回傳之後的畫面；不是這種回 null。
     * - 進板時問要不要投票、選哪一個投票（[Page.VotePrompt]，pttbbs `b_notes_poll`、`poll_choose`）：Enter 就是預設的 N（晚點再說／離開）
     * - 投票箱（[Page.VoteBox]，`poll_vote_one`）：打 0 取消（「記得再來投喔!!」、任意鍵），選了一半的也不會投出去
     * - 發文的表單（[Page.PostForm]；[postOptions] 做到一半，使用者就按了返回）：「種類」「標題」各按一次 Ctrl-C（清掉打的字、結束輸入），
     *   標題空的 PTT 就不發（`do_general`）
     * - 「查詢網友」的輸入框（[queryUser] 做到一半，使用者就切走）：Ctrl-C，不查、回到【休閒聊天區】（`complete_engine`）
     * 投票的輸入框最多 3 個字：先送 [VOTE_INPUT] 個退格，在終端畫面打到一半的字不會跟著送出去。
     * 進板的鍵是一次送出去的（[enterBoard]），後面的 End 被這個輸入框吃掉，所以退出來之後列表停在 PTT 記得的位置（要最新那頁時 [goToNewest] 會走過去）。
     */
    private suspend fun leaveStray(page: Page): Page? = when (page) {
        is Page.VotePrompt ->
            press(Keys.BACKSPACE.repeat(VOTE_INPUT) + Keys.ENTER, page) { it !is Page.VotePrompt && it !is Page.Unknown }
        is Page.VoteBox ->
            press(Keys.BACKSPACE.repeat(VOTE_INPUT) + "0" + Keys.ENTER, page) { it !is Page.VoteBox && it !is Page.Unknown }
        is Page.PostForm -> {
            val titlePrompt = if (page.titleAsked) page else press(Keys.ctrl('C'), page) { it is Page.PostForm && it.titleAsked }
            press(Keys.ctrl('C'), titlePrompt) { it !is Page.PostForm && it !is Page.Unknown }
        }
        else -> if (isQueryPrompt(page.screen)) press(Keys.ctrl('C'), page, ::isTalkMenu) else null
    }

    /** 【休閒聊天區】的「查詢網友」在等代號（pttbbs `t_query`：第 0 列「【查詢網友】」、第 1 列「請輸入使用者代號:」）。 */
    private fun isQueryPrompt(screen: Screen): Boolean = screen.lines.first().contains("查詢網友") && isUserIdPrompt(screen)

    /**
     * 終端停在編輯器（或 Ctrl-X 之後的「確定要儲存檔案嗎？」）時放棄它：Ctrl-X、a（「文章 沒有 存入」），等畫面離開編輯器。
     * App 走不到要去的頁面、使用者按了「放棄編輯」才叫（編輯器裡的字會不見，App 不自己決定）。不在編輯器就什麼都不做。
     * 之後停在哪（列表、信箱、任意鍵的訊息）由下一次走路自己處理。
     */
    suspend fun abandonEditor(): Unit = navigate { abandonEditor(awaitQuiet()) }

    private suspend fun abandonEditor(page: Page) {
        val prompt = when (page) {
            is Page.Editor -> press(Keys.ctrl('X'), page) { it is Page.SavePrompt }
            is Page.SavePrompt -> page
            else -> return
        }
        press("a" + Keys.ENTER, prompt) { it !is Page.SavePrompt && it !is Page.Editor && it !is Page.Unknown }
    }

    /**
     * 走到別頁途中的「按任意鍵繼續」：按掉。信箱超過上限時在私人信件區按左鍵，PTT 先說「您保存信件數目 N 超出上限 M, 請整理」、
     * 再把游標移到 R、不讓離開（pttbbs `menu.c` 的 `menu_cmd_left`）：App 不刪信，走不出去，按掉之後丟 [RefusedException]。
     */
    private suspend fun dismissOnTheWay(p: Page.PressAnyKey): Page {
        if (p.screen.lines.any { it.contains("保存信件數目") && it.contains("超出上限") }) {
            press(Keys.ENTER, p) { it !is Page.PressAnyKey }
            throw RefusedException(MAILBOX_OVER_LIMIT, p.screen)
        }
        return press(Keys.ENTER, p) { it !is Page.Unknown }
    }

    /** 走到主選單：看板、文章、我的最愛、分類、信箱、休閒聊天區、個人設定區按左鍵一層一層退出來。 */
    private suspend fun goToMainMenu(): Page.MainMenu {
        var page = awaitQuiet()
        repeat(MAX_STEPS + 2) {
            page = when (val p = page) {
                is Page.MainMenu -> return p
                is Page.BoardNamePrompt -> press(Keys.BACKSPACE.repeat(p.typed.length) + Keys.ENTER, p) { it !is Page.BoardNamePrompt }
                is Page.BoardKeywordPrompt -> press(Keys.ENTER, p) { it !is Page.BoardKeywordPrompt }
                is Page.MoveFavoritePrompt -> press(Keys.ENTER, p) { it !is Page.MoveFavoritePrompt }
                is Page.PressAnyKey -> dismissOnTheWay(p)
                is Page.Favorites, is Page.ArticleList, is Page.ArticleView, is Page.ClassRoot, is Page.MailMenu, is Page.MailList, is Page.TalkMenu, is Page.UserList, is Page.UserMenu ->
                    press(Keys.LEFT, p) { it !is Page.Unknown }
                else -> leaveStray(p) ?: throw UnexpectedScreenException("認不出現在的畫面，走不到主選單", p.screen)
            }
        }
        throw UnexpectedScreenException("按了 ${MAX_STEPS + 2} 次還沒到主選單", page.screen)
    }

    fun close() {
        reader?.cancel()
        transport.close()
        _closed.value = true
        _screens.value = terminal.snapshot()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 15_000L
        const val LOGIN_TIMEOUT_MS = 45_000L

        /** 畫面幾毫秒沒變就當它畫完了。 */
        const val QUIET_MS = 80L

        /** 文章列表畫到一半停住時最多等多久（[Page.Drawing]）：後半段晚到就等到它，一直沒來就照現在的畫面。 */
        const val LIST_STALL_MS = 2_000L

        /** 列表上找位移了的文章（[moveTo]）最多移幾次游標。 */
        private const val MAX_MOVES = 3

        /** 要動的那篇不在列表上了（[moveTo]）。 */
        const val ARTICLE_GONE = "找不到這篇文章：可能被刪了、改了標題，或列表變了。請重新整理列表再試"

        /** 發文打內文時等編輯器畫完：內文長的話回應分好幾段來，安靜久一點才算。 */
        const val BODY_QUIET_MS = 600L

        /** 清發文範本：一輪送幾個 Ctrl-Y（編輯器一頁 23 列）、最多幾輪。 */
        const val TEMPLATE_ROWS = 23
        const val TEMPLATE_ROUNDS = 20

        /** 登入途中停在認不出來的畫面多久，才按 Enter 推它一下。 */
        const val NUDGE_MS = 1_500L

        /** 走到某一頁最多按幾次鍵（每次都要看到畫面變了、認得出來）。 */
        const val MAX_STEPS = 6

        /** 一串鍵的第一個被水球吃掉時，整個操作最多從頭再做幾次（[navigate]）。 */
        const val MAX_RERUNS = 2

        /** 標題的輸入框前面的字（發文 `do_general`、改標題 `edit_title`）：後面可能有預填的。 */
        const val TITLE_LABEL = "標題："

        /** 回文、回信改標題的輸入框前面的字：後面預填「Re: 原標題」。 */
        const val NEW_TITLE_LABEL = "新標題："

        /** 投票的輸入框最多幾個字（pttbbs `poll_choose` 的 `ans[4]`、`poll_vote_one` 的 `vote[4]`）。 */
        private const val VOTE_INPUT = 3

        /**
         * 看板列表最多疊幾層（主選單 →【分類看板】→ 分類 → 子分類…）：從看板列表退回主選單一律送這麼多個左鍵，
         * 多的在主選單上只移游標（pttbbs `menu_cmd_left`）。
         */
        const val MAX_LIST_DEPTH = 4

        /** 進一個板最多一次送出幾次（[goToBoard]）：在列表裡進不去再從主選單試一次。 */
        const val MAX_ENTER_TRIES = 2

        /** 刪文、改標題、編輯這些 PTT 不給做時一個字都不回的操作：等多久沒反應就算了。 */
        const val SHORT_TIMEOUT_MS = 4_000L

        /** 登入失敗的訊息最多接畫面上的幾個字（[withScreenText]）。 */
        private const val SCREEN_TEXT_CHARS = 200

        /**
         * 收到水球之後試送第一個鍵（[sendPastWaterBall]）：等多久 PTT 一個 byte 都沒回，就算那個鍵被拿去收掉水球了。
         * 太短的話 PTT 慢一點就會把第一個鍵多送一次；太長的話被吃掉時要多等這麼久才補送。
         */
        const val WATER_BALL_KEY_MS = 2_000L

        /** 找板名的候選清單最多翻幾頁（一頁一百多個）。 */
        const val MAX_COMPLETION_PAGES = 4

        /** 中文關鍵字找看板最多翻幾頁（一頁 [BOARDS_PER_PAGE] 個）。 */
        const val MAX_BOARD_PAGES = 5
        /** 我的最愛最多翻幾頁（一頁 [BOARDS_PER_PAGE] 個）。 */
        const val MAX_FAVORITE_PAGES = 30
        /** 【分類看板】根目錄一頁 16 項（第 7 列起），線上三十幾項 */
        const val MAX_CLASS_PAGES = 4
        /** 信箱從最新的往前最多讀 10 頁（200 封） */
        const val MAX_MAIL_PAGES = 10
        /** 看板列表的第一列（上面是標題列、說明列、欄名列，pttbbs `choose_board` 的 `header_lines = 3`）。 */
        const val BOARD_LIST_FIRST_ROW = 3
        const val BOARDS_PER_PAGE = 20

        /** 「複製全文」最多翻幾頁（一頁 22 行，500 頁是一萬多行，幾千則推文的爆文也夠）。 */
        const val MAX_ARTICLE_PAGES = 500

        /** 文章一頁（第 2 頁起）有幾行：23 列全是文章（「第 22~44 行」）；PgDn 從一頁的最後一行接下去。 */
        const val PAGE_LINES = 22

        /** 【休閒聊天區】裡進使用者名單的那一項（pttbbs `talklist`：「Users 線上使用者列表」）。 */
        private const val USER_LIST_ITEM = "線上使用者"

        /**
         * 使用者名單搜尋之後往下翻著找人最多翻多久（[pageDownTo]）。一頁 20 人，每翻一頁一來一回大約 0.1～0.3 秒：
         * 一分鐘翻得過兩三百頁，也就是排在他前面、名單上不畫的人有幾千個也找得到。
         */
        const val USER_LIST_SCAN_MS = 60_000L

        /** 使用者名單翻到繞回第一頁之後重搜、再翻一輪，最多幾輪（[pageDownTo]）。 */
        const val USER_LIST_SCAN_ROUNDS = 2

        /** 使用者代號：2～12 個英數字、英文字母開頭（pttbbs `is_validuserid`）。水球的「★」後面不是這個樣子的（「暱稱小天使」）不是代號。 */
        private val BARE_USER_ID = Regex("""[A-Za-z][A-Za-z0-9]{1,11}""")

        /** 丟水球時同一個代號最多試名單上的幾列（對方同時登入好幾個）。 */
        const val USER_LIST_SAME_ID_ROWS = 5

        /** Ctrl-R 的訊息視窗的標題（pttbbs `CHAT_CAP_MESSAGE`）。 */
        private const val CHAT_TITLE = "聊天訊息"

        /** 問水球內容的提示、訊息視窗的輸入列，後面接「代號:」（pttbbs `PROMPT_STD`、`PROMPT_VERIFY`）。 */
        private const val WATER_PROMPT = "傳給"

        /** 切呼叫器最多按幾次 `p`（[setPager]）：PTT 輪一圈是三個狀態，按兩次就到得了任何一個。 */
        const val PAGER_PRESSES = 2

        /** 訊息視窗裡找人最多看幾個分頁。 */
        const val MAX_CHAT_TABS = 40

        /**
         * 訊息視窗的系統訊息：時間後面是「◆」（`chat_ui_print_sysmsg` 印的「◆ 對方拒收。」「◆ 對方已不在站上了。」），
         * 或 `chat_msg_deliver` 的錯誤原樣印出來的「糟糕! 沒送到! …」「糟糕! 對方不行了! …」「對方已不在站上了。」「系統連線服務異常，請稍候再試。」。
         */
        private val CHAT_SYSTEM = Regex("""^\d\d:\d\d (◆|糟糕|對方已不在站上|系統連線服務異常)""")

        /** 訊息視窗裡自己丟的：靠右，時間在最後面。 */
        private val CHAT_OUTGOING = Regex("""^\s+\S.* \d\d:\d\d$""")

        /** 紀錄一則最後面的時間（[chatSent] 拿掉它）。 */
        private val TRAILING_TIME = Regex(""" \d\d:\d\d$""")

        /** 一顆水球最多幾個 byte（PTT 的輸入框收得下 60 個，pttbbs `chat.c` 的 `CHAT_INPUT_SIZE`；App 留一點餘裕）。 */
        const val WATER_BALL_MAX_BYTES = 54

        /** 【個人設定區】裡放名片檔、簽名檔的那一項（pttbbs `userlist`：「My Files 【個人檔案】 (名片,簽名檔...)」）。 */
        private const val MY_FILES_ITEM = "【個人檔案】"

        /** 【個人檔案】裡的那一項（pttbbs `myfilelist`：「Signature 編輯簽名檔」）。 */
        private const val EDIT_SIGNATURE_ITEM = "編輯簽名檔"

        /** 簽名檔最多 9 個、一批至少印一個：翻 9 次一定看完。 */
        const val MAX_SIGNATURE_PAGES = 9

        /** 選單的一項：「(S)ignature」（前面可能有游標）。 */
        private val MENU_ITEM = Regex("""^\s*(>|●)?\s*\([A-Za-z0-9]\)""")

        /** 選單的游標：「> (C)lass」或「●(C)lass」（主選單真機是「>」）。 */
        private val MENU_CURSOR = Regex("""^\s*(>|●)\s*\(""")

        /** `my_query` 的一個欄位「《標籤》值」，值到下一個「《」或列尾。 */
        private val USER_FIELD = Regex("""《([^》]+)》([^《]*)""")

        /** 「《ＩＤ暱稱》id (暱稱)」的值。 */
        private val USER_ID = Regex("""(\S+)\s*\((.*)\)\s*""")

        /** 文章檔案開頭的標頭：作者、標題、時間三行（`write_header`）。 */
        const val HEADER_LINES = 3

        /** 編輯器 Esc-L 的提示（pttbbs `prompt_goto_line`）。 */
        const val GOTO_LINE_PROMPT = "跳至第幾行"

        /** 整個列表按 `#` 之後最下面一列的提示（pttbbs `select_by_aid`：「搜尋文章代碼(AID): #」）。 */
        const val AID_PROMPT = "搜尋文章代碼"

        /** 板名只會是這些字（pttbbs `is_validboardname`）：這樣的查詢用板名補完找，其他的用中文關鍵字找。 */
        val BOARD_NAME_CHARS = Regex("""[A-Za-z0-9_\-]+""")

        const val BAD_CREDENTIALS = "密碼不對或無此帳號"

        /** 登入途中 PTT 要使用者自己處理的畫面（[loginBlocker]）。 */
        const val LOGIN_NEEDS_AGREEMENT = "PTT 的使用者條款更新了，要你本人看過、同意才能繼續：請先用其他客戶端登入一次同意條款，再回來用 App"
        const val LOGIN_NEEDS_EMAIL = "PTT 要你先填（或更新）聯絡信箱才能繼續：請先用其他客戶端登入一次填好，再回來用 App"
        const val LOGIN_IDLE_ACCOUNT = "這個帳號太久沒用，PTT 要寄驗證碼到你的聯絡信箱確認是本人才能繼續：請先用其他客戶端登入一次解除，再回來用 App"
        const val LOGIN_NEEDS_ANSWERS = "PTT 要你先回答「異常發文確認」的問題才能繼續：請先用其他客戶端登入一次回答，再回來用 App"
        const val LOGIN_REFUSED = "PTT 現在不讓這個帳號登入"
        const val LOGIN_SUSPENDED = "PTT 暫停了這個帳號的登入，請等時間到了再試，這段時間一直重試可能會更久"
        const val MAILBOX_OVER_LIMIT = "信箱的信超過上限，PTT 要先整理（刪掉一些信）才讓你繼續：App 不能刪信，請到終端畫面或用其他客戶端整理信箱"

        /** 帳號開了兩步驟驗證（2FA）：App 不支援，登入停在 PTT 問驗證碼的地方。 */
        const val TWO_FACTOR = "這個帳號開了兩步驟驗證（2FA），App 還不支援：請在 PTT 的個人設定關掉兩步驟驗證，或用其他客戶端登入"

        /** pttbbs `select_read` 找不到時的訊息。 */
        const val NO_RESULTS = "找不到符合條件的文章"
    }
}
