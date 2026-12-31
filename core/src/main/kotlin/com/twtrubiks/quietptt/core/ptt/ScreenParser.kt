package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.terminal.Attr
import com.twtrubiks.quietptt.core.terminal.ColorSpan
import com.twtrubiks.quietptt.core.terminal.Screen

/**
 * 畫面辨識：從 24x80 的文字認出目前在哪一頁、把列表讀成資料。
 *
 * 全部靠文字特徵，所以站方改版面會壞：每個判斷旁邊都註明認的是哪個字，
 * 測試用 `core/src/test/resources/screens/` 裡真的畫面（用 tools/capture 抓）。
 * 認不出來回 [Page.Unknown]，App 退到終端畫面。
 */
object ScreenParser {
    fun parse(screen: Screen): Page {
        val lines = screen.lines
        val top = lines.first()
        val bottom = lines.last()
        // 文章頁最下面那列是固定的進度列：先認它，內文裡寫了什麼字都不算
        if (bottom.trimStart().startsWith("瀏覽")) return articleView(screen)
        // 編輯器最下面那列是「編輯文章 … ║插入│aipm║  1:  1」（pttbbs `edit_msg`）：也先認它，正在打的字不算
        editor(screen)?.let { return it }
        // 找看板的輸入框與候選清單：最下面可能是「按空白鍵可列出更多項目 [按任意鍵繼續]」，要排在任意鍵前面
        boardNamePrompt(screen)?.let { return it }
        // 推文內容的輸入框「推 代號:」在最下面一列（蓋掉文章的進度列）
        commentPrompt(screen)?.let { return it }
        // 私人信件區按 R 沒有信：最下面那列是「 ◆ 您沒有來信 … [按任意鍵繼續]」（`vmsg`，照原始碼寫的），
        // 要在任意鍵的提示前面認，不然分不出是信箱空的
        if (top.filterNot { it.isWhitespace() }.startsWith("【私人信件區】") && bottom.contains("您沒有來信")) {
            return Page.MailMenu(screen, noMail = true)
        }
        prompt(screen)?.let { return it }
        postForm(screen)?.let { return it }
        // 只看固定的列（不像上面的提示整個畫面找）：「標題：」「請確定刪除」在文章標題裡也可能出現
        deletePrompt(screen)?.let { return it }
        titlePrompt(screen)?.let { return it }
        // 標題列比對前先拿掉空格（置中的字可能被補空格）
        val title = top.filterNot { it.isWhitespace() }
        // 標題列是「【這一頁】　中間的字　看板《最近進過的板》」：右邊的「看板《》」每一頁都有（進過板之後），
        // 只有左邊的【】分得出是哪一頁。真機：從 Soft_Job 退回我的最愛，標題列是「【看板列表】 批踢踢實業坊 看板《Soft_Job》」
        return when {
            title.startsWith("【主功能表】") -> Page.MainMenu(screen)
            // 我的最愛的標題列是「【看板列表】　　批踢踢實業坊」（2026-11 真機截圖），沒有「我的最愛」這幾個字；分類、即時熱門看板的列表也是這個標題（真機）。
            // 第 1 列是指令提示：我的最愛是「[y]列出全部」，按 y 列出全部看板之後變成「[y]只列最愛」（pttbbs `board_fav_cmds`，真機）；
            // 分類、即時熱門看板的列表一直是「[y]只列最愛」（`Class()` 先 `LIST_BRD()`，真機）
            // 最下面那列的標籤：我的最愛不管有沒有按 y 都是「 我的最愛 」，分類、即時熱門看板的列表是「 看板列表 」（`brdlist_caption`，真機）
            title.startsWith("【看板列表】") -> Page.Favorites(
                screen,
                boards(screen),
                allBoards = lines[1].contains("只列最愛"),
                inClass = !bottom.trimStart().startsWith("我的最愛"),
                cursor = boardCursor(screen),
            )
            // 分組討論區的根目錄（pttbbs `board.c` 的 `redraw_title("分類看板")`，真機）
            title.startsWith("【分類看板】") -> {
                val rows = classRows(screen)
                Page.ClassRoot(screen, rows.map { it.first }, cursor = rows.firstOrNull { it.second }?.first?.index)
            }
            // 私人信件區的選單（真機）；按了 R 沒有信的「您沒有來信」上面先認走了
            title.startsWith("【私人信件區】") -> Page.MailMenu(screen, noMail = bottom.contains("您沒有來信"))
            // 主選單 t Enter（pttbbs `talklist`，選單的標題是「Talk 【 休閒聊天區 】」裡【】的字；照原始碼寫的）
            title.startsWith("【休閒聊天區】") -> Page.TalkMenu(screen)
            // 使用者名單（pttbbs `talk.c` `userlist_header` 的 `redraw_title`：列全部是「休閒聊天」、只列好友是「好友列表」；照原始碼與 BePTT 寫的）。
            // 「【休閒聊天區】」是上面的選單，多一個「區」
            title.startsWith("【休閒聊天】") -> Page.UserList(screen)
            title.startsWith("【好友列表】") -> Page.UserList(screen, friendsOnly = true)
            // 主選單 u Enter（pttbbs `userlist`：「User 【 個人設定區 】」）與裡面的「My Files 【個人檔案】」（`myfilelist`）；照原始碼寫的
            title.startsWith("【個人設定區】") || title.startsWith("【個人檔案】") -> Page.UserMenu(screen)
            // 寄信、回信（pttbbs `mail.c` 的 `vs_hdr`：「【站內寄信】」「【回  信】」「【群組信件】」；照原始碼寫的）
            title.startsWith("【站內寄信】") || title.startsWith("【回信】") || title.startsWith("【群組信件】") -> mailForm(screen)
            // 信箱的列表（pttbbs `mailtitle`，真機）
            title.startsWith("【郵件選單】") -> {
                val rows = mailRows(screen)
                Page.MailList(screen, rows.map { it.first }, cursor = rows.firstOrNull { it.second }?.first?.index)
            }
            // 文章列表左邊是「【板主:某某】」（沒有板主時是別的字），所以認右邊的「看板《」；主選單、看板列表上面已經先認走了。
            // 搜尋結果（pttbbs `MODE_SELECT`）右邊是「系列《MobileComm》」（`mbbsd/menu.c` 的 `title_tail_msgs`，**真機確認**），
            // 最下面那列的「文章列表」也變成「系列文章」。認標題列：最下面那列會被提示蓋掉
            top.contains("看板《") || top.contains("系列《") -> {
                val rows = articleRows(screen)
                Page.ArticleList(
                    screen,
                    boardName(top),
                    rows.map { it.article },
                    filtered = top.contains("系列《"),
                    cursor = rows.firstOrNull { it.cursor }?.article?.index,
                    online = lines.getOrNull(2)?.let { ONLINE.find(it) }?.groupValues?.get(1)?.toIntOrNull(),
                    drawing = listDrawing(screen, filtered = top.contains("系列《"), empty = rows.isEmpty()),
                )
            }
            else -> Page.Unknown(screen)
        }
    }

