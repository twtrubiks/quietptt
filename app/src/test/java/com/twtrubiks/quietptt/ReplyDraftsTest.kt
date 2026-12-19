package com.twtrubiks.quietptt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 回文的草稿（[ReplyDrafts]、[ReplyDraft.preview]）：一篇文章一份、跟發文的草稿共用一份 SharedPreferences 不打架、最多留 20 份。 */
class ReplyDraftsTest {
    @Test
    fun oneDraftPerArticleAndBoardNamesIgnoreCase() {
        val prefs = MemoryPrefs()
        val drafts = ReplyDrafts(prefs)
        drafts.save("Gossiping", "alice", "[問卦] 有沒有八卦", ReplyDraft("Re: [問卦] 有沒有八卦", "我覺得\n第二行"))
        assertEquals(ReplyDraft("Re: [問卦] 有沒有八卦", "我覺得\n第二行"), ReplyDrafts(prefs).get("gossiping", "alice", "[問卦] 有沒有八卦"))
        // 別的板、別的作者、別的標題都是別篇
        assertNull(drafts.get("Test", "alice", "[問卦] 有沒有八卦"))
        assertNull(drafts.get("Gossiping", "bob", "[問卦] 有沒有八卦"))
        assertNull(drafts.get("Gossiping", "alice", "[問卦] 有沒有別的"))
    }

    @Test
    fun savingAgainReplacesAndRemoveDeletes() {
        val drafts = ReplyDrafts(MemoryPrefs())
        drafts.save("Test", "alice", "標題", ReplyDraft("Re: 標題", "a"))
        drafts.save("Test", "alice", "標題", ReplyDraft("Re: 標題", "b"))
        assertEquals(ReplyDraft("Re: 標題", "b"), drafts.get("Test", "alice", "標題"))
        drafts.remove("Test", "alice", "標題")
        assertNull(drafts.get("Test", "alice", "標題"))
    }

    @Test
    fun postAndReplyDraftsShareThePrefsWithoutClashing() {
        val prefs = MemoryPrefs()
        val posts = PostDrafts(prefs)
        val replies = ReplyDrafts(prefs)
        posts.save("Test", PostDraft("發文的標題", "發文的內文"))
        replies.save("Test", "alice", "標題", ReplyDraft("Re: 標題", "回文的內文"))
        assertEquals(PostDraft("發文的標題", "發文的內文"), posts.get("Test"))
        assertEquals(ReplyDraft("Re: 標題", "回文的內文"), replies.get("Test", "alice", "標題"))
        posts.remove("Test")
        assertEquals(ReplyDraft("Re: 標題", "回文的內文"), replies.get("Test", "alice", "標題"))
    }

    @Test
    fun onlyTheNewestTwentyAreKept() {
        var clock = 0L
        val drafts = ReplyDrafts(MemoryPrefs()) { clock }
        for (n in 1..ReplyDrafts.MAX_DRAFTS) {
            clock = n.toLong()
            drafts.save("Test", "alice", "第 $n 篇", ReplyDraft("Re: 第 $n 篇", "內文 $n"))
        }
        // 第 1 篇重新存過，變成最新的：再存一份新的時丟掉的是第 2 篇
        clock = 100
        drafts.save("Test", "alice", "第 1 篇", ReplyDraft("Re: 第 1 篇", "改過"))
        clock = 101
        drafts.save("Test", "alice", "第 21 篇", ReplyDraft("Re: 第 21 篇", "內文 21"))
        assertNull(drafts.get("Test", "alice", "第 2 篇"))
        assertEquals(ReplyDraft("Re: 第 1 篇", "改過"), drafts.get("Test", "alice", "第 1 篇"))
        assertEquals(ReplyDraft("Re: 第 3 篇", "內文 3"), drafts.get("Test", "alice", "第 3 篇"))
        assertEquals(ReplyDraft("Re: 第 21 篇", "內文 21"), drafts.get("Test", "alice", "第 21 篇"))
    }

    @Test
    fun previewIsTheBodyBecauseTheTitleIsPrefilled() {
        assertEquals("我覺得 第二行", ReplyDraft("Re: 標題", "我覺得\n第二行").preview)
        assertEquals("Re: 新標題", ReplyDraft("Re: 新標題", "").preview)
        assertEquals("a".repeat(20) + "…", ReplyDraft("Re: 標題", "a".repeat(30)).preview)
    }
}
