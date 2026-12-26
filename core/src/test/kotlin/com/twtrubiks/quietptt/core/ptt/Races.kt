package com.twtrubiks.quietptt.core.ptt

import com.twtrubiks.quietptt.core.transport.FakePtt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue

/** [everyFrame] 的一次：水球搶在第 [frame] 個 frame 之前到，[ptt] 收到了什麼、[result] 是什麼。 */
class Raced<P, T>(private val frame: Int, val board: P, val ptt: FakePtt, val result: Result<T>) {
    override fun toString() = "水球搶在第 $frame 個 frame 之前：$result，PTT 收到 ${ptt.received.map(::visible)}"

    private fun visible(keys: String) = keys.map { if (it < ' ') "\\x%02x".format(it.code) else it.toString() }.joinToString("")
}

/**
 * 水球搶在 App 送的鍵之前到（[FakePtt.ballBeforeFrame]）：先沒有水球跑一次 [action]（一定要成功）看要送幾個 frame，
 * 再從第 1 個到最後一個各跑一次（同時跑），回傳每一次的結果。卡到逾時的直接算沒過。
 * [prepare] 是連上之後、開始算 frame 之前要做的。
 */
fun <P, T> FakeConnections.everyFrame(
    board: () -> P,
    ptt: (P) -> FakePtt,
    timeoutMs: Long = 40_000,
    prepare: suspend Session.() -> Unit = {},
    action: suspend Session.() -> T,
): List<Raced<P, T>> = runBlocking(Dispatchers.IO) {
    suspend fun run(frame: Int): Raced<P, T> {
        val at = board()
        val fake = ptt(at)
        val session = connect(fake)
        session.prepare()
        fake.received.clear()
        val before = fake.frames
        if (frame > 0) fake.ballBeforeFrame(frame)
        val result = runCatching { withTimeout(timeoutMs) { session.action() } }
        val raced = Raced(if (frame > 0) frame else fake.frames - before, at, fake, result)
        assertTrue("卡住了：$raced", result.exceptionOrNull() !is TimeoutCancellationException)
        return raced
    }
    val calm = run(0)
    assertTrue("沒有水球也沒成功：$calm", calm.result.isSuccess)
    val frames = calm.ptt.frames
    listOf(calm) + (1..frames).map { async { run(it) } }.awaitAll().filter { it.ptt.ballShown }
}
