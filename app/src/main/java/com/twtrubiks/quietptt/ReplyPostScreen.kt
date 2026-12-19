package com.twtrubiks.quietptt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.twtrubiks.quietptt.core.ptt.ArticleSearch
import com.twtrubiks.quietptt.core.ptt.ArticleSummary
import com.twtrubiks.quietptt.core.ptt.PostReply
import com.twtrubiks.quietptt.core.ptt.PostUnconfirmedException
import com.twtrubiks.quietptt.core.ptt.Session
import com.twtrubiks.quietptt.core.terminal.Big5Uao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 回文頁（文章頁下面工具列的「回文」，PTT 的 `y` → (F)看板）：上面一列說回的是誰的哪一篇，標題（預填「Re: 原標題」，可以改）、
 * 簽名檔、「引用原文」（預設勾，PTT 的預設也是引用；引言接在內文下面）、內文。「回文」先問一次再送。只回到看板，不寄給作者。
 *
 * 送出用 [Session.replyPost]：列表上游標移到那篇，先對那一列的作者與標題（[original]，從看板點進來才有），看板變了就不回。
 * 標題沒改就用 PTT 給的（「採用原標題」答 y）。走 App 的 scope（離開這一頁也要把 PTT 那邊的流程走完，不能留在編輯器裡），送的時候不給返回。
 * 發好了 toast、回文章（[onDone]）。失敗顯示原因、「重試」、「切到終端畫面」；存檔之後才出錯（[PostUnconfirmedException]）可能已經發出去了，
 * 只給「回上一頁」（回看板就看得到有沒有發出去）。
 * 記了兩組以上帳號時，標題下面一行「以 代號 回文」（[signedAs]）。
 *
 * 草稿（[ReplyDrafts]，一篇文章一份）同發文頁：打了東西還沒送就要走，先問「要保留這份草稿嗎？」（取消／捨棄草稿／保留草稿）；
 * 進來時這一篇有草稿就問「是否要恢復暫存內容」（刪除暫存／好）。回出去了就刪掉。
 */
