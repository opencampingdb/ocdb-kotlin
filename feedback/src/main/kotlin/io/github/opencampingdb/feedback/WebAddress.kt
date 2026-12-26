package io.github.opencampingdb.feedback

import java.text.Normalizer

/**
 * A web address, read as browsers and the intake read it (the WHATWG URL
 * standard), for the checks on a link's host. `java.net.URL` and Android's
 * `Uri` read some addresses another way, and a check that disagrees with the
 * browser is no check.
 */
internal class WebAddress private constructor(
    val scheme: String,
    /** The host, in lower case, with an international name in its `xn--` form. An IPv6 address keeps its brackets. */
    val host: String,
    val hasUser: Boolean,
    /** The port, unless it is the scheme's own. */
    val port: Int?,
) {
    companion object {
        private val start = Pattern("^([a-z][a-z0-9+.\\-]*):[/\\\\]*([^/\\\\?#]*)", ignoresCase = true)

        /** Reads an http or https address, or gives null when it is neither or a browser would refuse it. */
        fun read(text: String): WebAddress? {
            // Browsers drop tabs and line breaks anywhere in an address.
            val match = start.first(text.trim { it <= ' ' }.filter { it != '\t' && it != '\n' && it != '\r' }) ?: return null
            val scheme = match.groups[1]!!.lower
            if (scheme != "https" && scheme != "http") return null
            val user = match.groups[2]!!.substringBeforeLast('@', "")
            val authority = match.groups[2]!!.substringAfterLast('@')

            var name = authority
            var port: Int? = null
            val colon = authority.lastIndexOf(':')
            if (colon >= 0 && ']' !in authority.substring(colon)) {
                val digits = authority.substring(colon + 1)
                if (!digits.all { it.isDigitAscii }) return null
                if (digits.isNotEmpty()) {
                    val number = digits.toIntOrNull()?.takeIf { it <= 65535 } ?: return null
                    port = number.takeIf { it != (if (scheme == "https") 443 else 80) }
                }
                name = authority.substring(0, colon)
            }
            return WebAddress(scheme, host(name) ?: return null, user != "" && user != ":", port)
        }

        private fun isHex(c: Char) = c.isDigitAscii || c in 'a'..'f' || c in 'A'..'F'

        private fun host(name: String): String? {
            if (name.startsWith('[')) return name.lower.takeIf { name.endsWith(']') && name.drop(1).dropLast(1).all { it == ':' || it == '.' || isHex(it) } }
            val labels = (mapped(percentDecoded(name) ?: return null) ?: return null).split('.').map { label ->
                if (label.any { it.code >= 0x80 }) {
                    if (label.startsWith("xn--") || !isInternational(label)) return null
                    "xn--${Punycode.encode(label) ?: return null}"
                } else {
                    // A name already in its ASCII form must be the form of a real one.
                    if (label.startsWith("xn--")) {
                        val decoded = Punycode.decode(label.drop(4))
                        if (decoded.isNullOrEmpty() || !isInternational(decoded) || mapped(decoded) != decoded) return null
                    }
                    label
                }
            }
            val host = labels.joinToString(".")
            if (host.isEmpty() || host.any { it <= ' ' || it == '\u007f' || it in "#/:<>?@[\\]^|%" }) return null
            // A host whose last label is a number is an IPv4 address, in any of the ways to write one.
            val numbered = if (labels.last().isEmpty()) labels.dropLast(1) else labels
            val last = numbered.lastOrNull().orEmpty()
            return if (last.isNotEmpty() && (last.all { it.isDigitAscii } || number(last) != null)) ipv4(numbered) else host
        }

        /** What a host name leaves out: soft hyphens, joiners of no width and the characters that only choose how another looks. */
        private fun isIgnored(code: Int) =
            code in 0x180b..0x180f && code != 0x180e || code in 0xfe00..0xfe0f || code in 0xe0100..0xe01ef || code < 0xffff && code.toChar() in "\u00ad\u034f\u200b\u2060\u2064\ufeff"

        /**
         * The name in lower case, without the characters a host name leaves out and with the other full stops as `.`, as IDNA reads them.
         * Null when it holds a character that would only read as one with a full stop, such as `\u2024`.
         */
        private fun mapped(name: String): String? {
            val kept = StringBuilder()
            for (code in codePoints(name)) {
                when {
                    isIgnored(code) -> Unit
                    code == 0x3002 || code == 0xff0e || code == 0xff61 -> kept.append('.')
                    code >= 0x2000 && Normalizer.normalize(String(Character.toChars(code)), Normalizer.Form.NFKC).any { it == '.' || it == '\u3002' } -> return null
                    else -> kept.appendCodePoint(code)
                }
            }
            return Normalizer.normalize(kept, Normalizer.Form.NFKC).lower
        }

        private val MARKS = setOf(Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK)
        private val VIRAMAS = setOf(0x094d, 0x09cd, 0x0a4d, 0x0acd, 0x0b4d, 0x0bcd, 0x0c4d, 0x0ccd, 0x0d4d, 0x0dca)

        /** Characters that show as nothing, after [mapped], and the one that stands for text that could not be read. */
        private val BLANKS = setOf(0x115f, 0x1160, 0x17b4, 0x17b5, 0xfffd)
        private val RIGHT_TO_LEFT =
            setOf(Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC, Character.DIRECTIONALITY_ARABIC_NUMBER)
        private val MEANINGLESS = setOf(
            Character.CONTROL, Character.FORMAT, Character.UNASSIGNED, Character.PRIVATE_USE, Character.SURROGATE,
            Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR,
        )

        /** Whether a label may be in an international name: no accent first, and nothing without a meaning of its own. */
        private fun isInternational(label: String): Boolean {
            val codes = codePoints(label)
            val kinds = codes.map { Character.getType(it).toByte() }
            if (kinds.firstOrNull() in MARKS) return false
            // One label is not written in both directions.
            val directions = codes.map { Character.getDirectionality(it) }
            if (Character.DIRECTIONALITY_LEFT_TO_RIGHT in directions && directions.any { it in RIGHT_TO_LEFT }) return false
            return codes.indices.all { i ->
                // Joins the letters of some Indian scripts, after the sign that takes a letter's vowel away.
                val isJoiner = codes[i] == 0x200c || codes[i] == 0x200d
                if (isJoiner) i > 0 && codes[i - 1] in VIRAMAS else kinds[i] !in MEANINGLESS && codes[i] !in BLANKS && codes[i] !in 0x2ff0..0x2fff
            }
        }

        private fun percentDecoded(text: String): String? {
            if ('%' !in text) return text
            val bytes = text.encodeToByteArray()
            val out = ByteArray(bytes.size)
            var size = 0
            var i = 0
            while (i < bytes.size) {
                val hex = if (bytes[i] == '%'.code.toByte() && i + 2 < bytes.size) String(charArrayOf(bytes[i + 1].toInt().toChar(), bytes[i + 2].toInt().toChar())) else ""
                if (hex.length == 2 && hex.all(::isHex)) {
                    out[size++] = hex.toInt(16).toByte()
                    i += 3
                } else {
                    out[size++] = bytes[i]
                    i += 1
                }
            }
            return try {
                out.decodeToString(0, size, throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                null
            }
        }

        private fun number(part: String): ULong? {
            if (part.startsWith("0x")) {
                val digits = part.drop(2)
                return if (digits.isEmpty()) 0u else if (digits.all(::isHex)) digits.toULongOrNull(16) ?: ULong.MAX_VALUE else null
            }
            if (part.isEmpty() || !part.all { it.isDigitAscii }) return null
            if (part.length > 1 && part.startsWith('0')) return if (part.all { it < '8' }) part.toULongOrNull(8) ?: ULong.MAX_VALUE else null
            return part.toULongOrNull() ?: ULong.MAX_VALUE
        }

        private fun ipv4(parts: List<String>): String? {
            val numbers = parts.map { number(it) ?: return null }
            if (numbers.size !in 1..4 || numbers.dropLast(1).any { it > 255u } || numbers.last() >= 1uL shl 8 * (5 - numbers.size)) return null
            var address = numbers.last()
            numbers.dropLast(1).forEachIndexed { i, value -> address += value shl 8 * (3 - i) }
            return (24 downTo 0 step 8).joinToString(".") { (address shr it and 255u).toString() }
        }
    }
}

/** The characters of a text by code point. */
internal fun codePoints(text: String): List<Int> = text.codePoints().toArray().asList()

/** Punycode (RFC 3492), the ASCII form of an international host name. */
internal object Punycode {
    private fun threshold(k: Int, bias: Int) = (k - bias).coerceIn(1, 26)

    private fun adapted(delta: Int, points: Int, isFirst: Boolean): Int {
        var d = if (isFirst) delta / 700 else delta / 2
        d += d / points
        var steps = 0
        while (d > 455) {
            d /= 35
            steps += 36
        }
        return steps + 36 * d / (d + 38)
    }

    fun encode(label: String): String? {
        val input = codePoints(label)
        // Longer than any host name's label, and the sums below stay small.
        if (input.size > 63) return null
        val out = StringBuilder()
        input.filter { it < 0x80 }.forEach { out.append(it.toChar()) }
        val basic = out.length
        var handled = basic
        if (basic > 0) out.append('-')
        var n = 128
        var delta = 0
        var bias = 72
        while (handled < input.size) {
            val next = input.filter { it >= n }.min()
            delta += (next - n) * (handled + 1)
            n = next
            for (c in input) {
                if (c < n) delta += 1
                if (c != n) continue
                var q = delta
                var k = 36
                while (true) {
                    val t = threshold(k, bias)
                    if (q < t) break
                    out.append(digit(t + (q - t) % (36 - t)))
                    q = (q - t) / (36 - t)
                    k += 36
                }
                out.append(digit(q))
                bias = adapted(delta, handled + 1, handled == basic)
                delta = 0
                handled += 1
            }
            delta += 1
            n += 1
        }
        return out.toString()
    }

    fun decode(label: String): String? {
        if (label.length > 63) return null
        val basic = maxOf(label.lastIndexOf('-'), 0)
        val out = label.take(basic).mapTo(ArrayList()) { it.code }
        var n = 128
        var i = 0
        var bias = 72
        var at = if (basic > 0) basic + 1 else 0
        while (at < label.length) {
            val old = i
            var weight = 1
            var k = 36
            while (true) {
                val value = label.getOrNull(at)?.let(::value) ?: return null
                at += 1
                // Past any character there is. This also keeps the sums small.
                val sum = i + value.toLong() * weight
                if (sum >= LARGEST) return null
                i = sum.toInt()
                val t = threshold(k, bias)
                if (value < t) break
                val heavier = weight.toLong() * (36 - t)
                if (heavier >= LARGEST) return null
                weight = heavier.toInt()
                k += 36
            }
            bias = adapted(i - old, out.size + 1, old == 0)
            n += i / (out.size + 1)
            i %= out.size + 1
            if (n >= 0x110000 || n in 0xd800..0xdfff) return null
            out.add(i, n)
            i += 1
        }
        return StringBuilder().apply { out.forEach(::appendCodePoint) }.toString()
    }

    private const val LARGEST = 0x110000L * 64

    private fun value(digit: Char): Int? = if (digit in 'a'..'z') digit - 'a' else if (digit in '0'..'9') digit - '0' + 26 else null

    private fun digit(value: Int): Char = if (value < 26) 'a' + value else '0' + (value - 26)
}
