package com.twtrubiks.quietptt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Claude API key 的存法（[ClaudeKey]）與格式檢查（[claudeKeyProblem]），JVM 上跑：SharedPreferences 與加密都換成假的。 */
class ClaudeKeyTest {
    private val prefs = MemoryPrefs()

    /** 看得出來有加密過的假盒子。 */
    private object Box : PasswordBox {
        override fun seal(text: String) = "sealed:" + text.reversed()
        override fun open(encoded: String): String {
            require(encoded.startsWith("sealed:"))
            return encoded.removePrefix("sealed:").reversed()
        }
    }

    @Test
    fun theKeyIsStoredSealedAndTrimmed() {
        val key = ClaudeKey(prefs, Box)
        assertFalse(key.present)
        assertNull(key.load())

        assertTrue(key.save("  sk-ant-abc\n"))
        assertTrue(key.present)
        assertEquals("sk-ant-abc", key.load())
        assertFalse(prefs.all.values.any { it == "sk-ant-abc" })
        // 下次開 App 還在
        assertTrue(ClaudeKey(prefs, Box).present)
    }

    @Test
    fun clearingRemovesIt() {
        val key = ClaudeKey(prefs, Box)
        key.save("sk-ant-abc")
        key.clear()
        assertFalse(key.present)
        assertNull(key.load())
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun aKeyThatCannotBeOpenedCountsAsMissing() {
        prefs.edit().putString("api_key", "garbage").commit()
        val key = ClaudeKey(prefs, Box)
        assertTrue(key.present)
        assertNull(key.load())
    }

    @Test
    fun onlyAnthropicKeysWithoutSpacesCanBeSaved() {
        assertNull(claudeKeyProblem(" sk-ant-api03-abc_DEF-123 "))
        assertEquals("還沒填", claudeKeyProblem("  "))
        assertEquals("中間不能有空白或換行", claudeKeyProblem("sk-ant-abc def"))
        assertEquals("Claude 的 API key 是「sk-ant-」開頭", claudeKeyProblem("sk-proj-abc"))
    }
}