    /**
     * 編輯簽名檔的畫面上印出來的簽名檔（pttbbs `user.c` `showsignature`，照原始碼寫的）：第 2 列起，每個簽名檔先一列「【 簽名檔.N 】」
     * （N 是 1～9，一個比一個大），下面是內容，最多 6 列（`MAX_SIGLINES`），到下一個「【 簽名檔.」或畫面最下面為止。
     * 內容後面的空列去掉（畫面上分不出是簽名檔自己的空列還是沒印東西）；列尾的空白也去掉，有底色的留著。
     * 最後一個可能被畫面截掉（列數不夠就不印了）。
     */
    fun signatures(screen: Screen): List<SignatureFile> {
        val out = ArrayList<SignatureFile>()
        var number = 0
        var lines = ArrayList<String>()
        var colors = ArrayList<List<ColorSpan>>()
        fun flush() {
            if (number == 0) return
            while (lines.isNotEmpty() && lines.last().isBlank()) {
                lines.removeAt(lines.lastIndex)
                colors.removeAt(colors.lastIndex)
            }
            out += SignatureFile(number, lines, colors)
        }
        for (row in SIGNATURE_FIRST_ROW until screen.rows) {
            val line = screen.lines[row]
            val header = SIGNATURE_HEADER.matchEntire(line)?.groupValues?.get(1)?.toInt()
            if (header != null && header > number) {
                flush()
                number = header
                lines = ArrayList()
                colors = ArrayList()
            } else if (number != 0) {
                val spans = screen.spans(row)
                val keep = maxOf(line.trimEnd().length, spans.filter { it.bg != 0 }.maxOfOrNull { it.end } ?: 0)
                lines += line.take(keep)
                colors += spans.filter { it.start < keep }
            }
        }
        flush()
        return out
    }

    /**
     * 使用者名單（[Page.UserList]）上 [id] 在第幾列；畫面上沒有那個人回 null。
     * pttbbs `userlist_renderer` 一列是「游標、序號、呼叫器記號（`pagerchar`「* **f」）、隱身記號、代號（13～15 格）、暱稱…」：
     * 找代號（前後不是英數字，不分大小寫；只看前 [USER_LIST_ID_COLS] 欄，暱稱裡寫了代號的不算）在第 3 列到倒數第 2 列的哪一列。
     * **照原始碼與 BePTT 寫的，沒有真機畫面**。
     */
    fun userRow(screen: Screen, id: String): Int? = userRows(screen, id).firstOrNull()

    /** 使用者名單上 [id] 在的每一列（同時登入好幾個的人一個連線一列）；認法同 [userRow]。 */
    fun userRows(screen: Screen, id: String): List<Int> {
        val wanted = userIdPattern(id) ?: return emptyList()
        return (USER_LIST_FIRST_ROW until screen.rows - 1).filter { wanted.containsMatchIn(screen.text(it, 0, USER_LIST_ID_COLS)) }
    }

    /**
     * 使用者名單每一列最前面到代號那段（游標、編號、呼叫器記號、代號，前 [USER_LIST_ID_COLS] 欄）：比按鍵前後的名單換了頁、游標動了沒有。
     * 後面的閒置時間每次重畫都會變，不比。
     */
    fun userListHeads(screen: Screen): List<String> = (USER_LIST_FIRST_ROW until screen.rows - 1).map { screen.text(it, 0, USER_LIST_ID_COLS) }

    /**
     * 整頁的「使用限制」提示（pttbbs `contentcheck.c` 的 `activity_alert` → `alert_screen`，照原始碼寫的）：第 0 列 `vs_hdr2(" 使用限制 ", 狀態)`，
     * 第 2 列起紅字的原因、再下面是站方的說明，最下面「請按任意鍵繼續」（`pressanykey`）。狀態是「限速中」（`activity_slow_alert`）就是 [ActivityAlert.slow]。
     * 原因是第 1 列以下第一段不空的字。不是這個畫面回 null。
     */
    fun activityAlert(screen: Screen): ActivityAlert? {
        // 標題兩邊有沒有【】都認（`vs_hdr2` 沒有）
        val title = screen.lines.first().trim().removePrefix("【").trim()
        if (!title.startsWith("使用限制") || !screen.lines.last().contains("按任意鍵繼續")) return null
        val reason = screen.lines.drop(1).dropLast(1).map { it.trim() }.dropWhile { it.isEmpty() }.takeWhile { it.isNotEmpty() }.joinToString(" ")
        return ActivityAlert(slow = title.contains("限速中"), reason = reason)
    }

    /**
     * 使用者名單這一頁第一列的編號（pttbbs `userlist_renderer` 的 `num`：游標一格之後靠右的 7～8 格）；讀不出來是 null。
     * PgDn 翻過最後一頁會繞回第一頁（`userlist_cmd_pgdn`），這個編號就變小。
     */
    fun userListFirstNumber(screen: Screen): Int? = screen.text(USER_LIST_FIRST_ROW, 0, 9).filter(Char::isDigit).toIntOrNull()

    /** 使用者名單的游標在第幾列：那列最前面是「>」或「●」（pttbbs `cursor_show`）；找不到回 null。 */
    fun userListCursor(screen: Screen): Int? =
        (USER_LIST_FIRST_ROW until screen.rows - 1).firstOrNull { row -> screen.lines[row].trimStart().let { it.startsWith(">") || it.startsWith("●") } }

    /**
     * 使用者名單上 [id] 那一列（[row]，沒給就是 [userRow]）的呼叫器狀態：看代號前面兩格有沒有「*」「f」（[PagerMode.mark]），都沒有就是打開。
     * 畫面上沒有那個人回 null。
     */
    fun pagerOf(screen: Screen, id: String, row: Int? = userRow(screen, id)): PagerMode? {
        if (row == null) return null
        val head = screen.text(row, 0, USER_LIST_ID_COLS)
        val at = userIdPattern(id)?.find(head)?.range?.first ?: return null
        // 代號前面是序號與記號（游標的「●」是一個字）：前面兩個字就是記號那兩格
        val marks = head.substring((at - 2).coerceAtLeast(0), at)
        return PagerMode.entries.firstOrNull { it.mark != ' ' && it.mark in marks } ?: PagerMode.ON
    }

