package com.twtrubiks.quietptt

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.twtrubiks.quietptt.core.ptt.Session
import com.twtrubiks.quietptt.core.ptt.WaterBall
import kotlinx.coroutines.delay

/** 提醒在畫面上面留多久（沒按就自己收掉；水球還是記在水球頁）。 */
const val WATER_BANNER_MS = 8_000L

/**
 * 水球頁（首頁「我」的「水球」）：上面一列打代號「丟水球給…」，下面是這次開 App 有過水球的對象，一個人一列
 * （代號、最後一則、還沒看的幾顆），最近有動靜的在上面；點一列進對話頁（[WaterBallChatScreen]）。
 * 只列記憶體裡的（[WaterBalls]），不跟 PTT 要：進這一頁不會動到終端。
 */
@Composable
fun WaterBallsScreen(account: String, onOpen: (String) -> Unit, onBack: () -> Unit) {
    val waterBalls = LocalContext.current.container.waterBalls
    var to by rememberSaveable { mutableStateOf("") }
    val id = to.trim()
    val problem = when {
        id.isEmpty() -> null
        !validUserId(id) -> "代號是 2～12 個英數字、英文字母開頭"
        id.equals(account, ignoreCase = true) -> "不能丟水球給自己"
        else -> null
    }
    fun open() {
        if (id.isNotEmpty() && problem == null) {
            to = ""
            onOpen(id)
        }
    }
    Column(Modifier.fillMaxSize().testTag("water_balls")) {
        AppBar("水球", onBack = onBack)
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = to,
                onValueChange = { to = it.filterNot(Char::isWhitespace) },
                label = { Text("丟水球給（代號）") },
                singleLine = true,
                isError = problem != null,
                supportingText = { if (problem != null) Text(problem) },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { open() }),
                modifier = Modifier.weight(1f).testTag("water_to"),
            )
            TextButton(onClick = ::open, enabled = id.isNotEmpty() && problem == null, modifier = Modifier.padding(start = 8.dp).testTag("water_open")) {
                Text("開始")
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (waterBalls.threads.isEmpty()) {
            Text(
                "還沒有水球。\n別人丟給你的、你丟出去的會列在這裡；只留到 App 關掉，不存在手機上。\nApp 在前景、連著線的時候才收得到。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp).testTag("water_empty"),
            )
        } else {
            LazyColumn(Modifier.fillMaxSize().testTag("water_threads")) {
                items(waterBalls.threads, key = { it.peer.lowercase() }) { thread ->
                    val last = thread.messages.lastOrNull()
                    Row(
                        Modifier.fillMaxWidth().clickable { onOpen(thread.peer) }.padding(horizontal = 16.dp, vertical = 12.dp).testTag("water_thread"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(thread.peer, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (last != null) {
                                Text(
                                    (if (last.mine) "你：" else "") + last.text,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (thread.unread > 0) {
                            Box(
                                Modifier.padding(start = 12.dp).size(24.dp).background(MaterialTheme.colorScheme.primary, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    if (thread.unread > 99) "99+" else thread.unread.toString(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}

/**
 * 跟 [peer] 的水球對話：別人丟來的靠左、自己丟的靠右（下面一行小字是結果：送出中／已送出／沒有送出的原因，[waterStatusLabel]），
 * 新的在下面、來了新的就捲到底；最下面一列輸入框與「丟」。一顆只有一列、最多 [Session.WATER_BALL_MAX_BYTES] 個 byte（[waterTextProblem]）。
 * 「丟」叫 [WaterBalls.send]（終端會走到使用者名單，底下那一頁之後自己走回去）；上一顆還在送就先不能丟（PTT 一次只能做一件事，照順序來）。
 * 開著這一頁的時候對方丟來的不跳提醒、不算沒看（[WaterBalls.viewing]）。
 */
@Composable
fun WaterBallChatScreen(session: Session, peer: String, onTerminal: () -> Unit, onBack: () -> Unit) {
    val container = LocalContext.current.container
    val waterBalls = container.waterBalls
    val thread = remember(waterBalls, peer) { waterBalls.thread(peer) }
    var text by rememberSaveable(peer) { mutableStateOf("") }
    val listState = rememberLazyListState()
    val sending = thread.messages.lastOrNull { it.mine }?.status == WaterStatus.Sending
    val problem = waterTextProblem(text)

    DisposableEffect(peer) {
        waterBalls.viewing(peer)
        onDispose { waterBalls.viewing(null) }
    }
    LaunchedEffect(thread.messages.size) {
        if (thread.messages.isNotEmpty()) listState.animateScrollToItem(thread.messages.size - 1)
    }
    fun send() {
        if (sending || problem != null) return
        waterBalls.send(container.scope, session, thread.peer, cleanWaterText(text))
        text = ""
    }

    Column(Modifier.fillMaxSize().testTag("water_chat")) {
        AppBar(thread.peer, onBack = onBack, subtitle = "水球") { TerminalButton(onTerminal) }
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f).testTag("water_messages"),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
        ) {
            if (thread.messages.isEmpty()) {
                item(key = "empty") {
                    Text(
                        "對方要在站上、而且收水球才丟得到。一顆只有一列。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(thread.messages, key = { it.id }) { message -> WaterBubble(message) }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.replace('\n', ' ') },
                placeholder = { Text("丟給 ${thread.peer}") },
                singleLine = true,
                isError = text.isNotBlank() && problem != null,
                supportingText = { if (text.isNotBlank() && problem != null) Text(problem) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
                modifier = Modifier.weight(1f).testTag("water_text"),
            )
            TextButton(onClick = ::send, enabled = !sending && problem == null, modifier = Modifier.testTag("water_send")) {
                Text(if (sending) "送出中" else "丟")
            }
        }
    }
}

/** 一則水球的泡泡：自己的靠右、主色底；別人的靠左、淡底。字可以長按選取；自己的下面一行結果（沒丟成的是紅字）。 */
@Composable
private fun WaterBubble(message: WaterMessage) {
    val status = message.status
    val label = waterStatusLabel(status)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (message.mine) Alignment.End else Alignment.Start) {
        Surface(
            color = if (message.mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.widthIn(max = 320.dp).testTag(if (message.mine) "water_mine" else "water_theirs"),
        ) {
            SelectionContainer {
                Text(message.text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            }
        }
        if (label != null) {
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = if (waterStatusFailed(status)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, end = 4.dp).testTag("water_status"),
            )
        }
    }
}

/**
 * 收到水球時畫面最上面那一條：「★ 代號」與內容（最多兩行），右邊「回覆」（[onReply]：進對話頁）、「關閉」。
 * [WATER_BANNER_MS] 沒按就自己收掉（[onDismiss]）。只在 App 開著的時候有：沒有系統通知、不會在背景叫你。
 */
@Composable
fun WaterBallBanner(ball: WaterBall, onReply: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    LaunchedEffect(ball) {
        delay(WATER_BANNER_MS)
        onDismiss()
    }
    Surface(
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = MaterialTheme.shapes.medium,
        shadowElevation = 6.dp,
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).testTag("water_banner"),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("★ ${ball.from}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.inversePrimary, maxLines = 1)
                Text(ball.text, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = onReply, modifier = Modifier.testTag("water_banner_reply")) { Text("回覆", color = MaterialTheme.colorScheme.inversePrimary) }
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("water_banner_close")) { Text("關閉", color = MaterialTheme.colorScheme.inverseOnSurface) }
        }
    }
}

/**
 * 回到前景時畫面最上面那一條：「你不在的時候收到幾顆水球」與丟的人，右邊「查看」（[onOpen]）、「關閉」。
 * [WATER_BANNER_MS] 沒按就自己收掉（[onDismiss]）；沒看的顆數還在「我」的「水球」那一列。
 */
@Composable
fun WaterAwayBanner(away: WaterAway, onOpen: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    LaunchedEffect(away) {
        delay(WATER_BANNER_MS)
        onDismiss()
    }
    Surface(
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = MaterialTheme.shapes.medium,
        shadowElevation = 6.dp,
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).testTag("water_away_banner"),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(waterAwayLabel(away), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.inversePrimary, maxLines = 1)
                Text(away.peers.joinToString("、"), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = onOpen, modifier = Modifier.testTag("water_away_open")) { Text("查看", color = MaterialTheme.colorScheme.inversePrimary) }
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("water_away_close")) { Text("關閉", color = MaterialTheme.colorScheme.inverseOnSurface) }
        }
    }
}
