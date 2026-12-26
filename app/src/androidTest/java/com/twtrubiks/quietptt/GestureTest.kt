package com.twtrubiks.quietptt

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import com.twtrubiks.quietptt.core.ptt.LoginResult
import com.twtrubiks.quietptt.core.transport.Transport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import java.util.concurrent.TimeoutException

/**
 * 離開打字的頁（編輯、發文、回文、寫信）與刪文途中的文章頁，用真的觸控：手指橫著滑過畫面、系統返回鍵、轉螢幕。
 * - 打了字要走：先問；取消就留在這一頁、字還在；答要離開才走
 * - 送出、存檔、刪除途中：滑、按返回都不離開，做完才自己回上一頁，PTT 上剛好做一次
 * - 推文、改標題、刪文 PTT 不給做：跳出原因、留在文章頁；改標題改好了，文章頁換成新的標題
 *
 * 接的是 [MiniPtt]（不連網路、假帳號）；途中用 [MiniPtt.delayMs] 拖長。
 */
@RunWith(AndroidJUnit4::class)
class GestureTest : UiTest() {
    private val ptt = MiniPtt(ACCOUNT)
    private val newTransport = Connection::class.java.getDeclaredField("newTransport").apply { isAccessible = true }
    private val realTransport = newTransport.get(container.connection)

    @Before
    fun signIn() {
        container.credentials.clear()
        context.getSharedPreferences("drafts", Context.MODE_PRIVATE).edit().clear().commit()
        val local: () -> Transport = ptt::connect
        newTransport.set(container.connection, local)
        launchApp()
        waitFor(res("login_button"), timeout = 30_000)
        val result = runBlocking { container.connection.login(ACCOUNT, "password", remember = false) }
        assertTrue("登入：$result", result is LoginResult.Success)
        waitFor(res("board_row"), timeout = 20_000)
    }

    /** 失敗就先截圖再登出（用 `@After` 登出的話，截圖只拍得到登入頁）。 */
    @get:Rule
    val signOutAfterwards = TestRule { test, description ->
        object : Statement() {
            override fun evaluate() = try {
                test.evaluate()
            } catch (e: Throwable) {
                screenshot("failed-${description.methodName}")
                throw e
            } finally {
                signOut()
            }
        }
    }

    private fun signOut() {
        ptt.delayMs = 0
        device.setOrientationNatural()
        device.unfreezeRotation()
        instrumentation.runOnMainSync { container.connection.logout() }
        newTransport.set(container.connection, realTransport)
        container.credentials.clear()
    }

    // ---- 打了字要走：先問

    @Test
    fun editAsksBeforeLeaving() {
        openEditor()
        swipeBack()
        waitFor(ARTICLE_PAGE) // 沒改就滑：直接走
        openMenu("編輯文章")
        type("edit_body", "第一行\n改到一半")
        asksBeforeLeaving("edit_body", "改到一半", discard = "捨棄修改", below = ARTICLE_PAGE, picture = "gesture-edit-asks")
    }

    @Test
    fun postAsksBeforeLeaving() {
        openBoard()
        tap(res("post_button"))
        type("post_title", "打到一半的文章")
        type("post_body", "發文打到一半")
        asksBeforeLeaving("post_body", "發文打到一半", discard = "捨棄草稿", below = BOARD_PAGE, picture = "gesture-post-asks")
    }

    @Test
    fun replyAsksBeforeLeaving() {
        openArticle("第 5 篇文章")
        tap(res("reply_button"))
        type("reply_body", "回文打到一半")
        asksBeforeLeaving("reply_body", "回文打到一半", discard = "捨棄草稿", below = ARTICLE_PAGE)
    }

    @Test
    fun mailAsksBeforeLeaving() {
        openNewMail()
        type("mail_body", "寫信寫到一半")
        asksBeforeLeaving("mail_body", "寫信寫到一半", discard = "離開", below = MAIL_PAGE)
    }

    // ---- 送出途中：不離開

    @Test
    fun editStaysWhileSaving() {
        openEditor()
        type("edit_body", "第一行\n改好的一行")
        tap(res("save_button"))
        slowly { answer("確定要儲存修改?", "儲存") }
        staysWhile("正在存檔", picture = "gesture-edit-saving")
        waitFor(ARTICLE_PAGE, timeout = SENT_TIMEOUT_MS)
        val file = ptt.posts.last().file
        assertEquals("改好的一行", file.single { "改好的一行" in it })
        assertEquals("存了一次", 1, file.count { it.startsWith("※ 編輯: ") })
    }

