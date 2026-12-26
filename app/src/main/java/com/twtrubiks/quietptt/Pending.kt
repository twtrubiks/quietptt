package com.twtrubiks.quietptt

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import com.twtrubiks.quietptt.core.ptt.UnconfirmedException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * 發文、回文、寫信送出去的那一次：在送（[active]）、送好了（[done]）、出錯（[error]；[unconfirmed]：已經存檔了才出錯，可能送出去了，不給重試）。
 * 放在 [PendingSends] 裡（[rememberPending]），不放在頁面的 `remember`。
 */
class Sending {
    var active by mutableStateOf(false)
    var done by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var unconfirmed by mutableStateOf(false)
}

/**
 * 每一頁送出去的事（發文、回文、寫信、編輯文章、推文、改標題、刪文）送到哪了，與文章頁的 AI 摘要（[SummaryJob]），
 * 照那一頁的 [Route.key] 存一份（一頁不只一件就各取一個名字），放在 [AppContainer.pending]：
 * 跟著那一頁在 stack 上的時間活（[QuietPttApp] 把那一頁拿掉時 [forget]），不跟著畫面。
 *
 * 送出途中畫面被拆掉重建（轉螢幕、切到別的 App 被系統收掉、上面疊了終端畫面或水球對話），回來還接得上：
 * 送好了照樣回上一頁，還在送照樣轉圈。放在頁面的 `remember` 的話，重建的那一頁不知道送過了，
 * 只剩 rememberSaveable 留著的標題與內文，看起來像還沒送，再按一次就發兩篇；摘要則是要重送一次、多花一次錢。只在主執行緒用。
 */
class PendingSends {
    private val byRoute = HashMap<String, HashMap<String, Any>>()

    /** [routeKey] 那一頁叫 [name] 的那一份，還沒有就用 [create] 建一份。 */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> of(routeKey: String, name: String = "", create: () -> T): T =
        byRoute.getOrPut(routeKey) { HashMap() }.getOrPut(name, create) as T

    /**
     * [routeKey] 那一頁拿掉了：忘掉它的每一份（還在送的話送完也沒人看，下次進同一頁從頭來）。
     * 是 [AutoCloseable] 的就關掉（AI 摘要還在等模型就停）。
     */
    fun forget(routeKey: String) {
        byRoute.remove(routeKey)?.values?.forEach { (it as? AutoCloseable)?.close() }
    }
}

/** [what]（「推文」「修改標題」「刪除」）沒做成的說法。最後確認送出去之後才出錯的（[UnconfirmedException]）不說失敗：可能已經做成了。 */
fun failureText(what: String, e: Exception): String =
    if (e is UnconfirmedException) "$what${e.message}" else "${what}失敗：${e.message ?: e::class.simpleName}"

/**
 * 還沒讓使用者看到的失敗訊息（推文、改標題、刪文），[QuietPttApp] 在前景時一則一則跳出來。
 * 放在 [AppContainer]、不放在頁面：送出途中轉螢幕、退到背景被斷線、離開那一頁，失敗了照樣說得到。從哪個執行緒叫都行。
 */
class Notices {
    private val waiting = MutableStateFlow(emptyList<String>())

    fun add(text: String) = waiting.update { it + text }

    /** 有訊息就 [show]，說過的不再說；一直等，取消才停。 */
    suspend fun collect(show: (String) -> Unit) {
        waiting.collect { texts ->
            if (texts.isEmpty()) return@collect
            texts.forEach(show)
            waiting.update { it.drop(texts.size) }
        }
    }
}

/** 現在畫的這一頁的 [Route.key]（[QuietPttApp] 給）：[rememberPending] 照這個找。 */
val LocalRouteKey = staticCompositionLocalOf { "" }

/** 這一頁送出去的事的狀態（[PendingSends]）：頁面重建也是同一份。一頁不只一件就給 [name]。 */
@Composable
fun <T : Any> rememberPending(name: String = "", create: () -> T): T {
    val pending = LocalContext.current.container.pending
    val key = LocalRouteKey.current
    return remember(pending, key, name) { pending.of(key, name, create) }
}
