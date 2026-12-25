package com.twtrubiks.quietptt

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.twtrubiks.quietptt.core.ptt.ArticleText
import com.twtrubiks.quietptt.core.summary.SummaryExchange
import com.twtrubiks.quietptt.core.summary.SummaryModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 摘要做到哪了。 */
enum class SummaryPhase {
    /** 還沒做（或按了「停止」）。 */
    IDLE,

    /** 正在把整篇文章從 PTT 讀完。 */
    READING,

    /** 文章送出去了，模型正在寫。 */
    WRITING,
    DONE,
    FAILED,
}

/** 摘要之後追問的一題：[question] 是使用者問的，模型邊寫 [answer] 邊長，寫完 [done]。 */
@Stable
class SummaryAsk(val id: Int, val question: String) {
    var answer by mutableStateOf("")
        internal set

    /** 回答寫到輸出上限被切斷。 */
    var cutOff by mutableStateOf(false)
        internal set
    var done by mutableStateOf(false)
        internal set
}

/**
 * 文章頁的「AI 摘要」：一篇文章一個，放在 [PendingSends]：跟著文章頁在 stack 上的時間活，頁面重建（轉螢幕、上面疊了別頁、
 * 背景斷線後重登）還在，離開文章才丟（[close]）；不存手機。
 *
 * 按了才做：整篇還沒讀完就先讀完（[SummaryPhase.READING]），再把整篇的字送給 Claude（[SummaryPhase.WRITING]，
 * `ClaudeClient.summarize`），模型邊寫 [text] 邊長。在 App 的 scope 裡跑：讀整篇那段要把 PTT 的流程走完（翻到底、退回列表），
 * 中途不能斷；模型與 effort 用設定頁選的（`summaryModel`、`summaryEffort`）；送出去之後可以 [cancel]（「停止」、離開文章）。關掉摘要頁不會停，再打開看得到做完的。
 *
 * 摘要做完之後可以追問（[ask]）：對著送出去的那一份文章與摘要、前面問過的一起再送一次（`ClaudeClient.ask`），問答接在 [asks]。
 * 追問不重讀文章；重新摘要（[start]）會把問答清掉。
 */
@Stable
class SummaryJob : AutoCloseable {
    /** 摘要頁開著。 */
    var open by mutableStateOf(false)
    var phase by mutableStateOf(SummaryPhase.IDLE)
        private set

    /** 模型寫到目前為止的字。 */
    var text by mutableStateOf("")
        private set

    /** 摘要的是文章的前幾行（送出去的那一份）。 */
    var lines by mutableIntStateOf(0)
        private set

    /** 這次用哪個模型（按下時設定頁選的）；追問也用它。 */
    var model by mutableStateOf(SummaryModel.SONNET)
        private set

    /** 摘要下面要另外說的：文章太長只摘要了前面、摘要被切斷、按了「停止」只寫到一半。 */
    var note by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** 追問的問答，照問的順序；最後一個可能還在寫。沒答成的不留（問題放回 [question]）。 */
    val asks = mutableStateListOf<SummaryAsk>()

    /** 輸入框裡正在打的問題。 */
    var question by mutableStateOf("")

    /** 上一題沒答成的原因。 */
    var askError by mutableStateOf<String?>(null)
        private set

    /** 問答變長時摘要頁跟著捲到最下面（[keepsFollowing]）。問了新的一題、沒答成的原因出來就跟；使用者自己往上捲就不跟。 */
    var following by mutableStateOf(true)
        internal set

    val running: Boolean get() = phase == SummaryPhase.READING || phase == SummaryPhase.WRITING

    /** 有一題模型還在答。 */
    val asking: Boolean get() = asks.lastOrNull()?.done == false

    private var job: Job? = null
    private var askJob: Job? = null
    private var nextAsk = 0

    /** 送給模型的那一份文章與它的看板：追問時原樣再送。 */
    private var sent: ArticleText? = null
    private var sentBoard = ""

    /**
     * 開始做（已經在做就不管）。[current] 是文章頁現在讀到的；不完整就叫 [readWhole] 把整篇讀完
     * （`Session.wholeArticle`，讀完的順便放上畫面）。
     */
    fun start(container: AppContainer, board: String, current: ArticleText, readWhole: suspend () -> ArticleText) {
        if (running) return
        askJob?.cancel()
        asks.clear()
        askError = null
        following = true
        sent = null
        phase = SummaryPhase.READING
        text = ""
        note = null
        error = null
        // AppContainer.scope 沒有例外處理器：例外一律在這裡接住
        job = container.scope.launch {
            try {
                val key = container.claudeKey.load() ?: throw IllegalStateException("讀不到 API key，請到設定重新填")
                // 讀整篇不能半路停（PTT 會卡在文章中間）；要停等讀完再停
                val whole = if (current.complete) current else withContext(NonCancellable) { readWhole() }
                ensureActive()
                lines = whole.lastLine
                model = container.summaryModel.value
                phase = SummaryPhase.WRITING
                val summary = container.claude.summarize(key, board, whole, model, container.summaryEffort.value) { text = it }
                text = summary.text
                note = listOfNotNull(
                    "文章太長，只摘要了前 ${whole.lastLine} 行".takeUnless { whole.complete },
                    "摘要太長，後面被切掉了".takeIf { summary.cutOff },
                ).joinToString("；").ifEmpty { null }
                sent = whole
                sentBoard = board
                phase = SummaryPhase.DONE
            } catch (e: CancellationException) {
                // 寫出來的字留著，下面說只寫到一半
                if (text.isNotEmpty()) note = "已經停止，只寫到這裡"
                phase = SummaryPhase.IDLE
                throw e
            } catch (e: Exception) {
                error = e.message ?: e::class.simpleName
                phase = SummaryPhase.FAILED
            }
        }
    }

