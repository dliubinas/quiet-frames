package com.cy01.fixtures

/**
 * A hand-rolled reader for the flat, single-line JSON objects used by the
 * NDJSON [RecordedSession] format.
 *
 * Deliberately not a general-purpose JSON library, and deliberately not a
 * dependency: fixture lines need only object nesting one level deep
 * (`meta.device`, `meta.phone`), strings, integers and booleans — never
 * arrays. Pulling a serialization library into a module whose entire point is
 * to stay dependency-free for that shape would be the worse trade. If the
 * schema ever grows arrays, extend this rather than reach for a library.
 */
internal object MiniJson {
    /**
     * Escapes [value] for embedding between double quotes in a hand-built JSON
     * line (see `RecordedSessionEncoder`).
     *
     * The inverse of [Parser.parseEscape]: kept next to the parser, rather than
     * in a general string-utilities file, so the two stay obviously in sync as
     * the format evolves. Operator note text is free-form and can contain
     * quotes, backslashes or newlines, so this has to be a real escaper rather
     * than a hope that callers never type those characters.
     */
    fun escape(value: String): String = buildString {
        for (c in value) {
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c == '\b' -> append("\\b")
                c.code == 0x0C -> append("\\f")
                c.code < 0x20 -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
    }

    /** Parses a single line as a JSON object and returns its top-level fields. */
    fun parseObject(line: String): Map<String, Any?> {
        val parser = Parser(line)
        val value = parser.parseValue()
        parser.skipWhitespace()
        require(parser.atEnd()) { "Unexpected trailing content after JSON value: $line" }
        require(value is Map<*, *>) { "Expected a JSON object on this line: $line" }
        @Suppress("UNCHECKED_CAST")
        return value as Map<String, Any?>
    }

    /**
     * Recursive-descent parser over one line of text.
     *
     * Numbers with no `.`/`e` parse as [Long]; everything else numeric parses
     * as [Double]. Callers that expect an integer field go through
     * [RecordedSessionLoader]'s typed accessors, which narrow `Long` to `Int`.
     */
    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd() = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        fun parseValue(): Any? {
            skipWhitespace()
            require(!atEnd()) { "Unexpected end of JSON in: $text" }
            return when {
                text[pos] == '{' -> parseObjectValue()
                text[pos] == '"' -> parseString()
                text.startsWith("true", pos) -> { pos += 4; true }
                text.startsWith("false", pos) -> { pos += 5; false }
                text.startsWith("null", pos) -> { pos += 4; null }
                else -> parseNumber()
            }
        }

        private fun parseObjectValue(): Map<String, Any?> {
            expect('{')
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return result
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                result[key] = parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> {
                        pos++
                    }
                    '}' -> {
                        pos++
                        return result
                    }
                    else -> throw IllegalArgumentException(
                        "Expected ',' or '}' at position $pos in: $text"
                    )
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                require(pos < text.length) { "Unterminated string in: $text" }
                when (val c = text[pos++]) {
                    '"' -> return out.toString()
                    '\\' -> out.append(parseEscape())
                    else -> out.append(c)
                }
            }
        }

        private fun parseEscape(): Char {
            require(pos < text.length) { "Unterminated escape sequence in: $text" }
            return when (val escaped = text[pos++]) {
                '"' -> '"'
                '\\' -> '\\'
                '/' -> '/'
                'n' -> '\n'
                't' -> '\t'
                'r' -> '\r'
                'b' -> '\b'
                'f' -> 0x0C.toChar()
                'u' -> {
                    require(pos + 4 <= text.length) { "Truncated \\u escape in: $text" }
                    val code = text.substring(pos, pos + 4).toInt(16)
                    pos += 4
                    code.toChar()
                }
                else -> throw IllegalArgumentException("Unknown escape '\\$escaped' in: $text")
            }
        }

        private fun parseNumber(): Any {
            val start = pos
            if (peek() == '-') pos++
            while (pos < text.length && text[pos].isDigit()) pos++
            var isDouble = false
            if (pos < text.length && text[pos] == '.') {
                isDouble = true
                pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                isDouble = true
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            val raw = text.substring(start, pos)
            require(raw.isNotEmpty() && raw != "-") { "Invalid number at position $start in: $text" }
            return if (isDouble) raw.toDouble() else raw.toLong()
        }

        private fun peek(): Char {
            require(pos < text.length) { "Unexpected end of JSON in: $text" }
            return text[pos]
        }

        private fun expect(c: Char) {
            require(!atEnd() && text[pos] == c) { "Expected '$c' at position $pos in: $text" }
            pos++
        }
    }
}
