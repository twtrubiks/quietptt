package com.twtrubiks.quietptt

import android.content.ClipData
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.twtrubiks.quietptt.core.ptt.Session
import com.twtrubiks.quietptt.core.terminal.Keys
import com.twtrubiks.quietptt.core.terminal.Screen
import kotlinx.coroutines.launch
import kotlin.math.floor

/**
 * 終端畫面：原始的 24x80 加軟鍵與打字框。畫面辨識認不出來的時候（公告、驗證問題、改版、App 不替使用者答的 y/n）靠這一頁走出去。
 * - 進來是唯讀的（只看畫面、可以複製），下面只有一句說明與「開始操作」；按了才有軟鍵與打字框。
 *   不小心點進來不會送出任何鍵：在這裡按的鍵直接送到 PTT，停在 App 認不出來的畫面的話其他頁會走不回去
 * - 三排軟鍵，每排平均分寬度、不用捲（手機直著放全部看得到）：方向與 Enter、退格；翻頁、Space、Tab、Esc；
 *   Ctrl（亮著時下一個字母變成 Ctrl 鍵）、常用的 ^C ^X ^Z ^L、y n q
 * - 打字框：系統鍵盤打英數、符號、中文（送出時轉 Big5-UAO，轉不了的字送「?」）。鍵盤的送出鍵與「送出↵」連 Enter 一起送，「送出」只送字
 * - 整頁（預設）：字級算到 24x80 整個塞得進畫面，不用拖；放大：字級照可用的高度算，80 欄比手機寬，橫向捲（[TerminalViewport]）。
 *   右上角切換，記在設定（[AppContainer.terminalWholePage]）
 * - 上下也能捲：游標那一列（PTT 等你打字的地方）換了、或鍵盤叫出來畫面變矮，就捲到看得到游標
 * 「複製」把目前 24 列的文字放進剪貼簿：在手機上就能抓畫面回報（跟 tools/capture 存的 fixture 同樣格式）。
 * TODO：顏色（Cell.attr）、觸控手勢（左右滑＝左右鍵、上下滑＝翻頁）。
 */
@Composable
fun TerminalScreen(session: Session, onBack: () -> Unit) {
    val screen by session.screens.collectAsState()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val wholePage = LocalContext.current.container.terminalWholePage
    var copied by remember { mutableStateOf(false) }
    var ctrl by rememberSaveable { mutableStateOf(false) }
    var typed by rememberSaveable { mutableStateOf("") }
    // 唯讀：按了「開始操作」才出軟鍵與打字框（離開這一頁再進來又是唯讀）
    var unlocked by rememberSaveable { mutableStateOf(false) }
    fun send(keys: String) {
        scope.launch { runCatching { session.typeInTerminal(keys) } }
    }
    // 字母鍵與打字框：Ctrl 亮著就轉成 Ctrl 鍵，送完熄掉（跟實體鍵盤按著 Ctrl 打一個字一樣）
    fun type(text: String, enter: Boolean = false) {
        send(terminalInput(text, ctrl, enter))
        ctrl = false
    }
    fun sendTyped(enter: Boolean) {
        type(typed, enter)
        typed = ""
    }
    Column(Modifier.fillMaxSize()) {
        AppBar("終端畫面", onBack = onBack) {
            // 寫的是按了會變成哪一種
            TextButton(
                onClick = { wholePage.set(!wholePage.value) },
                modifier = Modifier.testTag("terminal_zoom"),
            ) { Text(if (wholePage.value) "放大" else "整頁") }
            TextButton(
                onClick = {
                    scope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("PTT 畫面", screen.toString())))
                        copied = true
                    }
                },
                modifier = Modifier.testTag("copy_screen_button"),
            ) { Text(if (copied) "已複製" else "複製") }
        }
        // 唯讀與開始操作下面佔的高度不一樣（一行說明、三排軟鍵加打字框）：換了就重算字級
        TerminalViewport(screen, wholePage.value, fitKey = unlocked, modifier = Modifier.weight(1f).fillMaxWidth())
        if (!unlocked) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "只看不送鍵。在這裡按的鍵會直接送到 PTT。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f).testTag("terminal_locked"),
                )
                Button(onClick = { unlocked = true }, modifier = Modifier.testTag("terminal_unlock")) { Text("開始操作") }
            }
        } else {
            // 三排、每排平均分寬度，不用捲：最常用的方向鍵、Enter、退格在第一排
            KeyRow {
                SoftKey("←") { send(Keys.LEFT) }
                SoftKey("↑") { send(Keys.UP) }
                SoftKey("↓") { send(Keys.DOWN) }
                SoftKey("→") { send(Keys.RIGHT) }
                SoftKey("Enter") { send(Keys.ENTER) }
                SoftKey("⌫") { send(Keys.BACKSPACE) }
            }
            KeyRow {
                SoftKey("PgUp") { send(Keys.PAGE_UP) }
                SoftKey("PgDn") { send(Keys.PAGE_DOWN) }
                SoftKey("Home") { send(Keys.HOME) }
                SoftKey("End") { send(Keys.END) }
                SoftKey("Space") { send(" ") }
                SoftKey("Tab") { send(Keys.TAB) }
                SoftKey("Esc") { send(Keys.ESC) }
            }
            KeyRow {
                SoftKey("Ctrl", selected = ctrl, modifier = Modifier.testTag("ctrl_key")) { ctrl = !ctrl }
                // 取消、編輯器的存檔選單、快速切換、整頁重畫
                SoftKey("^C") { send(Keys.ctrl('C')) }
                SoftKey("^X") { send(Keys.ctrl('X')) }
                SoftKey("^Z") { send(Keys.ctrl('Z')) }
                SoftKey("^L") { send(Keys.CTRL_L) }
                // 不用叫鍵盤就能答的
                SoftKey("y") { type("y") }
                SoftKey("n") { type("n") }
                SoftKey("q") { type("q") }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it },
                    singleLine = true,
                    placeholder = { Text(if (ctrl) "Ctrl ＋ 字母" else "英數、符號、中文") },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { sendTyped(enter = true) }),
                    modifier = Modifier.weight(1f).testTag("terminal_input"),
                )
                TextButton(
                    onClick = { sendTyped(enter = false) },
                    enabled = typed.isNotEmpty(),
                    modifier = Modifier.testTag("terminal_send"),
                ) { Text("送出") }
                Button(
                    onClick = { sendTyped(enter = true) },
                    modifier = Modifier.testTag("terminal_send_enter"),
                ) { Text("送出↵") }
            }
        }
    }
}

