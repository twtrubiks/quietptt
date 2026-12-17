package com.twtrubiks.quietptt

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.twtrubiks.quietptt.core.ptt.Session
import com.twtrubiks.quietptt.core.ptt.WaterBall
import com.twtrubiks.quietptt.core.ptt.WaterBallResult
import com.twtrubiks.quietptt.core.terminal.Big5Uao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 一則水球現在怎麼了：別人丟來的一律是 [Received]；自己丟的先 [Sending]，PTT 走完變成 [Done] 或 [Failed]。 */
sealed interface WaterStatus {
    data object Received : WaterStatus
    data object Sending : WaterStatus
    data class Done(val result: WaterBallResult) : WaterStatus

    /** 還沒問到「要不要丟」就出錯：確定沒有丟出去，[reason] 是原因。 */
    data class Failed(val reason: String) : WaterStatus
}

/** 對話裡的一則：[mine] 是自己丟的。[id] 只在這次開 App 裡不重複（列表的 key）。 */
@Stable
class WaterMessage(val id: Long, val mine: Boolean, val text: String, status: WaterStatus) {
    var status by mutableStateOf(status)
}

/** 跟 [peer] 的水球：[messages] 舊的在前面，[unread] 是還沒看的（別人丟來、當時沒開著這個對話）。 */
@Stable
class WaterThread(val peer: String) {
    val messages = mutableStateListOf<WaterMessage>()
    var unread by mutableIntStateOf(0)
}

/** App 不在前景的時候收到的水球：一共 [count] 顆，[peers] 是誰丟的（照先後、不重複）。 */
data class WaterAway(val count: Int, val peers: List<String>)

/**
 * 這次開 App 收到、丟出去的水球，**只在記憶體**：不存手機，App 關掉就沒了（別人的訊息不留在這支手機上）；換帳號登入也清掉。
 * [threads] 一個對象一串，最近有動靜的在最上面；[banner] 是畫面上面那條提醒要顯示的那一顆（沒有就 null）。
 * App 不在前景（[foreground]）的時候收到的不一顆一顆跳：先數著，回到前景時整理成一條 [away]（「你不在的時候收到幾顆水球」）。
 * 都是 Compose 的狀態，畫面直接讀。收、丟都在 `AppContainer.scope`（不在主執行緒）裡改。
 */
@Stable
class WaterBalls {
    val threads = mutableStateListOf<WaterThread>()
    var banner by mutableStateOf<WaterBall?>(null)
        private set
    var away by mutableStateOf<WaterAway?>(null)
        private set

    @Volatile private var inForeground = true
    private var missed = 0
    private val missedPeers = mutableListOf<String>()

    /** 現在開著跟誰的對話頁（小寫）：他丟來的不跳提醒、不算沒看。 */
    @Volatile private var viewing: String? = null
    @Volatile private var owner: String? = null
    private var nextId = 0L

    /** 還沒看的總共幾顆（「我」那頁的格子上顯示）。 */
    val unread: Int get() = threads.sumOf { it.unread }

    /** 現在登入的是 [account]：跟上次不一樣就全部清掉。 */
    @Synchronized
    fun signedIn(account: String) {
        if (owner.equals(account, ignoreCase = true)) return
        owner = account
        threads.clear()
        banner = null
        away = null
        missed = 0
        missedPeers.clear()
    }

    /** App 到了前景（[on]）、退到背景：回到前景時把不在的時候收到的整理成 [away]。 */
    @Synchronized
    fun foreground(on: Boolean) {
        inForeground = on
        if (!on || missed == 0) return
        away = WaterAway(missed, missedPeers.toList())
        missed = 0
        missedPeers.clear()
    }

    /** 跟 [peer] 的那一串（不分大小寫）；沒有就開一串、放最上面。 */
    @Synchronized
    fun thread(peer: String): WaterThread =
        threads.firstOrNull { it.peer.equals(peer, ignoreCase = true) } ?: WaterThread(peer).also { threads.add(0, it) }

    /** 收到一顆。[notify]（設定「收到水球時提醒」）關著就只記下來、不跳提醒。 */
    @Synchronized
    fun received(ball: WaterBall, notify: Boolean) {
        val thread = bump(ball.from)
        thread.messages += WaterMessage(nextId++, mine = false, text = ball.text, status = WaterStatus.Received)
        if (viewing.equals(ball.from, ignoreCase = true)) return
        thread.unread++
        if (!notify) return
        if (inForeground) {
            banner = ball
        } else {
            missed++
            if (missedPeers.none { it.equals(ball.from, ignoreCase = true) }) missedPeers += ball.from
        }
    }

    /** 「你不在的時候…」那條看過了。[notice] 有給的話，現在顯示的還是它才收掉。 */
    fun dismissAway(notice: WaterAway? = null) {
        if (notice == null || away === notice) away = null
    }

    /** 提醒看過了（按了「回覆」「關閉」，或時間到）。[ball] 有給的話，現在顯示的還是它才收掉。 */
    fun dismissBanner(ball: WaterBall? = null) {
        if (ball == null || banner === ball) banner = null
    }

