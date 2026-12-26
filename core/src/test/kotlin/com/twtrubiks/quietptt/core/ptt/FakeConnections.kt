package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.transport.FakePtt
import com.twtrubiks.quietptt.core.transport.WebSocketTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 測試連假 PTT（[FakePtt]）用的：一個 OkHttp client、一個 [scope]，記著開過的假 PTT 與 [Session]，[close] 一起收掉。
 * 每個測試類別一個，`@After` 叫 [close]。
 */
class FakeConnections : Closeable {
    private val client = OkHttpClient()

    /** 給 [Session] 收資料用，測試自己要開 coroutine（收水球、看新信）也用這個。 */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // 同時開好幾條連線的測試（[everyFrame]）從不同的執行緒叫 [connect]
    private val fakes = CopyOnWriteArrayList<FakePtt>()
    private val sessions = CopyOnWriteArrayList<Session>()

    /** 開 [ptt]（[FakePtt.start]），收尾時一起關。 */
    fun start(ptt: FakePtt): FakePtt = ptt.start().also { fakes += it }

    /**
     * 連上 [ptt]（還沒開的話先開），**等它畫出第一個畫面**才回來。
     *
     * 不等的話：假 PTT 是連上之後才送第一個畫面，JVM 剛起來時（第一個跑的測試要載 OkHttp、MockWebServer、Big5 對照表）
     * 可能晚超過 [Session.QUIET_MS]；測試接著叫的 `goToFavorites` 之類先等畫面安靜，就把還沒畫的空白畫面當成畫完了，認不出來。
     * App 不會這樣：連上之後先登入，登入等的是登入畫面（[Page.Login]），不是畫面安靜。
     */
    suspend fun connect(ptt: FakePtt): Session {
        if (fakes.none { it === ptt }) start(ptt)
        val session = Session(WebSocketTransport(client, url = ptt.url), scope)
        sessions += session
        session.connect()
        withTimeout(FIRST_SCREEN_TIMEOUT_MS) { session.screens.first { screen -> screen.lines.any { it.isNotBlank() } } }
        return session
    }

    override fun close() {
        sessions.forEach { it.close() }
        fakes.forEach { it.close() }
        scope.cancel()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private companion object {
        const val FIRST_SCREEN_TIMEOUT_MS = 10_000L
    }
}
