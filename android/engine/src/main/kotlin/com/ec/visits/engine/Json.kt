package com.ec.visits.engine

/** A JSON number kept as its literal text so Long/Double/Float round-trip exactly. */
class JsonNumber(val raw: String) {
    fun toLong(): Long = raw.toLongOrNull() ?: raw.toDouble().toLong()
    fun toInt(): Int = toLong().toInt()
    fun toDouble(): Double = raw.toDouble()
    fun toFloat(): Float = raw.toFloat()
    override fun equals(other: Any?): Boolean = other is JsonNumber && other.raw == raw
    override fun hashCode(): Int = raw.hashCode()
    override fun toString(): String = raw
}

/**
 * Minimal dependency-free JSON. parse() yields LinkedHashMap<String, Any?>, ArrayList<Any?>, String,
 * JsonNumber, Boolean or null. write() accepts those plus Kotlin numbers, Pair (as 2-array) and enums (as name).
 */
object Json {
    fun parse(text: String): Any? = Parser(text).parseDocument()

    fun write(value: Any?): String {
        val sb = StringBuilder()
        write(sb, value)
        return sb.toString()
    }

    fun write(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> writeString(sb, value)
            is Boolean -> sb.append(if (value) "true" else "false")
            is JsonNumber -> sb.append(value.raw)
            is Double -> if (value.isFinite()) sb.append(value.toString()) else sb.append("null")
            is Float -> if (value.isFinite()) sb.append(value.toString()) else sb.append("null")
            is Int -> sb.append(value.toString())
            is Long -> sb.append(value.toString())
            is Short -> sb.append(value.toString())
            is Byte -> sb.append(value.toString())
            is Enum<*> -> writeString(sb, value.name)
            is Pair<*, *> -> {
                sb.append('[')
                write(sb, value.first)
                sb.append(',')
                write(sb, value.second)
                sb.append(']')
            }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    write(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (v in value) {
                    if (!first) sb.append(',')
                    first = false
                    write(sb, v)
                }
                sb.append(']')
            }
            else -> throw IllegalArgumentException("unsupported JSON value: ${value::class.java.name}")
        }
    }

    fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch < ' ') {
                    sb.append("\\u")
                    val hex = Integer.toHexString(ch.code)
                    for (i in hex.length until 4) sb.append('0')
                    sb.append(hex)
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun parseDocument(): Any? {
            skipWs()
            val v = parseValue()
            skipWs()
            if (i != s.length) fail("trailing characters")
            return v
        }

        private fun fail(msg: String): Nothing = throw IllegalArgumentException("JSON parse error at $i: $msg")

        private fun skipWs() {
            while (i < s.length) {
                val c = s[i]
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') i++ else break
            }
        }

        private fun parseValue(): Any? {
            if (i >= s.length) fail("unexpected end")
            return when (val c = s[i]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || (c in '0'..'9')) parseNumber() else fail("unexpected '$c'")
            }
        }

        private fun literal(word: String, value: Any?): Any? {
            if (!s.startsWith(word, i)) fail("expected $word")
            i += word.length
            return value
        }

        private fun parseObject(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++ // {
            skipWs()
            if (i < s.length && s[i] == '}') {
                i++
                return m
            }
            while (true) {
                skipWs()
                if (i >= s.length || s[i] != '"') fail("expected key")
                val k = parseString()
                skipWs()
                if (i >= s.length || s[i] != ':') fail("expected ':'")
                i++
                skipWs()
                m[k] = parseValue()
                skipWs()
                if (i >= s.length) fail("unterminated object")
                when (s[i]) {
                    ',' -> i++
                    '}' -> {
                        i++
                        return m
                    }
                    else -> fail("expected ',' or '}'")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            val a = ArrayList<Any?>()
            i++ // [
            skipWs()
            if (i < s.length && s[i] == ']') {
                i++
                return a
            }
            while (true) {
                skipWs()
                a.add(parseValue())
                skipWs()
                if (i >= s.length) fail("unterminated array")
                when (s[i]) {
                    ',' -> i++
                    ']' -> {
                        i++
                        return a
                    }
                    else -> fail("expected ',' or ']'")
                }
            }
        }

        private fun parseString(): String {
            i++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail("unterminated string")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) fail("bad escape")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail("bad unicode escape")
                                val code = s.substring(i, i + 4).toIntOrNull(16) ?: fail("bad unicode escape")
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> fail("bad escape '$e'")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun parseNumber(): JsonNumber {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length) {
                val c = s[i]
                if ((c in '0'..'9') || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') i++ else break
            }
            val raw = s.substring(start, i)
            if (raw.toDoubleOrNull() == null) fail("bad number '$raw'")
            return JsonNumber(raw)
        }
    }
}

// Small typed accessors for decoding parsed JSON objects.
internal fun Map<*, *>.jNum(k: String): JsonNumber = this[k] as? JsonNumber ?: throw IllegalArgumentException("missing number '$k'")
internal fun Map<*, *>.jNumOrNull(k: String): JsonNumber? = this[k] as? JsonNumber
internal fun Map<*, *>.jStr(k: String): String = this[k] as? String ?: throw IllegalArgumentException("missing string '$k'")
internal fun Map<*, *>.jStrOrNull(k: String): String? = this[k] as? String
internal fun Map<*, *>.jBool(k: String): Boolean = this[k] as? Boolean ?: throw IllegalArgumentException("missing bool '$k'")
internal fun Map<*, *>.jObjOrNull(k: String): Map<*, *>? = this[k] as? Map<*, *>
internal fun Map<*, *>.jArr(k: String): List<*> = this[k] as? List<*> ?: emptyList<Any?>()