    /**
     * 把 [question] 送去問（摘要做完才能問；上一題還在答、沒打字就不管）。模型邊寫，[asks] 最後那一個的回答邊長。
     * 沒答成（失敗、按了「停止」）那一題不留，問題放回輸入框。
     */
    fun ask(container: AppContainer) {
        val whole = sent ?: return
        val asked = question.trim()
        if (phase != SummaryPhase.DONE || asking || asked.isEmpty()) return
        val earlier = asks.map { SummaryExchange(it.question, it.answer) }
        val summary = text
        val ask = SummaryAsk(nextAsk++, asked)
        asks += ask
        question = ""
        askError = null
        following = true
        // AppContainer.scope 沒有例外處理器：例外一律在這裡接住
        askJob = container.scope.launch {
            try {
                val key = container.claudeKey.load() ?: throw IllegalStateException("讀不到 API key，請到設定重新填")
                val answer = container.claude.ask(
                    key, sentBoard, whole, summary, earlier, asked, model, container.summaryEffort.value,
                ) { ask.answer = it }
                ask.answer = answer.text
                ask.cutOff = answer.cutOff
                ask.done = true
            } catch (e: CancellationException) {
                giveBack(ask)
                throw e
            } catch (e: Exception) {
                askError = e.message ?: e::class.simpleName
                following = true
                giveBack(ask)
            }
        }
    }

    /** 沒答成的那一題拿掉；輸入框還空著就把問題放回去，不用重打。 */
    private fun giveBack(ask: SummaryAsk) {
        if (asks.remove(ask) && question.isBlank()) question = ask.question
    }

    /** 正在答的那一題不要了（「停止」）。 */
    fun cancelAsk() {
        askJob?.cancel()
    }

    /** 停下來（「停止」、離開文章）：正在讀整篇的話等那段讀完才停。 */
    fun cancel() {
        job?.cancel()
        askJob?.cancel()
    }

    /** 離開文章了（[PendingSends.forget]）。 */
    override fun close() = cancel()
}

/**
 * 摘要頁捲到 [value]（最底是 [max]）之後，還要不要跟著變長的問答捲到最下面。[following] 是現在有沒有在跟，[seen] 是上一次看到捲在哪。
 * 在最底就跟；位置變小是使用者往上捲，不拉回去；內容變長（位置沒動、最底變遠）不算。
 */
internal fun keepsFollowing(following: Boolean, seen: Int, value: Int, max: Int): Boolean = when {
    value >= max -> true
    value < seen -> false
    else -> following
}

/** 問答變長（還沒答完、答完）時跟著捲到最下面，見 [SummaryJob.following]。沒有問答（只有摘要）時不捲：摘要從頭看。 */
private suspend fun followAnswers(job: SummaryJob, scroll: ScrollState) {
    var seen = scroll.value
    // 等排版好了、最底真的變遠了才捲：照回答的字變了就捲的話，拿到的是排版之前的最底，最後一行會留在輸入框下面
    fun asked() = job.asks.isNotEmpty() || job.askError != null
    snapshotFlow { listOf(scroll.value, scroll.maxValue, asked(), job.following, scroll.isScrollInProgress) }.collect {
        val max = scroll.maxValue
        if (max == Int.MAX_VALUE) return@collect // 還沒排版過
        job.following = keepsFollowing(job.following, seen, scroll.value, max)
        seen = scroll.value
        // 手指還在捲就先不動，放開之後再看一次
        if (asked() && job.following && seen < max && !scroll.isScrollInProgress) {
            try {
                scroll.scrollTo(max)
            } catch (e: CancellationException) {
                // 剛好在這時開始用手指捲：讓給他。是這一頁收掉的話照樣停
                currentCoroutineContext().ensureActive()
            }
            seen = scroll.value
        }
    }
}

