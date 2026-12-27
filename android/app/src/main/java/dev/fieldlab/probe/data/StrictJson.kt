package dev.fieldlab.probe.data

/**
 * Minimal strict RFC 8259 JSON encoder/decoder shared between JVM and Android.
 * Rejects nonfinite numbers, duplicate object keys, trailing garbage and invalid escapes.
 */
object StrictJson {
    fun encode(value: Any?): String {
        val sb = StringBuilder(256)
        writeValue(sb, value)
        return sb.toString()
    }

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int -> sb.append(value)
            is Long -> sb.append(value)
            is Double -> {
                require(value.isFinite()) { "Nonfinite Double rejected in JSON encoding: $value" }
                sb.append(value.toString())
            }
            is Float -> {
                require(value.isFinite()) { "Nonfinite Float rejected in JSON encoding: $value" }
                sb.append(value.toDouble().toString())
            }
            is String -> writeString(sb, value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    require(k is String) { "JSON object keys must be strings" }
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k)
                    sb.append(':')
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            else -> throw IllegalArgumentException("Unsupported JSON type: ${value::class.java.name}")
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u%04x".format(ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    fun parseObject(text: String): LinkedHashMap<String, Any?> {
        val p = Parser(text)
        p.skipWs()
        val res = p.parseObj()
        p.skipWs()
        if (!p.eof()) throw IllegalArgumentException("Trailing characters after JSON object at ${p.pos}")
        return res
    }

    private class Parser(private val s: String) {
        var pos = 0
        fun eof(): Boolean = pos >= s.length
        fun peek(): Char = if (eof()) '\u0000' else s[pos]

        fun skipWs() {
            while (!eof() && s[pos].let { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) pos++
        }

        fun parseValue(): Any? {
            skipWs()
            if (eof()) throw IllegalArgumentException("Unexpected end of JSON input")
            return when (peek()) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't' -> expectLiteral("true", true)
                'f' -> expectLiteral("false", false)
                'n' -> expectLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '${peek()}' at $pos")
            }
        }

        fun parseObj(): LinkedHashMap<String, Any?> {
            if (peek() != '{') throw IllegalArgumentException("Expected '{' at $pos")
            pos++
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') { pos++; return map }
            while (true) {
                skipWs()
                if (peek() != '"') throw IllegalArgumentException("Expected string key at $pos")
                val key = parseStr()
                if (map.containsKey(key)) throw IllegalArgumentException("Duplicate JSON key: $key")
                skipWs()
                if (peek() != ':') throw IllegalArgumentException("Expected ':' at $pos")
                pos++
                val v = parseValue()
                map[key] = v
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> { pos++; return map }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        fun parseArr(): ArrayList<Any?> {
            if (peek() != '[') throw IllegalArgumentException("Expected '[' at $pos")
            pos++
            val list = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') { pos++; return list }
            while (true) {
                list.add(parseValue())
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> { pos++; return list }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        fun parseStr(): String {
            if (peek() != '"') throw IllegalArgumentException("Expected '\"' at $pos")
            pos++
            val sb = StringBuilder()
            while (!eof()) {
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (eof()) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw IllegalArgumentException("Short unicode escape")
                                val hex = s.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape \\$esc")
                        }
                    }
                    c.code < 0x20 -> throw IllegalArgumentException("Unescaped control char in JSON string")
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun expectLiteral(lit: String, value: Any?): Any? {
            if (!s.startsWith(lit, pos)) throw IllegalArgumentException("Invalid literal at $pos")
            pos += lit.length
            return value
        }

        fun parseNumber(): Double {
            val start = pos
            if (peek() == '-') pos++
            if (eof() || !s[pos].isDigit()) throw IllegalArgumentException("Invalid number at $pos")
            while (!eof() && s[pos].isDigit()) pos++
            if (!eof() && s[pos] == '.') {
                pos++
                if (eof() || !s[pos].isDigit()) throw IllegalArgumentException("Invalid fraction at $pos")
                while (!eof() && s[pos].isDigit()) pos++
            }
            if (!eof() && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (!eof() && (s[pos] == '+' || s[pos] == '-')) pos++
                if (eof() || !s[pos].isDigit()) throw IllegalArgumentException("Invalid exponent at $pos")
                while (!eof() && s[pos].isDigit()) pos++
            }
            val token = s.substring(start, pos)
            val d = token.toDoubleOrNull() ?: throw IllegalArgumentException("Unparseable number: $token")
            if (!d.isFinite()) throw IllegalArgumentException("Nonfinite number rejected: $token")
            return d
        }
    }
}