    /** 對話頁打開（[peer]）、離開（null）：打開就把那一串算看過了，他的提醒也收掉。 */
    @Synchronized
    fun viewing(peer: String?) {
        viewing = peer
        if (peer == null) return
        threads.firstOrNull { it.peer.equals(peer, ignoreCase = true) }?.unread = 0
        if (banner?.from.equals(peer, ignoreCase = true)) banner = null
        if (away?.peers?.all { it.equals(peer, ignoreCase = true) } == true) away = null
    }

    /**
     * 丟一顆給 [peer]：先記成「送出中」，在 [scope]（`AppContainer.scope`，離開那一頁也會把 PTT 的流程走完）裡叫 [Session.throwWaterBall]，
     * 回來把結果記上去。例外一律接住（那個 scope 沒有例外處理器）：還沒問到要不要丟就出錯的是 [WaterStatus.Failed]。不自動重丟。
     */
    fun send(scope: CoroutineScope, session: Session, peer: String, text: String) {
        val message = synchronized(this) {
            WaterMessage(nextId++, mine = true, text = text, status = WaterStatus.Sending).also { bump(peer).messages += it }
        }
        scope.launch {
            message.status = try {
                WaterStatus.Done(session.throwWaterBall(peer, text))
            } catch (e: CancellationException) {
                message.status = WaterStatus.Failed("取消了")
                throw e
            } catch (e: Exception) {
                WaterStatus.Failed((e.message ?: e::class.simpleName ?: "不知道為什麼").lineSequence().first())
            }
        }
    }

    /** [peer] 那一串移到最上面（沒有就開一串）。 */
    private fun bump(peer: String): WaterThread {
        val thread = thread(peer)
        val at = threads.indexOf(thread)
        if (at > 0) {
            threads.removeAt(at)
            threads.add(0, thread)
        }
        return thread
    }
}

/** 一則水球下面那行小字；別人丟來的沒有。 */
fun waterStatusLabel(status: WaterStatus): String? = when (status) {
    WaterStatus.Received -> null
    WaterStatus.Sending -> "送出中…"
    is WaterStatus.Failed -> "沒有送出：${status.reason}"
    is WaterStatus.Done -> when (status.result) {
        WaterBallResult.SENT -> "已送出"
        WaterBallResult.PROBABLY_SENT -> "已送出（PTT 沒有回報結果）"
        WaterBallResult.OFFLINE -> "沒有送出：PTT 說對方不在站上"
        WaterBallResult.NOT_FOUND -> "沒有送出：PTT 的使用者名單上沒有對方（不一定是下站：可能隱身了或剛上站；他丟水球給你之後就回得了）"
        WaterBallResult.REJECTED -> "沒有送出：對方不收水球"
        WaterBallResult.FULL -> "沒有送出：對方有太多水球還沒看"
        WaterBallResult.FAILED -> "沒有送出：PTT 說沒丟到，等一下再試"
        WaterBallResult.NOT_DELIVERED -> "沒有送出：PTT 沒有收下（可能被拒收，或對方收不了），等一下再試"
        WaterBallResult.ANGEL -> "沒有送出：小天使、小主人的水球不能在這裡回，請到終端畫面按 Ctrl-R 回"
        WaterBallResult.PAGER_OFF -> "沒有送出：你的呼叫器是關閉，對方回不了（設定 → 呼叫器）"
        WaterBallResult.UNKNOWN -> "不確定有沒有送出，不會自動重丟"
    }
}

/** 回到前景那條提醒的第一行。 */
fun waterAwayLabel(away: WaterAway): String = "你不在的時候收到 ${away.count} 顆水球"

/** 這個狀態是不是沒丟成（對話頁用紅字）。 */
fun waterStatusFailed(status: WaterStatus): Boolean = when (status) {
    is WaterStatus.Failed -> true
    is WaterStatus.Done -> status.result != WaterBallResult.SENT && status.result != WaterBallResult.PROBABLY_SENT
    else -> false
}

/** 水球的內容整理成一列：換行、控制字元換成空白，頭尾空白去掉。 */
fun cleanWaterText(text: String): String = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()

/** 水球內容不能送的原因（空的、超過 [Session.WATER_BALL_MAX_BYTES] 個 Big5 byte）；可以送回 null。 */
fun waterTextProblem(text: String): String? {
    val clean = cleanWaterText(text)
    val bytes = Big5Uao.encode(clean).size
    return when {
        clean.isEmpty() -> "請輸入內容"
        bytes > Session.WATER_BALL_MAX_BYTES -> "太長了：$bytes／${Session.WATER_BALL_MAX_BYTES}（中文算 2）"
        else -> null
    }
}

/** 代號只會是英數字，2～12 個字、英文字母開頭（pttbbs `is_validuserid`）；丟水球前先擋掉打錯的。 */
fun validUserId(id: String): Boolean = Regex("""[A-Za-z][A-Za-z0-9]{1,11}""").matches(id.trim())
