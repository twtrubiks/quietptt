package com.twtrubiks.quietptt

import android.app.Application
import android.content.Context
import com.twtrubiks.quietptt.core.summary.ClaudeClient
import com.twtrubiks.quietptt.core.summary.SummaryEffort
import com.twtrubiks.quietptt.core.summary.SummaryModel
import com.twtrubiks.quietptt.core.transport.SshTransport
import com.twtrubiks.quietptt.core.transport.Transport
import com.twtrubiks.quietptt.core.transport.WebSocketTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * 啟動時什麼都不做：不碰網路、不初始化任何 SDK。只掛上「退到背景就斷線」的觀察者（水球也靠它知道現在在不在前景）。
 * （「自動登入」是畫面到了前景才由那個觀察者發起，不在這裡。）
 */
class QuietPttApplication : Application() {
    val container by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        container.connection.watchForeground { container.waterBalls.foreground(it) }
    }
}

val Context.container: AppContainer get() = (applicationContext as QuietPttApplication).container

/** 整個 App 共用的東西：設定、帳密、搜尋紀錄、連線、AI 摘要的 API key。 */
class AppContainer(context: Context) {
    private val settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** 深色模式。 */
    val theme = EnumSetting(settings, "theme", ThemeMode.entries, ThemeMode.SYSTEM)

    /** 文章與信的字級（文章頁「⋮」或設定裡改），預設標準（跟著系統的字體大小）。 */
    val articleTextSize = EnumSetting(settings, "article_text_size", ArticleTextSize.entries, ArticleTextSize.NORMAL)

    /** 文章列表每列的日期後面顯示「#序號」（預設開）：看板與搜尋結果的列表。 */
    val showArticleIndex = BoolSetting(settings, "show_article_index", true)

    /** 終端畫面整頁（預設開：24x80 整個塞進畫面，不用拖）；關掉是放大（字照高度算、橫著捲）。終端畫面右上角切換。 */
    val terminalWholePage = BoolSetting(settings, "terminal_whole_page", true)

    /** 連線方式，預設 SSH；切換後下次連線才生效。 */
    val transport = EnumSetting(settings, "transport", TransportKind.entries, TransportKind.SSH)

    /** 退到背景多久才主動斷線，預設 2 分鐘；每次退到背景時讀，改了下一次就生效。 */
    val backgroundGrace = EnumSetting(settings, "background_grace", BackgroundGrace.entries, BackgroundGrace.TWO_MINUTES)

    /** 滑動退出（回上一頁）的方向，預設由左至右（跟 BePTT 一樣）。 */
    val swipeBack = EnumSetting(settings, "swipe_back", SwipeBackMode.entries, SwipeBackMode.LEFT_TO_RIGHT)

    /** 記住帳號與密碼（預設開）。關掉時只留帳號、不留密碼。 */
    val rememberPassword = BoolSetting(settings, "remember_password", true)

    /** 自動登入（預設開，跟 BePTT 一樣）：打開 App 時用上次登入的那組帳密直接登入。要記得密碼才有用。 */
    val autoLogin = BoolSetting(settings, "auto_login", true)

    /**
     * 重複登入時刪除其他連線（預設開）：PTT 問「您想刪除其他重複登入的連線嗎」時答 y。關掉答 n，別的地方的連線不會被踢，
     * 但其他連線已經有 3 條時登不進去（登入頁給「刪除其他連線再登入」）。
     */
    val kickOtherLogins = BoolSetting(settings, "kick_other_logins", true)

    /** 發文、回文的文末加上 [sentFromFooter]（預設開）：發文頁、回文頁的勾選框與設定頁的開關是同一個。 */
    val sentFrom = BoolSetting(settings, "sent_from", true)

    /** 文末那段自己設的字（設定頁「文末文字」打的；預設空的：用 [DEFAULT_FOOTER_TEXT]）。分隔線「-----」不在裡面，固定會加。 */
    val footerText = StringSetting(settings, "footer_text")

    /** 發文時沒選分類（[missingCategory]）就在確認框提醒（預設開）。只有發文頁看；回文、改標題不看。 */
    val remindCategory = BoolSetting(settings, "remind_category", true)

    /** 發文頁、回文頁打開時先帶進內文欄位的字（設定頁打的；預設空的，不帶）。 */
    val bodyTemplate = StringSetting(settings, "body_template")

