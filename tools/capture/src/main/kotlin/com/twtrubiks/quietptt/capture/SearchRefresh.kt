package com.twtrubiks.quietptt.capture

import com.twtrubiks.quietptt.core.ptt.ArticleRef
import com.twtrubiks.quietptt.core.ptt.ArticleSearch
import com.twtrubiks.quietptt.core.ptt.ArticleSummary
import com.twtrubiks.quietptt.core.ptt.ArticleText
import com.twtrubiks.quietptt.core.ptt.LoginResult
import com.twtrubiks.quietptt.core.ptt.NewPost
import com.twtrubiks.quietptt.core.ptt.Page
import com.twtrubiks.quietptt.core.ptt.PushType
import com.twtrubiks.quietptt.core.ptt.ScreenParser
import com.twtrubiks.quietptt.core.ptt.SearchKind
import com.twtrubiks.quietptt.core.ptt.Session
import com.twtrubiks.quietptt.core.ptt.connectsWith
import com.twtrubiks.quietptt.core.ptt.header
import com.twtrubiks.quietptt.core.ptt.updatedWith
import com.twtrubiks.quietptt.core.record.Redactor
import com.twtrubiks.quietptt.core.transport.Transport
import com.twtrubiks.quietptt.core.transport.WebSocketTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * `capture --search-refresh [看板]`：搜尋、開文章、退回、載入更早的、重整混著做，看列表會不會跳掉、混進別的文章、開到別篇。**只看不寫**。
 * [ListModel] 照 `BoardScreen` 併列表的寫法（終端上每一個畫面都看，畫到一半的也是），每一步之後對：
 * 結果是不是都符合搜尋條件、序號有沒有缺或重複、開到的是不是點的那篇。
 * [scenarios]：`board`（看板重整）、`author`、`title`、`push`（各種搜尋）、`repeat`（作者搜尋連著重整幾次）。[slow] 有給就用 [SlowTransport]。
 */
suspend fun searchRefresh(board: String, scenarios: Set<String>, slow: Long? = null) {
    val id = System.getenv("PTT_ID")?.trim().orEmpty()
    val password = System.getenv("PTT_PASSWORD").orEmpty()
    require(id.isNotEmpty() && password.isNotEmpty()) { "沒有環境變數 PTT_ID、PTT_PASSWORD" }
    val secrets = listOf(id, password)
    val started = System.currentTimeMillis()
    fun say(text: String) = println(Redactor.redact("%6.1fs %s".format((System.currentTimeMillis() - started) / 1000.0, text), secrets))

    val out = File("tools/capture/out").apply { mkdirs() }
    val recorder = Recorder(File(out, "search-$board-${started / 1000}.txt"), File(out, "search-$board-${started / 1000}-screens.txt"))
    recorder.secrets += secrets
    val http = OkHttpClient()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val session = Session(LoggingTransport(RecordingTransport(WebSocketTransport(http).let { if (slow != null) SlowTransport(it, slow) else it }, recorder), recorder), scope)
    try {
        session.connect()
        LoggingTransport.hide = true
        val login = session.login(id, password, kickOthers = false)
        LoggingTransport.hide = false
        say("登入：${login::class.simpleName}${(login as? LoginResult.Failed)?.message?.let { "（$it）" } ?: ""}")
        if (login !is LoginResult.Success) return
        SearchRefresh(session, scope, board, recorder, ::say).run(scenarios)
    } catch (e: Exception) {
        say("✗ 中斷：${e::class.simpleName} ${e.message}")
        say(session.screens.value.toString())
        exitCode = 1
    } finally {
        recorder.save()
        session.close()
        scope.cancel()
        http.dispatcher.executorService.shutdown()
        say("錄影：${recorder.recordingFile.path}")
    }
}

/** 模擬手機網路卡一下：長一點的回應有三分之一的機會切成兩段，後半段晚 [gapMs] 才到（內容不改）。[seed] 固定，切在哪裡可以重現。 */
class SlowTransport(private val inner: Transport, seed: Long) : Transport by inner {
    private val random = kotlin.random.Random(seed)
    private var rest: ByteArray? = null

