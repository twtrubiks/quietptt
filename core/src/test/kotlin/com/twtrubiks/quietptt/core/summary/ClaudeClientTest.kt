package com.twtrubiks.quietptt.core.summary

import com.twtrubiks.quietptt.core.ptt.ArticleText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** [ClaudeClient] 對著假的 api.anthropic.com（MockWebServer）：送出去的請求、串流回應接成摘要、各種失敗說成什麼。不連真的 API。 */
class ClaudeClientTest {
    private val server = MockWebServer()
    private val http = OkHttpClient()
    private val article = ArticleText(
        lines = listOf(" 作者  someone (某人)", " 標題  [問卦] 這是\"標題\"", "本文第一行\t有 tab", "推 pusher: 我也覺得 \\o/"),
        lastLine = 4,
        complete = true,
    )

    @Before
    fun setUp() = server.start()

    @After
    fun tearDown() {
        server.close()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun client() = ClaudeClient(http, url = server.url("/v1/messages").toString())

    private fun sse(vararg events: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "text/event-stream")
        .body(events.joinToString("") { "event: x\ndata: $it\n\n" })
        .build()

    private fun delta(text: String) = """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":${Json.quote(text)}}}"""

    private fun stop(reason: String) = """{"type":"message_delta","delta":{"stop_reason":"$reason"},"usage":{"output_tokens":12}}"""

    @Test
    fun theRequestCarriesTheKeyTheModelAndTheWholeArticle() = runBlocking {
        server.enqueue(sse(delta("好"), stop("end_turn")))
        client().summarize("sk-test", "Gossiping", article, SummaryModel.HAIKU, SummaryEffort.LOW)

        val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("POST", request.method)
        assertEquals("sk-test", request.headers["x-api-key"])
        assertEquals("2026-10-21", request.headers["anthropic-version"])
        val body = Json.parse(request.body!!.utf8()) as Map<*, *>
        assertEquals("claude-haiku-5-5", body["model"])
        assertEquals(mapOf("effort" to "low"), body["output_config"])
        // Haiku 沒有被拒絕時自動換模型
        assertFalse(body.containsKey("fallbacks"))
        assertEquals(null, request.headers["anthropic-beta"])
        assertEquals(true, body["stream"])
        assertEquals(SummaryPrompt.SYSTEM, body["system"])
        val message = (body["messages"] as List<*>).single() as Map<*, *>
        assertEquals("user", message["role"])
        // 引號、tab、反斜線、換行都原樣送到
        assertEquals("看板：Gossiping\n<article>\n${article.plainText()}\n</article>", message["content"])
    }

    @Test
    fun theDefaultIsSonnetAtMediumEffortWithFallbacks() = runBlocking {
        server.enqueue(sse(delta("好"), stop("end_turn")))
        client().summarize("sk-test", "Gossiping", article)

        val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("server-side-fallback-2026-07-01", request.headers["anthropic-beta"])
        val body = Json.parse(request.body!!.utf8()) as Map<*, *>
        assertEquals("claude-sonnet-5-6", body["model"])
        assertEquals(mapOf("effort" to "medium"), body["output_config"])
        assertEquals("default", body["fallbacks"])
    }

    @Test
    fun textDeltasAreJoinedAndReportedAsTheyArrive() = runBlocking {
        server.enqueue(
            sse(
                """{"type":"message_start","message":{"id":"msg_1"}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"想一下"}}""",
                delta("【本文重點】"),
                """{"type":"ping"}""",
                delta("在問\n晚餐"),
                stop("end_turn"),
                """{"type":"message_stop"}""",
            ),
        )
        val seen = mutableListOf<String>()
        val summary = client().summarize("k", "Food", article, onText = { seen += it })

        assertEquals(Summary("【本文重點】在問\n晚餐", cutOff = false), summary)
        assertEquals(listOf("【本文重點】", "【本文重點】在問\n晚餐"), seen)
    }

    @Test
    fun hittingTheOutputLimitIsReportedAsCutOff() = runBlocking {
        server.enqueue(sse(delta("寫到一半"), stop("max_tokens")))
        assertTrue(client().summarize("k", "Food", article).cutOff)
    }

    @Test
    fun anArticleThatWasNotReadToTheEndSaysSo() {
        val partial = ArticleText(lines = listOf("a", "b"), lastLine = 2, complete = false)
        assertTrue(SummaryPrompt.user("Food", partial).contains("只有前 2 行"))
        assertFalse(SummaryPrompt.user("Food", article).contains("只有前"))
    }

    private fun failure(response: MockResponse): String {
        server.enqueue(response)
        return assertThrows(SummaryException::class.java) { runBlocking { client().summarize("k", "Food", article) } }.message!!
    }

    @Test
    fun aRefusalIsAnError() {
        assertEquals("模型拒絕摘要這篇文章", failure(sse(stop("refusal"))))
    }

    @Test
    fun aStreamThatEndsWithoutAStopReasonIsAnError() {
        assertEquals("回應中途斷了，請再試一次", failure(sse(delta("寫到一半"))))
    }

    @Test
    fun anErrorEventInTheStreamIsAnError() {
        val message = failure(sse(delta("寫"), """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""))
        assertEquals("Anthropic 現在太忙，晚一點再試（Overloaded）", message)
    }

    @Test
    fun aWrongKeySaysToFixItInSettings() {
        val body = """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}"""
        val message = failure(MockResponse.Builder().code(401).body(body).build())
        assertEquals("API key 不對或已經失效，請到設定重新填（HTTP 401：invalid x-api-key）", message)
    }

    @Test
    fun anErrorPageThatIsNotJsonStillGivesTheStatus() {
        assertEquals("Anthropic 那邊暫時有問題，晚一點再試（HTTP 503）", failure(MockResponse.Builder().code(503).body("<html>").build()))
    }

    @Test
    fun aFollowUpSendsTheArticleTheSummaryAndEarlierQuestionsAgain() = runBlocking {
        server.enqueue(sse(delta("他說"), delta("好吃"), stop("end_turn")))
        val seen = mutableListOf<String>()
        val answer = client().ask(
            "sk-test", "Food", article,
            summary = "【本文重點】在問晚餐",
            earlier = listOf(SummaryExchange("誰最兇？", "pusher")),
            question = "pusher 說了什麼？",
            model = SummaryModel.SONNET,
            effort = SummaryEffort.LOW,
            onText = { seen += it },
        )

        assertEquals(Summary("他說好吃", cutOff = false), answer)
        assertEquals(listOf("他說", "他說好吃"), seen)
        val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("sk-test", request.headers["x-api-key"])
        val body = Json.parse(request.body!!.utf8()) as Map<*, *>
        assertEquals("claude-sonnet-5-6", body["model"])
        assertEquals(mapOf("effort" to "low"), body["output_config"])
        assertEquals(SummaryPrompt.ASK_SYSTEM, body["system"])
        val messages = (body["messages"] as List<*>).map { it as Map<*, *> }
        assertEquals(listOf("user", "assistant", "user", "assistant", "user"), messages.map { it["role"] })
        // 文章那一則標成可以快取：接著問時不用再算一次全價
        val first = (messages[0]["content"] as List<*>).single() as Map<*, *>
        assertEquals("text", first["type"])
        assertEquals("看板：Food\n<article>\n${article.plainText()}\n</article>", first["text"])
        assertEquals(mapOf("type" to "ephemeral"), first["cache_control"])
        assertEquals(listOf("【本文重點】在問晚餐", "誰最兇？", "pusher", "pusher 說了什麼？"), messages.drop(1).map { it["content"] })
    }

    @Test
    fun aRefusedFollowUpSaysSo() {
        server.enqueue(sse(stop("refusal")))
        val error = assertThrows(SummaryException::class.java) {
            runBlocking { client().ask("k", "Food", article, "摘要", emptyList(), "問題") }
        }
        assertEquals("模型拒絕回答這個問題", error.message)
    }

    /** 取消跟關掉連線是兩條執行緒的事，誰先到不一定：連著取消很多次，每一次都要是取消，不能變成「連不上 Anthropic」。 */
    @Test
    fun cancellingClosesTheConnection() = runBlocking {
        repeat(100) {
            // 回應的標頭先到、內容卡住：模型還在寫
            server.enqueue(
                MockResponse.Builder().code(200).body("data: ${delta("第一段")}\n\n").bodyDelay(30, TimeUnit.SECONDS).build(),
            )
            // 另一條執行緒上跑：這條要卡在 takeRequest 上等
            val job = async(Dispatchers.Default) { client().summarize("k", "Food", article) }
            checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            // 不用等 30 秒：取消馬上回來
            withTimeout(5_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
        }
    }

    @Test
    fun jsonStringsRoundTrip() {
        val text = "引號\" 反斜線\\ 換行\n tab\t 控制\u0001 中文 😀"
        assertEquals(text, Json.parse(Json.quote(text)))
        assertEquals("a/b é", Json.parse(""""a\/b \u00e9""""))
        assertEquals(mapOf("a" to listOf(1.0, true, null), "b" to emptyMap<String, Any?>()), Json.parse("""{ "a": [1, true, null], "b": {} }"""))
    }
}