    @Test
    fun postStaysWhileSending() {
        openBoard()
        val before = ptt.posts.size
        tap(res("post_button"))
        type("post_title", "送出途中的文章") // 沒選分類，對話框的按鈕是「仍然發文」
        type("post_body", "發文送出的一行")
        send("send_button")
        slowly { answer("確定要發表文章?", "仍然發文") }
        staysWhile("正在發表文章")
        device.setOrientationLeft()
        staysWhile("正在發表文章", picture = "gesture-post-sending-landscape")
        device.setOrientationNatural()
        waitFor(BOARD_PAGE, timeout = SENT_TIMEOUT_MS)
        assertEquals("剛好多一篇", before + 1, ptt.posts.size)
        assertTrue(ptt.posts.last().file.any { "發文送出的一行" in it })
    }

    @Test
    fun replyStaysWhileSending() {
        openArticle("第 5 篇文章")
        val before = ptt.posts.size
        tap(res("reply_button"))
        type("reply_body", "回文送出的一行")
        send("send_reply_button")
        slowly { answer("確定要回文?", "回文") }
        staysWhile("正在回文")
        waitFor(ARTICLE_PAGE, timeout = SENT_TIMEOUT_MS)
        assertEquals("剛好多一篇", before + 1, ptt.posts.size)
        assertEquals("Re: [測試] 第 5 篇文章", ptt.posts.last().title)
        assertTrue(ptt.posts.last().file.any { "回文送出的一行" in it })
    }

    @Test
    fun mailStaysWhileSending() {
        openNewMail()
        val before = ptt.mails.size
        type("mail_to", ACCOUNT)
        type("mail_title", "送出途中的信")
        type("mail_body", "寄出的一行")
        send("send_mail_button")
        slowly { answer("確定要寄出?", "寄出") }
        staysWhile("正在寄信")
        waitFor(MAIL_PAGE, timeout = SENT_TIMEOUT_MS)
        assertEquals("剛好多一封", before + 1, ptt.mails.size)
        assertTrue(ptt.mails.last().file.any { "寄出的一行" in it })
    }

    @Test
    fun articleStaysWhileDeleting() {
        openArticle(MiniPtt.MINE)
        openMenu("刪除文章")
        slowly { answer("確定要刪除文章?", "刪除") }
        for ((name, leave) in waysOut) {
            leave()
            pause(500)
            assertTrue("刪除途中$name：要留在文章頁", device.hasObject(ARTICLE_PAGE))
        }
        waitFor(BOARD_PAGE, timeout = SENT_TIMEOUT_MS)
        assertTrue("刪掉了", ptt.posts.none { MiniPtt.MINE in it.title })
        assertEquals("只刪那一篇", 5, ptt.posts.size)
    }

    /** 推文送到一半轉螢幕：不重送，推文列收起來，看得到自己推的那一則。 */
    @Test
    fun pushSurvivesRotation() {
        openArticle("第 5 篇文章")
        tap(res("push_button"))
        type("push_text", "轉螢幕的推文")
        slowly { tap(res("push_send")) }
        pause(1000)
        device.setOrientationLeft()
        pause(1500)
        device.setOrientationNatural()
        val post = ptt.posts.single { it.title == "[測試] 第 5 篇文章" }
        waitUntil("推上去", SENT_TIMEOUT_MS) { post.file.any { "轉螢幕的推文" in it } }
        waitUntil("推文列收起來", SENT_TIMEOUT_MS) { device.hasObject(ARTICLE_PAGE) && !device.hasObject(res("push_text")) }
        waitFor(By.textContains("轉螢幕的推文"), timeout = SENT_TIMEOUT_MS)
        assertEquals("剛好推一次", 1, post.file.count { "轉螢幕的推文" in it })
    }

    // ---- 改標題；PTT 不給做