    override suspend fun read(): ByteArray? {
        rest?.let {
            rest = null
            delay(gapMs)
            return it
        }
        val bytes = inner.read() ?: return null
        if (LoggingTransport.hide || bytes.size < 800 || random.nextInt(3) != 0) return bytes
        val cut = random.nextInt(100, bytes.size - 50)
        rest = bytes.copyOfRange(cut, bytes.size)
        return bytes.copyOf(cut)
    }

    companion object {
        /** 兩段隔多久（`--gap`）。 */
        var gapMs = 150L
    }
}

/** 送出去的按鍵也錄（登入時的不留）。 */
class LoggingTransport(private val inner: Transport, private val recorder: Recorder) : Transport by inner {
    override suspend fun write(bytes: ByteArray) {
        recorder.sent(if (hide) null else bytes, if (hide) "<登入>" else step)
        inner.write(bytes)
    }

    companion object {
        @Volatile var hide = false
        @Volatile var step = ""
    }
}

/** `BoardScreen` 的列表狀態（照抄它的併法）：[live] 對每一個畫面叫一次，[refresh]、[loadOlder] 是使用者的動作。 */
private class ListModel(
    private val session: Session,
    scope: CoroutineScope,
    private val board: String,
    private val search: ArticleSearch?,
    private val say: (String) -> Unit,
) {
    var articles: List<ArticleSummary> = emptyList()
    var noResults = false
    @Volatile private var done = false
    private var last: Page.ArticleList? = null
    val jumps = ArrayList<String>()

    private val watcher: Job = scope.launch {
        // 跟 App 一樣：畫面是 StateFlow（只留最新的），一個影格看一次
        session.screens.collectLatest { screen ->
            val page = ScreenParser.parse(screen) as? Page.ArticleList ?: return@collectLatest
            // 畫到一半的先等後半段（畫面一變就重來）
            delay(if (page.drawing == Page.Drawing.DONE) FRAME_MS else Session.LIST_STALL_MS)
            live(page)
        }
    }

    @Synchronized
    private fun live(page: Page.ArticleList) {
        last = page
        if (!done || !page.isBoard(board) || page.filtered != (search != null)) return
        val updated = articles.updatedWith(page.articles, newest = page.drawing == Page.Drawing.DONE && page.showsEnd)
        if (updated != null) {
            articles = updated
        } else if (articles.connectsWith(page.articles)) {
            jumps += "對不上：${range(articles)} 與 ${range(page.articles)}"
            say("  ! 列表跟終端上那頁一篇都對不上（App 會重整、跳回最上面）：${range(articles)} 與 ${range(page.articles)}")
        }
    }

    suspend fun enter(newest: Boolean = true) {
        done = false
        noResults = if (search == null) {
            session.showBoard(board, newest = newest)
            false
        } else {
            session.searchArticles(board, search) == null
        }
        done = true
        last?.let(::live)
    }

    fun leave() {
        done = false
    }

    suspend fun refresh() {
        val fresh = session.reloadBoard(board, search)
        synchronized(this) {
            if (fresh == null) {
                noResults = true
                articles = emptyList()
            } else {
                articles = articles.updatedWith(fresh.articles, newest = fresh.drawing == Page.Drawing.DONE) ?: fresh.articles
            }
        }
    }

    suspend fun loadOlder() {
        val oldest = articles.firstNotNullOfOrNull { it.index } ?: return
        if (oldest <= 1) return
        val more = session.olderArticles(board, before = oldest, search = search)
        synchronized(this) { articles = articles.updatedWith(more) ?: articles }
    }

    fun close() = watcher.cancel()

    private companion object {
        const val FRAME_MS = 16L
    }
}

private fun range(list: List<ArticleSummary>): String {
    val n = list.mapNotNull { it.index }
    return "#${n.minOrNull()}～#${n.maxOrNull()}（${n.size} 篇）"
}

