package com.vela.android.lab.core.marketdataset.ingestion

/** Strict, bounded JSON lexer/tree. Numeric tokens are slices, never Number or floating point. */
internal class LosslessDatasetJson(private val input: String) {
    sealed class Value {
        data class ObjectValue(val fields: Map<String, Value>) : Value()
        data class ArrayValue(val items: List<Value>) : Value()
        data class Text(val value: String) : Value()
        data class Numeric(val lexeme: String) : Value()
        data class Literal(val value: String) : Value()
    }
    private var offset = 0
    private var nodes = 0
    private fun bad(): Nothing = reject(DatasetIngestionReason.MALFORMED_JSON)
    private fun whitespace() { while (offset < input.length && input[offset] in " \t\r\n") offset++ }
    private fun consume(ch: Char): Boolean = if (offset < input.length && input[offset] == ch) { offset++; true } else false
    private fun expect(ch: Char) { if (!consume(ch)) bad() }

    fun parse(): Value {
        if (input.length > MAX_FRAME_CHARS) reject(DatasetIngestionReason.LIMIT_EXCEEDED)
        val result = value(0); whitespace(); if (offset != input.length) bad()
        return result
    }
    private fun value(depth: Int): Value {
        if (depth > 8 || ++nodes > 1024) reject(DatasetIngestionReason.LIMIT_EXCEEDED)
        whitespace()
        if (offset >= input.length) bad()
        return when (input[offset]) {
            '{' -> objectValue(depth)
            '[' -> arrayValue(depth)
            '"' -> Value.Text(string())
            '-', in '0'..'9' -> number()
            else -> {
                val literal = listOf("null", "true", "false").firstOrNull { input.startsWith(it, offset) } ?: bad()
                offset += literal.length; Value.Literal(literal)
            }
        }
    }
    private fun objectValue(depth: Int): Value.ObjectValue {
        expect('{'); whitespace()
        val fields = linkedMapOf<String, Value>()
        if (consume('}')) return Value.ObjectValue(fields)
        do {
            whitespace(); if (offset >= input.length || input[offset] != '"') bad()
            val key = string(); whitespace(); expect(':')
            if (key in fields) bad() // Includes escaped aliases of the same key.
            fields[key] = value(depth + 1); whitespace()
            if (consume('}')) return Value.ObjectValue(fields)
            expect(',')
        } while (true)
    }
    private fun arrayValue(depth: Int): Value.ArrayValue {
        expect('['); whitespace(); val items = mutableListOf<Value>()
        if (consume(']')) return Value.ArrayValue(items)
        do {
            if (items.size >= MAX_BATCH_RECEIPTS) reject(DatasetIngestionReason.LIMIT_EXCEEDED)
            items += value(depth + 1); whitespace()
            if (consume(']')) return Value.ArrayValue(items)
            expect(',')
        } while (true)
    }
    private fun number(): Value.Numeric {
        val start = offset; consume('-')
        if (!consume('0')) {
            if (offset >= input.length || input[offset] !in '1'..'9') bad()
            while (offset < input.length && input[offset] in '0'..'9') offset++
        }
        if (consume('.')) digits()
        if (consume('e') || consume('E')) { if (!consume('+')) consume('-'); digits() }
        if (offset - start > 512) reject(DatasetIngestionReason.LIMIT_EXCEEDED)
        return Value.Numeric(input.substring(start, offset))
    }
    private fun digits() {
        val start = offset
        while (offset < input.length && input[offset] in '0'..'9') offset++
        if (start == offset) bad()
    }
    private fun string(): String {
        expect('"'); val text = StringBuilder()
        while (offset < input.length) {
            val ch = input[offset++]
            if (ch == '"') {
                val result = text.toString(); var i = 0
                while (i < result.length) {
                    val c = result[i++]
                    if (c.isHighSurrogate()) { if (i == result.length || !result[i++].isLowSurrogate()) bad() }
                    else if (c.isLowSurrogate()) bad()
                }
                return result
            }
            if (ch < ' ') bad()
            if (ch == '\\') {
                if (offset >= input.length) bad()
                text.append(when (val escaped = input[offset++]) {
                    '"', '\\', '/' -> escaped
                    'b' -> '\b'; 'f' -> '\u000c'; 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'
                    'u' -> {
                        if (offset + 4 > input.length) bad()
                        val hex = input.substring(offset, offset + 4)
                        if (hex.any { it !in "0123456789abcdefABCDEF" }) bad()
                        offset += 4; hex.toInt(16).toChar()
                    }
                    else -> bad()
                })
            } else text.append(ch)
            if (text.length > 4096) reject(DatasetIngestionReason.LIMIT_EXCEEDED)
        }
        bad()
    }
}
