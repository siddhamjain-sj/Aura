package dev.aura.assistant

/**
 * Tiny zero-dependency JSON reader/writer. The app avoids heavy JSON
 * libraries so the APK stays small and the build stays fast.
 */
object Json {

    fun obj(vararg pairs: Pair<String, Any?>): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        for ((key, value) in pairs) map[key] = value
        return map
    }

    fun parse(text: String): Any? {
        return try {
            val reader = Reader(text)
            reader.skipWhitespace()
            val value = reader.readValue()
            reader.skipWhitespace()
            value
        } catch (e: Exception) {
            null
        }
    }

    fun stringify(value: Any?): String {
        val out = StringBuilder()
        write(value, out)
        return out.toString()
    }

    private fun write(value: Any?, out: StringBuilder) {
        when (value) {
            null -> out.append("null")
            is String -> writeString(value, out)
            is Boolean -> out.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> out.append(value.toString())
            is Double -> out.append(number(value))
            is Float -> out.append(number(value.toDouble()))
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, item) in value) {
                    if (!first) out.append(',')
                    first = false
                    writeString(key.toString(), out)
                    out.append(':')
                    write(item, out)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    write(item, out)
                }
                out.append(']')
            }
            else -> writeString(value.toString(), out)
        }
    }

    private fun number(value: Double): String {
        if (value.isNaN() || value.isInfinite()) return "0"
        val asLong = value.toLong()
        return if (value == asLong.toDouble()) asLong.toString() else value.toString()
    }

    private fun writeString(value: String, out: StringBuilder) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (ch.code < 0x20) {
                    out.append(String.format("\\u%04x", ch.code))
                } else {
                    out.append(ch)
                }
            }
        }
        out.append('"')
    }

    private class Reader(private val text: String) {
        private var pos = 0

        fun skipWhitespace() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        fun readValue(): Any? {
            skipWhitespace()
            if (pos >= text.length) return null
            return when (text[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> {
                    consume("true")
                    true
                }
                'f' -> {
                    consume("false")
                    false
                }
                'n' -> {
                    consume("null")
                    null
                }
                else -> readNumber()
            }
        }

        private fun consume(literal: String) {
            require(text.startsWith(literal, pos)) { "Invalid JSON literal" }
            pos += literal.length
        }

        private fun readObject(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            pos++
            skipWhitespace()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return map
            }
            while (pos < text.length) {
                skipWhitespace()
                val key = readString()
                skipWhitespace()
                require(pos < text.length && text[pos] == ':') { "Expected ':'" }
                pos++
                val value = readValue()
                key?.let { map[it] = value }
                skipWhitespace()
                if (pos >= text.length) throw IllegalArgumentException("Unterminated object")
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }

                    else -> throw IllegalArgumentException("Unexpected character in object")
                }
            }
            throw IllegalArgumentException("Unterminated object")
        }

        private fun readArray(): List<Any?> {
            val list = ArrayList<Any?>()
            pos++
            skipWhitespace()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return list
            }
            while (pos < text.length) {
                list.add(readValue())
                skipWhitespace()
                if (pos >= text.length) throw IllegalArgumentException("Unterminated array")
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }

                    else -> throw IllegalArgumentException("Unexpected character in array")
                }
            }
            throw IllegalArgumentException("Unterminated array")
        }

        private fun readString(): String? {
            if (pos >= text.length || text[pos] != '"') return null
            pos++
            val out = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos]
                if (ch == '"') {
                    pos++
                    return out.toString()
                }
                if (ch == '\\') {
                    pos++
                    if (pos >= text.length) break
                    when (val esc = text[pos]) {
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'u' -> {
                            val hex = text.substring(
                                pos + 1,
                                (pos + 5).coerceAtMost(text.length)
                            )
                            out.append(hex.toIntOrNull(16)?.toChar() ?: ' ')
                            pos += 4
                        }

                        else -> out.append(esc)
                    }
                    pos++
                } else {
                    out.append(ch)
                    pos++
                }
            }
            return out.toString()
        }

        private fun readNumber(): Any? {
            val start = pos
            while (pos < text.length) {
                val ch = text[pos]
                if (ch.isDigit() || ch == '-' || ch == '+' || ch == '.' ||
                    ch == 'e' || ch == 'E'
                ) {
                    pos++
                } else {
                    break
                }
            }
            if (start == pos) {
                throw IllegalArgumentException("Unexpected character")
            }
            val raw = text.substring(start, pos)
            return raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: null
        }
    }
}
