package com.twtrubiks.quietptt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.twtrubiks.quietptt.core.ptt.ArticleText
import com.twtrubiks.quietptt.core.summary.SummaryModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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

/**
 * 文章頁的「AI 摘要」：一篇文章一個，跟著文章頁（離開文章就丟，不存手機）。
 *
 * 按了才做：整篇還沒讀完就先讀完（[SummaryPhase.READING]），再把整篇的字送給 Claude（[SummaryPhase.WRITING]，
 * `ClaudeClient.summarize`），模型邊寫 [text] 邊長。在 App 的 scope 裡跑：讀整篇那段要把 PTT 的流程走完（翻到底、退回列表），
 * 中途不能斷；模型與 effort 用設定頁選的（`summaryModel`、`summaryEffort`）；送出去之後可以 [cancel]（「停止」、離開文章）。關掉對話框不會停，再打開看得到做完的。
 */
@Stable
class SummaryJob {
    /** 對話框開著。 */
    var open by mutableStateOf(false)
    var phase by mutableStateOf(SummaryPhase.IDLE)
        private set

    /** 模型寫到目前為止的字。 */
    var text by mutableStateOf("")
        private set

    /** 摘要的是文章的前幾行（送出去的那一份）。 */
    var lines by mutableIntStateOf(0)
        private set

    /** 這次用哪個模型（按下時設定頁選的）。 */
    var model by mutableStateOf(SummaryModel.SONNET)
        private set

    /** 做完之後要另外說的：文章太長只摘要了前面、摘要被切斷。 */
    var note by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    val running: Boolean get() = phase == SummaryPhase.READING || phase == SummaryPhase.WRITING

    private var job: Job? = null

    /**
     * 開始做（已經在做就不管）。[current] 是文章頁現在讀到的；不完整就叫 [readWhole] 把整篇讀完
     * （`Session.wholeArticle`，讀完的順便放上畫面）。
     */
    fun start(container: AppContainer, board: String, current: ArticleText, readWhole: suspend () -> ArticleText) {
        if (running) return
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
                phase = SummaryPhase.DONE
            } catch (e: CancellationException) {
                phase = SummaryPhase.IDLE
                throw e
            } catch (e: Exception) {
                error = e.message ?: e::class.simpleName
                phase = SummaryPhase.FAILED
            }
        }
    }

    /** 停下來（「停止」、離開文章）：正在讀整篇的話等那段讀完才停。 */
    fun cancel() {
        job?.cancel()
    }
}

/**
 * 「AI 摘要」的對話框：讀整篇、等模型時轉圈；模型開始寫就邊寫邊顯示（可以長按選字）；最下面一行小字說是誰寫的、依哪幾行。
 * 左下的按鈕照狀態：模型在寫是「停止」、做完是「重新摘要」與「複製」、失敗是「重試」。「關閉」只是收起來。
 */
@Composable
fun SummaryDialog(job: SummaryJob, onRestart: () -> Unit, onCopy: (String) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        modifier = DialogTestTags,
        onDismissRequest = onDismiss,
        title = { Text("AI 摘要") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                val waiting = when {
                    job.phase == SummaryPhase.READING -> "正在讀整篇文章…"
                    job.phase == SummaryPhase.WRITING && job.text.isEmpty() -> "文章送出去了（${job.lines} 行），等 Claude 回應…"
                    else -> null
                }
                if (waiting != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(waiting)
                    }
                }
                if (job.text.isNotEmpty()) {
                    SelectionContainer { Text(job.text, modifier = Modifier.testTag("summary_text")) }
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
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("summary_close")) { Text("關閉") } },
        dismissButton = {
            when (job.phase) {
                SummaryPhase.WRITING -> TextButton(onClick = job::cancel, modifier = Modifier.testTag("summary_stop")) { Text("停止") }
                SummaryPhase.DONE -> Row {
                    TextButton(onClick = onRestart, modifier = Modifier.testTag("summary_again")) { Text("重新摘要") }
                    TextButton(onClick = { onCopy(job.text) }, modifier = Modifier.testTag("summary_copy")) { Text("複製") }
                }
                SummaryPhase.FAILED, SummaryPhase.IDLE -> TextButton(onClick = onRestart, modifier = Modifier.testTag("summary_retry")) {
                    Text(if (job.phase == SummaryPhase.FAILED) "重試" else "開始摘要")
                }
                SummaryPhase.READING -> {}
            }
        },
    )
}
