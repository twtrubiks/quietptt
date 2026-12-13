package com.twtrubiks.quietptt

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.twtrubiks.quietptt.core.ptt.PagerMode
import com.twtrubiks.quietptt.core.ptt.Session
import com.twtrubiks.quietptt.core.ptt.SignatureFile
import com.twtrubiks.quietptt.core.summary.SummaryEffort
import com.twtrubiks.quietptt.core.summary.SummaryModel

/**
 * 設定：一列一個項目（標題、下面一行灰色的說明），分成「外觀」「連線與登入」「發文」「水球」「資料」「帳號」「關於」七段。
 * 開關的在右邊放 Switch（點整列都算）；幾個選一個的右邊寫現在選的那個，點了跳對話框挑（「預設簽名檔」也是）；「預設內文」「文末文字」點了跳對話框打。
 * 登入著的時候（[account] 不是 null）「帳號」那段多一列「登出」，說明寫目前登入的帳號；
 * 「預設簽名檔」的對話框用 [session] 把 PTT 上的簽名檔讀來預覽（[DefaultSignatureDialog]），沒登入就只有選項；
 * 「呼叫器」用 [session] 讀、改 PTT 上的狀態（[PagerDialog]），沒登入整列變淡。
 * 這裡沒有、以後也不會有的：遙測開關（因為沒有遙測）、背景通知、前景服務。
 */