/**
 * 「AI 摘要」那一頁（蓋滿整個畫面的對話框，返回鍵或「←」收起來）：讀整篇、等模型時轉圈；模型開始寫就邊寫邊顯示；
 * 摘要下面一行小字說是誰寫的、依哪幾行。字跟文章本文一樣大，跟著「文章字級」，可以長按選字。
 * 右上的按鈕照狀態：模型在寫是「停止」、做完是「重新摘要」與「複製」、失敗是「重試」；停在一半是「重新摘要」，寫出來的留著。
 * [canStart]：文章頁讀到文章了，才能（重新）摘要；頁面重建之後文章要再打開一次，那幾秒先不能按。
 *
 * 摘要做完之後最下面有一列輸入框與「問」：問這篇文章或摘要（[onAsk]），問答接在摘要下面往下長、自己捲到底（自己往上捲了就不拉回去）；
 * 模型在答時「問」變成「停止」。
 */
@Composable
fun SummaryPage(
    job: SummaryJob,
    canStart: Boolean,
    onRestart: () -> Unit,
    onAsk: () -> Unit,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        // 蓋滿整個視窗；系統列與鍵盤的位置自己讓（safeDrawingPadding）
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(Modifier.fillMaxSize().then(DialogTestTags), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().testTag("summary_page")) {
                AppBar("AI 摘要", onBack = onDismiss) {
                    when {
                        job.phase == SummaryPhase.WRITING ->
                            TextButton(onClick = job::cancel, modifier = Modifier.testTag("summary_stop")) { Text("停止") }
                        // 還在答追問時先不給重做：重做會把問答清掉
                        job.phase == SummaryPhase.DONE && !job.asking -> {
                            TextButton(onClick = onRestart, enabled = canStart, modifier = Modifier.testTag("summary_again")) { Text("重新摘要") }
                            TextButton(onClick = { onCopy(job.text) }, modifier = Modifier.testTag("summary_copy")) { Text("複製") }
                        }
                        job.phase == SummaryPhase.FAILED || job.phase == SummaryPhase.IDLE ->
                            TextButton(onClick = onRestart, enabled = canStart, modifier = Modifier.testTag("summary_retry")) {
                                Text(if (job.phase == SummaryPhase.FAILED) "重試" else if (job.text.isEmpty()) "開始摘要" else "重新摘要")
                            }
                        else -> {}
                    }
                }
                val scroll = rememberScrollState()
                LaunchedEffect(job, scroll) { followAnswers(job, scroll) }
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(16.dp)) {
                    ArticleTextScale { SummaryBody(job) }
                }
                if (job.phase == SummaryPhase.DONE) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(
                        Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = job.question,
                            onValueChange = { job.question = it },
                            placeholder = { Text("問這篇文章或摘要") },
                            maxLines = 4,
                            modifier = Modifier.weight(1f).testTag("summary_question"),
                        )
                        if (job.asking) {
                            TextButton(onClick = job::cancelAsk, modifier = Modifier.testTag("summary_ask_stop")) { Text("停止") }
                        } else {
                            TextButton(onClick = onAsk, enabled = job.question.isNotBlank(), modifier = Modifier.testTag("summary_ask")) {
                                Text("問")
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 摘要頁中間會捲的那一段：等待的轉圈、摘要、失敗的原因、小字，下面接追問的問答。 */
@Composable
private fun SummaryBody(job: SummaryJob) {
    val waiting = when {
        job.phase == SummaryPhase.READING -> "正在讀整篇文章…"
        job.phase == SummaryPhase.WRITING && job.text.isEmpty() -> "文章送出去了（${job.lines} 行），等 Claude 回應…"
        job.phase == SummaryPhase.IDLE && job.text.isEmpty() -> "還沒有摘要"
        else -> null
    }
    if (waiting != null) Waiting(waiting, spinning = job.running)
    if (job.text.isNotEmpty()) {
        SelectionContainer {
            Text(job.text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("summary_text"))
        }
    }
    job.error?.let {
        Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("summary_error"))
    }
    job.note?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
    }
    if (job.text.isNotEmpty()) {
        Text(
            "Claude ${job.model.label} 依按下時的 ${job.lines} 行寫的，可能有錯",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
    for (ask in job.asks) {
        key(ask.id) { AskItem(ask) }
    }
    job.askError?.let {
        Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 12.dp).testTag("summary_ask_error"))
    }
}

/** 追問的一題：問題是靠右的泡泡，下面是模型的回答（還沒開始寫就轉圈）。 */
@Composable
private fun AskItem(ask: SummaryAsk) {
    Column(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.align(Alignment.End).widthIn(max = 300.dp),
        ) {
            SelectionContainer {
                Text(
                    ask.question,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp).testTag("summary_asked"),
                )
            }
        }
        Spacer(Modifier.size(8.dp))
        if (ask.answer.isEmpty()) {
            Waiting("等 Claude 回答…", spinning = true)
        } else {
            SelectionContainer {
                Text(ask.answer, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("summary_answer"))
            }
        }
        if (ask.cutOff) {
            Text(
                "回答太長，後面被切掉了",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

/** 一列「在等什麼」：[spinning] 時前面轉圈。 */
@Composable
private fun Waiting(label: String, spinning: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (spinning) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(12.dp))
        }
        Text(label)
    }
}