    /** PTT 只改列表，文章裡「標題」那一行還是舊的：文章頁、再開一次對話框都要是新的。 */
    @Test
    fun newTitleShowsOnTheArticle() {
        openArticle(MiniPtt.MINE)
        openMenu("修改標題")
        type("title_field", "[測試] 改過的標題")
        hideKeyboard() // 對話框的按鈕在鍵盤下面
        toastAfter("標題改好了") { answer("修改標題", "修改") }
        waitFor(By.text("[測試] 改過的標題"))
        assertEquals("[測試] 改過的標題", ptt.posts.last().title)
        assertTrue("文章裡那一行 PTT 不改", ptt.posts.last().file.any { it == "標題: [測試] ${MiniPtt.MINE}" })
        pause(500)
        screenshot("gesture-title-changed")
        openMenu("修改標題")
        assertEquals("預填現在的標題", "[測試] 改過的標題", typedIn("title_field"))
    }

    @Test
    fun refusedPushSaysWhy() {
        openArticle("第 5 篇文章")
        tap(res("push_button"))
        type("push_text", "推不上去的推文")
        refusing { toastAfter("推文失敗：$REFUSAL", picture = "gesture-push-refused") { tap(res("push_send")) } }
        waitUntil("推文列還在、字還在") { "推不上去的推文" in typedIn("push_text") }
        assertTrue(ptt.posts.none { post -> post.file.any { "推不上去的推文" in it } })
    }

    @Test
    fun refusedTitleSaysWhy() {
        openArticle(MiniPtt.MINE)
        openMenu("修改標題")
        type("title_field", "[測試] 改不成的標題")
        hideKeyboard()
        refusing { toastAfter("修改標題失敗：$REFUSAL") { answer("修改標題", "修改") } }
        assertTrue(device.hasObject(ARTICLE_PAGE))
        waitFor(By.textContains(MiniPtt.MINE))
        assertTrue(ptt.posts.none { "改不成的標題" in it.title })
    }

    @Test
    fun refusedDeleteSaysWhy() {
        openArticle(MiniPtt.MINE)
        openMenu("刪除文章")
        refusing { toastAfter("刪除失敗：$REFUSAL") { answer("確定要刪除文章?", "刪除") } }
        waitFor(ARTICLE_PAGE)
        assertEquals("一篇都沒少", 6, ptt.posts.size)
    }

    private fun refusing(block: () -> Unit) {
        ptt.refusal = REFUSAL
        block()
        ptt.refusal = null
    }

    /** 做 [action]，等 [text] 的 toast 跳出來（toast 不在 App 的視窗裡，UiAutomator 找不到，看系統送的無障礙事件）。 */
    private fun toastAfter(text: String, picture: String? = null, action: () -> Unit) {
        val seen = mutableListOf<String>()
        try {
            instrumentation.uiAutomation.executeAndWaitForEvent(
                action,
                { event ->
                    event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && event.text.joinToString("").also { seen += it } == text
                },
                20_000,
            )
        } catch (e: TimeoutException) {
            throw AssertionError("沒有跳出「$text」，跳過的：$seen", e)
        }
        if (picture != null) {
            pause(300)
            screenshot(picture)
        }
    }

    // ---- 手勢

    private val waysOut = listOf<Pair<String, () -> Unit>>(
        "從上面橫著滑" to { swipeBack(0.3f) },
        "在輸入框上橫著滑" to { swipeBack(0.45f) },
        "按返回鍵" to {
            hideKeyboard()
            device.pressBack()
        },
    )

    /** 一根手指由左往右滑過畫面；[y] 是高度的幾成。從離左邊兩成的地方開始，不碰到系統自己的返回手勢。 */
    private fun swipeBack(y: Float = 0.45f) {
        val height = (device.displayHeight * y).toInt()
        device.swipe((device.displayWidth * 0.2).toInt(), height, (device.displayWidth * 0.9).toInt(), height, SWIPE_STEPS)
    }

    /** 每一種離開都要先問；取消之後還在這一頁、[typed] 還在。最後滑一次、按 [discard]，要回到 [below]。 */
    private fun asksBeforeLeaving(field: String, typed: String, discard: String, below: BySelector, picture: String? = null) {
        for ((name, leave) in waysOut) {
            leave()
            assertTrue("$name：要先問", appears(By.text(discard)))
            if (picture != null && name == waysOut.first().first) {
                pause(500)
                screenshot(picture)
            }
            device.pressBack() // 關掉對話框＝取消
            waitUntil("$name 之後取消，對話框要收起來") { !device.hasObject(By.text(discard)) }
            assertTrue("$name 之後取消：字要還在", typed in find(res(field)).text)
        }
        swipeBack()
        answer("離開", discard)
        waitFor(below)
        waitUntil("離開之後打字的頁要收掉") { !device.hasObject(res(field)) }
    }