@Composable
fun SettingsScreen(account: String?, session: Session?, onBack: () -> Unit, onLogout: () -> Unit) {
    val context = LocalContext.current
    val container = context.container
    val uriHandler = LocalUriHandler.current
    val version = remember(context) {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    }
    var editingTemplate by rememberSaveable { mutableStateOf(false) }
    var editingFooter by rememberSaveable { mutableStateOf(false) }
    var choosingSignature by rememberSaveable { mutableStateOf(false) }
    // PTT 上的簽名檔：第一次打開「預設簽名檔」才讀，讀到的留到離開設定頁（或換了連線）
    val signatureLoading = remember(session) { Action() }
    var signatureFiles by remember(session) { mutableStateOf<List<SignatureFile>?>(null) }
    var confirmForget by rememberSaveable { mutableStateOf(false) }
    var editingClaudeKey by rememberSaveable { mutableStateOf(false) }
    // PTT 上的呼叫器：第一次打開「呼叫器」才讀，讀到的留到離開設定頁（或換了連線）
    var choosingPager by rememberSaveable { mutableStateOf(false) }
    val pagerAction = remember(session) { Action() }
    var pagerMode by remember(session) { mutableStateOf<PagerMode?>(null) }

    fun open(url: String) {
        runCatching { uriHandler.openUri(url) }.onFailure { context.toast("打不開連結：$url") }
    }

    Column(Modifier.fillMaxSize()) {
        AppBar("設定", onBack = onBack)
        Column(Modifier.verticalScroll(rememberScrollState())) {
            SectionHeader("外觀")
            ChoiceRow("深色模式", null, "theme", ThemeMode.entries, container.theme.value, { it.label }, container.theme::set)
            ChoiceRow(
                "文章字級", "文章與信的字；文章頁「⋮」也能改", "text_size",
                ArticleTextSize.entries, container.articleTextSize.value, { it.label }, container.articleTextSize::set,
            )
            ChoiceRow(
                "滑動回上一頁", "往這個方向滑過畫面三成，或快速一甩", "swipe_back",
                SwipeBackMode.entries, container.swipeBack.value, { it.label }, container.swipeBack::set,
            )
            SwitchRow(
                "文章列表顯示序號", "每列日期後面的「#序號」；連著看就知道列表中間有沒有缺",
                "show_article_index_switch", container.showArticleIndex.value, container.showArticleIndex::set,
            )

            SectionHeader("連線與登入")
            ChoiceRow(
                "連線方式", "切換後下次連線生效", "transport",
                TransportKind.entries, container.transport.value, { it.label }, container.transport::set,
                shortLabel = { it.shortLabel },
            )
            ChoiceRow(
                "背景多久後斷線", "螢幕關閉時系統可能提早斷線；回來會自動重新登入", "background_grace",
                BackgroundGrace.entries, container.backgroundGrace.value, { it.label }, container.backgroundGrace::set,
            )
            SwitchRow("記住帳號與密碼", "關掉只記帳號，存著的密碼馬上丟掉", "remember_switch", container.rememberPassword.value) {
                container.rememberPassword.set(it)
                // 關掉就馬上把存著的密碼（每一組）丟掉，帳號留著
                if (!it) container.credentials.forgetPasswords()
            }
            SwitchRow("自動登入", "打開 App 時用上次的帳號直接登入（要記住密碼）", "auto_login_switch", container.autoLogin.value, container.autoLogin::set)
            SwitchRow(
                "重複登入時刪除其他連線", "開著會把別處的連線踢下線；關掉就留著，別處滿 3 條時登入頁再問",
                "kick_other_logins_switch", container.kickOtherLogins.value, container.kickOtherLogins::set,
            )

            SectionHeader("發文")
            SwitchRow(
                sentFromLabel(container.footerText.value), "發文、回文時加在內文最後面（上面一列「-----」）；發文頁也能勾",
                "sent_from_switch", container.sentFrom.value, container.sentFrom::set,
            )
            SettingRow(
                "文末文字",
                if (container.footerText.value.isBlank()) "預設的「$DEFAULT_FOOTER_TEXT」；點了可以改成自己的" else footerText(container.footerText.value).lineSequence().first(),
                "footer_text_row",
                onClick = { editingFooter = true },
            )
            SwitchRow(
                "沒選分類時提醒", "發文時沒選分類、標題開頭也沒有自己打「[分類]」，送出前的確認框會提醒",
                "remind_category_switch", container.remindCategory.value, container.remindCategory::set,
            )
            val template = container.bodyTemplate.value
            SettingRow(
                "預設內文",
                if (template.isBlank()) "發文、回文時先帶進內文欄位；現在沒有設" else template.trim().lineSequence().first(),
                "body_template_row",
                onClick = { editingTemplate = true },
            )

            SettingRow(
                "預設簽名檔", "發文、回文時先選好這個；發文頁還能換。點進去可以預覽", "default_signature_row",
                value = signatureLabel(defaultSignature(container.defaultSignature.value)),
                onClick = { choosingSignature = true },
            )

            SectionHeader("水球")
            SettingRow(
                "呼叫器",
                if (session == null) "登入之後才能設定" else "誰可以丟水球給你；設定存在 PTT 上，別的地方登入也一樣",
                "pager_row",
                value = pagerMode?.label,
                enabled = session != null,
                onClick = { choosingPager = true },
            )

            SwitchRow(
                "收到水球時提醒", "App 開著時在畫面上面跳一條；關掉只是不提醒，水球照樣記在「我」的水球頁",
                "notify_water_balls_switch", container.notifyWaterBalls.value, container.notifyWaterBalls::set,
            )

            SectionHeader("AI 摘要")
            SettingRow(
                "Claude API key",
                if (container.claudeKey.present) "文章頁「⋮」的「AI 摘要」按了才把那篇文章送給 Anthropic；費用算在這把 key" else "填了文章頁「⋮」才有「AI 摘要」；沒填就不會連 Anthropic",
                "claude_key_row",
                value = if (container.claudeKey.present) "已設定" else "沒有設",
                onClick = { editingClaudeKey = true },
            )
            ChoiceRow(
                "摘要用的模型", "越大的越仔細，也越貴、越慢", "summary_model",
                SummaryModel.entries, container.summaryModel.value, { "${it.label}（${it.note}）" }, container.summaryModel::set,
                shortLabel = { it.label },
            )
            ChoiceRow(
                "思考程度（effort）", "模型花多少力氣想；越高越久、越貴", "summary_effort",
                SummaryEffort.entries, container.summaryEffort.value, { "${it.label}（${it.note}）" }, container.summaryEffort::set,
                shortLabel = { it.label },
            )

            SectionHeader("資料")
            SettingRow(
                "清除搜尋紀錄",
                if (container.searchHistory.isEmpty) "現在沒有紀錄" else "看板裡搜過的標題、作者、推文數（只存在這支手機）",
                "clear_search_history_button",
                enabled = !container.searchHistory.isEmpty,
                onClick = { container.searchHistory.clearAll() },
            )

            SectionHeader("帳號")
            if (account != null) {
                SettingRow("登出", "目前登入：$account", "logout_button", onClick = onLogout)
            }
            SettingRow(
                "忘記所有帳號與密碼", "這支手機記著的每一組都刪掉", "forget_button",
                titleColor = MaterialTheme.colorScheme.error,
                onClick = { confirmForget = true },
            )

            SectionHeader("關於")
            SettingRow("QuietPTT $version", "沒有廣告、沒有遙測、不在背景做事；只連 ptt.cc，自己填了 API key 用「AI 摘要」時才連 Anthropic", "about_version")
            SettingRow("GitHub 原始碼", GITHUB_URL.removePrefix("https://"), "about_github", onClick = { open(GITHUB_URL) })
            SettingRow("問題回報、建議", "$GITHUB_URL/issues".removePrefix("https://"), "about_issues", onClick = { open("$GITHUB_URL/issues") })
        }
    }

    if (editingTemplate) {
        BodyTemplateDialog(
            initial = container.bodyTemplate.value,
            onSave = {
                container.bodyTemplate.set(it)
                editingTemplate = false
            },
            onDismiss = { editingTemplate = false },
        )
    }
    if (editingClaudeKey) {
        ClaudeKeyDialog(
            present = container.claudeKey.present,
            onSave = {
                if (container.claudeKey.save(it)) editingClaudeKey = false else context.toast("存不進去（KeyStore 出問題）")
            },
            onClear = {
                container.claudeKey.clear()
                editingClaudeKey = false
            },
            onDismiss = { editingClaudeKey = false },
        )
    }
    if (editingFooter) {
        FooterTextDialog(
            initial = container.footerText.value,
            onSave = {
                container.footerText.set(cleanFooterText(it))
                editingFooter = false
            },
            onDismiss = { editingFooter = false },
        )
    }
    if (choosingSignature) {
        DefaultSignatureDialog(
            selected = defaultSignature(container.defaultSignature.value),
            online = session != null,
            files = signatureFiles,
            loading = signatureLoading,
            onLoad = {
                if (session != null) signatureLoading.launch(container) { signatureFiles = session.signatures() }
            },
            onSelect = {
                container.defaultSignature.set(it)
                choosingSignature = false
            },
            onDismiss = { choosingSignature = false },
        )
    }
    if (choosingPager && session != null) {
        PagerDialog(
            mode = pagerMode,
            action = pagerAction,
            onLoad = { pagerAction.launch(container) { pagerMode = session.pager() } },
            onSelect = { target ->
                pagerAction.launch(container) {
                    val now = session.setPager(target)
                    pagerMode = now
                    check(now == target) { "PTT 沒有切到「${target.label}」，現在是「${now.label}」" }
                }
            },
            onDismiss = { choosingPager = false },
        )
    }
    if (confirmForget) {
        AlertDialog(
            modifier = DialogTestTags,
            onDismissRequest = { confirmForget = false },
            title = { Text("忘記所有帳號與密碼？") },
            text = { Text("這支手機記著的帳號與密碼都會刪掉，並且登出。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmForget = false
                        container.credentials.clear()
                        onLogout()
                    },
                    modifier = Modifier.testTag("forget_confirm"),
                ) { Text("忘記") }
            },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("取消") } },
        )
    }
}

