package kr.kivilab.appbot.ui

import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Strict, dependency-free JSON reader/writer for the decoder host contract files
 * (`manifest.json`, `state.json`, `wkhush-decoder-release/1`).
 *
 * The Android `org.json` reader silently keeps the last of duplicate keys and accepts non-finite
 * numbers, so the host-owned contract is parsed here instead: duplicate keys, NaN/Infinity, lone
 * trailing content, invalid UTF-8 and bad escapes are refused with a fixed code. The writer emits
 * the canonical form (sorted keys, `,`/`:` separators, raw UTF-8, no spaces), so a manifest whose
 * bytes are not already canonical is detected by re-serialising it and comparing the bytes.
 */
internal object WkhushStrictJson {
    private const val MAX_DEPTH = 64

    private class Refusal(code: String) : Exception(code)

    /** Strictly decodes UTF-8 bytes and parses one JSON value. */
    fun parse(raw: ByteArray, code: String): Any? {
        val text = try {
            decodeUtf8(raw)
        } catch (_: CharacterCodingException) {
            WkhushDecoderContract.refuse(code)
        }
        val parser = Parser(text, code)
        return try {
            parser.document()
        } catch (r: Refusal) {
            WkhushDecoderContract.refuse(r.message ?: code)
        }
    }

    /** Parses and requires a JSON object. */
    @Suppress("UNCHECKED_CAST")
    fun parseObject(raw: ByteArray, code: String): Map<String, Any?> {
        val value = parse(raw, code)
        if (value !is Map<*, *>) WkhushDecoderContract.refuse(code)
        return value as Map<String, Any?>
    }

    fun decodeUtf8(raw: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return decoder.decode(ByteBuffer.wrap(raw)).toString()
    }

    /** Canonical form: sorted object keys, `,`/`:` without spaces, non-ASCII kept as UTF-8. */
    fun canonical(value: Any?): ByteArray = StringBuilder().also { append(it, value) }.toString().toByteArray(Charsets.UTF_8)

    private fun append(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(if (value) "true" else "false")
            is Long -> out.append(value.toString())
            is Int -> out.append(value.toString())
            is Double -> out.append(formatDouble(value))
            is String -> appendString(out, value)
            is Map<*, *> -> {
                out.append('{')
                val keys = value.keys.map { it as String }.sorted()
                for ((i, key) in keys.withIndex()) {
                    if (i > 0) out.append(',')
                    appendString(out, key)
                    out.append(':')
                    append(out, value[key])
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                for ((i, item) in value.withIndex()) {
                    if (i > 0) out.append(',')
                    append(out, item)
                }
                out.append(']')
            }
            else -> WkhushDecoderContract.refuse("json_invalid")
        }
    }

    /** Python `json.dumps` float repr parity: fixed for exponent -4..15, else `1e-05`/`1e+16`. */
    internal fun formatDouble(d: Double): String {
        if (d.isNaN() || d.isInfinite()) WkhushDecoderContract.refuse("json_invalid")
        if (d == 0.0) return if (1.0 / d < 0.0) "-0.0" else "0.0"
        val neg = d < 0.0
        val abs = if (neg) -d else d
        val bd = BigDecimal.valueOf(abs).stripTrailingZeros()
        val digits = bd.unscaledValue().toString()
        val e = digits.length - bd.scale()
        val sciExp = e - 1
        val sb = StringBuilder()
        if (neg) sb.append('-')
        if (sciExp in -4..15) {
            when {
                e <= 0 -> {
                    sb.append("0.")
                    repeat(-e) { sb.append('0') }
                    sb.append(digits)
                }
                e >= digits.length -> {
                    sb.append(digits)
                    repeat(e - digits.length) { sb.append('0') }
                    sb.append(".0")
                }
                else -> sb.append(digits.substring(0, e)).append('.').append(digits.substring(e))
            }
        } else {
            sb.append(digits[0])
            if (digits.length > 1) sb.append('.').append(digits.substring(1))
            sb.append('e').append(if (sciExp < 0) '-' else '+')
            sb.append(Math.abs(sciExp).toString().padStart(2, '0'))
        }
        return sb.toString()
    }

    private fun appendString(out: StringBuilder, s: String) {
        out.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch.code < 0x20) {
                    out.append("\\u")
                    out.append(ch.code.toString(16).padStart(4, '0'))
                } else out.append(ch)
            }
        }
        out.append('"')
    }

    private class Parser(private val s: String, private val code: String) {
        private var i = 0

        fun document(): Any? {
            skipWhitespace()
            val value = value(0)
            skipWhitespace()
            if (i != s.length) fail()
            return value
        }

        private fun fail(): Nothing = throw Refusal(code)

        private fun skipWhitespace() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        private fun value(depth: Int): Any? {
            if (depth > MAX_DEPTH) fail()
            if (i >= s.length) fail()
            return when (s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> number()
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            if (!s.startsWith(word, i)) fail()
            i += word.length
            return result
        }

        private fun obj(depth: Int): Map<String, Any?> {
            i++ // {
            val out = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (i < s.length && s[i] == '}') { i++; return out }
            while (true) {
                skipWhitespace()
                if (i >= s.length || s[i] != '"') fail()
                val key = string()
                if (out.containsKey(key)) fail() // duplicate keys are refused
                skipWhitespace()
                if (i >= s.length || s[i] != ':') fail()
                i++
                skipWhitespace()
                out[key] = value(depth + 1)
                skipWhitespace()
                if (i >= s.length) fail()
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return out }
                    else -> fail()
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            i++ // [
            val out = ArrayList<Any?>()
            skipWhitespace()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (true) {
                skipWhitespace()
                out.add(value(depth + 1))
                skipWhitespace()
                if (i >= s.length) fail()
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return out }
                    else -> fail()
                }
            }
        }

        private fun string(): String {
            i++ // opening quote
            val out = StringBuilder()
            while (true) {
                if (i >= s.length) fail()
                val ch = s[i++]
                when {
                    ch == '"' -> return out.toString()
                    ch == '\\' -> {
                        if (i >= s.length) fail()
                        when (val esc = s[i++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail()
                                val hex = s.substring(i, i + 4)
                                if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) fail()
                                val code = hex.toInt(16)
                                // Lone/paired surrogates are refused: strings are strict Unicode scalars.
                                if (code in 0xD800..0xDFFF) fail()
                                out.append(code.toChar())
                                i += 4
                            }
                            else -> { @Suppress("UNUSED_VARIABLE") val ignored = esc; fail() }
                        }
                    }
                    ch.code < 0x20 -> fail()
                    ch.code in 0xD800..0xDFFF -> fail()
                    else -> out.append(ch)
                }
            }
        }

        private fun number(): Any {
            val start = i
            if (i < s.length && s[i] == '-') i++
            if (i >= s.length) fail()
            if (s[i] == '0') i++
            else if (s[i] in '1'..'9') { while (i < s.length && s[i] in '0'..'9') i++ }
            else fail()
            var floating = false
            if (i < s.length && s[i] == '.') {
                floating = true
                i++
                if (i >= s.length || s[i] !in '0'..'9') fail()
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                floating = true
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                if (i >= s.length || s[i] !in '0'..'9') fail()
                while (i < s.length && s[i] in '0'..'9') i++
            }
            val token = s.substring(start, i)
            if (!floating) {
                return token.toLongOrNull() ?: fail()
            }
            val d = token.toDoubleOrNull() ?: fail()
            if (d.isNaN() || d.isInfinite()) fail()
            return d
        }
    }
}
