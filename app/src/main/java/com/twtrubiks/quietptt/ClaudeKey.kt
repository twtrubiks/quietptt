package com.twtrubiks.quietptt

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit

/**
 * 使用者自己的 Claude API key（設定頁「AI 摘要」填的），文章頁的「AI 摘要」用。跟密碼一樣用 AndroidKeyStore 的金鑰加密後存進
 * SharedPreferences `claude`（不備份、不隨換機傳輸）；沒填就沒有「AI 摘要」這個功能，App 也不會連 Anthropic。
 *
 * [present] 是 Compose 的狀態（有沒有存著一把），畫面直接讀；[box] 是加解密（JVM 測試換成假的）。
 */
class ClaudeKey(private val prefs: SharedPreferences, private val box: PasswordBox = KeyStoreBox) {
    var present by mutableStateOf(prefs.contains(KEY))
        private set

    /** 存著的那把；沒存、或解不開（KeyStore 的金鑰被系統清掉）回 null。 */
    fun load(): String? = prefs.getString(KEY, null)?.let { runCatching { box.open(it) }.getOrNull() }

    /** 存 [key]（前後空白去掉）。加密失敗（KeyStore 出問題）就不存，回 false。 */
    fun save(key: String): Boolean {
        val sealed = runCatching { box.seal(key.trim()) }.getOrNull() ?: return false
        prefs.edit { putString(KEY, sealed) }
        present = true
        return true
    }

    fun clear() {
        prefs.edit { remove(KEY) }
        present = false
    }

    private companion object {
        const val KEY = "api_key"
    }
}

/** 填的 API key（前後空白不算）不能存的原因；可以存回 null。Anthropic 的 key 都是 `sk-ant-` 開頭、中間沒有空白。 */
fun claudeKeyProblem(text: String): String? {
    val key = text.trim()
    return when {
        key.isEmpty() -> "還沒填"
        key.any { it.isWhitespace() } -> "中間不能有空白或換行"
        !key.startsWith("sk-ant-") -> "Claude 的 API key 是「sk-ant-」開頭"
        else -> null
    }
}