/** 一段的小標題（主色的小字）；上面一條分隔線。 */
@Composable
private fun SectionHeader(title: String) {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Text(
        title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

/** 一列的字：[title] 與下面灰色的 [subtitle]（最多兩行）。[enabled] 是 false 時整列變淡。 */
@Composable
private fun RowText(title: String, subtitle: String?, enabled: Boolean, titleColor: Color, modifier: Modifier = Modifier) {
    val fade = if (enabled) 1f else 0.38f
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = titleColor.copy(alpha = fade))
        if (subtitle != null) {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = fade),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 設定頁每一列共用的外框：至少 56dp 高、左右 16dp。 */
private val rowPadding = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp)

/** 一列：標題、說明，右邊可以有一段字 [value]（現在選的那個）。[onClick] 是 null 就只是顯示。 */
@Composable
private fun SettingRow(
    title: String,
    subtitle: String?,
    tag: String,
    value: String? = null,
    enabled: Boolean = true,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .testTag(tag)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
            .then(rowPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowText(title, subtitle, enabled, titleColor, Modifier.weight(1f))
        if (value != null) {
            Text(
                value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp),
            )
        }
    }
}

/** 開關的一列：右邊一個 Switch，點整列都會切。 */
@Composable
private fun SwitchRow(title: String, subtitle: String?, tag: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .testTag(tag)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .then(rowPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowText(title, subtitle, true, MaterialTheme.colorScheme.onSurface, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, modifier = Modifier.padding(start = 16.dp))
    }
}

