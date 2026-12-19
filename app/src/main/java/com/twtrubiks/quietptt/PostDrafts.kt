package com.twtrubiks.quietptt

import android.content.SharedPreferences
import androidx.core.content.edit
import java.security.MessageDigest

/** 發文頁存下來的草稿：標題與內文（分類、簽名檔不存）。 */
data class PostDraft(val title: String, val body: String) {
    /** 「恢復內容」對話框裡給人認的開頭：有標題用標題，沒有用內文；一行，最多 [PREVIEW_CHARS] 個字。 */
    val preview: String
        get() {
            val text = title.ifBlank { body }.trim().replace(Regex("\\s+"), " ")
            return if (text.length > PREVIEW_CHARS) text.take(PREVIEW_CHARS) + "…" else text
        }

    companion object {
        const val PREVIEW_CHARS = 20
    }
}

/**
 * 發文的草稿，一個看板一份（板名不分大小寫）：離開發文頁時選「保留草稿」才存，下次進同一個板的發文頁問要不要恢復；
 * 發出去了、選「捨棄草稿」或「刪除暫存」就刪掉。回文的見 [ReplyDrafts]；寫信沒有草稿。
 *
 * 存在 SharedPreferences `drafts`：一個看板兩個鍵（`<板名小寫>.title`、`<板名小寫>.body`）。
 * 不備份、不隨換機傳輸（`data_extraction_rules.xml`）。
 */
class PostDrafts(private val prefs: SharedPreferences) {
    fun get(board: String): PostDraft? {
        val body = prefs.getString(bodyKey(board), null) ?: return null
        return PostDraft(prefs.getString(titleKey(board), null).orEmpty(), body)
    }

    fun save(board: String, draft: PostDraft) = prefs.edit {
        putString(titleKey(board), draft.title)
        putString(bodyKey(board), draft.body)
    }

    fun remove(board: String) = prefs.edit {
        remove(titleKey(board))
        remove(bodyKey(board))
    }

    private fun titleKey(board: String) = "${board.lowercase()}.title"
    private fun bodyKey(board: String) = "${board.lowercase()}.body"
}

/**
 * 發文頁打的東西值不值得問「要保留這份草稿嗎？」：有標題，或內文不是空的、也不是原樣的預設內文（[template]）。
 * 回文頁的標題是預填的，沒改過就當成空的傳進來。
 */
fun worthKeeping(title: String, body: String, template: String): Boolean =
    title.isNotBlank() || (body.isNotBlank() && body != template)

/** 回文頁存下來的草稿：標題（預填的「Re: 原標題」或改過的）與內文（簽名檔、引用原文不存）。 */
data class ReplyDraft(val title: String, val body: String) {
    /** 「恢復內容」對話框裡給人認的開頭：內文（標題多半是預填的），內文空的才用標題；規則同 [PostDraft.preview]。 */
    val preview: String get() = PostDraft("", body.ifBlank { title }).preview
}

/**
 * 回文的草稿，一篇文章一份：離開回文頁時選「保留草稿」才存，下次回同一篇問要不要恢復；回出去了、選「捨棄草稿」或「刪除暫存」就刪掉。
 * 認文章用看板（不分大小寫）與原文的作者、標題（回文頁上面那兩行），不用序號：刪文、搜尋結果都會讓同一個序號換成別篇。
 *
 * 跟 [PostDrafts] 存在同一份 SharedPreferences `drafts`：一篇三個鍵（`re:<雜湊>.title`、`.body`、`.at` 存的時間），
 * 雜湊是那三樣的 SHA-256 前 16 個 byte（板名沒有「:」，跟發文的鍵不會撞）。最多留 [MAX_DRAFTS] 份，再存一份就丟掉最久以前存的。
 */
class ReplyDrafts(private val prefs: SharedPreferences, private val now: () -> Long = System::currentTimeMillis) {
    fun get(board: String, author: String, title: String): ReplyDraft? {
        val id = id(board, author, title)
        val body = prefs.getString("$id.body", null) ?: return null
        return ReplyDraft(prefs.getString("$id.title", null).orEmpty(), body)
    }

    fun save(board: String, author: String, title: String, draft: ReplyDraft) {
        val id = id(board, author, title)
        val oldest = savedAt().filterKeys { it != id }.entries.sortedByDescending { it.value }.drop(MAX_DRAFTS - 1).map { it.key }
        prefs.edit {
            oldest.forEach { removeDraft(it) }
            putString("$id.title", draft.title)
            putString("$id.body", draft.body)
            putLong("$id.at", now())
        }
    }

    fun remove(board: String, author: String, title: String) = prefs.edit { removeDraft(id(board, author, title)) }

    /** 存著的每一份什麼時候存的（鍵是 `re:<雜湊>`）。 */
    private fun savedAt(): Map<String, Long> = prefs.all.mapNotNull { (key, value) ->
        if (key.startsWith(PREFIX) && key.endsWith(".at") && value is Long) key.removeSuffix(".at") to value else null
    }.toMap()

    private fun SharedPreferences.Editor.removeDraft(id: String) {
        remove("$id.title")
        remove("$id.body")
        remove("$id.at")
    }

    private fun id(board: String, author: String, title: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("${board.lowercase()}\n$author\n$title".toByteArray())
        return PREFIX + digest.take(16).joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val MAX_DRAFTS = 20
        private const val PREFIX = "re:"
    }
}