private class SearchRefresh(
    private val session: Session,
    private val scope: CoroutineScope,
    private val board: String,
    private val recorder: Recorder,
    private val say: (String) -> Unit,
) {
    private suspend fun <T> step(name: String, block: suspend () -> T): T {
        LoggingTransport.step = name
        recorder.note(name)
        val t = System.currentTimeMillis()
        return block().also { say("· $name（${System.currentTimeMillis() - t} ms）") }
    }

    private fun matches(a: ArticleSummary, search: ArticleSearch): Boolean = when (search.kind) {
        SearchKind.AUTHOR -> a.author.equals(search.query, ignoreCase = true)
        SearchKind.TITLE -> a.title.contains(search.query, ignoreCase = true)
        SearchKind.PUSH_COUNT -> (a.pushCount ?: 0) >= search.query.toInt()
    }

    /** 列表對不對：都符合條件、序號連續、最新那頁跟終端上的一樣。 */
    private fun check(model: ListModel, search: ArticleSearch?, where: String) {
        val n = model.articles.mapNotNull { it.index }
        val terminal = session.page as? Page.ArticleList
        val problems = buildList {
            if (search != null) {
                val wrong = model.articles.filterNot { matches(it, search) }
                if (wrong.isNotEmpty()) add("有 ${wrong.size} 篇不符合搜尋條件：${wrong.take(3).map { "#${it.index} ${it.author} ${it.pushCount} ${it.title.take(16)}" }}")
            }
            if (n.zipWithNext().any { (a, b) -> b != a + 1 }) add("序號不連續：${n.zipWithNext().filter { (a, b) -> b != a + 1 }}")
            val now = terminal?.articles?.filter { it.index != null }.orEmpty().associateBy { it.index }
            val stale = model.articles.filter { a -> now[a.index]?.let { it.author != a.author || it.title != a.title } == true }
            if (stale.isNotEmpty()) add("有 ${stale.size} 個序號跟終端上的不是同一篇")
            val max = now.keys.filterNotNull().maxOrNull()
            if (terminal != null && terminal.filtered && terminal.screen.lines[22].isBlank() && max != null && (n.maxOrNull() ?: 0) > max) add("列表最後 #${n.max()} 比 PTT 的最後一筆 #$max 還多")
        }
        say("  $where：${range(model.articles)}" + if (problems.isEmpty()) "　✓" else "")
        problems.forEach { say("  ✗ $it") }
    }

    /** 點列表上的 [article]：開到的標頭要是同一篇。回傳是不是。 */
    private suspend fun open(article: ArticleSummary, search: ArticleSearch?): Boolean {
        val view = step("開 #${article.index} ${article.author}「${article.title.take(18)}」") { session.openArticle(board, ArticleRef.Numbered(article.index!!), search, article) }
        val header = (ArticleText.EMPTY + view).header
        val shown = article.subject.take(12)
        val sameAuthor = header?.author?.substringBefore(" ")?.equals(article.author, ignoreCase = true)
        // 列表的標題可能改過、標頭還是舊的：作者一樣、標題有一半的字一樣就算同一篇
        val common = shown.count { header?.title?.contains(it) == true }
        val ok = sameAuthor != false && common * 2 >= shown.length
        say("  開到：${header?.author?.substringBefore(" ")}「${header?.title?.take(30)}」" + if (ok) "　✓" else "　✗ 不是點的那篇")
        return ok
    }

    suspend fun run(scenarios: Set<String>) {
        val whole = ListModel(session, scope, board, null, say)
        step("進 $board") { whole.enter() }
        check(whole, null, "看板")
        if ("board" in scenarios) boardScenario(whole)
        if ("author" in scenarios) {
            // 列表上發最多篇的作者；重疊的話 PTT 的搜尋結果比較多筆
            step("載入更早的") { whole.loadOlder() }
            step("載入更早的") { whole.loadOlder() }
            val author = whole.articles.filter { !it.deleted && it.index != null }.groupingBy { it.author }.eachCount().maxBy { it.value }
            say("  作者 ${author.key}，列表上 ${author.value} 篇")
            whole.leave()
            searchScenario(ArticleSearch(SearchKind.AUTHOR, author.key))
        }
        if ("title" in scenarios) {
            whole.leave()
            searchScenario(ArticleSearch(SearchKind.TITLE, "[問卦]"))
        }
        if ("repeat" in scenarios) {
            val author = whole.articles.last { !it.deleted && it.index != null }.author
            whole.leave()
            repeatScenario(ArticleSearch(SearchKind.AUTHOR, author), times = 4)
        }
        if ("push" in scenarios) {
            whole.leave()
            pushScenario()
        }
        whole.leave()
        step("退回整個 $board") { whole.enter(newest = false) }
        check(whole, null, "退回看板")
        step("看板重整") { whole.refresh() }
        check(whole, null, "看板重整後")
        whole.close()
    }

    private suspend fun boardScenario(whole: ListModel) {
        step("載入更早的") { whole.loadOlder() }
        check(whole, null, "載入更早")
        repeat(3) {
            step("看板重整") { whole.refresh() }
            check(whole, null, "看板重整後")
            delay(3_000)
        }
        val target = whole.articles.filter { it.index != null && !it.deleted }.let { it[it.size / 3] }
        whole.leave()
        open(target, null)
        step("從文章退回") { whole.enter(newest = false) }
        check(whole, null, "從文章退回")
        step("載入更早的") { whole.loadOlder() }
        check(whole, null, "再載入更早")
        step("看板重整") { whole.refresh() }
        check(whole, null, "看板重整後")
    }

    private suspend fun searchScenario(search: ArticleSearch) {
        val results = ListModel(session, scope, board, search, say)
        step("搜尋 ${search.kind.label} ${search.query}") { results.enter() }
        check(results, search, "搜尋結果")
        step("結果載入更早的") { results.loadOlder() }
        check(results, search, "結果載入更早")
        val target = results.articles.filter { !it.deleted }.let { it[it.size / 2] }
        results.leave()
        open(target, search)
        step("從文章退回結果") { results.enter() }
        check(results, search, "退回結果")
        step("結果重整") { results.refresh() }
        check(results, search, "結果重整後")
        val newest = results.articles.last()
        results.leave()
        open(newest, search)
        // 在文章裡、從文章退回來馬上重整
        step("從文章退回結果") { results.enter() }
        step("結果重整") { results.refresh() }
        check(results, search, "結果再重整後")
        say("  列表跳掉 ${results.jumps.size} 次")
        results.close()
    }

    /** 搜尋一次、重整好幾次：每次重整後列表要還是那個搜尋的結果。 */
    private suspend fun repeatScenario(search: ArticleSearch, times: Int) {
        val results = ListModel(session, scope, board, search, say)
        step("搜尋 ${search.kind.label} ${search.query}") { results.enter() }
        delay(SETTLE_MS)
        check(results, search, "搜尋結果")
        repeat(times) {
            step("結果重整") { results.refresh() }
            delay(SETTLE_MS)
            check(results, search, "結果重整後")
            step("結果載入更早的") { results.loadOlder() }
            delay(SETTLE_MS)
            check(results, search, "結果載入更早")
        }
        say("  列表跳掉 ${results.jumps.size} 次")
        results.close()
    }

    /** 推文數：看文章的時候別的文章也在長推文，結果裡的第幾筆會變。照著一開始的列表一篇一篇點。 */
    private suspend fun pushScenario() {
        val search = ArticleSearch(SearchKind.PUSH_COUNT, "2")
        val results = ListModel(session, scope, board, search, say)
        step("搜尋 推文數 ${search.query}") { results.enter() }
        check(results, search, "搜尋結果")
        var wrong = 0
        var opened = 0
        val listed = results.articles.filter { !it.deleted }
        repeat(PUSH_ROUNDS) {
            // 使用者一直看著同一份列表，由新到舊一篇一篇點
            val target = listed.getOrNull(listed.size - 1 - opened) ?: return@repeat
            results.leave()
            // 使用者看著列表、還沒點的時間
            opened++
            if (!open(target, search)) wrong++
            delay(READ_MS)
            step("從文章退回結果") { results.enter() }
            check(results, search, "退回結果")
        }
        say("  開了 $opened 篇，開錯 $wrong 篇；列表跳掉 ${results.jumps.size} 次")
        results.close()
    }

    companion object {
        const val PUSH_ROUNDS = 8

        /** 等後半段到、App 併完。 */
        const val SETTLE_MS = 400L
        const val READ_MS = 6_000L
    }
}

private const val LOGIN_GAP_MS = 20_000L

/**
 * `capture --search-shift-write`：會**寫**到 PTT，**只在 Test 板**（寫死），只動自己剛發的那 4 篇（刪之前核對作者與標題），最後都刪掉。
 * 使用者要求才跑。兩條連線：一條當 App（看「作者＝自己」的搜尋結果），另一條發文、刪文，讓搜尋結果的序號往前移，
 * 看 App 拿著舊的序號會不會開到別篇、重整後列表對不對。[second] 是另一組：重整途中載入更早的、推文、刪文。
 */
suspend fun searchShift(second: Boolean) {
    val board = "Test"
    val id = System.getenv("PTT_ID")?.trim().orEmpty()
    val password = System.getenv("PTT_PASSWORD").orEmpty()
    require(id.isNotEmpty() && password.isNotEmpty()) { "沒有環境變數 PTT_ID、PTT_PASSWORD" }
    val started = System.currentTimeMillis()
    fun say(text: String) = println(Redactor.redact("%6.1fs %s".format((System.currentTimeMillis() - started) / 1000.0, text), listOf(id, password)))
    val http = OkHttpClient()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val app = Session(WebSocketTransport(http), scope)
    val other = Session(WebSocketTransport(http), scope)
    val stamp = LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss"))
    fun title(name: String) = "QuietPTT 搜尋測試$name $stamp"
    val left = mutableSetOf<String>()
    var posted = 0

    /** 另一條連線刪掉自己的那篇：列表上作者是自己、標題完全一樣才刪。 */
    suspend fun delete(name: String) {
        val list = other.reloadBoard(board)!!
        val row = list.articles.singleOrNull { it.index != null && it.author.equals(id, ignoreCase = true) && it.title.endsWith(title(name)) }
            ?: error("最新那頁找不到自己的「${title(name)}」，不刪")
        other.deleteArticle(board, row.index!!, row = row)
        left -= name
        say("  （另一條連線刪掉了 $name，看板 #${row.index}）")
    }
    fun name(a: ArticleSummary) = Regex("搜尋測試(.) $stamp").find(a.title)?.groupValues?.get(1)
    fun mine(list: List<ArticleSummary>) = list.mapNotNull { a -> name(a)?.let { "#${a.index}=$it" } }
    fun opened(view: Page.ArticleView) = Regex("搜尋測試(.) $stamp").find(view.body.take(3).joinToString(" "))?.groupValues?.get(1) ?: "別的文章"

    try {
        for ((who, session) in listOf("App" to app, "另一條" to other)) {
            // PTT 連著登入兩次會說「登入太頻繁，請稍候幾秒再試」
            if (session === other) delay(LOGIN_GAP_MS)
            session.connect()
            val login = session.login(id, password, kickOthers = false)
            say("$who 登入：${login::class.simpleName}")
            if (login is LoginResult.Failed) say(login.message + "\n" + login.screen.toString())
            if (login !is LoginResult.Success) return
        }
        suspend fun post(name: String) {
            other.post(board, NewPost(category = null, title = title(name), body = "這是 QuietPTT（Android 的 PTT App）的自動測試，等一下會自己刪掉。"))
            left += name
            posted++
            say("發了 $name")
        }
        for (name in listOf("A", "B", "C")) post(name)
        if (second) {
            say("五、看板重整還沒做完就捲到底載入更早的（途中有新文章 D）")
            val whole = ListModel(app, scope, board, null, ::say)
            whole.enter()
            delay(200)
            say("  重整前：${range(whole.articles)} ${mine(whole.articles)}")
            post("D")
            val refreshing = scope.launch { whole.refresh() }
            delay(30)
            whole.loadOlder()
            refreshing.join()
            delay(300)
            say("  做完：${range(whole.articles)} ${mine(whole.articles)}（應該有 D）")
            whole.close()
        } else {
            post("D")
        }
        val search = ArticleSearch(SearchKind.AUTHOR, id)
        val results = ListModel(app, scope, board, search, ::say)
        results.enter()
        delay(200)
        say("App 搜尋作者（自己）：${mine(results.articles)}")

        if (second) {
            say("六、開著 C，查詢作者資料（終端離開文章），途中 A 被刪，回來推文")
            val c = results.articles.first { name(it) == "C" }
            results.leave()
            say("  點 #${c.index}（C），開到 ${opened(app.openArticle(board, ArticleRef.Numbered(c.index!!), search, c))}")
            app.queryUser(id)
            delete("A")
            val comment = "推給C $stamp"
            app.push(board, ArticleRef.Numbered(c.index!!), PushType.ARROW, comment, search, c)
            for (name in listOf("B", "C", "D")) {
                val row = other.reloadBoard(board)!!.articles.single { name(it) == name }
                val text = other.wholeArticle(board, ArticleRef.Numbered(row.index!!))
                if (text.lines.any { it.contains(comment) }) say("  推文「$comment」出現在 $name（應該是 C）")
            }

            say("七、列表列著，查詢作者資料，途中 B 被刪，長按 C 刪除文章")
            val fresh = ListModel(app, scope, board, search, ::say)
            fresh.enter()
            delay(200)
            say("  App 列著：${mine(fresh.articles)}")
            app.queryUser(id)
            delete("B")
            val target = fresh.articles.first { name(it) == "C" }
            fresh.leave()
            app.deleteArticle(board, target.index!!, search, target)
            val remain = other.reloadBoard(board)!!.articles.filter { it.author.equals(id, ignoreCase = true) }.mapNotNull(::name)
            say("  刪 #${target.index}（C）之後，看板上還在的：$remain（應該是 [D]）")
            left.retainAll(remain.toSet())
            fresh.close()
            results.close()
            return
        }

        say("一、在搜尋結果裡看 B，途中 A 被刪，按文章頁的「重整」")
        val b = results.articles.first { name(it) == "B" }
        results.leave()
        say("  點 #${b.index}（B），開到 ${opened(app.openArticle(board, ArticleRef.Numbered(b.index!!), search, b))}")
        delete("A")
        say("  重整之後是 ${opened(app.reloadArticle(board, ArticleRef.Numbered(b.index!!), search, b))}（應該是 B）")

        say("二、退回搜尋結果、再重整")
        results.enter()
        delay(200)
        say("  退回：${mine(results.articles)}，PTT 上：${mine((app.page as Page.ArticleList).articles)}")
        results.refresh()
        delay(200)
        say("  重整：${mine(results.articles)}，PTT 上：${mine((app.page as Page.ArticleList).articles)}")
        results.close()

        say("三、列表列著，查詢作者資料（終端離開看板），途中 B 被刪，再點 C")
        val fresh = ListModel(app, scope, board, search, ::say)
        fresh.enter()
        delay(200)
        say("  App 列著：${mine(fresh.articles)}")
        app.queryUser(id)
        delete("B")
        val c = fresh.articles.first { name(it) == "C" }
        fresh.leave()
        say("  點 #${c.index}（C），開到 ${opened(app.openArticle(board, ArticleRef.Numbered(c.index!!), search, c))}（應該是 C）")

        say("四、再列一次，查詢作者資料，途中 C 被刪，長按 D 改標題成 E")
        fresh.enter()
        delay(200)
        say("  App 列著：${mine(fresh.articles)}")
        app.queryUser(id)
        delete("C")
        val d = fresh.articles.first { name(it) == "D" }
        fresh.leave()
        val renamed = app.editTitle(board, d.index!!, title("E"), search, d)
        left -= "D"
        left += "E"
        say("  改 #${d.index}（D）之後，游標那列是 ${renamed.atCursor?.let(::name)}，看板上：${mine(other.reloadBoard(board)!!.articles)}（應該只有 E）")
        fresh.close()
    } catch (e: Exception) {
        say("✗ ${e::class.simpleName} ${e.message}")
        exitCode = 1
    } finally {
        for (name in left.toList()) try { delete(name) } catch (e: Exception) { say("✗ 沒刪掉 $name：${e.message}") }
        say(if (posted == 0) "一篇都沒發" else if (left.isEmpty()) "發的 $posted 篇都刪掉了" else "✗ 還留著：$left，要自己到 Test 板刪")
        app.close()
        other.close()
        scope.cancel()
        http.dispatcher.executorService.shutdown()
    }
}