/**
 * 幾個選一個的一列：右邊寫現在選的（[shortLabel]，沒給就用 [label]），點了跳對話框，一個選項一列（testTag 是 `[tag]_名字小寫`），點了就存、關掉對話框。
 */
@Composable
private fun <E : Enum<E>> ChoiceRow(
    title: String,
    subtitle: String?,
    tag: String,
    entries: List<E>,
    selected: E,
    label: (E) -> String,
    onSelect: (E) -> Unit,
    shortLabel: (E) -> String = label,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    SettingRow(title, subtitle, tag, value = shortLabel(selected), onClick = { open = true })
    if (open) {
        AlertDialog(
            modifier = DialogTestTags,
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = {
                Column {
                    for (entry in entries) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .testTag("${tag}_${entry.name.lowercase()}")
                                .clickable {
                                    onSelect(entry)
                                    open = false
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = entry == selected, onClick = null, modifier = Modifier.padding(8.dp))
                            Text(label(entry))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("取消") } },
        )
    }
}

/** 打「預設內文」的對話框：多行輸入框，按「儲存」才存（留空就是不帶），「取消」或點外面不存。 */
@Composable
private fun BodyTemplateDialog(initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        modifier = DialogTestTags,
        onDismissRequest = onDismiss,
        title = { Text("預設內文") },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth().testTag("body_template"),
                )
                Text(
                    "發文、回文時先幫你打在內文欄位裡，送出前可以改；留空就不帶。只存在這支手機",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text) }, modifier = Modifier.testTag("body_template_save")) { Text("儲存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/**
 * 填 Claude API key 的對話框：一格密碼式的輸入框（打的字不顯示；已經存著的那把不帶出來），下面說明什麼時候會送什麼出去。
 * 格式不對（[claudeKeyProblem]）時說原因、「儲存」按不下去。已經存著一把（[present]）的話多一顆「清除」：清掉就沒有「AI 摘要」。
 */
@Composable
private fun ClaudeKeyDialog(present: Boolean, onSave: (String) -> Unit, onClear: () -> Unit, onDismiss: () -> Unit) {
    // 不用 rememberSaveable：key 不放進 Activity 的存檔
    var text by remember { mutableStateOf("") }
    val problem = claudeKeyProblem(text)
    AlertDialog(
        modifier = DialogTestTags,
        onDismissRequest = onDismiss,
        title = { Text("Claude API key") },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    placeholder = { Text(if (present) "已設定；要換就貼新的" else "sk-ant-…") },
                    isError = text.isNotBlank() && problem != null,
                    supportingText = { if (text.isNotBlank() && problem != null) Text(problem) },
                    modifier = Modifier.fillMaxWidth().testTag("claude_key"),
                )
                Text(
                    "在 console.anthropic.com 申請。只有在文章頁按了「AI 摘要」時，才把那一篇的文章與推文送到 api.anthropic.com 寫摘要，" +
                        "費用算在這把 key 上；其他時候不會連。key 加密後只存在這支手機",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(text) }, enabled = problem == null, modifier = Modifier.testTag("claude_key_save")) { Text("儲存") }
        },
        dismissButton = {
            Row {
                if (present) TextButton(onClick = onClear, modifier = Modifier.testTag("claude_key_clear")) { Text("清除") }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

/**
 * 打「文末文字」的對話框：多行輸入框，下面照實際會加的樣子預覽（「-----」那列是固定的）。按「儲存」才存；留空就用預設的 [DEFAULT_FOOTER_TEXT]。
 * 太多列、太寬（[footerTextProblem]）時說原因，「儲存」按不下去。「用預設的」把輸入框清空。
 */
@Composable
private fun FooterTextDialog(initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val problem = footerTextProblem(text)
    AlertDialog(
        modifier = DialogTestTags,
        onDismissRequest = onDismiss,
        title = { Text("文末文字") },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text(DEFAULT_FOOTER_TEXT) },
                    isError = problem != null,
                    supportingText = { if (problem != null) Text(problem) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth().testTag("footer_text"),
                )
                Text(
                    "發文、回文時加在內文最後面：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Text(
                    sentFromFooter(text),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), MaterialTheme.shapes.small)
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .testTag("footer_text_preview"),
                )
                Text(
                    "留空就用預設的；最多 $FOOTER_MAX_LINES 列、每列 $FOOTER_MAX_WIDTH 格。只存在這支手機",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(text) }, enabled = problem == null, modifier = Modifier.testTag("footer_text_save")) { Text("儲存") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { text = "" }, modifier = Modifier.testTag("footer_text_default")) { Text("用預設的") }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

/**
 * 挑「預設簽名檔」的對話框：一個選項一列（不使用／簽名檔 1～9／隨機，testTag 是 `default_signature_序號`），點了就存、關掉。
 * 登入著（[online]）的話一打開就把 PTT 上的簽名檔讀來（[onLoad] 叫 `Session.signatures`：終端會走到主選單，底下那一頁之後自己走回去），
 * 讀的時候最上面轉圈；讀到的（[files]）畫在「簽名檔 N」下面（[SignaturePreview]），PTT 上沒有的那幾個寫「沒有這個簽名檔」。
 * 讀過就不再讀，要再讀按「重新讀取」（在 PTT 上改過簽名檔之後）。沒登入、讀不到都還是可以選。
 */
@Composable
private fun DefaultSignatureDialog(
    selected: String,
    online: Boolean,
    files: List<SignatureFile>?,
    loading: Action,
    onLoad: () -> Unit,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(online) {
        if (online && files == null) onLoad()
    }
    val note = MaterialTheme.typography.bodySmall
    val faded = MaterialTheme.colorScheme.onSurfaceVariant
    AlertDialog(
        modifier = DialogTestTags,
        onDismissRequest = onDismiss,
        title = { Text("預設簽名檔") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                when {
                    !online -> Text("登入之後才能預覽簽名檔的內容", style = note, color = faded)
                    loading.active -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("default_signature_loading")) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("正在讀取 PTT 上的簽名檔…", style = note, color = faded)
                    }
                    loading.error != null -> Text("讀不到簽名檔：${loading.error}", style = note, color = MaterialTheme.colorScheme.error)
                    files != null && files.isEmpty() ->
                        Text("PTT 上還沒有簽名檔（個人設定區 →【個人檔案】→ 編輯簽名檔）", style = note, color = faded)
                }
                SIGNATURES.forEachIndexed { i, signature ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .testTag("default_signature_$i")
                            .clickable { onSelect(signature) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = signature == selected, onClick = null, modifier = Modifier.padding(8.dp))
                        Text(signatureLabel(signature))
                    }
                    val number = signature.toIntOrNull()?.takeIf { it > 0 }
                    if (number != null && files != null) {
                        val file = files.firstOrNull { it.number == number }
                        if (file == null || file.lines.isEmpty()) {
                            Text(
                                if (file == null) "沒有這個簽名檔" else "（空的）",
                                style = note,
                                color = faded.copy(alpha = 0.6f),
                                modifier = Modifier.padding(start = 40.dp, bottom = 4.dp),
                            )
                        } else {
                            SignaturePreview(file, Modifier.padding(start = 40.dp, bottom = 4.dp).testTag("default_signature_preview_$number"))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("關閉") } },
        dismissButton = {
            if (online) {
                TextButton(onClick = onLoad, enabled = !loading.active, modifier = Modifier.testTag("default_signature_reload")) { Text("重新讀取") }
            }
        },
    )
}

