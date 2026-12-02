package com.twtrubiks.quietptt

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import com.twtrubiks.quietptt.core.ptt.PagerMode

/** 文末那段字沒有自己設的時候用這個（不寫手機型號）。 */
const val DEFAULT_FOOTER_TEXT = "Sent from QuietPTT"

/** 自己設的文末文字最多幾列、每列最多幾格寬（中文算 2 格；PTT 一列 80 格，留一點邊）。 */
const val FOOTER_MAX_LINES = 3
const val FOOTER_MAX_WIDTH = 78

/** 一列字在 PTT 上佔幾格：ASCII 算 1，其他（中文、全形）算 2。 */
fun columnWidth(line: String): Int = line.sumOf { c -> (if (c.code < 0x80) 1 else 2).toInt() }

/** 自己打的文末文字整理一下：控制字元拿掉（換行留著）、每列的列尾空白去掉、最前面與最後面的空列去掉。 */
fun cleanFooterText(text: String): String =
    text.lines()
        .map { line -> line.filterNot { it.isISOControl() }.trimEnd() }
        .dropWhile { it.isEmpty() }
        .dropLastWhile { it.isEmpty() }
        .joinToString("\n")

/** 自己打的文末文字（整理過的）不能存的原因；可以存（包括空的：用預設的）回 null。 */
fun footerTextProblem(text: String): String? {
    val lines = cleanFooterText(text).lines()
    return when {
        lines.size > FOOTER_MAX_LINES -> "最多 $FOOTER_MAX_LINES 列"
        lines.any { columnWidth(it) > FOOTER_MAX_WIDTH } -> "每列最多 $FOOTER_MAX_WIDTH 格（中文算 2 格）"
        else -> null
    }
}

/** 文末那段字：設定頁自己打的 [custom]，空的就是 [DEFAULT_FOOTER_TEXT]。 */
fun footerText(custom: String): String = cleanFooterText(custom).ifEmpty { DEFAULT_FOOTER_TEXT }

/** 發文、回文時接在內文最後面的那幾列（設定「文末加上…」開著才加）：一列「-----」（固定的），下面是 [footerText]。 */
fun sentFromFooter(custom: String): String = "-----\n" + footerText(custom)

/** 發文頁、回文頁勾選框與設定頁開關的字：「文末加上「第一列」」，不只一列的後面加「…」。 */
fun sentFromLabel(custom: String): String {
    val lines = footerText(custom).lines()
    return "文末加上「${lines.first()}${if (lines.size > 1) "…" else ""}」"
}

/** 設定頁「呼叫器」每個狀態下面那行說明（pttbbs `my_write`、`my_talk` 的判斷）。 */
fun pagerNote(mode: PagerMode): String = when (mode) {
    PagerMode.ON -> "大家都可以丟水球、找你聊天"
    PagerMode.OFF -> "水球照收；不是好友的不能找你聊天"
    PagerMode.UNPLUGGED -> "誰都不能丟水球給你、找你聊天"
    PagerMode.WATERPROOF -> "誰都不能丟水球給你"
    PagerMode.FRIENDS -> "只收好友的水球"
}

/** 原始碼（設定頁「關於」）。 */
const val GITHUB_URL = "https://github.com/twtrubiks/quietptt"

enum class ThemeMode(val label: String) {
    SYSTEM("跟系統"),
    LIGHT("淺色"),
    DARK("深色"),
}

/** 文章與信的字級（[ArticleTextScale]）：系統的字體大小再乘 [scale]。 */
enum class ArticleTextSize(val label: String, val scale: Float) {
    SMALL("小", 0.85f),
    NORMAL("標準", 1f),
    LARGE("大", 1.15f),
    LARGER("更大", 1.3f),
    LARGEST("最大", 1.5f),
}

enum class TransportKind(val label: String, val shortLabel: String) {
    SSH("SSH（ptt.cc:22）", "SSH"),
    WEBSOCKET("WebSocket（ws.ptt.cc）", "WebSocket"),
    ;

    /** 另一種連線方式（登入頁連不上時的「改用…連線再試一次」）。 */
    val other: TransportKind get() = if (this == SSH) WEBSOCKET else SSH
}

/** 退到背景多久才主動斷線（[Connection]）。螢幕關著時系統可能更早把連線弄死，這是「最多留多久」。 */
enum class BackgroundGrace(val label: String, val ms: Long) {
    TWO_MINUTES("2 分鐘", 120_000L),
    FIVE_MINUTES("5 分鐘", 300_000L),
    TEN_MINUTES("10 分鐘", 600_000L),
}

/**
 * 使用者的設定，存在 SharedPreferences `settings`（存名字，不存序號）。
 * [value] 是 Compose 的狀態，畫面直接讀。
 */
class EnumSetting<E : Enum<E>>(private val prefs: SharedPreferences, private val key: String, entries: List<E>, default: E) {
    var value by mutableStateOf(prefs.getString(key, null)?.let { saved -> entries.firstOrNull { it.name == saved } } ?: default)
        private set

    fun set(value: E) {
        this.value = value
        prefs.edit { putString(key, value.name) }
    }
}

class StringSetting(private val prefs: SharedPreferences, private val key: String, default: String = "") {
    var value by mutableStateOf(prefs.getString(key, null) ?: default)
        private set

    fun set(value: String) {
        this.value = value
        prefs.edit { putString(key, value) }
    }
}

class BoolSetting(private val prefs: SharedPreferences, private val key: String, default: Boolean) {
    var value by mutableStateOf(prefs.getBoolean(key, default))
        private set

    fun set(value: Boolean) {
        this.value = value
        prefs.edit { putBoolean(key, value) }
    }
}
