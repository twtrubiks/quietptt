package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.terminal.Big5Uao
import com.twtrubiks.quietptt.core.terminal.Keys
import com.twtrubiks.quietptt.core.terminal.Screen
import com.twtrubiks.quietptt.core.terminal.Terminal
import com.twtrubiks.quietptt.core.transport.FakePtt
import com.twtrubiks.quietptt.core.transport.FakePtt.Companion.replaceRow
import com.twtrubiks.quietptt.core.transport.WebSocketTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * 水球：收（最下面一列的「★代號 內容」：`ScreenParser.waterBall`、`WaterBallWatch`、`Session.waterBalls`）與丟（`Session.throwWaterBall`）。
 * 主選單是真機的 fixture，其他畫面照 pttbbs `talk.c` 排的，**沒有真機畫面**。
 */
class WaterBallTest {
    private val client = OkHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fakes = mutableListOf<FakePtt>()
    private val sessions = mutableListOf<Session>()

    @After
    fun tearDown() {
        sessions.forEach { it.close() }
        fakes.forEach { it.close() }
        scope.cancel()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun aColoredStarLineAtTheBottomIsAWaterBall() {
        assertEquals(WaterBall("someone", "安安 在嗎"), ScreenParser.waterBall(withBall(MAIN_MENU, "someone", "安安 在嗎")))
        // 平常的最下面一列、沒有底色的「★」開頭都不是
        assertNull(ScreenParser.waterBall(Screen.of(MAIN_MENU)))
        assertNull(ScreenParser.waterBall(Screen.of(replaceRow(MAIN_MENU, 23, "★someone 安安"))))
    }

    @Test
    fun aWhiteStarIsABallToAnAngel() {
        assertFalse(ScreenParser.waterBallToAngel(withBall(MAIN_MENU, "someone", "安安")))
        assertFalse(ScreenParser.waterBallToAngel(Screen.of(MAIN_MENU)))
        val terminal = Terminal()
        terminal.feed(FakePtt.render(MAIN_MENU))
        terminal.feed(ballBytes("master", "請問", color = 37))
        assertEquals(WaterBall("master", "請問"), ScreenParser.waterBall(terminal.snapshot()))
        assertTrue(ScreenParser.waterBallToAngel(terminal.snapshot()))
    }

    @Test
    fun aBallFromAnAngelIsNotAnsweredHere() = runBlocking {
        // 「★」後面不是代號：一個鍵都不按
        val ptt = bbs(lastFrom = "熱心小天使")
        val session = connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.awaitPage { it is Page.MainMenu } }
        assertEquals(WaterBallResult.ANGEL, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("熱心小天使", "安安") })
        assertEquals(emptyList<String>(), ptt.received)
    }

    @Test
    fun aBallFromAMasterIsNotAnsweredFromTheList() = runBlocking {
        // 亮白字的「★代號」是小主人丟來的：從名單回會露出自己的代號，不碰 PTT
        val ptt = bbs()
        val session = connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.awaitPage { it is Page.MainMenu } }
        receiveBall(session, ptt, ballBytes("friend1", "請問", color = 37))
        assertEquals(WaterBallResult.ANGEL, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("friend1", "安安") })
        assertEquals(emptyList<String>(), ptt.received)
    }

    @Test
    fun ctrlRThatAsksAsAnAngelIsCancelled() = runBlocking {
        // 沒認出是小主人的（這裡畫成黃字）：Ctrl-R 問的是「回答小主人: 」，Ctrl-C 取消，不走名單
        val ptt = bbs(lastFrom = "friend1", replyPrompt = "回答小主人: ")
        val session = connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.awaitPage { it is Page.MainMenu } }
        receiveBall(session, ptt, ballBytes("friend1", "請問"))
        assertEquals(WaterBallResult.ANGEL, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("friend1", "安安") })
        assertEquals(listOf(Keys.ctrl('R'), Keys.ctrl('C')), ptt.received)
        assertTrue("${session.page}", session.page is Page.MainMenu)
    }

    @Test
    fun theWatchPutsTheFooterBackAndReportsEachBallOnce() {
        val watch = WaterBallWatch()
        val plain = Screen.of(MAIN_MENU)
        assertSame(plain, watch.pass(plain).first)
        val (masked, ball) = watch.pass(withBall(MAIN_MENU, "someone", "安安"))
        assertEquals(WaterBall("someone", "安安"), ball)
        assertEquals(plain.lines.last(), masked.lines.last())
        assertTrue(ScreenParser.parse(masked) is Page.MainMenu)
        // 還蓋在那裡：不再報一次；換了一顆才報
        assertNull(watch.pass(withBall(MAIN_MENU, "someone", "安安")).second)
        assertEquals(WaterBall("other", "嗨"), watch.pass(withBall(MAIN_MENU, "other", "嗨")).second)
        // 最下面一列重畫過之後，同樣的字再來一次是新的一顆
        watch.pass(plain)
        assertEquals(WaterBall("other", "嗨"), watch.pass(withBall(MAIN_MENU, "other", "嗨")).second)
    }

    @Test
    fun anIncomingBallIsEmittedAndThePageStaysRecognized() = runBlocking {
        val ptt = FakePtt(MAIN_MENU)
        val session = connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.awaitPage { it is Page.MainMenu } }
        val incoming = async(start = CoroutineStart.UNDISPATCHED) { session.waterBalls.first() }
        ptt.sendRaw(ballBytes("someone", "安安"))
        assertEquals(WaterBall("someone", "安安"), withTimeout(TEST_TIMEOUT_MS) { incoming.await() })
        delay(LAG_MS)
        assertTrue("${session.page}", session.page is Page.MainMenu)
    }

    @Test
    fun theFirstKeyIsOneCharacterOrOneWholeEscapeSequence() {
        assertEquals("1", firstKey("123\r"))
        assertEquals("安", firstKey("安安\r"))
        assertEquals("\uD83D\uDE00", firstKey("\uD83D\uDE00a"))
        assertEquals(Keys.DOWN, firstKey(Keys.DOWN.repeat(3)))
        assertEquals(Keys.PAGE_DOWN, firstKey(Keys.PAGE_DOWN + "x"))
        assertEquals(Keys.HOME, firstKey(Keys.HOME))
        assertEquals(Keys.ESC, firstKey(Keys.ESC))
        assertEquals(Keys.ctrl('C'), firstKey(Keys.ctrl('C') + "x"))
    }

    @Test
    fun aKeyTakenToDismissTheBallIsSentAgain() = runBlocking {
        // PTT 畫完水球停下來等一個鍵（pttbbs `write_request_default` 的 `vkey()`）：那個鍵收掉水球、什麼都不畫
        val typed = StringBuffer()
        val ptt = dismissing(typed, eat = 1)
        val session = connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.awaitPage { it is Page.MainMenu } }
        receiveBall(session, ptt, ballBytes("someone", "安安"))
        withTimeout(TEST_TIMEOUT_MS) { session.send("t\r") }
        // 先只送第一個鍵，PTT 沒回：被吃掉了，整段再送一次
        awaitReceived(ptt, 2)
        assertEquals(listOf("t", "t\r"), ptt.received)
        assertEquals("t\r", typed.toString())
    }

    @Test
    fun aKeyThePageGotIsNotSentTwice() = runBlocking {
        // 自己的呼叫器關閉、OFO 水球模式、編輯器裡：PTT 不等，鍵照樣給底下那一頁
        val typed = StringBuffer()
        val ptt = dismissing(typed, eat = 0)
        val session = connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.awaitPage { it is Page.MainMenu } }
        receiveBall(session, ptt, ballBytes("someone", "安安"))
        withTimeout(TEST_TIMEOUT_MS) { session.send("t\r") }
        awaitReceived(ptt, 2)
        assertEquals(listOf("t", "\r"), ptt.received)
        assertEquals("t\r", typed.toString())
        // 試過一次就回到平常的送法
        withTimeout(TEST_TIMEOUT_MS) { session.send(Keys.LEFT) }
        awaitReceived(ptt, 3)
        assertEquals(listOf("t", "\r", Keys.LEFT), ptt.received)
    }

    @Test
    fun eachQueuedBallTakesItsOwnKey() = runBlocking {
        // 同時來兩顆：PTT 一次秀一顆，第一個鍵收掉第一顆、畫出第二顆，再等一個鍵
        val typed = StringBuffer()
        val ptt = dismissing(typed, eat = 2, later = listOf(ballBytes("other", "第二顆")))
        val session = connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.awaitPage { it is Page.MainMenu } }
        receiveBall(session, ptt, ballBytes("someone", "第一顆"))
        withTimeout(TEST_TIMEOUT_MS) { session.send(Keys.DOWN + "\r") }
        awaitReceived(ptt, 3)
        assertEquals(listOf(Keys.DOWN, Keys.DOWN, Keys.DOWN + "\r"), ptt.received)
        assertEquals(Keys.DOWN + "\r", typed.toString())
    }

    @Test
    fun anUnpluggedUserIsNotEvenAsked() = runBlocking {
        // 拔掉的人 PTT 讓你打完內容才說「對方拒收了」（pttbbs `my_write_is_rejected`）：不按 w，直接算不收
        assertEquals(true, PagerMode.UNPLUGGED.blocksWaterballs)
        val ptt = bbs(others = PagerMode.UNPLUGGED)
        val session = connect(ptt)
        assertEquals(WaterBallResult.REJECTED, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("MySelf", "安安") })
        assertEquals(listOf("t\r", "\r", Keys.LEFT, Keys.LEFT), ptt.received)
    }

    @Test
    fun whenTheFirstRowOfSomeoneLoggedInTwiceSaysGoneTheNextRowIsTried() = runBlocking {
        // 同時登入兩個：第一列（第 4 列）PTT 說落跑，按掉、往下一格丟第二列
        val ptt = twins(askFirst = false)
        val session = connect(ptt)
        assertEquals(WaterBallResult.SENT, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("twin", "安安") })
        assertEquals(
            listOf("t\r", "\r", Keys.DOWN, "w", "\r", Keys.DOWN, "w", "安安\r", "y\r", Keys.LEFT, Keys.LEFT),
            ptt.received,
        )
        assertTrue("${session.page}", session.page is Page.MainMenu)
    }

    @Test
    fun aRowThatSaysGoneOnlyAfterTheTextIsAlsoRetried() = runBlocking {
        // 自己收過水球時，認不得的那一列也問內容，打完才說落跑（不問要不要丟）
        val ptt = twins(askFirst = true)
        val session = connect(ptt)
        assertEquals(WaterBallResult.SENT, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("twin", "安安") })
        assertEquals(
            listOf("t\r", "\r", Keys.DOWN, "w", "安安\r", "\r", Keys.DOWN, "w", "安安\r", "y\r", Keys.LEFT, Keys.LEFT),
            ptt.received,
        )
    }

    @Test
    fun someoneNotOnTheListIsAnsweredWithCtrlR() = runBlocking {
        // 隱身的 ghost 名單上找不到，但最後一顆水球是他丟的：Ctrl-R 回他；PTT 重畫的那顆不算新的
        val ptt = bbs(lastFrom = "ghost")
        val session = connect(ptt)
        val balls = scope.async { withTimeoutOrNull(TEST_TIMEOUT_MS) { session.waterBalls.first() } }
        // 結果那一列馬上被 PTT 畫回來的主選單蓋掉，看不看得到都算丟出去了
        val result = withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("ghost", "安安") }
        assertTrue("$result", result == WaterBallResult.SENT || result == WaterBallResult.PROBABLY_SENT)
        assertEquals(listOf("t\r", "\r", "s", "ghost\r", Keys.LEFT, Keys.LEFT, Keys.ctrl('R'), "安安\r", "y\r"), ptt.received)
        assertTrue("${session.page}", session.page is Page.MainMenu)
        balls.cancel()
        assertTrue(balls.isCancelled)
    }

    @Test
    fun theLastThrowerIsAnsweredWithCtrlRWithoutTheList() = runBlocking {
        val ptt = bbs(lastFrom = "friend1")
        val session = connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.awaitPage { it is Page.MainMenu } }
        receiveBall(session, ptt, ballBytes("friend1", "上一顆"))
        val result = withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("Friend1", "安安") }
        assertTrue("$result", result == WaterBallResult.SENT || result == WaterBallResult.PROBABLY_SENT)
        assertEquals(listOf(Keys.ctrl('R'), "安安\r", "y\r"), ptt.received)
        assertTrue("${session.page}", session.page is Page.MainMenu)
    }

    @Test
    fun whenCtrlRWouldAnswerSomeoneElseTheLastThrowerGoesThroughTheList() = runBlocking {
        // 這裡看到最後一顆是 friend1 的，PTT 那邊最後一顆卻是別人的（沒記到的那顆）：Ctrl-R 不丟，走名單，名單之後不再按 Ctrl-R
        val ptt = bbs(lastFrom = "other")
        val session = connect(ptt)
        withTimeout(TEST_TIMEOUT_MS) { session.awaitPage { it is Page.MainMenu } }
        receiveBall(session, ptt, ballBytes("friend1", "上一顆"))
        assertEquals(WaterBallResult.SENT, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("friend1", "安安") })
        assertEquals(listOf(Keys.ctrl('R'), "安安\r", "n\r", "t\r"), ptt.received.take(4))
        assertEquals(1, ptt.received.count { it == Keys.ctrl('R') })
    }

    @Test
    fun ctrlRThatWouldAnswerSomeoneElseIsDeclined() = runBlocking {
        val ptt = bbs(lastFrom = "other")
        val session = connect(ptt)
        assertEquals(WaterBallResult.NOT_FOUND, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("ghost", "安安") })
        assertEquals(listOf(Keys.ctrl('R'), "安安\r", "n\r"), ptt.received.takeLast(3))
        assertTrue("${session.page}", session.page is Page.MainMenu)
    }

    @Test
    fun aMissIsAFailure() = runBlocking {
        val ptt = bbs(result = "糟糕! 沒打中! ~>_<~")
        val session = connect(ptt)
        assertEquals(WaterBallResult.FAILED, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("friend1", "安安") })
    }

    @Test
    fun oneMoreBallIsSent() = runBlocking {
        val ptt = bbs(result = "再補上一粒! *^o^*")
        val session = connect(ptt)
        assertEquals(WaterBallResult.SENT, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("friend1", "安安") })
    }

    @Test
    fun throwingMovesToTheUserTypesTheTextAndConfirms() = runBlocking {
        val ptt = bbs()
        val session = connect(ptt)
        assertEquals(WaterBallResult.SENT, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("Friend1", "安安") })
        // 游標在第一個人，friend1 在下面第三列
        assertEquals(listOf("t\r", "\r", Keys.DOWN.repeat(3), "w", "安安\r", "y\r", Keys.LEFT, Keys.LEFT), ptt.received)
        assertTrue("${session.page}", session.page is Page.MainMenu)
    }

    @Test
    fun aWaterproofUserIsNotEvenAsked() = runBlocking {
        val ptt = bbs()
        val session = connect(ptt)
        assertEquals(WaterBallResult.REJECTED, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("someone", "安安") })
        assertEquals(listOf("t\r", "\r", Keys.LEFT, Keys.LEFT), ptt.received)
    }

    @Test
    fun someoneTheSearchDoesNotFindIsNotFoundWithoutPaging() = runBlocking {
        // PTT 不認這個代號：名單沒換頁、游標沒動，不往下翻
        val ptt = bbs()
        val session = connect(ptt)
        assertEquals(WaterBallResult.NOT_FOUND, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("ghost", "安安") })
        // 名單上沒有就試 Ctrl-R：沒收過水球，PTT 沒反應
        assertEquals(listOf("t\r", "\r", "s", "ghost\r", Keys.LEFT, Keys.LEFT, Keys.ctrl('R')), ptt.received)
    }

    @Test
    fun aSearchThatJumpsShortOfTheUserPagesDownToHim() = runBlocking {
        // pttbbs 搜尋跳到的頁在他前面：往下翻兩頁才有他（第 4 列），游標還在第 6 列，往上兩格
        val ptt = misjumping(pagesAway = 2)
        val session = connect(ptt)
        assertEquals(WaterBallResult.SENT, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("stranger", "安安") })
        assertEquals(
            listOf("t\r", "\r", "s", "stranger\r", Keys.PAGE_DOWN, Keys.PAGE_DOWN, Keys.UP.repeat(2), "w", "安安\r", "y\r", Keys.LEFT, Keys.LEFT),
            ptt.received,
        )
        assertTrue("${session.page}", session.page is Page.MainMenu)
    }

    @Test
    fun pagingDownStopsAfterTheLimit() = runBlocking {
        val ptt = misjumping(pagesAway = null)
        val session = connect(ptt)
        assertEquals(WaterBallResult.NOT_FOUND, withTimeout(TEST_TIMEOUT_MS * 2) { session.throwWaterBall("stranger", "安安") })
        assertEquals(Session.USER_LIST_SEARCH_PAGES, ptt.received.count { it == Keys.PAGE_DOWN })
        assertEquals(listOf(Keys.LEFT, Keys.LEFT, Keys.ctrl('R')), ptt.received.takeLast(3))
    }

    @Test
    fun theOtherSideLeavingAfterTheConfirmIsOffline() = runBlocking {
        val ptt = bbs(result = " ◆ 糟糕! 對方已落跑了(不在站上)!  [按任意鍵繼續]")
        val session = connect(ptt)
        assertEquals(WaterBallResult.OFFLINE, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("friend1", "安安") })
        assertEquals("\r", ptt.received[6])
        assertTrue("${session.page}", session.page is Page.MainMenu)
    }

    @Test
    fun noMessageAfterTheConfirmCountsAsProbablySent() = runBlocking {
        val ptt = bbs(result = null)
        val session = connect(ptt)
        assertEquals(WaterBallResult.PROBABLY_SENT, withTimeout(TEST_TIMEOUT_MS) { session.throwWaterBall("friend1", "安安") })
    }

    private suspend fun connect(ptt: FakePtt): Session {
        fakes += ptt.start()
        val session = Session(WebSocketTransport(client, url = ptt.url), scope)
        sessions += session
        session.connect()
        return session
    }

    /** 等假的 PTT 收到 [count] 個 frame（[Session.send] 寫出去就回來了，對方還沒收到），再多等一下看有沒有多送。 */
    private suspend fun awaitReceived(ptt: FakePtt, count: Int) {
        withTimeout(TEST_TIMEOUT_MS) { while (ptt.received.size < count) delay(10) }
        delay(LAG_MS)
    }

    /** 主選單收到 [ball] 之後等 [Session.waterBalls] 發出來（發出來時 [Session] 已經記下「剛收到水球」）。 */
    private suspend fun receiveBall(session: Session, ptt: FakePtt, ball: ByteArray) {
        val incoming = scope.async(start = CoroutineStart.UNDISPATCHED) { session.waterBalls.first() }
        ptt.sendRaw(ball)
        withTimeout(TEST_TIMEOUT_MS) { incoming.await() }
    }

    /**
     * 主選單上收水球的 PTT：接下來的 [eat] 個鍵拿去收掉水球、不畫任何東西（pttbbs `write_request_default`）；
     * 每收掉一顆就畫 [later] 的下一顆（同時來好幾顆時一次秀一顆）。其他的鍵記到 [typed]、換成休閒聊天區（有回東西）。
     */
    private fun dismissing(typed: StringBuffer, eat: Int, later: List<ByteArray> = emptyList()): FakePtt {
        val toEat = AtomicInteger(eat)
        val queued = ConcurrentLinkedQueue(later)
        return FakePtt(MAIN_MENU) { input ->
            var rest = input
            while (rest.isNotEmpty() && toEat.get() > 0) {
                rest = rest.substring(firstKey(rest).length)
                toEat.decrementAndGet()
                queued.poll()?.let { sendRaw(it) }
            }
            if (rest.isNotEmpty()) {
                typed.append(rest)
                show(QueryUserTest.TALK_MENU)
            }
        }
    }

    /**
     * [result] 是答 y 之後最下面一列的字（null：名單直接重畫，什麼都沒說）。[lastFrom] 是最後丟水球來的人（主選單的 Ctrl-R 回他，第 0 列問 [replyPrompt]，Ctrl-C 取消；null：沒收過）。
     * 名單上 MySelf（第 [ME_ROW] 列）的呼叫器是 [others]；丟得到的是 friend1 和 MySelf。
     */
    private fun bbs(
        result: String? = "訊息砸過去了! *^o^*",
        others: PagerMode = PagerMode.ON,
        lastFrom: String? = null,
        replyPrompt: String = "訊息傳過去: ",
    ): FakePtt {
        var at = "main"
        var cursor = FIRST_ROW
        var target = ""
        fun list() = listWithCursor(cursor, others)
        return FakePtt(MAIN_MENU) { input ->
            Thread.sleep(LAG_MS)
            val next = when {
                at == "main" && input == "t\r" -> "talk" to QueryUserTest.TALK_MENU
                at == "talk" && input == "\r" -> "list" to list()
                at == "list" && input.isNotEmpty() && input.replace(Keys.DOWN, "").isEmpty() -> {
                    cursor += input.length / Keys.DOWN.length
                    "list" to list()
                }
                at == "list" && input == "s" -> "search" to replaceRow(list(), 1, "請輸入使用者代號: ")
                // 沒有這個人：回到名單，游標不動
                at == "search" && input.endsWith("\r") -> "list" to list()
                at == "list" && input == "w" && cursor in THROWABLE -> {
                    target = THROWABLE.getValue(cursor)
                    "prompt" to replaceRow(list(), 0, "丟$target:")
                }
                at == "prompt" && input == "安安\r" -> "confirm" to replaceRow(list(), 0, "丟$target: 安安 [Y/n]: ")
                at == "confirm" && input == "y\r" -> when {
                    result == null -> "list" to list()
                    result.contains("按任意鍵繼續") -> "anykey" to replaceRow(list(), 23, result)
                    else -> "list" to replaceRow(list(), 23, result)
                }
                at == "anykey" && input == "\r" -> "list" to list()
                at == "list" && input == Keys.LEFT -> "talk" to QueryUserTest.TALK_MENU
                at == "talk" && input == Keys.LEFT -> "main" to MAIN_MENU
                // Ctrl-R：最下面一列再畫一次 [lastFrom] 的水球，第 0 列問內容（沒收過水球就沒反應）
                at == "main" && input == Keys.ctrl('R') && lastFrom != null -> "reply" to replaceRow(MAIN_MENU, 0, replyPrompt)
                at == "reply" && input == Keys.ctrl('C') -> "main" to MAIN_MENU
                at == "reply" && input == "安安\r" -> "replyConfirm" to replaceRow(MAIN_MENU, 0, "丟$lastFrom: 安安 [Y/n]: ")
                at == "replyConfirm" && input == "y\r" -> {
                    // 結果畫在最下面一列，接著把原來的畫面畫回來（`scr_restore`）
                    show(replaceRow(MAIN_MENU, 23, result ?: ""))
                    "main" to MAIN_MENU
                }
                at == "replyConfirm" && input == "n\r" -> "main" to MAIN_MENU
                else -> null
            }
            if (next != null) {
                at = next.first
                show(next.second)
                if (at == "reply") sendRaw(ballBytes(lastFrom!!, "上一顆"))
            }
        }
    }

    /**
     * 搜尋 stranger 跳到的頁上沒有他（pttbbs 算錯頁數）、游標在第 6 列；往下第 [pagesAway] 頁才有他（第 4 列；null：一直翻都沒有）。
     * PgDn 換頁、游標留在同一列（`userlist_cmd_pgdn`）。
     */
    private fun misjumping(pagesAway: Int?): FakePtt {
        var at = "main"
        var shown = -1 // -1：剛進名單的那頁；0：搜尋跳到的那頁；之後每按一次 PgDn 加一
        var cursor = FIRST_ROW
        fun ids(): List<String> = when (shown) {
            -1 -> listOf("alpha", "bravo", "charlie", "delta", "echo")
            pagesAway -> listOf("page${shown}a", "stranger", "page${shown}c", "page${shown}d", "page${shown}e")
            else -> List(5) { "page$shown${'a' + it}" }
        }
        fun list() = usersPage(ids(), firstNumber = 100 * (shown + 1) + 1, cursor = cursor)
        return FakePtt(MAIN_MENU) { input ->
            val next = when {
                at == "main" && input == "t\r" -> "talk" to QueryUserTest.TALK_MENU
                at == "talk" && input == "\r" -> "list" to list()
                at == "list" && input == "s" -> "search" to replaceRow(list(), 1, "請輸入使用者代號: ")
                at == "search" && input == "stranger\r" -> {
                    shown = 0
                    cursor = 6
                    "list" to list()
                }
                at == "list" && input == Keys.PAGE_DOWN -> {
                    shown++
                    "list" to list()
                }
                at == "list" && input.isNotEmpty() && input.replace(Keys.UP, "").isEmpty() -> {
                    cursor -= input.length / Keys.UP.length
                    "list" to list()
                }
                at == "list" && input == "w" && ids().getOrNull(cursor - FIRST_ROW) == "stranger" -> "prompt" to replaceRow(list(), 0, "丟stranger:")
                at == "prompt" && input == "安安\r" -> "confirm" to replaceRow(list(), 0, "丟stranger: 安安 [Y/n]: ")
                at == "confirm" && input == "y\r" -> "list" to replaceRow(list(), 23, "訊息砸過去了! *^o^*")
                at == "list" && input == Keys.LEFT -> "talk" to QueryUserTest.TALK_MENU
                at == "talk" && input == Keys.LEFT -> "main" to MAIN_MENU
                else -> null
            }
            if (next != null) {
                at = next.first
                show(next.second)
            }
        }
    }

    /**
     * twin 同時登入兩個（第 4、5 列），PTT 只認第 5 列那個（pttbbs `my_write` 的 `search_ulist_userid`）。
     * 對第 4 列按 `w`：[askFirst] 是 false 就直接說落跑；true 先問內容、打完才說落跑。
     */
    private fun twins(askFirst: Boolean): FakePtt {
        var at = "main"
        var cursor = FIRST_ROW
        val gone = " ◆ 糟糕! 對方已落跑了(不在站上)!  [按任意鍵繼續]"
        fun list() = usersPage(listOf("alpha", "twin", "twin", "delta"), firstNumber = 1, cursor = cursor)
        return FakePtt(MAIN_MENU) { input ->
            Thread.sleep(LAG_MS)
            val next = when {
                at == "main" && input == "t\r" -> "talk" to QueryUserTest.TALK_MENU
                at == "talk" && input == "\r" -> "list" to list()
                at == "list" && input.isNotEmpty() && input.replace(Keys.DOWN, "").isEmpty() -> {
                    cursor += input.length / Keys.DOWN.length
                    "list" to list()
                }
                at == "list" && input == "w" && cursor == FIRST_ROW + 1 ->
                    if (askFirst) "stale" to replaceRow(list(), 0, "丟twin:") else "anykey" to replaceRow(list(), 23, gone)
                at == "stale" && input == "安安\r" -> "anykey" to replaceRow(list(), 23, gone)
                at == "anykey" && input == "\r" -> "list" to list()
                at == "list" && input == "w" && cursor == FIRST_ROW + 2 -> "prompt" to replaceRow(list(), 0, "丟twin:")
                at == "prompt" && input == "安安\r" -> "confirm" to replaceRow(list(), 0, "丟twin: 安安 [Y/n]: ")
                at == "confirm" && input == "y\r" -> "list" to replaceRow(list(), 23, "訊息砸過去了! *^o^*")
                at == "list" && input == Keys.LEFT -> "talk" to QueryUserTest.TALK_MENU
                at == "talk" && input == Keys.LEFT -> "main" to MAIN_MENU
                else -> null
            }
            if (next != null) {
                at = next.first
                show(next.second)
            }
        }
    }

    companion object {
        const val LAG_MS = 100L
        const val TEST_TIMEOUT_MS = 15_000L

        /** 名單第一個人在第 3 列；friend1 是第四個（[PagerTest.userList]）。 */
        const val FIRST_ROW = 3
        const val ME_ROW = 5
        const val FRIEND_ROW = 6

        /** 假的 PTT 給丟的：哪一列是誰。 */
        val THROWABLE = mapOf(ME_ROW to "MySelf", FRIEND_ROW to "friend1")

        val MAIN_MENU: String = Fixtures.text("main-menu")

        /** 使用者名單，游標「>」在第 [row] 列的最前面；MySelf 的呼叫器是 [me]。 */
        fun listWithCursor(row: Int, me: PagerMode = PagerMode.ON): String {
            val lines = PagerTest.userList(me).lines()
            return lines.mapIndexed { i, line -> if (i == row) ">" + line.drop(1) else line }.joinToString("\n")
        }

        /** 列全部的使用者名單（排法同 [PagerTest.userList]）：[ids] 從 [firstNumber] 號排下來，游標「>」在第 [cursor] 列。 */
        fun usersPage(ids: List<String>, firstNumber: Int, cursor: Int): String {
            val rows = ids.mapIndexed { i, id -> "%7d %c %-13s%-17s%-17s%-13s".format(firstNumber + i, ' ', id, "暱稱", "1.2.3.4", "閱讀文章") }
            val head = listOf(
                "【休閒聊天】                     批踢踢實業坊",
                "  排序：[代號] 上站人數：26407  我的朋友：1   與我為友：1   板友：0",
                "  編號   P 代號         暱稱             故鄉             動態         閒置",
            )
            val blank = List(24 - head.size - rows.size - 1) { "" }
            val lines = head + rows + blank + " 休閒聊天  (TAB/f)排序/好友 (a/o)交友 (q/w)查詢/丟水球 (t/m)聊天/寫信 (h)說明"
            return lines.mapIndexed { i, line -> if (i == cursor) ">" + line.drop(1) else line }.joinToString("\n")
        }

        /** PTT 畫水球的那段：游標移到最下面一列、清掉，亮黃字青底的「★代號」、白字紫底的「 內容 」（pttbbs `show_call_in`）。 */
        fun ballBytes(from: String, text: String, color: Int = 33): ByteArray =
            Big5Uao.encode("\u001b[24;1H\u001b[K\u001b[1;$color;46m★$from\u001b[37;45m $text \u001b[m")

        /** [screen] 的最下面一列被水球蓋掉之後的樣子（真的經過終端，才有顏色）。 */
        fun withBall(screen: String, from: String, text: String): Screen {
            val terminal = Terminal()
            terminal.feed(FakePtt.render(screen))
            terminal.feed(ballBytes(from, text))
            return terminal.snapshot()
        }
    }
}