/**
 * 「呼叫器」的對話框：一打開就把 PTT 上現在的狀態讀來（[onLoad] 叫 `Session.pager`：終端會走到使用者名單，底下那一頁之後自己走回去），
 * 讀的時候最上面轉圈。一個狀態一列（testTag 是 `pager_名字小寫`）、下面一行說明（[pagerNote]）；點了就叫 [onSelect]（`Session.setPager`），
 * 切的時候也轉圈、每一列按不下去，切完圓點跟著 PTT 回的狀態走。讀不到、切不過去顯示原因，可以「重新讀取」。
 */
@Composable
private fun PagerDialog(mode: PagerMode?, action: Action, onLoad: () -> Unit, onSelect: (PagerMode) -> Unit, onDismiss: () -> Unit) {
    LaunchedEffect(Unit) {
        if (mode == null) onLoad()
    }
    val note = MaterialTheme.typography.bodySmall
    val faded = MaterialTheme.colorScheme.onSurfaceVariant
    AlertDialog(
        modifier = DialogTestTags,
        onDismissRequest = onDismiss,
        title = { Text("呼叫器") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                when {
                    action.active -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("pager_loading")) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(if (mode == null) "正在讀取 PTT 上的呼叫器…" else "正在跟 PTT 確認…", style = note, color = faded)
                    }
                    action.error != null ->
                        Text(action.error.orEmpty(), style = note, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("pager_error"))
                }
                for (entry in PagerMode.entries) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .testTag("pager_${entry.name.lowercase()}")
                            .clickable(enabled = !action.active && entry != mode) { onSelect(entry) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = entry == mode, onClick = null, enabled = !action.active, modifier = Modifier.padding(8.dp))
                        Column {
                            Text(entry.label)
                            Text(pagerNote(entry), style = note, color = faded)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("關閉") } },
        dismissButton = {
            TextButton(onClick = onLoad, enabled = !action.active, modifier = Modifier.testTag("pager_reload")) { Text("重新讀取") }
        },
    )
}

/**
 * 一個簽名檔照 PTT 上的樣子：等寬字、不換行（太寬就整塊橫著捲）、照 PTT 的 ANSI 色（[colored]，跟文章本文同一組顏色），外面一塊淡淡的底。
 */
@Composable
private fun SignaturePreview(file: SignatureFile, modifier: Modifier = Modifier) {
    Column(
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), MaterialTheme.shapes.small)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        file.lines.forEachIndexed { i, line ->
            Text(
                colored(AnnotatedString(line), file.colors.getOrElse(i) { emptyList() }),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                softWrap = false,
                maxLines = 1,
            )
        }
    }
}
