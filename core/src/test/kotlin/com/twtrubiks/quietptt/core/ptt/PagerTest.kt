package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.terminal.Keys
import com.twtrubiks.quietptt.core.terminal.Screen
import com.twtrubiks.quietptt.core.transport.FakePtt
import com.twtrubiks.quietptt.core.transport.FakePtt.Companion.replaceRow
import com.twtrubiks.quietptt.core.transport.WebSocketTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 呼叫器（`Session.pager`、`Session.setPager`）：主選單 `t` Enter →【休閒聊天區】「線上使用者列表」Enter → 使用者名單上找自己那一列的記號，
 * 按 `p` 切換 → 左鍵兩次回主選單。登入頁、主選單是真機的 fixture，其他畫面照 pttbbs `talk.c` 排的，**沒有真機畫面**。
 */
class PagerTest {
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
    fun userListIsRecognizedAndIsNotTheTalkMenu() {
        val all = ScreenParser.parse(Screen.of(userList(PagerMode.ON)))
        assertTrue("$all", all is Page.UserList && !all.friendsOnly)
        val friends = ScreenParser.parse(Screen.of(userList(PagerMode.ON, friendsOnly = true)))
        assertTrue("$friends", friends is Page.UserList && friends.friendsOnly)
        assertTrue(ScreenParser.parse(Screen.of(QueryUserTest.TALK_MENU)) is Page.TalkMenu)
    }

    @Test
    fun pagerMarkIsReadFromMyOwnRow() {
        for (mode in PagerMode.entries) {
            assertEquals(mode, ScreenParser.pagerOf(Screen.of(userList(mode)), "MySelf"))
        }
        // 還沒換新的 mbbsd 畫的「-」「W」（存的值 2、3）：pttbbs 讀成關閉，這裡也是
        for (mark in listOf('-', 'W')) {
            assertEquals("$mark", PagerMode.OFF, ScreenParser.pagerOf(Screen.of(userList(PagerMode.ON, mark = mark)), "MySelf"))
        }
        // 別人的記號不算；不分大小寫；名單上沒有的人、只是代號開頭一樣的人、暱稱裡寫了代號的都不算
        val screen = Screen.of(userList(PagerMode.ON))
        assertEquals(PagerMode.OFF, ScreenParser.pagerOf(screen, "someone"))
        assertEquals(PagerMode.FRIENDS, ScreenParser.pagerOf(screen, "friend1"))
        assertNull(ScreenParser.pagerOf(screen, "nobody"))
        assertNull(ScreenParser.pagerOf(screen, "mysel"))
        assertNull(ScreenParser.pagerOf(screen, "fan"))
    }

    @Test
    fun readingThePagerGoesToTheUserListAndBack() = runBlocking {
        val ptt = bbs(PagerMode.OFF)
        val session = login(ptt)
        assertEquals(PagerMode.OFF, withTimeout(TEST_TIMEOUT_MS) { session.pager() })
        // 游標已經在 Users（第一項）：直接 Enter
        assertEquals(listOf("t\r", "\r", Keys.LEFT, Keys.LEFT), ptt.received.drop(LOGIN_KEYS))
        assertTrue("${session.page}", session.page is Page.MainMenu)
    }

    @Test
    fun settingThePagerPressesPUntilItGetsThere() = runBlocking {
        val ptt = bbs(PagerMode.ON)
        val session = login(ptt)
        // 打開 → 好友 → 關閉：按兩次
        assertEquals(PagerMode.OFF, withTimeout(TEST_TIMEOUT_MS) { session.setPager(PagerMode.OFF) })
        assertEquals(listOf("t\r", "\r", "p", "p", Keys.LEFT, Keys.LEFT), ptt.received.drop(LOGIN_KEYS))
        assertTrue("${session.page}", session.page is Page.MainMenu)
    }

    @Test
    fun anOlderMbbsdThatCyclesFiveModesStillGetsThere() = runBlocking {
        // 還沒換新的 mbbsd：關閉 → 打開 → 「-」 → 「W」 → 好友，從關閉切到好友按四次（中間的「-」「W」讀成關閉，不停）
        val ptt = bbs(PagerMode.OFF, cycle = OLD_CYCLE)
        val session = login(ptt)
        assertEquals(PagerMode.FRIENDS, withTimeout(TEST_TIMEOUT_MS) { session.setPager(PagerMode.FRIENDS) })
        assertEquals(listOf("t\r", "\r", "p", "p", "p", "p", Keys.LEFT, Keys.LEFT), ptt.received.drop(LOGIN_KEYS))
    }

    @Test
    fun alreadyThereMeansNoKey() = runBlocking {
        val ptt = bbs(PagerMode.FRIENDS)
        val session = login(ptt)
        assertEquals(PagerMode.FRIENDS, withTimeout(TEST_TIMEOUT_MS) { session.setPager(PagerMode.FRIENDS) })
        assertEquals(listOf("t\r", "\r", Keys.LEFT, Keys.LEFT), ptt.received.drop(LOGIN_KEYS))
    }