    /** 畫面寫著 [busy] 的時候，每一種離開都不理：不走也不問。 */
    private fun staysWhile(busy: String, picture: String? = null) {
        val sending = By.textStartsWith(busy)
        waitFor(sending)
        if (picture != null) screenshot(picture)
        for ((name, leave) in waysOut) {
            leave()
            pause(500)
            assertTrue("$busy，$name：要留在這一頁", device.hasObject(sending))
            assertTrue("$busy，$name：不用問", !device.hasObject(By.text("取消")))
        }
    }

    /** 從 [start] 開始 PTT 每張畫面慢 [SLOW_MS] 才到；測試結束時恢復。 */
    private fun slowly(start: () -> Unit) {
        ptt.delayMs = SLOW_MS
        start()
    }

    // ---- 走到那一頁

    private fun openBoard() {
        tap(res("board_row"))
        waitFor(BOARD_PAGE)
        waitFor(By.textContains(MiniPtt.MINE))
    }

    private fun openArticle(title: String) {
        openBoard()
        tap(By.textContains(title))
        waitFor(ARTICLE_PAGE)
        waitFor(By.textContains("--"))
    }

    private fun openMenu(item: String) {
        tap(res("more_button"))
        tap(By.text(item))
    }

    private fun openEditor() {
        openArticle(MiniPtt.MINE)
        openMenu("編輯文章")
        waitFor(res("edit_body"), timeout = 20_000)
    }

    private fun openNewMail() {
        tap(res("tab_mail"))
        waitFor(By.textContains("以前的信"), timeout = 20_000)
        tap(MAIL_PAGE)
        waitFor(res("mail_body"))
    }

    // ---- 找元件

    /** 等畫面停下來（轉場、對話框的動畫）再按：找到之後先等一下，按之前重新找一次。 */
    private fun tap(selector: BySelector) {
        waitFor(selector)
        pause(700)
        find(selector).click()
    }

    /** 按送出鈕：它在內文下面，鍵盤開著時被擋住、找不到，先收鍵盤。 */
    private fun send(button: String) {
        hideKeyboard()
        tap(res(button))
    }

    /** 標題是 [title] 的對話框出來了，按 [button]：標題可能跟按鈕同一個字（「離開」），要的是標題下面最近的那一個。 */
    private fun answer(title: String, button: String) {
        waitFor(By.text(title))
        pause(700)
        val top = find(By.text(title)).visibleBounds.centerY()
        device.findObjects(By.text(button)).filter { it.visibleBounds.centerY() > top }.minBy { it.visibleBounds.centerY() }.click()
    }

    private fun type(tag: String, text: String) {
        tap(res(tag))
        pause(500)
        find(res(tag)).text = text
        waitUntil("$tag 要打得進字") { typedIn(tag).contains(text.lines().last()) }
    }

    private fun typedIn(tag: String): String = find(res(tag)).text.orEmpty()

    private fun appears(selector: BySelector): Boolean = runCatching { waitFor(selector, timeout = 5_000) }.isSuccess

    private fun waitUntil(what: String, timeout: Long = 10_000, done: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeout
        while (!done()) {
            if (SystemClock.uptimeMillis() > end) throw AssertionError("等不到：$what")
            pause(100)
        }
    }

    private companion object {
        const val ACCOUNT = "tester"

        /** PTT 不給做的時候說的話。 */
        const val REFUSAL = "本板目前不開放"

        /** 送出途中每張畫面慢多久；送一次至少四、五張，夠做完一輪手勢。 */
        const val SLOW_MS = 2_500L

        /** 慢成那樣，最多等多久送完。 */
        const val SENT_TIMEOUT_MS = 120_000L

        /** 一步 5 毫秒：0.1 秒滑完，跟手指甩一下差不多。 */
        const val SWIPE_STEPS = 20

        val BOARD_PAGE: BySelector = res("post_button")
        val ARTICLE_PAGE: BySelector = res("article_bottom_bar")
        val MAIL_PAGE: BySelector = res("write_mail_button")
    }
}
