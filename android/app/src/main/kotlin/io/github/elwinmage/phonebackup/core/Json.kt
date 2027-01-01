package io.github.elwinmage.phonebackup.core

/** Minimal JSON reader and writer: keeps the engine free of Android classes. */
object Json {
    fun write(value: Any?): String = StringBuilder().also { append(it, value) }.toString()

    private fun append(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is Boolean, is Int, is Long, is Double -> out.append(value)
            is Map<*, *> -> {
                out.append('{')
                value.entries.forEachIndexed { i, (key, item) ->
                    if (i > 0) out.append(',')
                    quote(out, key.toString())
                    out.append(':')
                    append(out, item)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                value.forEachIndexed { i, item ->
                    if (i > 0) out.append(',')
                    append(out, item)
                }
                out.append(']')
            }
            else -> quote(out, value.toString())
        }
    }

    private fun quote(out: StringBuilder, text: String) {
        out.append('"')
        for (c in text) {
            when {
                c == '"' || c == '\\' -> out.append('\\').append(c)
                c < ' ' || c.isSurrogate() || c == '\u2028' || c == '\u2029' ->
                    out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    fun read(text: String): Any? = Reader(text).document()

    @Suppress("UNCHECKED_CAST")
    fun readObject(text: String): Map<String, Any?> =
        read(text) as? Map<String, Any?> ?: throw IllegalArgumentException("JSON object expected")

    private class Reader(private val s: String) {
        private var i = 0

        fun document(): Any? = value().also { space(); if (i != s.length) fail() }

        private fun fail(): Nothing = throw IllegalArgumentException("invalid JSON at $i")

        private fun space() {
            while (i < s.length && s[i] in " \t\r\n") i++
        }

        private fun next(): Char = if (i < s.length) s[i++] else fail()

        private fun expect(c: Char) {
            if (next() != c) fail()
        }

        private fun peek(): Char {
            space()
            return if (i < s.length) s[i] else fail()
        }

        private fun value(): Any? = when (peek()) {
            '{' -> objectValue()
            '[' -> arrayValue()
            '"' -> string()
            't' -> word("true", true)
            'f' -> word("false", false)
            'n' -> word("null", null)
            else -> number()
        }

        private fun word(text: String, result: Any?): Any? {
            if (!s.startsWith(text, i)) fail()
            i += text.length
            return result
        }

        private fun number(): Any {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            val text = s.substring(start, i)
            return text.toLongOrNull() ?: text.toDoubleOrNull() ?: fail()
        }

        private fun objectValue(): Map<String, Any?> {
            val result = LinkedHashMap<String, Any?>()
            expect('{')
            if (peek() == '}') { i++; return result }
            while (true) {
                if (peek() != '"') fail()
                val key = string()
                if (peek() != ':') fail()
                i++
                result[key] = value()
                peek()
                when (next()) { ',' -> Unit; '}' -> return result; else -> fail() }
            }
        }

        private fun arrayValue(): List<Any?> {
            val result = ArrayList<Any?>()
            expect('[')
            if (peek() == ']') { i++; return result }
            while (true) {
                result.add(value())
                peek()
                when (next()) { ',' -> Unit; ']' -> return result; else -> fail() }
            }
        }

        private fun string(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                when (val c = next()) {
                    '"' -> return out.toString()
                    '\\' -> when (val e = next()) {
                        'n' -> out.append('\n')
                        't' -> out.append('\t')
                        'r' -> out.append('\r')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        'u' -> {
                            if (i + 4 > s.length) fail()
                            out.append((s.substring(i, i + 4).toIntOrNull(16) ?: fail()).toChar())
                            i += 4
                        }
                        '"', '\\', '/' -> out.append(e)
                        else -> fail()
                    }
                    else -> out.append(c)
                }
            }
        }
    }
}
