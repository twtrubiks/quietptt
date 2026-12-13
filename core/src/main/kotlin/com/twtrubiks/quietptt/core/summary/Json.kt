package com.twtrubiks.quietptt.core.summary

/**
 * 夠 [ClaudeClient] 用的 JSON：把字串寫成 JSON 字串（[quote]）、把一段 JSON 讀成 Kotlin 的值（[parse]）。
 * 物件是 `Map<String, Any?>`、陣列是 `List<Any?>`、字串是 `String`、數字是 `Double`、`true`／`false` 是 `Boolean`、`null` 是 null。
 * 不另外帶 JSON 套件（core 沒有 Android 的 `org.json`）。
 */
internal object Json {
    /** [text] 寫成 JSON 字串（含前後的引號）：引號、反斜線、控制字元跳脫，其他照原樣（UTF-8）。 */
    fun quote(text: String): String = buildString(text.length + 2) {
        append('"')
        for (c in text) {
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c.code < 0x20 -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> append(c)
            }
        }
        append('"')
    }

    /** 讀一段 JSON；格式不對丟 [IllegalArgumentException]。 */
    fun parse(text: String): Any? {
        val reader = Reader(text)
        val value = reader.value()
        reader.skipSpace()
        require(reader.at == text.length) { "JSON 後面還有東西" }
        return value
    }

    private class Reader(private val text: String) {
        var at = 0

        fun skipSpace() {
            while (at < text.length && text[at].isWhitespace()) at++
        }

        fun value(): Any? {
            skipSpace()
            require(at < text.length) { "JSON 不完整" }
            return when (val c = text[at]) {
                '{' -> obj()
                '[' -> array()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c.isDigit()) number() else throw IllegalArgumentException("JSON 第 $at 個字不對")
            }
        }

        private fun literal(word: String, value: Any?): Any? {
            require(text.startsWith(word, at)) { "JSON 第 $at 個字不對" }
            at += word.length
            return value
        }

        private fun number(): Double {
            val start = at
            while (at < text.length && (text[at].isDigit() || text[at] in "+-.eE")) at++
            return text.substring(start, at).toDoubleOrNull() ?: throw IllegalArgumentException("JSON 第 $start 個字不是數字")
        }

        private fun string(): String {
            at++ // 開頭的引號
            val out = StringBuilder()
            while (true) {
                require(at < text.length) { "JSON 字串沒有結尾" }
                val c = text[at++]
                when (c) {
                    '"' -> return out.toString()
                    '\\' -> {
                        require(at < text.length) { "JSON 字串沒有結尾" }
                        when (val e = text[at++]) {
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'u' -> {
                                require(at + 4 <= text.length) { "JSON 字串沒有結尾" }
                                out.append(text.substring(at, at + 4).toInt(16).toChar())
                                at += 4
                            }
                            // 引號、反斜線、斜線：就是那個字
                            else -> out.append(e)
                        }
                    }
                    else -> out.append(c)
                }
            }
        }

        private fun array(): List<Any?> {
            at++
            val out = ArrayList<Any?>()
            skipSpace()
            if (at < text.length && text[at] == ']') {
                at++
                return out
            }
            while (true) {
                out += value()
                skipSpace()
                require(at < text.length) { "JSON 陣列沒有結尾" }
                when (text[at++]) {
                    ',' -> {}
                    ']' -> return out
                    else -> throw IllegalArgumentException("JSON 第 ${at - 1} 個字不對")
                }
            }
        }

        private fun obj(): Map<String, Any?> {
            at++
            val out = LinkedHashMap<String, Any?>()
            skipSpace()
            if (at < text.length && text[at] == '}') {
                at++
                return out
            }
            while (true) {
                skipSpace()
                require(at < text.length && text[at] == '"') { "JSON 第 $at 個字不對" }
                val key = string()
                skipSpace()
                require(at < text.length && text[at] == ':') { "JSON 第 $at 個字不對" }
                at++
                out[key] = value()
                skipSpace()
                require(at < text.length) { "JSON 物件沒有結尾" }
                when (text[at++]) {
                    ',' -> {}
                    '}' -> return out
                    else -> throw IllegalArgumentException("JSON 第 ${at - 1} 個字不對")
                }
            }
        }
    }
}

/** 物件裡 [key] 那一欄是物件就回它，不然 null。 */
internal fun Any?.obj(key: String): Map<*, *>? = (this as? Map<*, *>)?.get(key) as? Map<*, *>

/** 物件裡 [key] 那一欄是字串就回它，不然 null。 */
internal fun Any?.str(key: String): String? = (this as? Map<*, *>)?.get(key) as? String