    private fun userIdPattern(id: String): Regex? =
        id.takeIf { it.isNotBlank() }?.let { Regex("""(?<![A-Za-z0-9])${Regex.escape(it.trim())}(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE) }

    /**
     * 畫面上別人丟來的水球（pttbbs `format_msg_alert` → `outmsg`：亮黃字青底的「★代號」、接白字紫底的「 內容 」）。沒有就回 null；在哪一列看 [waterBallRow]。
     * **照原始碼寫的，沒有真機畫面**。
     */
    fun waterBall(screen: Screen): WaterBall? = waterBallRow(screen)?.let { waterBallAt(screen, it) }

    /**
     * 水球在哪一列（pttbbs `outmsg` 畫在 `b_lines - msg_occupied`）：平常是最下面一列；
     * 最下面一列開著輸入框的時候（推文內容、推文的「確定[y/N]:」、搜尋、跳號；`vtuikit.c` 的 `vgetstring` 開在那一列會把 `msg_occupied` 加一）是倒數第 2 列。
     * 倒數第 2 列也可能是文章內文，所以多看兩件事：第 0 欄的底色是青色、最下面一列是輸入框（有字、第 0 欄沒有底色；進度列、說明列都有底色）。
     */
    internal fun waterBallRow(screen: Screen): Int? {
        val bottom = screen.rows - 1
        if (waterBallAt(screen, bottom) != null) return bottom
        val first = screen.cells[bottom].firstOrNull() ?: return null
        val asking = screen.lines[bottom].isNotBlank() && first.attr.bg == Attr.DEFAULT_BG && !first.attr.reverse
        if (!asking || screen.cells[bottom - 1].first().attr.bg != CYAN) return null
        return (bottom - 1).takeIf { waterBallAt(screen, it) != null }
    }

    /** 第 [row] 列是不是水球：第 0 欄是「★」、有底色（文章列表置底文的「★」不在第 0 欄，也沒有底色），後面是代號、一個空白、內容。 */
    private fun waterBallAt(screen: Screen, row: Int): WaterBall? {
        val first = screen.cells[row].firstOrNull() ?: return null
        if (first.ch != '★' || (first.attr.bg == Attr.DEFAULT_BG && !first.attr.reverse)) return null
        val match = WATER_BALL.matchEntire(screen.lines[row].trimEnd()) ?: return null
        return WaterBall(match.groupValues[1], match.groupValues[2].trim())
    }

    /**
     * 水球是不是小主人丟給小天使的（pttbbs `angel_chatmsg_color`：`MSGMODE_TOANGEL` 的「★代號」是亮白字青底，其他的是亮黃字青底）：
     * 認第 0 欄「★」的前景是白色。不是水球回 false。**照原始碼寫的，沒有真機畫面**。
     */
    fun waterBallToAngel(screen: Screen): Boolean =
        waterBallRow(screen)?.let { row -> screen.cells[row].first().attr.let { it.fg == WHITE && !it.reverse } } ?: false

    /**
     * 標題列有沒有寫「你有新信件」（pttbbs `menu.c` 的 `redraw_title`：`ISNEWMAIL` 時把中間那格的字換成紅底閃爍的「你有新信件」，照原始碼寫的）。
     * 中間那格平常是「批踢踢實業坊」，文章列表是板的中文名稱；左邊的【】、右邊的「看板《》」不變，[parse] 照樣認得出是哪一頁。
     * 只有第 0 列是標題列的頁回 true／false：主選單、看板列表、分類看板、私人信件區、休閒聊天區、個人設定區、信箱、文章列表。
     * 其他頁（文章內文、提示、編輯器、認不出來的）第 0 列不是標題列，回 null（看不出來）。
     */
    fun newMail(page: Page): Boolean? = when (page) {
        is Page.MainMenu, is Page.Favorites, is Page.ClassRoot, is Page.MailMenu, is Page.TalkMenu, is Page.UserList, is Page.UserMenu, is Page.MailList, is Page.ArticleList ->
            page.screen.lines.first().contains("你有新信件")
        else -> null
    }

    /**
     * 登入途中的提示常常疊在同一個畫面上：代號下面一列問密碼、密碼下面問要不要刪重複登入、再下面「請按任意鍵繼續」。
     * 游標停在正在問的那一列，也就是**最下面**的那個提示，所以照列號取最下面的。沒有任何提示回 null。
     */
    private fun prompt(screen: Screen): Page? {
        val lines = screen.lines
        // 登入時沒寫完的文章（pttbbs `restore_backup`）：第 0 列「【編輯器自動復原】」、第 1 列開頭「您有一篇文章尚未完成」。
        // 先認：第 4 列以下是那篇文章的預覽，裡面寫了什麼字都有可能（「按任意鍵繼續」「請輸入代號」），照最下面的提示取會認錯
        if (lines[0].contains("編輯器自動復原") && Prompt.UNFINISHED_POST.matches(lines[1])) return Page.UnfinishedPostPrompt(screen)
        var found: Prompt? = null
        var foundRow = -1
        for (prompt in Prompt.entries) {
            val row = lines.indexOfLast(prompt::matches)
            // 只會畫在最下面兩列的提示，出現在上面（文章標題裡）不算。
            // 文章列表、信箱的第 22 列還是一列文章／信：那一列的標題也擋不掉，要擋的提示另外加 [Prompt.lineStart]
            if (prompt.bottomOnly && row < lines.size - 2) continue
            if (row > foundRow) {
                found = prompt
                foundRow = row
            }
        }
        return when (found) {
            null -> null
            Prompt.LOGIN -> Page.Login(screen, loginError(lines))
            Prompt.PASSWORD -> Page.PasswordPrompt(screen)
            Prompt.DUPLICATE_LOGIN -> Page.DuplicateLoginPrompt(screen)
            Prompt.DELETE_FAILED_LOGINS -> Page.DeleteFailedLoginsPrompt(screen)
            Prompt.UNFINISHED_POST -> Page.UnfinishedPostPrompt(screen)
            Prompt.VOTE -> Page.VotePrompt(screen)
            // 第 0 列是「【投票箱】」才算（`vs_hdr("投票箱")`）：「輸入您的選擇」在別的畫面的內文裡也可能出現
            Prompt.VOTE_BOX -> if (lines.first().contains("投票箱")) Page.VoteBox(screen) else null
            Prompt.PUSH -> Page.PushPrompt(screen)
            Prompt.SAVE -> Page.SavePrompt(screen)
            Prompt.SIGNATURE -> Page.SignaturePrompt(screen)
            Prompt.ANONYMOUS -> Page.AnonymousPrompt(screen)
            Prompt.MAIL_BACKUP -> Page.BackupPrompt(screen)
            Prompt.REPLY -> Page.ReplyPrompt(screen, lines[foundRow].trim())
            Prompt.QUOTE_RATIO -> Page.QuoteRatioPrompt(screen)
            Prompt.CONFIRM, Prompt.CONFIRM_YN, Prompt.DELETE_FAVORITE -> Page.ConfirmPrompt(screen, lines[foundRow].trim())
            Prompt.BOARD_KEYWORD -> Page.BoardKeywordPrompt(screen)
            Prompt.MOVE_FAVORITE -> Page.MoveFavoritePrompt(screen)
            Prompt.ANY_KEY -> Page.PressAnyKey(screen)
        }
    }

    /**
     * 每一種提示認的字。密碼打錯的訊息也算登入頁：錯誤訊息在密碼那列下面，就是又回到要你輸入代號了。
     * [lineStart]：pttbbs 從第 0 欄畫的提示（`getdata(row, 0, …)`），要在一列的**開頭**（前面的空白不算）。
     * 列表（文章、信、看板）每一列的開頭是游標與序號，標題裡寫了同樣的字也不會認錯。
     * 認錯的代價大的（[Session] 認出來會自己按鍵）才加：例如列表最後一列的文章標題是「現在可以投票嗎？」，認成投票的提示就會按 Enter 打開那篇。
     */
    private enum class Prompt(val bottomOnly: Boolean, vararg val words: String, val lineStart: Boolean = false) {
        LOGIN(false, "請輸入代號", "密碼不對", "無此帳號"),
        PASSWORD(false, "請輸入您的密碼"),
        DUPLICATE_LOGIN(false, "您想刪除其他重複登入的連線嗎"),
        DELETE_FAILED_LOGINS(false, "您要刪除以上錯誤嘗試的記錄嗎"),
        // 登入時（pttbbs `restore_backup`，第 1 列第 0 欄）：「您有一篇文章尚未完成，(S)寫入暫存檔 (Q)算了？[S] 」；照原始碼寫的。
        // 要在一列的開頭：文章、信的標題也可能是這幾個字
        UNFINISHED_POST(false, "您有一篇文章尚未完成", lineStart = true),
        // 進板時、列表按投票鍵（pttbbs `b_notes_poll`、`poll_choose`，第 22 列第 0 欄）：「現在可以投票嗎？ (y)投票 (s)不要再問 [N]晚點再說 : 」
        // 「請輸入要投的項目，(s)不要再問，或是 [N]離開。」；照原始碼寫的。
        // 要在一列的開頭：文章列表的第 22 列是一篇文章（最新那頁通常是最後一篇置底文），標題裡有這幾個字的話不算
        VOTE(true, "現在可以投票嗎", "請輸入要投的項目", lineStart = true),
        // 投票箱（pttbbs `poll_vote_one`，第 20 列）：「輸入您的選擇: 」；照原始碼寫的
        VOTE_BOX(false, "輸入您的選擇:"),
        PUSH(false, "您覺得這篇文章"),
        // 發文存檔（pttbbs `edit.c`）：Ctrl-X 之後、簽名檔、匿名板的名稱與確認
        SAVE(false, "確定要儲存檔案嗎"),
        SIGNATURE(false, "請選擇簽名檔"),
        ANONYMOUS(false, "請輸入你想用的ID"),
        // 信寄出去之後（pttbbs `hold_mail`，第 22 列）：「已順利寄出，是否自存底稿(Y/N)？[N] 」；上面可能還留著簽名檔的畫面
        MAIL_BACKUP(true, "是否自存底稿"),
        // 文章列表按 `y`（pttbbs `do_generalboardreply` 第 22 列、`do_reply` 的 `vans` 第 23 列）：「▲ 回應至 (F)看板 …」
        // 「▲ 無法回應至看板。 改回應至 …」「很抱歉, 本板不開放回覆文章，…」。列表最下面那列是「(y)回應」，沒有「回應至」
        REPLY(true, "回應至", "不開放回覆文章"),
        // 回文存檔時引言太多（`check_quote`，第 12 列）：「(E)繼續編輯 (W)強制寫入？[E] 」；上面還留著「確定要儲存檔案嗎」
        QUOTE_RATIO(false, "(W)強制寫入"),
        CONFIRM(false, "確定[y/N]"),
        // 改標題（pttbbs `edit_title`）：「確定(Y/N)?[n] 」，要扣稿費時是「修改此標題需扣除全部稿費 N 批幣，確定(Y/N)?[n] 」
        CONFIRM_YN(true, "確定(Y/N)?"),
        // 看板列表按 `/`（`board_cmd_search_keyword`）
        BOARD_KEYWORD(true, "請輸入看板中文關鍵字"),
        // 我的最愛按 `d`（`fav_cmd_toggle_or_del`）：最下面那列「你確定刪除嗎? [N/y]」（`vans`，只有 y 算答應）；照原始碼寫的
        DELETE_FAVORITE(true, "你確定刪除嗎"),
        // 我的最愛按 `M`（`imovefav`）：第 22 列「請輸入新次序:」
        MOVE_FAVORITE(true, "請輸入新次序"),
        // 「請按任意鍵繼續」是整列置中的那種；「找不到符合條件的文章。 [按任意鍵繼續]」這種訊息（`vshowmsg`）右邊是「[按任意鍵繼續]」
        ANY_KEY(false, "按任意鍵繼續");

        /** [line] 上有這個提示（[lineStart] 的要在開頭）。 */
        fun matches(line: String): Boolean =
            words.any { if (lineStart) line.trimStart().startsWith(it) else line.contains(it) }
    }

    /**
     * 發文的表單（pttbbs `do_general`）：第 19 列「發表文章於【 MobileComm 】 …看板」、
     * 第 21 列「種類：1.問題 2.建議 3.討論 … (1-8或不選)」（每個分類最多 4 個 byte，`%4.4s`）；選完之後第 22 列「標題：」。
     * 板規（`post.note`）會先印在上面幾列，不管它。
     * 回文（`y` 答 f）也是這個表單，但沒有「種類：」，是「原標題: 」「採用原標題[Y/n]? 」：認成 [Page.ReplyForm]。
     */
    private fun postForm(screen: Screen): Page? {
        val lines = screen.lines
        val headerRow = lines.indexOfFirst { it.contains("發表文章於") }
        if (headerRow < 0) return null
        val board = lines[headerRow].substringAfter("【", "").substringBefore("】").trim()
        val kindRow = lines.withIndex().firstOrNull { (row, line) -> row > headerRow && line.trimStart().startsWith("種類：") }?.index
            ?: return replyForm(screen, headerRow, board)
        val kinds = lines[kindRow].substringAfter("種類：")
        val categories = CATEGORY.findAll(kinds).map { it.groupValues[2] }.toList()
        val titleAsked = lines.drop(kindRow + 1).any { it.trimStart().startsWith("標題：") }
        return Page.PostForm(screen, board, categories, titleAsked)
    }

    /**
     * 回文的表單（pttbbs `do_reply_title(20, …)`，照原始碼寫的）：「發表文章於」下面第 20 列「原標題: 」、第 21 列「採用原標題[Y/n]? 」，
     * 答 n 之後同一列換成「新標題：」；最後第 22 列「請問要引用原文嗎」。答過的提示留在畫面上，**由後往前**認。
     * 「發表文章於」下面什麼都還沒有（正在畫）是 [Page.ReplyForm.Step.OTHER]。
     */
    private fun replyForm(screen: Screen, headerRow: Int, board: String): Page.ReplyForm {
        val lines = screen.lines
        val below = lines.drop(headerRow + 1)
        val step = when {
            lines[screen.rows - 2].contains("請問要引用原文嗎") -> Page.ReplyForm.Step.QUOTE
            below.any { it.trimStart().startsWith("新標題：") } -> Page.ReplyForm.Step.NEW_TITLE
            below.any { it.contains("採用原標題") } -> Page.ReplyForm.Step.KEEP_TITLE
            else -> Page.ReplyForm.Step.OTHER
        }
        return Page.ReplyForm(screen, board, step)
    }

    /**
     * 編輯器的狀態列：左邊「編輯文章」（Markdown 的文章是「編輯 Markdown」），右邊「║插入│aipm║  1:  1」（`edit_msg`：插入／取代、
     * a 彩色、i 自動縮排、p 注音、m Markdown，大寫是開著；最後是游標的「行:欄」，`%3d:%3d`）。第四格也有「r」（raw）的：**真機**是「aipr」，兩種都認。
     */
    private fun editor(screen: Screen): Page? {
        val bottom = screen.lines.last()
        if (!bottom.contains("編輯文章") && !bottom.contains("編輯 Markdown")) return null
        val status = EDITOR_STATUS.find(bottom) ?: return null
        return Page.Editor(
            screen,
            insertMode = status.groupValues[1] == "插入",
            indentMode = status.groupValues[2][1] == 'I',
            line = status.groupValues[3].toIntOrNull() ?: 1,
            column = status.groupValues[4].toIntOrNull() ?: 1,
        )
    }

    /**
     * 找看板的輸入框（pttbbs `CompleteBoard`→`complete_engine`，照原始碼寫的）：第 0 列「【 搜尋全站看板 】」或「【 增加我的最愛 】」，
     * 第 1 列「請輸入看板名稱(按空白鍵自動搜尋): 」或「請輸入欲加入的看板名稱(按空白鍵自動搜尋)：」，後面是打到一半的字。
     * 按了空白鍵：第 2 列「相關資訊一覽表」（**真機**是「---- 相關資訊一覽表 ----」），第 3 列起候選的板名一欄一欄排（`ShowVector`）。
     * 一頁放不下時（**真機**：打「M」）最後一格是「...」（[Page.BoardNamePrompt.truncated]），再按空白鍵畫面不變、不會翻頁，只能多打幾個字。
     * 最下面「按空白鍵可列出更多項目」（`vshowmsg`）是照原始碼留著的，真機上打「M」沒看到。
     */
    private fun boardNamePrompt(screen: Screen): Page? {
        val lines = screen.lines
        val prompt = lines[1]
        val adding = prompt.contains("請輸入欲加入的看板名稱")
        if (!adding && !prompt.contains("請輸入看板名稱")) return null
        val typed = prompt.substringAfterLast(')').trimStart(':', '：', ' ').trim()
        val listed = lines[2].contains("相關資訊一覽表")
        val candidates = if (!listed) {
            null
        } else {
            (LIST_FIRST_ROW until screen.rows - 1).flatMap { row -> lines[row].split(' ').filter { BOARD_NAME.matches(it) } }
        }
        val truncated = listed && (LIST_FIRST_ROW until screen.rows - 1).any { row -> lines[row].split(' ').any { it == "..." } }
        return Page.BoardNamePrompt(
            screen,
            adding,
            typed,
            candidates,
            more = lines.last().contains("按空白鍵可列出更多項目"),
            truncated = truncated,
        )
    }

    /** 推文內容的輸入框（pttbbs `comment`）：最下面一列「推 代號:」（對齊的板是「推 代號        :」），游標在冒號後面。 */
    private fun commentPrompt(screen: Screen): Page? {
        val bottom = screen.lines.last()
        val match = COMMENT_PROMPT.matchEntire(bottom) ?: return null
        val type = PushType.of(match.groupValues[1][0]) ?: return null
        return Page.CommentPrompt(screen, type)
    }

    /**
     * 寄信、回信進編輯器之前的畫面（pttbbs `m_send`／`mail_reply`／`multi_reply` → `mail_ui_send`，照原始碼寫的）。
     * 畫面不清，答過的提示留在上面，所以照流程**由後往前**認：第 22 列的引用原文、今日免費額度 → 帳號重新註冊 → 新標題 → 採用原標題 →
     * 群組信件 → 第 2 列「主題：」→ 第 1 列「請輸入使用者代號」。
     * （回信時答了「確定仍然要寄信給對方嗎」y 之後 PTT 從第 3 列起清掉，那一列不會留著。）
     */
    private fun mailForm(screen: Screen): Page.MailForm {
        val lines = screen.lines
        val promptRow = lines[screen.rows - 2]
        val step = when {
            promptRow.contains("請問要引用原文嗎") -> Page.MailForm.Step.QUOTE
            promptRow.contains("確定繼續？[y/N]") -> Page.MailForm.Step.QUOTA
            lines.any { it.contains("確定仍然要寄信給對方嗎") } -> Page.MailForm.Step.REREGISTERED
            lines.any { it.trimStart().startsWith("新標題：") } -> Page.MailForm.Step.NEW_TITLE
            lines.any { it.contains("採用原標題") } -> Page.MailForm.Step.KEEP_TITLE
            lines.any { it.contains("請問要回信給原發信者") } -> Page.MailForm.Step.GROUP_REPLY
            lines[2].trimStart().startsWith("主題：") -> Page.MailForm.Step.SUBJECT
            lines[1].contains("請輸入使用者代號") -> Page.MailForm.Step.RECIPIENT
            else -> Page.MailForm.Step.OTHER
        }
        return Page.MailForm(screen, step)
    }

    /**
     * 文章列表按 `d`：「請確定刪除(Y/N)?[N] 」（pttbbs `del_post`、`MSG_DEL_NY`）。
     * 兩種問法都認。整個畫面清掉再問的表單（「Ask in a full screen form, below the post to delete」）：第 0 列「刪除文章」（`modlog_form`）、
     * 第 2 列是要刪的那篇（`show_post_line`）、問題在第 4 列（真機）；有稿酬的文章第 4 列先印「刪除此文會收回稿酬 …」、問題往下推到第 6 列，
     * 所以第 4 列以下哪一列都認（那裡只有 PTT 印的字，文章標題在第 2 列）。或疊在列表上、第 1 列問
     */
    private fun deletePrompt(screen: Screen): Page? {
        val overList = screen.lines[1].trimStart().startsWith("請確定刪除")
        val form = screen.lines[0].trim().startsWith("刪除文章") && screen.lines.drop(4).any { it.trimStart().startsWith("請確定刪除") }
        return if (overList || form) Page.DeletePrompt(screen) else null
    }

    /** 文章列表按 `T`：第 22 列「標題：」後面預填目前的標題（pttbbs `edit_title`，`getdata_buf`）。 */
    private fun titlePrompt(screen: Screen): Page? {
        val row = screen.lines[screen.rows - 2]
        if (!row.startsWith("標題：")) return null
        return Page.TitlePrompt(screen, row.removePrefix("標題：").trim())
    }

    /** 登入頁上一次失敗的訊息，例如「密碼不對或無此帳號」。 */
    private fun loginError(lines: List<String>): String? =
        lines.map { it.trim() }.lastOrNull { it.contains("密碼不對") || it.contains("無此帳號") }

    /**
     * 第一列右邊「看板《Gossiping》」（搜尋結果是「系列《》」）裡的板名。中間那格是板主訂的板標題，裡面也可能有《》
     * （真機：Lifeismoney「[省錢] 省錢板 熊貓《必勝客送你吃》」），所以找最右邊的「看板《」「系列《」。
     */
    private fun boardName(top: String): String {
        val tail = maxOf(top.lastIndexOf("看板《"), top.lastIndexOf("系列《"))
        if (tail < 0) return ""
        val start = tail + "看板".length
        val end = top.indexOf('》', start + 1)
        return if (end > start) top.substring(start + 1, end) else ""
    }

    /**
     * 我的最愛（看板列表）的每一行。欄位是固定的（pttbbs `mbbsd/board.c` 的 `brdlist_coldefs`，欄位以半形算、0 起；真機對過）：
     *
     * ```
     * 0      游標「>」
     * 1～6   序號 %6d
     * 7      隱板記號
     * 8～9   未讀「ˇ」（全形，佔兩欄）
     * 10～22 板名
     * 23～29 分類（4 欄）、空白、「◎」看板／「Σ」群組（連結的「＠」只有站長與群組長看得到）
     * 30～63 中文敘述：右邊可能有黃色的「[投票中]」「[樂透]」（`brdlist_desc_tag`），敘述太長時先截成「…」，標記不算標題
     * 64～66 人氣：「爆!」「HOT」「10 」「 3 」「   」——後面緊接著板主，沒有空格（真機：「爆!rayccccc/P…」）；顏色見 [Popularity]
     * 67～   板主（太長截成「…」）
     * ```
     *
     * 目錄（資料夾）另外畫（`brdlist_folder`）：「%7d %c MyFavFolder  目錄 □標題」，標題從第 30 欄起。
     * 沒有權限進去的板另外畫（`brdlist_hidden`）：「%7dX%c 板名 [隱板] <目前無法進入此看板>」（或「[禁入]」），分類欄是那個原因，沒有人氣與板主。
     * 分隔線（`brdlist_separator`）也有序號：「%7d %c ------------      -----…」，板名的位置是一串「-」，不是看板，跳過。
     */
    private fun boards(screen: Screen): List<Board> = (LIST_FIRST_ROW until screen.rows - 1).mapNotNull { boardRow(screen, it) }

    /**
     * 看板敘述右邊的黃色標記拿掉（pttbbs `board.c` 的 `brdlist_desc_tag`：開著的投票「[投票中]」、收注中的樂透「[樂透]」，
     * `brdlist_format_tag_desc` 靠在敘述欄最右邊；敘述放不下時先截成「…」，那個「…」照留）。
     */
    private fun withoutBoardTag(desc: String): String = BOARD_TAG.replace(desc.trimEnd(), "").trim()

    /** 看板列表的游標：第 0 欄是「>」（或舊式的「●」）的那一列的序號。 */
    private fun boardCursor(screen: Screen): Int? = (LIST_FIRST_ROW until screen.rows - 1)
        .firstOrNull { screen.text(it, 0, 1).let { c -> c == ">" || c == "●" } }
        ?.let { boardRow(screen, it)?.index }

    private fun boardRow(screen: Screen, row: Int): Board? {
        val index = screen.text(row, 0, 7).filter { it.isDigit() }.toIntOrNull() ?: return null
        val name = screen.text(row, 10, 23).trim().ifEmpty { return null }
        if (name.all { it == '-' }) return null // 分隔線
        // 沒有權限進去的板（`brdlist_hidden`）：分類欄的位置是「[隱板]」或「[禁入]」，後面「<目前無法進入此看板>」
        val locked = screen.text(row, 23, 30).trim()
        if (locked == "[隱板]" || locked == "[禁入]") {
            return Board(index = index, name = name, category = "", title = "$locked ${screen.text(row, 30).trim()}".trim())
        }
        // 我的最愛的目錄是「□」（brdlist_folder）；分類看板裡的子分類是「Σ」（BRD_GROUPBOARD，有類別欄）
        val symbol = screen.text(row, 27, 30).trim()
        val isFolder = symbol == "□" || symbol == "Σ"
        return Board(
            index = index,
            name = name,
            category = if (symbol == "□") "" else screen.text(row, 23, 27).trim(),
            title = if (symbol == "□") screen.text(row, 30).trim() else withoutBoardTag(screen.text(row, 30, 64)),
            unread = screen.text(row, 8, 10).contains('ˇ'),
            isFolder = isFolder,
            popularity = if (symbol == "□") null else popularity(screen, row),
        )
    }

    /**
     * 第 [row] 列的人氣欄（64～66 欄）：字拿掉空白與「爆!」的「!」，顏色取第一個不是空白的字的（10 人以下是「 3 」，前面是空白）。
     * 整欄空白（沒人）是 null。
     */
    private fun popularity(screen: Screen, row: Int): Popularity? {
        val text = screen.text(row, 64, 67).trim().removeSuffix("!").ifEmpty { return null }
        val attr = (64 until 67).map { screen.cells[row][it] }.first { it.ch != ' ' }.attr
        return Popularity(text, fg = if (attr.reverse) attr.bg else attr.fg, bold = attr.bold)
    }

    /**
     * 文章列表的每一行。欄位是固定的（pttbbs `mbbsd/bbs.c` 的 `readdoent` 與欄寬 `bbs_coldefs`，欄位以半形算、0 起）：
     *
     * ```
     * 0     游標（「>」；舊式游標「●」佔 0～1 欄，會蓋掉 6 位數序號的第一位）
     * 1～6  序號 %6d 靠右；置底文是「  ★ 」
     * 7     空白
     * 8     標記：+ 未讀、~ 有新推文、m/M 已標記、! 已解決、s/S、=、*、#、D…（沒有就是空白）
     * 9～10 推文數：爆、1～99、X1～X9、XX、--（隱藏的文章、封鎖的作者）
     * 11～16 日期 %-6.5s（「11/07 」「 7/18 」）
     * 17～29 作者
     * 30～  「□ 標題」（回文是「R: 」、轉錄「轉 」、隱藏「隱 」、連署「ˇ 」，只拿掉一般文章的「□」）
     * ```
     *
     * 推文數後面**緊接著日期，沒有空格**（「+ 511/07」）：以前用正規式要求中間有空格，有推文的列全都認不出來。
     * 被刪的文章站方可能用 %7d 印序號、超過 6 欄被截成「…」，跟舊式游標一樣序號不可靠，改用上下列的序號推（列表上的序號是連號的）。
     */
    private fun articleRows(screen: Screen): List<ArticleRow> {
        val rows = (LIST_FIRST_ROW until screen.rows - 1).mapNotNull { articleRow(screen, it) }
        return rows.mapIndexed { i, row ->
            if (row.indexIsSure || row.article.index == null) return@mapIndexed row
            val before = rows.getOrNull(i - 1)?.takeIf { it.indexIsSure }?.article?.index
            val after = rows.getOrNull(i + 1)?.takeIf { it.indexIsSure }?.article?.index
            val index = before?.plus(1) ?: after?.minus(1) ?: row.article.index
            ArticleRow(row.article.copy(index = index), indexIsSure = true, cursor = row.cursor)
        }
    }

    /**
     * 文章列表畫完了沒（[Page.Drawing]）：最下面一列認「文章列表」（搜尋結果是「系列文章」），終端的游標要停在「>」上（舊式「●」的後半）：
     * 畫那一列的途中游標也在那一列，所以連欄一起看。
     * 一篇都沒有的列表（[empty]）沒有「>」，只看最下面一列。
     */
    private fun listDrawing(screen: Screen, filtered: Boolean, empty: Boolean): Page.Drawing {
        val bottom = screen.lines.last().trimStart()
        val caption = if (filtered) "系列文章" else "文章列表"
        return when {
            bottom.startsWith(caption) -> {
                val mark = screen.text(screen.cursorRow, 0, 2)
                val back = screen.cursorRow in LIST_FIRST_ROW until screen.rows - 1 &&
                    (mark.startsWith(">") && screen.cursorCol == 0 || mark.startsWith("●") && screen.cursorCol == 1)
                if (back || empty) Page.Drawing.DONE else Page.Drawing.PARTIAL
            }
            bottom.isEmpty() || bottom.startsWith("文章列表") || bottom.startsWith("系列文章") -> Page.Drawing.PARTIAL
            else -> Page.Drawing.COVERED
        }
    }

    /** [cursor]：游標在這一列（第 0 欄的「>」，或舊式游標「●」）。 */
    private class ArticleRow(val article: ArticleSummary, val indexIsSure: Boolean, val cursor: Boolean)

    private fun articleRow(screen: Screen, row: Int): ArticleRow? {
        val date = screen.text(row, 11, 17).trim()
        if (!DATE.matches(date)) return null
        val number = screen.text(row, 0, 7)
        val pinned = number.contains('★')
        val digits = number.filter { it.isDigit() }
        if (!pinned && digits.isEmpty()) return null
        val mark = screen.text(row, 8, 9).firstOrNull()?.takeUnless { it == ' ' }
        val title = screen.text(row, 30).trim().removePrefix("□").trim()
        val article = ArticleSummary(
            index = if (pinned) null else digits.toInt(),
            mark = mark,
            pushCount = pushCount(screen.text(row, 9, 11).trim()),
            date = date,
            author = screen.text(row, 17, 30).trim(),
            title = title,
        )
        return ArticleRow(
            article,
            indexIsSure = !number.contains('●') && !number.contains('…'),
            cursor = number.startsWith(">") || number.contains('●'),
        )
    }

    private fun pushCount(text: String): Int? = when {
        text.isEmpty() -> null
        text == "爆" -> 100
        text == "XX" -> -100
        text.length == 2 && text[0] == 'X' && text[1].isDigit() -> -10 * text[1].digitToInt()
        else -> text.toIntOrNull()
    }

    /**
     * 文章頁：最下面那列「瀏覽 第 1/7 頁 (  5%)  目前顯示: 第 01~22 行 (y)回應(X)推文 (←)離開(h)說明」（真機）。
     * 很長的文章一開始沒有總頁數：「瀏覽 第 1 頁 (  1%)」。
     *
     * 這一頁有依讀者不同的字（`\*s` 這類，系統信、一些公告）或移位碼時，pmore 把「目前顯示: 第 a~b 行」換成
     * 「▲此頁內容會依閱讀者不同,原文未必有您的資料」或「▲此頁內容含移位碼,可能會顯示偽造的系統訊息」
     * （`PMORE_MSG_WARN_FAKEUSERINFO`／`_MOVECMD`；真機，信箱裡的系統信）。
     * 第 1 頁的行號還算得出來（從第 1 行開始，跟 [ArticleText.plus] 一樣算：標頭下面的分隔線不算一行）；後面幾頁算不出來，認不得（App 退到終端畫面）。
     */
    private fun articleView(screen: Screen): Page {
        val bottom = screen.lines.last()
        val page = PAGE_OF.find(bottom)
        val percent = PERCENT.find(bottom)
        val rows = ROWS_SHOWN.find(bottom)
        if (page == null || percent == null) return Page.Unknown(screen)
        val rows23 = screen.rows - 1
        val spans = List(rows23) { screen.spans(it) }
        // 去掉列尾空白；有底色的空白留著（ANSI 圖是用上色的空白畫的，去掉就缺一塊）
        val body = List(rows23) { row ->
            val line = screen.lines[row]
            val keep = maxOf(line.trimEnd().length, spans[row].lastOrNull { it.bg != Attr.DEFAULT_BG }?.end ?: 0)
            line.substring(0, keep.coerceAtMost(line.length))
        }
        val colors = List(rows23) { row ->
            val keep = body[row].length
            spans[row].mapNotNull { span -> if (span.start >= keep) null else span.copy(end = span.end.coerceAtMost(keep)) }
        }
        val pageNumber = page.groupValues[1].toInt()
        val pages = page.groupValues[2].toIntOrNull()
        val percentValue = percent.groupValues[1].toInt()
        // 行號「目前顯示: 第 a~b 行」；第 1 頁有警告蓋住它的話從第 1 行數，後面幾頁數不出來
        val firstLine = when {
            rows != null -> rows.groupValues[1].toInt()
            pageNumber == 1 && READER_WARNINGS.any { bottom.contains(it) } -> 1
            else -> return Page.Unknown(screen)
        }
        val separator = ArticleText.separatorRow(firstLine, body)
        // 標頭下面的分隔線不是文章的一行。列數比行數多幾列，就是有幾列是長行折下來的；沒寫行號的話只認寬度剛好的
        val last = percentValue >= 100
        val textRows = if (separator != null) body.filterIndexed { row, _ -> row != separator } else body
        val shownLast = rows?.groupValues?.get(2)?.toInt()
        val continued = LineWrap.continuedRows(
            body = body,
            first = if (separator != null) separator + 1 else 0,
            count = shownLast?.let { LineWrap.folds(textRows, lines = it - firstLine + 1, last = last, full = firstLine > 1) } ?: 0..body.size,
        )
        // 沒寫行號：這頁用掉幾列，沒到底的話整頁都是（空的也是文章的空行），到底了算到最後一個有字的列
        val used = if (last) (textRows.indexOfLast { it.isNotBlank() } + 1).coerceAtLeast(1) else textRows.size
        val bottomLine = shownLast ?: (used - continued.size)
        // 最下面那行可能還有下半在下一頁：留給下一頁（從它開始）讀整行。整頁只有它的話就只讀得到這些
        val cut = !last && bottomLine > firstLine && LineWrap.mayContinue(body.last())
        val progress = ArticleProgress(
            page = pageNumber,
            pages = pages,
            percent = percentValue,
            firstLine = firstLine,
            lastLine = if (cut) bottomLine - 1 else bottomLine,
        )
        return Page.ArticleView(screen, body, progress, colors, footerDone = bottom.contains("離開"), continued = continued, bottomLine = shownLast)
    }

    /**
     * 【分類看板】根目錄的每一列（pttbbs `board.c`：`prints("          %s%s%*s %s", col_num, t_desc, pad, t_bm)`，`col_num` 是「%7d%c%s」；真機 對過）：
     *
     * ```
     * 0～9   空白（游標畫在第 10 欄，蓋掉序號前面的空白）
     * 10～16 序號 %7d
     * 17     隱板記號
     * 18～19 「ˇ」有新文章（全形）、「D 」選取、或空白
     * 20～59 中文敘述（40 欄；右邊可能有「[投票中]」「[樂透]」，同 [boardRow]）
     * 61～   板主
     * ```
     * 第二個值是游標在不在這一列。
     */
    private fun classRows(screen: Screen): List<Pair<ClassEntry, Boolean>> =
        (CLASS_FIRST_ROW until screen.rows - 1).mapNotNull { row ->
            val number = screen.text(row, 10, 17)
            val index = number.filter { it.isDigit() }.toIntOrNull() ?: return@mapNotNull null
            val title = withoutBoardTag(screen.text(row, 20, 60)).ifEmpty { return@mapNotNull null }
            val cursor = number.first() == '>' || number.first() == '●'
            ClassEntry(index, title, unread = screen.text(row, 18, 20).contains('ˇ')) to cursor
        }

    /**
     * 信箱列表的每一列（pttbbs `mail.c` 的 `maildoent`：「%5d %c 」序號與狀態、日期 %-6s、作者、「◇ 標題」；真機 對過：游標在第 0 欄、序號到第 5 欄、狀態第 7 欄、日期第 9 欄起、作者第 15 欄起、標題第 30 欄起）。
     * 欄位之間的空白不算死，用正規式切：序號、狀態字元、日期「11/08」、作者（沒有空白）、剩下的是標題。第二個值是游標在不在這一列。
     */
    private fun mailRows(screen: Screen): List<Pair<MailSummary, Boolean>> =
        (LIST_FIRST_ROW until screen.rows - 1).mapNotNull { row ->
            val line = screen.lines[row]
            val m = MAIL_ROW.matchEntire(line) ?: return@mapNotNull null
            val (cursor, index, state, date, author, title) = m.destructured
            MailSummary(index.toInt(), state.firstOrNull() ?: ' ', date, author, title.removePrefix("◇").trim()) to cursor.isNotEmpty()
        }

    /**
     * 文章資訊的框（文章列表按 `Q`，pttbbs `bbs.c` `view_postinfo`）：游標那篇的上面或下面畫一個框，
     * 「┌──┐」與「└──┘」中間每一列是「│ 內容」，右邊界「│」另外印在第 76 欄：
     *
     * ```
     * │ 文章代碼(AID): #1f2-Ab_9 (MobileComm) [ptt.cc] [討論] s24u 綠線案例       │
     * │ 文章網址: https://www.ptt.cc/bbs/MobileComm/M.1762412345.A.1B2.html       │
     * │ 這一篇文章值 34 Ptt幣                                                     │
     * ```
     *
     * （價格那列也可能是「特殊文章，無價格記錄」或匿名文章的「匿名管理編號: …」。）框畫完之後最下面是 `pressanykey` 的「請按任意鍵繼續」。
     * 代碼是「文章代碼(AID)」那列「#」後面的 8 個字；網址是框裡第一個 http(s) 開頭的；其他不空的列照抄成 [ArticleInfo.notes]。沒有框回 null。
     */
    fun articleInfo(screen: Screen): ArticleInfo? {
        val lines = screen.lines
        val top = lines.indexOfFirst { it.trimStart().startsWith("┌") }
        if (top < 0) return null
        val bottom = (top + 1 until lines.size).firstOrNull { lines[it].trimStart().startsWith("└") } ?: return null
        val rows = lines.subList(top + 1, bottom)
            .map { it.trim().removePrefix("│").removeSuffix("│").trim() }
            .filter { it.isNotEmpty() }
        val aidRow = rows.firstOrNull { it.contains("AID") || it.contains("文章代碼") }
        val aid = aidRow?.let { AID.find(it)?.groupValues?.get(1) }
        val url = rows.firstNotNullOfOrNull { WEB_URL.find(it)?.value }
        val notes = rows.filter { it != aidRow && (url == null || !it.contains(url)) }
        return ArticleInfo(aid, url, notes)
    }

    /** 列表從第 3 列（0 起算）開始：第 0 列標題、第 1 列說明、第 2 列欄位名稱。 */
    private const val LIST_FIRST_ROW = 3

    /** ANSI 的白色（`37`）。 */
    private const val WHITE = 7

    /** 青色的色碼（底色用）。 */
    private const val CYAN = 6

    /** 水球那一列：「★代號 內容」（內容可以是空的）。 */
    private val WATER_BALL = Regex("""★(\S+)(?: (.*))?""")

    /** 使用者名單第 0 列標題、第 1 列人數、第 2 列欄名，第 3 列起一列一個人（pttbbs `userlist_header`、`userlist_renderer`）。 */
    private const val USER_LIST_FIRST_ROW = 3

    /** 使用者名單一列的序號、記號、代號在前面這幾欄裡（序號 7 格、空一格、記號 2 格、代號 13 格），後面是暱稱。 */
    private const val USER_LIST_ID_COLS = 24

    /** 看板敘述右邊的標記（[withoutBoardTag]）。 */
    private val BOARD_TAG = Regex("""\s*\[(投票中|樂透)]$""")

    /** 【分類看板】根目錄第 1～6 列是圖（`header_lines = 7`），列表從第 7 列開始。 */
    private const val CLASS_FIRST_ROW = 7

    // 信箱的一列：「>   12 + 11/08  someone        ◇ 標題」。狀態字元是 + 空白 M m R r D 其中一個（空白時那一格就是空白）
    private val MAIL_ROW = Regex("""^([>●])?\s*(\d+) ([+ MmRrD]) +(\d{1,2}/\d{2}) +(\S+) +(.*?)\s*$""")

    // 文章代碼：「#」後面 8 個字（pttbbs `aidu2aidc`：0-9A-Za-z、減號、底線）
    private val AID = Regex("""#([0-9A-Za-z_\-]{8})(?![0-9A-Za-z_\-])""")
    // 文章資訊框裡的網址：到空白或右邊界「│」為止
    private val WEB_URL = Regex("""https?://[^\s│]+""")

    // 文章列表第 2 列（欄位標題）右邊的「人氣:179」（pttbbs `readtitle` 的 `col_header_right`）
    /** 編輯簽名檔的畫面從第 2 列起印簽名檔（第 0 列是問句，`showsignature` 的 `move(2, 0)`）。 */
    private const val SIGNATURE_FIRST_ROW = 2

    /** 一個簽名檔的開頭那列「【 簽名檔.3 】」（`showsignature`）。 */
    private val SIGNATURE_HEADER = Regex("""【 簽名檔\.([1-9]) 】\s*""")

    private val ONLINE = Regex("""人氣:(\d+)""")

    // 日期欄：「11/07」「7/18」（前面的空白 trim 掉了）
    private val DATE = Regex("""\d{1,2}/\d{1,2}""")
    private val PAGE_OF = Regex("""第\s*(\d+)(?:/(\d+))?\s*頁""")
    private val PERCENT = Regex("""\(\s*(\d+)%\)""")
    private val ROWS_SHOWN = Regex("""(\d+)~(\d+)\s*行""")
    // pmore 換掉「目前顯示」的兩種警告（`pmore.c` 的 `PMORE_MSG_WARN_FAKEUSERINFO`、`PMORE_MSG_WARN_MOVECMD`）
    private val READER_WARNINGS = listOf("此頁內容會依閱讀者不同", "此頁內容含移位碼")

    // 「1.問題 2.建議 」：分類不含空白與括號（後面的「(1-8或不選)」不是分類）。每個分類是 `%4.4s`，不到 4 個 byte 的前面補空白：
    // 一個字的分類是「5.  圖」（**真機**：Test 板「1.測試 2.色彩 3.控制 4.簽名 5.  圖 6.動畫 7.互動 8.公告」）
    private val CATEGORY = Regex("""(\d)\.\s*([^\s(]+)""")
    private val EDITOR_STATUS = Regex("""║(插入|取代)│([aA][iI][pP][rRmM])║\s*(\d+):\s*(\d+)""")

    // 板名：英數、底線、減號、點（**真機**：候選清單裡有「M.D.Scout87」）；清單太長時最後一格是「...」，不是板名
    private val BOARD_NAME = Regex("""[A-Za-z0-9_.\-]*[A-Za-z0-9_\-][A-Za-z0-9_.\-]*""")

    // 「推 someone:」「噓 someone        :」（推文內容還沒打之前整列就這樣）
    private val COMMENT_PROMPT = Regex("""\s*([推噓→]) [A-Za-z0-9_]+\s*:\s*""")
}