/**
 * 打字框或字母鍵要送的字：[ctrl] 亮著時英文字母換成 Ctrl 鍵（`x` → ^X），其他字（數字、符號、中文）照送；
 * [enter] 最後加一個 Enter（不受 Ctrl 影響）。
 */
internal fun terminalInput(text: String, ctrl: Boolean, enter: Boolean): String = buildString {
    for (ch in text) append(if (ctrl && (ch in 'a'..'z' || ch in 'A'..'Z')) Keys.ctrl(ch) else ch.toString())
    if (enter) append(Keys.ENTER)
}

/**
 * 終端那 24 列。每一列的高是整數 px（[terminalLinePx]），24 列加起來就是算出來的高，最後一列不會被切掉：
 * - [wholePage] 整頁：80 欄塞得進寬度、24 列塞得進高度，取小的那個（直著放通常是寬度決定，橫著放是高度）
 * - 放大：只照高度算，24 列剛好填滿（行高夾在 [MIN_LINE_SP]～[MAX_LINE_SP]），80 欄比直著的手機寬，橫向捲
 * 字是行高的 [FONT_TO_LINE]。鍵盤叫出來畫面變矮時不跟著縮小（記著最高的那次），改成上下捲；轉向、[fitKey] 換了（唯讀與開始操作）之後重算。
 * 上下也能捲：游標那一列換了、或鍵盤叫出來畫面變矮，就捲到看得到游標（PTT 等你打字的地方）。
 */
@Composable
private fun TerminalViewport(screen: Screen, wholePage: Boolean, fitKey: Any?, modifier: Modifier = Modifier) {
    val vertical = rememberScrollState()
    val density = LocalDensity.current
    var viewport by remember { mutableIntStateOf(0) }
    var width by remember { mutableIntStateOf(0) }
    val orientation = LocalConfiguration.current.orientation
    var fitHeight by remember(orientation, fitKey) { mutableIntStateOf(0) }
    val columnsWidth = rememberColumnsWidth(screen.cols)
    val linePx = with(density) {
        if (fitHeight <= 0 || width <= 0) {
            TERMINAL_LINE_HEIGHT.roundToPx()
        } else {
            val padding = TERMINAL_PADDING.toPx() * 2
            terminalLinePx(
                wholePage = wholePage,
                width = width - padding,
                height = fitHeight - padding,
                rows = screen.rows,
                columnsWidth = columnsWidth,
                minLine = MIN_LINE_SP.sp.toPx(),
                maxLine = MAX_LINE_SP.sp.toPx(),
            )
        }
    }
    LaunchedEffect(screen.cursorRow, viewport, linePx) {
        if (viewport <= 0) return@LaunchedEffect
        val pad = with(density) { TERMINAL_PADDING.roundToPx() }
        val top = pad + screen.cursorRow * linePx
        val bottom = pad + (screen.cursorRow + 1) * linePx
        when {
            top < vertical.value -> vertical.animateScrollTo(top)
            bottom > vertical.value + viewport -> vertical.animateScrollTo(bottom - viewport)
        }
    }
    Box(
        modifier
            .onSizeChanged {
                viewport = it.height
                width = it.width
                if (it.height > fitHeight) fitHeight = it.height
            }
            .verticalScroll(vertical),
    ) {
        with(density) {
            TerminalText(
                screen,
                fontSize = (linePx * FONT_TO_LINE).toSp(),
                lineHeight = linePx.toSp(),
                rowHeight = linePx.toDp(),
            )
        }
    }
}