    /** 發文頁、回文頁打開時先選好的簽名檔（[SIGNATURES] 裡的一個：`0` 不加、`1`～`9`、`x` 隨機；預設 `0`）。寫信不看這個。 */
    val defaultSignature = StringSetting(settings, "default_signature", "0")

    /** 收到水球時在畫面上面跳一條提醒（預設開）。關掉只是不提醒：水球照樣記在水球頁；要別人丟不進來是 PTT 的呼叫器。 */
    val notifyWaterBalls = BoolSetting(settings, "notify_water_balls", true)

    /** 這次開 App 收到、丟出去的水球，只在記憶體（[WaterBalls]）。 */
    val waterBalls = WaterBalls()

    /** 帳號與加密過的密碼，另一份 SharedPreferences（不備份、不隨換機傳輸）。 */
    val credentials = Credentials(context.getSharedPreferences("account", Context.MODE_PRIVATE))

    /** 看板裡搜尋的紀錄（標題、作者、推文數各一份），另一份 SharedPreferences（不備份、不隨換機傳輸）。第一次開搜尋或設定才讀。 */
    val searchHistory by lazy { SearchHistory(context.getSharedPreferences("search_history", Context.MODE_PRIVATE)) }

    /** 發文的草稿（一個看板一份），另一份 SharedPreferences（不備份、不隨換機傳輸）。第一次開發文頁才讀。 */
    val drafts by lazy { PostDrafts(context.getSharedPreferences("drafts", Context.MODE_PRIVATE)) }

    /** 回文的草稿（一篇文章一份），跟發文的草稿同一份 SharedPreferences。第一次開回文頁才讀。 */
    val replyDrafts by lazy { ReplyDrafts(context.getSharedPreferences("drafts", Context.MODE_PRIVATE)) }

    /** 發文、回文、寫信、編輯文章、推文、改標題、刪文送到哪了與文章的 AI 摘要，跟著那一頁、只在記憶體（[PendingSends]：頁面重建也接得上）。 */
    val pending = PendingSends()

    /** 推文、改標題、刪文沒做成的訊息，[QuietPttApp] 在前景時跳出來。 */
    val notices = Notices()

    /** 看板上次列過的文章，只在記憶體（再進同一個板先列這份，見 [BoardScreen]）。第一次進板才建。 */
    val boardLists by lazy { BoardLists() }

    /** 使用者自己的 Claude API key（加密），另一份 SharedPreferences（不備份、不隨換機傳輸）。第一次開文章頁或設定才讀。 */
    val claudeKey by lazy { ClaudeKey(context.getSharedPreferences("claude", Context.MODE_PRIVATE)) }

    /** 「AI 摘要」用哪個模型，預設 Sonnet。 */
    val summaryModel = EnumSetting(settings, "summary_model", SummaryModel.entries, SummaryModel.SONNET)

    /** 「AI 摘要」的模型花多少力氣想，預設中。 */
    val summaryEffort = EnumSetting(settings, "summary_effort", SummaryEffort.entries, SummaryEffort.MEDIUM)

    /** 文章頁「AI 摘要」叫 Claude 用；按了「AI 摘要」才建、才連 api.anthropic.com。 */
    val claude by lazy { ClaudeClient(http) }

    /** WebSocket 連線、文章裡「開啟圖片」、「AI 摘要」用；`pingInterval` 保持預設 0，不送 ping。選 WebSocket 或第一次開圖時才建。 */
    val http: OkHttpClient by lazy { OkHttpClient() }

    /** 收資料、解析畫面都在 Default，不在主執行緒。 */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val connection = Connection(
        scope,
        credentials,
        autoLogin = { autoLogin.value },
        kickOtherLogins = { kickOtherLogins.value },
        backgroundGraceMs = { backgroundGrace.value.ms },
    ) { newTransport() }

    init {
        // 水球是 PTT 自己畫到畫面上的（不用問、不用輪詢）：登入著就收，連線換了收新的那條。這個 collect 不會丟例外
        scope.launch {
            connection.state.collectLatest { state ->
                if (state is ConnectionState.Online) {
                    waterBalls.signedIn(state.account)
                    state.session.waterBalls.collect { waterBalls.received(it, notifyWaterBalls.value) }
                }
            }
        }
    }

    fun newTransport(): Transport = when (transport.value) {
        TransportKind.SSH -> SshTransport()
        TransportKind.WEBSOCKET -> WebSocketTransport(http)
    }
}