@Composable
fun ReplyPostScreen(
    session: Session,
    board: String,
    index: Int,
    search: ArticleSearch?,
    title: String,
    author: String,
    original: ArticleSummary?,
    onDone: () -> Unit,
    onTerminal: () -> Unit,
    onBack: () -> Unit,
    signedAs: String? = null,
) {
    val context = LocalContext.current
    val container = context.container
    val defaultTitle = remember(title) { replyTitle(title) }
    var newTitle by rememberSaveable { mutableStateOf(defaultTitle) }
    // 先帶入設定的「預設內文」，游標在最後面
    var bodyField by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(container.bodyTemplate.value.let { TextFieldValue(it, TextRange(it.length)) })
    }
    val body = bodyField.text
    // 先選好設定的「預設簽名檔」，這次要換再點按鈕
    var signature by rememberSaveable { mutableStateOf(defaultSignature(container.defaultSignature.value)) }
    var quote by rememberSaveable { mutableStateOf(true) }
    var signatureOpen by rememberSaveable { mutableStateOf(false) }
    var confirmOpen by rememberSaveable { mutableStateOf(false) }
    // 這一篇存著的草稿：進來問一次要不要恢復（問過就不再問，轉螢幕也是）
    val drafts = container.replyDrafts
    var draft by remember(board, author, title) { mutableStateOf(drafts.get(board, author, title)) }
    var restoreAsked by rememberSaveable { mutableStateOf(false) }
    var leaveOpen by rememberSaveable { mutableStateOf(false) }
    // 送出途中頁面重建（轉螢幕、切到別的 App 被收掉）也是同一份：送好了照樣回文章，還在送照樣轉圈
    val sending = rememberPending { Sending() }

    // 標題沒改就交給 PTT（「採用原標題」答 y），不檢查長度
    val titleChanged = newTitle.trim() != defaultTitle
    val titleError = if (titleChanged) replyTitleProblem(newTitle) else null
    val bodyError = replyBodyProblem(body)
    val problem = titleError ?: bodyError

    fun send() {
        if (sending.active || sending.unconfirmed) return
        sending.active = true
        sending.error = null
        val reply = PostReply(body, newTitle.trim().takeIf { titleChanged }, quote, signature.first(), if (container.sentFrom.value) sentFromFooter(container.footerText.value) else "")
        container.scope.launch {
            try {
                session.replyPost(board, index, original, reply, search)
                container.boardLists.wrote(board)
                drafts.remove(board, author, title)
                context.toast("回文發好了")
                sending.done = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: PostUnconfirmedException) {
                // 已經存檔了才出錯：可能發出去了，不給重試（會發兩篇）
                sending.unconfirmed = true
                container.boardLists.wrote(board)
                sending.error = e.message
            } catch (e: Exception) {
                sending.error = e.message ?: e::class.simpleName
            } finally {
                sending.active = false
            }
        }
    }
    LaunchedEffect(sending.done) { if (sending.done) onDone() }
    BackHandler(enabled = sending.active) {}

    // 打了東西還沒送就要走（返回鍵、左上角、「取消」、橫著滑）：先問要不要保留草稿。標題是預填的，沒改過不算
    val guarded = !sending.active && !sending.done && worthKeeping(if (titleChanged) newTitle else "", body, container.bodyTemplate.value)
    fun leave() {
        if (guarded) leaveOpen = true else onBack()
    }
    BackHandler(enabled = guarded) { leaveOpen = true }
    val backGuard = LocalBackGuard.current
    DisposableEffect(guarded) {
        backGuard.value = if (guarded) ({ leaveOpen = true }) else null
        onDispose { backGuard.value = null }
    }

    Column(Modifier.fillMaxSize()) {
        AppBar("回文", onBack = if (sending.active) null else ::leave, subtitle = signedAs?.let { "以 $it 回文" }) {
            TerminalButton(onTerminal)
        }
        if (sending.active) {
            Column(
                Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator()
                Spacer(Modifier.height(12.dp))
                Text("正在回文…請不要離開")
            }
        } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            sending.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("reply_error"))
                Row {
                    if (sending.unconfirmed) {
                        TextButton(onClick = onDone) { Text("回上一頁") }
                    } else {
                        TextButton(onClick = ::send) { Text("重試") }
                    }
                    TextButton(onClick = onTerminal) { Text("切到終端畫面") }
                }
                Spacer(Modifier.height(8.dp))
            }
            Text("回應 $author 的文章（$board 板）", style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("reply_to"))
            Text(title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = newTitle,
                onValueChange = { newTitle = it.replace("\n", " ") },
                label = { Text("標題") },
                singleLine = true,
                isError = newTitle.isNotEmpty() && titleError != null,
                supportingText = { if (newTitle.isNotEmpty() && titleError != null) Text(titleError) },
                modifier = Modifier.fillMaxWidth().testTag("reply_title"),
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = { signatureOpen = true }, modifier = Modifier.testTag("signature_button")) {
                Text(signatureLabel(signature))
            }
            CheckRow("引用原文", quote, "reply_quote") { quote = it }
            OutlinedTextField(
                value = bodyField,
                onValueChange = { bodyField = it },
                label = { Text("內文") },
                supportingText = { if (quote) Text("原文會引用在內文下面；PTT 規定引言不能超過八成") },
                minLines = 10,
                modifier = Modifier.fillMaxWidth().testTag("reply_body"),
            )
            CheckRow(sentFromLabel(container.footerText.value), container.sentFrom.value, "reply_sent_from", container.sentFrom::set)
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = ::leave) { Text("取消") }
                TextButton(
                    onClick = { confirmOpen = true },
                    enabled = problem == null && !sending.unconfirmed,
                    modifier = Modifier.testTag("send_reply_button"),
                ) { Text("回文") }
            }
        }
    }

    val saved = draft
    if (saved != null && !restoreAsked && !sending.active && !sending.done) {
        RestoreDraftDialog(
            preview = saved.preview,
            onRestore = {
                newTitle = saved.title.ifBlank { defaultTitle }
                bodyField = TextFieldValue(saved.body, TextRange(saved.body.length))
                restoreAsked = true
            },
            onDelete = {
                drafts.remove(board, author, title)
                draft = null
                restoreAsked = true
            },
            // 點外面、返回鍵：這次不載入，草稿留著
            onDismiss = { restoreAsked = true },
        )
    }
    if (leaveOpen) {
        KeepDraftDialog(
            onCancel = { leaveOpen = false },
            onDiscard = {
                drafts.remove(board, author, title)
                leaveOpen = false
                onBack()
            },
            onKeep = {
                drafts.save(board, author, title, ReplyDraft(newTitle.trim(), body))
                leaveOpen = false
                onBack()
            },
        )
    }
    if (signatureOpen) {
        ChoiceDialog(
            title = "簽名檔",
            choices = SIGNATURES.map(::signatureLabel),
            selected = SIGNATURES.indexOf(signature),
            onSelect = {
                signature = SIGNATURES[it]
                signatureOpen = false
            },
            onDismiss = { signatureOpen = false },
            tag = "signature",
        )
    }
    if (confirmOpen) {
        AlertDialog(
            onDismissRequest = { confirmOpen = false },
            title = { Text("確定要回文?") },
            text = { Text("回應 $author 的文章（$board 板）\n" + postSummary(null, newTitle.trim(), body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmOpen = false
                        send()
                    },
                    modifier = Modifier.testTag("confirm_send_reply"),
                ) { Text("回文") }
            },
            dismissButton = { TextButton(onClick = { confirmOpen = false }) { Text("取消") } },
        )
    }
}

/** 送出中的狀態：離開這一頁也要留著，所以不放在 composable 的區域變數。 */
/**
 * 改過的回文標題不能送的原因；可以就是 null。pttbbs `do_reply_title` 的「新標題：」最多 [REPLY_TITLE_BYTES] 個 byte
 * （`TTLEN` 減結尾，中文字算 2）。
 */
fun replyTitleProblem(title: String): String? {
    val t = title.trim()
    if (t.isEmpty()) return "請輸入標題"
    val bytes = Big5Uao.encode(t).size
    return if (bytes > REPLY_TITLE_BYTES) "標題太長（最多 $REPLY_TITLE_BYTES 個字元，中文算 2 個；現在 $bytes 個）" else null
}

const val REPLY_TITLE_BYTES = 63

/** 回文的內文不能是空的（只有引言 PTT 也會說引言太多）。 */
fun replyBodyProblem(body: String): String? = if (body.isBlank()) "請輸入內文" else null
