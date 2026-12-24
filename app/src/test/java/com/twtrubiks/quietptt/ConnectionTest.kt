package com.twtrubiks.quietptt

import com.twtrubiks.quietptt.core.terminal.Big5Uao
import com.twtrubiks.quietptt.core.transport.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 什麼時候自動登入、登入幾次（[Connection]），JVM 上跑：連線是假的（[Line]），前景與背景直接叫、時鐘自己撥。
 * PTT 會把登入太多次的帳號暫停，所以每一種都數 [lines]（連了幾次）。
 */
class ConnectionTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lines = CopyOnWriteArrayList<Line>()
    private val credentials = Credentials(MemoryPrefs(), FakeBox)

    @Volatile private var now = 1_000_000L

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun aLineThatDiedInTheBackgroundIsLoggedInAgainOnce() = runBlocking {
        val connection = signedIn()
        connection.enteredBackground()
        lines.last().hangUp()
        connection.awaitOffline()
        assertEquals("背景中不登入", 1, lines.size)
        connection.enteredForeground()
        assertTrue("頁面留在原地", connection.awaitOnline().resumed)
        assertEquals(2, lines.size)
    }

    @Test
    fun aLineFoundDeadJustAfterComingBackIsLoggedInAgainOnce() = runBlocking {
        val connection = signedIn()
        connection.enteredBackground()
        connection.enteredForeground()
        now += 3_000
        lines.last().hangUp()
        withTimeout(TIMEOUT_MS) { connection.state.first { it is ConnectionState.Online && it.resumed } }
        assertEquals(2, lines.size)
    }

    @Test
    fun beingKickedRightAfterTheAutomaticLoginDoesNotLoginAgainAndAgain() = runBlocking {
        val connection = signedIn()
        connection.enteredBackground()
        connection.enteredForeground()
        connection.kickEveryLogin()
        withTimeout(TIMEOUT_MS) { while (lines.size < 2) delay(10) }
        // 重登的那條馬上又斷了，還在回前景 15 秒內：停在登入頁，不再試
        delay(SETTLE_MS)
        assertEquals(2, lines.size)
        assertEquals("連線中斷", (connection.state.value as ConnectionState.Offline).reason)
    }

    @Test
    fun theNextTimeItDiesInTheBackgroundItIsLoggedInAgain() = runBlocking {
        val connection = signedIn()
        repeat(2) { round ->
            connection.enteredBackground()
            lines.last().hangUp()
            connection.awaitOffline()
            connection.enteredForeground()
            connection.awaitOnline()
            assertEquals(round + 2, lines.size)
        }
    }

    @Test
    fun aLineThatDiesInTheForegroundIsNotLoggedInAgain() = runBlocking {
        val connection = signedIn()
        connection.enteredBackground()
        connection.enteredForeground()
        now += Connection.RESUME_GRACE_MS
        lines.last().hangUp()
        assertEquals("連線中斷", connection.awaitOffline().reason)
        delay(SETTLE_MS)
        assertEquals(1, lines.size)
    }

    @Test
    fun openingTheAppLogsInOnlyOnce() = runBlocking {
        credentials.save("someone", "secret")
        val connection = connection()
        connection.kickEveryLogin()
        connection.enteredForeground()
        withTimeout(TIMEOUT_MS) { while (lines.isEmpty()) delay(10) }
        delay(SETTLE_MS)
        assertEquals("連線中斷", (connection.state.value as ConnectionState.Offline).reason)
        connection.enteredBackground()
        connection.enteredForeground()
        delay(SETTLE_MS)
        assertEquals(1, lines.size)
    }

    private fun connection() = Connection(scope, credentials, autoLogin = { true }, kickOtherLogins = { false }, clock = { now }) {
        Line().also { lines += it }
    }

    /** 打開 App（沒有記住的帳號，不會自動登入）、手動登入好了，記住密碼。 */
    private suspend fun signedIn(): Connection = connection().also {
        it.enteredForeground()
        withTimeout(TIMEOUT_MS) { it.login("someone", "secret", remember = true) }
        it.awaitOnline()
        assertEquals(1, lines.size)
    }

    /** 從現在起，一登入好就被 PTT 斷線（已經登入著的也是）。 */
    private fun Connection.kickEveryLogin() {
        scope.launch { state.collect { if (it is ConnectionState.Online) lines.last().hangUp() } }
    }

    private suspend fun Connection.awaitOnline() = withTimeout(TIMEOUT_MS) { state.first { it is ConnectionState.Online } } as ConnectionState.Online

    private suspend fun Connection.awaitOffline() = withTimeout(TIMEOUT_MS) { state.first { it is ConnectionState.Offline } } as ConnectionState.Offline

    /** 一條假的 PTT 連線：代號、密碼都收，進主選單。 */
    private class Line : Transport {
        private val out = Channel<ByteArray>(Channel.UNLIMITED)
        private var answers = 0

        override suspend fun connect() = show("請輸入代號，或以 guest 參觀，或以 new 註冊: ")

        override suspend fun read(): ByteArray? = out.receiveCatching().getOrNull()

        override suspend fun write(bytes: ByteArray) {
            if (!Big5Uao.decode(bytes).endsWith("\r")) return
            when (++answers) {
                1 -> show("請輸入您的密碼: ")
                2 -> show("【主功能表】                     批踢踢實業坊")
            }
        }

        private fun show(text: String) {
            out.trySend(Big5Uao.encode("\u001b[2J\u001b[H$text"))
        }

        fun hangUp() {
            out.close()
        }

        override fun close() = hangUp()
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L

        /** 夠再登入好幾次的時間（一次大約半秒）：這段時間裡沒有再連，就是不會再連。 */
        const val SETTLE_MS = 3_000L
    }
}
