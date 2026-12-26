package io.github.opencampingdb.feedback

import java.util.Locale
import java.util.regex.Matcher

/**
 * A regular expression that reads text as the JavaScript package's does.
 *
 * The checks here must answer as `@opencampingdb/ocdb-js/feedback` and the intake do,
 * so the patterns are the same, and `\d`, `\s` and `\b` mean what they mean
 * there: ASCII digits, JavaScript's own list of spaces, and the edges of ASCII
 * words. Android's engine reads all three as Unicode does, and Java's another way again.
 *
 * With `ignoresCase` it matches ASCII letters in either case. Write the pattern's own in lower case.
 */
internal class Pattern(source: String, private val ignoresCase: Boolean = false, unicodeCase: Boolean = false) {
    private val expression = java.util.regex.Pattern.compile(
        translated(source),
        if (unicodeCase) java.util.regex.Pattern.CASE_INSENSITIVE or java.util.regex.Pattern.UNICODE_CASE else 0,
    )

    /** A match: the whole of it, then each group, null for a group that took no part. */
    class Match(val groups: List<String?>, val range: IntRange) {
        val text get() = groups[0]!!
    }

    /** ASCII alone, so every place in the text stays where it was. */
    private fun matcher(text: String): Matcher =
        expression.matcher(if (ignoresCase) String(CharArray(text.length) { if (text[it] in 'A'..'Z') text[it] + 32 else text[it] }) else text)

    private fun match(found: Matcher, text: String) =
        Match((0..found.groupCount()).map { if (found.start(it) < 0) null else text.substring(found.start(it), found.end(it)) }, found.start() until found.end())

    fun matches(text: String): Boolean = matcher(text).find()

    fun first(text: String): Match? = matcher(text).let { if (it.find()) match(it, text) else null }

    fun all(text: String): List<Match> {
        val found = matcher(text)
        val out = ArrayList<Match>()
        while (found.find()) out += match(found, text)
        return out
    }

    /** `text` with each match replaced by what `replacement` gives for it. */
    fun replace(text: String, replacement: (Match) -> String): String {
        val out = StringBuilder()
        var at = 0
        for (match in all(text)) {
            out.append(text, at, match.range.first).append(replacement(match))
            at = match.range.last + 1
        }
        return out.append(text, at, text.length).toString()
    }

    fun replace(text: String, replacement: String): String = replace(text) { replacement }

    /** The parts of `text` between matches. */
    fun split(text: String): List<String> {
        val out = ArrayList<String>()
        var at = 0
        for (match in all(text)) {
            out += text.substring(at, match.range.first)
            at = match.range.last + 1
        }
        return out + text.substring(at)
    }

    private companion object {
        const val SPACE = "\\t\\n\\u000B\\f\\r\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF"
        const val EDGE = "(?:(?<=[A-Za-z0-9_])(?![A-Za-z0-9_])|(?<![A-Za-z0-9_])(?=[A-Za-z0-9_]))"

        fun translated(source: String): String {
            val out = StringBuilder()
            var inClass = false
            var i = 0
            while (i < source.length) {
                val c = source[i++]
                when {
                    c == '\\' ->
                        when (val escaped = source[i++]) {
                            'd' -> out.append(if (inClass) "0-9" else "[0-9]")
                            's' -> out.append(if (inClass) SPACE else "[$SPACE]")
                            'S' -> out.append("[^$SPACE]")
                            'b' -> out.append(EDGE)
                            else -> out.append('\\').append(escaped)
                        }
                    // One engine or the other takes these in a class as signs of its own.
                    inClass && c in "[&~" -> out.append('\\').append(c)
                    c == '[' -> {
                        inClass = true
                        out.append(c)
                    }
                    c == ']' -> {
                        inClass = false
                        out.append(c)
                    }
                    // `$` also matches before a line break that ends the text.
                    c == '$' && !inClass -> out.append("\\z")
                    else -> out.append(c)
                }
            }
            return out.toString()
        }
    }
}

/** What JavaScript takes as a space or line break. */
internal val Char.isScriptSpace: Boolean
    get() = this in '\t'..'\r' || this in "\u0020\u00a0\u1680\u2028\u2029\u202f\u205f\u3000\ufeff" || this in '\u2000'..'\u200a'

/** Without the spaces and line breaks at either end, by JavaScript's list of them. */
internal val String.trimmed: String get() = trim { it.isScriptSpace }

/** In lower or upper case as JavaScript writes it, whatever the phone's language. */
internal val String.upper: String get() = uppercase(Locale.ROOT)
internal val String.lower: String
    get() {
        val low = lowercase(Locale.ROOT)
        if ('Σ' !in this) return low
        // Android and Java do not agree on which sigma ends a word. This is Unicode's own rule: a cased letter before it and none after.
        val sigmas = indices.filter { this[it] == 'Σ' || this[it] == 'σ' || this[it] == 'ς' }.iterator()
        return buildString(low.length) {
            for (c in low) {
                if (c != 'σ' && c != 'ς') {
                    append(c)
                    continue
                }
                val at = sigmas.next()
                append(if (this@lower[at] != 'Σ') this@lower[at] else if (isCased(this@lower, at, -1) && !isCased(this@lower, at, 1)) 'ς' else 'σ')
            }
        }
    }

/** Whether the first character on one side of `at` that says anything of case is a letter with one. */
private fun isCased(text: String, at: Int, step: Int): Boolean {
    var i = at + step
    while (i in text.indices) {
        val isLow = step < 0 && i > 0 && Character.isSurrogatePair(text[i - 1], text[i])
        val code = if (isLow) text.codePointAt(i - 1) else text.codePointAt(i)
        val saysNothing = code < 0xffff && code.toChar() in "'.:\u00b7\u0387\u055f\u05f4\u2018\u2019\u2024\u2027\ufe13\ufe52\ufe55\uff07\uff0e\uff1a" ||
            when (Character.getType(code).toByte()) {
                Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.FORMAT, Character.MODIFIER_LETTER, Character.MODIFIER_SYMBOL -> true
                else -> false
            }
        if (!saysNothing) return Character.isUpperCase(code) || Character.isLowerCase(code) || Character.isTitleCase(code)
        i += step * Character.charCount(code)
    }
    return false
}

internal val Char.isDigitAscii: Boolean get() = this in '0'..'9'
