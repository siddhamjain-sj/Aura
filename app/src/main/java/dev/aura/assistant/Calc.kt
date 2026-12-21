package dev.aura.assistant

import java.util.Locale
import kotlin.math.pow

/** Small safe arithmetic evaluator for offline "calculate 12% of 500" style asks. */
object Calc {

    fun evaluate(expression: String): Double? {
        var text = expression.lowercase(Locale.ROOT).trim()
        text = text.replace(Regex("^(?:what is|what's|calculate|calc|how much is|kitna hai|kitna)\\s+"), "")
        text = text.replace("x", "*").replace("×", "*").replace("÷", "/")
        text = text.replace("plus", "+").replace("minus", "-")
        text = text.replace("times", "*").replace("into", "*")
        text = text.replace("divided by", "/").replace("by", "/")
        text = text.replace("percent of", "% of")

        val percentOf = Regex("([0-9.]+)\\s*%\\s*(?:of)\\s*([0-9.]+)")
            .find(text)
        if (percentOf != null) {
            val p = percentOf.groupValues[1].toDoubleOrNull() ?: return null
            val base = percentOf.groupValues[2].toDoubleOrNull() ?: return null
            return p * base / 100.0
        }

        text = text.replace("?", "").replace("=", "").replace(",", "")
        text = text.replace(Regex("[^0-9+\\-*/().^% ]"), "").trim()
        if (text.isEmpty() || text.none { it.isDigit() }) return null

        return try {
            val parser = Parser(text)
            val value = parser.expression()
            parser.skipSpaces()
            if (parser.pos < text.length) null else value
        } catch (e: Exception) {
            null
        }
    }

    fun format(value: Double): String {
        return if (value == value.toLong().toDouble()) {
            value.toLong().toString()
        } else {
            String.format(Locale.US, "%.4f", value).trimEnd('0').trimEnd('.')
        }
    }

    private class Parser(private val text: String) {
        var pos = 0

        fun skipSpaces() {
            while (pos < text.length && text[pos] == ' ') pos++
        }

        private fun peek(): Char? {
            skipSpaces()
            return if (pos < text.length) text[pos] else null
        }

        fun expression(): Double {
            var value = term()
            while (true) {
                val ch = peek() ?: break
                if (ch == '+') {
                    pos++
                    value += term()
                } else if (ch == '-') {
                    pos++
                    value -= term()
                } else {
                    break
                }
            }
            return value
        }

        private fun term(): Double {
            var value = power()
            while (true) {
                val ch = peek() ?: break
                when (ch) {
                    '*' -> {
                        pos++
                        value *= power()
                    }
                    '/' -> {
                        pos++
                        val divisor = power()
                        if (divisor == 0.0) throw ArithmeticException("divide by zero")
                        value /= divisor
                    }
                    '%' -> {
                        pos++
                        value %= power()
                    }
                    else -> return value
                }
            }
            return value
        }

        private fun power(): Double {
            val base = unary()
            if (peek() == '^') {
                pos++
                return base.pow(power())
            }
            return base
        }

        private fun unary(): Double {
            val ch = peek()
            if (ch == '-') {
                pos++
                return -unary()
            }
            if (ch == '+') {
                pos++
                return unary()
            }
            return atom()
        }

        private fun atom(): Double {
            val ch = peek() ?: throw IllegalArgumentException("unexpected end")
            if (ch == '(') {
                pos++
                val value = expression()
                if (peek() == ')') pos++
                return value
            }
            val start = pos
            while (pos < text.length && (text[pos].isDigit() || text[pos] == '.')) pos++
            if (start == pos) throw IllegalArgumentException("expected number")
            return text.substring(start, pos).toDouble()
        }
    }
}