    @Test
    fun whenIAmNotOnThePageItSearchesForMe() = runBlocking {
        val ptt = bbs(PagerMode.FRIENDS, visible = false)
        val session = login(ptt)
        assertEquals(PagerMode.FRIENDS, withTimeout(TEST_TIMEOUT_MS) { session.pager() })
        assertEquals(listOf("t\r", "\r", "s", "myself\r", Keys.LEFT, Keys.LEFT), ptt.received.drop(LOGIN_KEYS))
    }

    @Test
    fun friendsOnlyListIsSwitchedToSearchAndSwitchedBack() = runBlocking {
        val ptt = bbs(PagerMode.ON, visible = false, friendsOnly = true)
        val session = login(ptt)
        assertEquals(PagerMode.ON, withTimeout(TEST_TIMEOUT_MS) { session.pager() })
        assertEquals(listOf("t\r", "\r", "f", "s", "myself\r", "f", Keys.LEFT, Keys.LEFT), ptt.received.drop(LOGIN_KEYS))
    }

    private suspend fun login(ptt: FakePtt): Session {
        fakes += ptt.start()
        val session = Session(WebSocketTransport(client, url = ptt.url), scope)
        sessions += session
        session.connect()
        assertEquals(LoginResult.Success, withTimeout(TEST_TIMEOUT_MS) { session.login("myself", "secret") })
        return session
    }

    /**
     * [start] 是一開始的呼叫器；[visible] 是 false 時自己不在名單的第一頁，要搜尋才看得到；[friendsOnly] 是一開始只列好友。
     * 按 `p` 照 [cycle] 換自己的記號。
     */
    private fun bbs(start: PagerMode, visible: Boolean = true, friendsOnly: Boolean = false, cycle: List<Char> = CYCLE): FakePtt {
        var at = "login"
        var mark = start.mark
        var shown = visible
        var friends = friendsOnly
        fun list() = userList(start, friends, shown, mark)
        return FakePtt(Fixtures.text("login")) { input ->
            Thread.sleep(LAG_MS)
            val next = when {
                at == "login" && input == "myself\r" -> "password" to PASSWORD
                at == "password" && input == "secret\r" -> "main" to MAIN_MENU
                at == "main" && input == "t\r" -> "talk" to QueryUserTest.TALK_MENU
                at == "talk" && input == "\r" -> "list" to list()
                at == "list" && input == "p" -> {
                    mark = cycle[(cycle.indexOf(mark) + 1) % cycle.size]
                    "list" to list()
                }
                at == "list" && input == "f" -> {
                    friends = !friends
                    "list" to list()
                }
                // 只列好友的名單不能搜尋：不理它
                at == "list" && input == "s" && !friends -> "search" to replaceRow(list(), 1, "請輸入使用者代號: ")
                at == "search" && input == "myself\r" -> {
                    shown = true
                    "list" to list()
                }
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
        const val TEST_TIMEOUT_MS = 10_000L

        /** 登入送的兩段（代號、密碼）。 */
        const val LOGIN_KEYS = 2

        val MAIN_MENU: String = Fixtures.text("main-menu")
        /** 代號下面多出密碼的提示（最下面的提示才算數）。 */
        val PASSWORD: String = replaceRow(Fixtures.text("login"), 22, "請輸入您的密碼: ")

        /** 按 `p` 輪的記號（pttbbs `chat_toggle_mode` 的 `WMSG_NEXT`）：打開 → 好友 → 關閉。 */
        val CYCLE = listOf(' ', 'f', '*')

        /** 還沒換新的 mbbsd 按 `p` 輪的記號（存的值 0～4 照順序、`pagerchar`「* -Wf」）：關閉 → 打開 → 「-」 → 「W」 → 好友。 */
        val OLD_CYCLE = listOf('*', ' ', '-', 'W', 'f')

        /**
         * 使用者名單（pttbbs `userlist_renderer`）：一列是序號 7 格、空一格、呼叫器記號、隱身記號、代號 13 格、暱稱…。
         * 自己（MySelf）的記號是 [mark]（[mode] 的）；[showMe] 是 false 時自己不在這一頁。
         * someone 的記號是還沒換新的 mbbsd 畫的「W」（讀成關閉），other 是關閉。
         */
        fun userList(mode: PagerMode, friendsOnly: Boolean = false, showMe: Boolean = true, mark: Char = mode.mark): String {
            fun row(number: Int, mark: Char, id: String, nick: String) =
                "%7d %c %-13s%-17s%-17s%-13s".format(number, mark, id, nick, "1.2.3.4", "閱讀文章")
            val rows = listOfNotNull(
                row(1, 'W', "someone", "小明"),
                row(2, ' ', "MySelfish", "不是我"),
                if (showMe) row(3, mark, "MySelf", "我") else null,
                row(4, 'f', "friend1", "fan of fan"),
                row(5, '*', "other", "nobody 的朋友"),
            )
            val head = listOf(
                (if (friendsOnly) "【好友列表】" else "【休閒聊天】") + "                     批踢踢實業坊",
                "  排序：[代號] 上站人數：26407  我的朋友：1   與我為友：1   板友：0",
                "  編號   P 代號         暱稱             故鄉             動態         閒置",
            )
            val blank = List(24 - head.size - rows.size - 1) { "" }
            return (head + rows + blank + " 休閒聊天  (TAB/f)排序/好友 (a/o)交友 (q/w)查詢/丟水球 (t/m)聊天/寫信 (h)說明").joinToString("\n")
        }
    }
}