/**
 * 行高 1px 時 [cols] 欄有多寬（px）：用等寬字型量 [cols] 個英數、[cols]/2 個中文（全形字佔兩欄），取寬的那個。
 * 字型、系統字體大小換了（[LocalDensity] 跟著換）才重量。
 */
@Composable
private fun rememberColumnsWidth(cols: Int): Float {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(measurer, density, cols) {
        val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = SAMPLE_FONT_SIZE)
        val widest = listOf("M".repeat(cols), "國".repeat(cols / 2))
            .maxOf { measurer.measure(it, style, softWrap = false, maxLines = 1).size.width }
        widest / with(density) { SAMPLE_FONT_SIZE.toPx() / FONT_TO_LINE }
    }
}

/**
 * 終端一列的高（整數 px，捨去：加起來不會超過可用的高）。[width]、[height] 是扣掉邊距之後可用的寬高，
 * [columnsWidth] 是行高 1px 時一整列（80 欄）多寬。
 * - [wholePage]：寬度與高度都要塞得進去，取小的
 * - 不是整頁（放大）：只照高度算，夾在 [minLine]～[maxLine]
 * 最少 1px。
 */
internal fun terminalLinePx(
    wholePage: Boolean,
    width: Float,
    height: Float,
    rows: Int,
    columnsWidth: Float,
    minLine: Float,
    maxLine: Float,
): Int {
    val byHeight = height / rows
    val line = if (wholePage) minOf(byHeight, width / columnsWidth) else byHeight.coerceIn(minLine, maxLine)
    return floor(line).toInt().coerceAtLeast(1)
}

/**
 * 24 列等寬文字，橫向可捲。終端畫面與登入失敗時「看當時的畫面」共用。
 * 每一列的高寫死（[rowHeight]，預設是 [lineHeight]）：終端畫面才算得出游標那列在哪，最後一列也不會因為中文字型比較高被擠掉。
 */
@Composable
fun TerminalText(
    screen: Screen,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TERMINAL_FONT_SIZE,
    lineHeight: TextUnit = TERMINAL_LINE_HEIGHT,
    rowHeight: Dp = with(LocalDensity.current) { lineHeight.toDp() },
) {
    Column(
        modifier
            .horizontalScroll(rememberScrollState())
            .padding(TERMINAL_PADDING)
            .testTag("terminal"),
    ) {
        for (line in screen.lines) {
            Text(
                line,
                fontFamily = FontFamily.Monospace,
                fontSize = fontSize,
                lineHeight = lineHeight,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.height(rowHeight),
            )
        }
    }
}

/** 一排軟鍵：每顆平均分寬度（[SoftKey] 的 weight），不用捲。 */
@Composable
private fun KeyRow(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** 一顆軟鍵：平均分那一排的寬度、高 [KEY_HEIGHT]。[selected]（亮著的 Ctrl）畫成實心的。 */
@Composable
private fun RowScope.SoftKey(label: String, selected: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val keyModifier = Modifier.weight(1f).padding(horizontal = 2.dp).height(KEY_HEIGHT).then(modifier)
    val content: @Composable RowScope.() -> Unit = {
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Clip)
    }
    if (selected) {
        Button(onClick = onClick, modifier = keyModifier, contentPadding = KEY_PADDING, content = content)
    } else {
        OutlinedButton(onClick = onClick, modifier = keyModifier, contentPadding = KEY_PADDING, content = content)
    }
}

private val TERMINAL_FONT_SIZE = 12.sp
private val TERMINAL_LINE_HEIGHT = 15.sp
private val TERMINAL_PADDING = 4.dp

/** 放大時行高的上下限（sp）：太小看不清楚，太大一列放得下的字太少。整頁不夾，塞得進去為止。 */
private const val MIN_LINE_SP = 12.5f
private const val MAX_LINE_SP = 25f

/** 字級是行高的幾倍（12sp 的字配 15sp 的行高）。 */
private const val FONT_TO_LINE = 0.8f

/** 量一列多寬時用的字級：大一點，量出來的寬度捨入誤差小。 */
private val SAMPLE_FONT_SIZE = 40.sp

private val KEY_HEIGHT = 40.dp
private val KEY_PADDING = PaddingValues(horizontal = 0.dp, vertical = 0.dp)
