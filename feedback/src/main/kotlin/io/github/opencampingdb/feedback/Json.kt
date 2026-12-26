package io.github.opencampingdb.feedback

/**
 * A JSON value, with an object's keys in the order they were written.
 *
 * Submissions are built, checked, stored and sent as this, so what is checked is what goes out.
 */
internal sealed interface Json {
    data object Null : Json

    data class Bool(val value: Boolean) : Json

    class Num(val value: Double) : Json {
        // Not a data class, which takes 0 and -0 as different.
        override fun equals(other: Any?) = other is Num && value == other.value

        override fun hashCode() = (value + 0.0).hashCode()
    }

    data class Text(val value: String) : Json

    data class Arr(val values: List<Json>) : Json

    /** Two are equal when they hold the same values, whatever the order. */
    data class Obj(val fields: Map<String, Json>) : Json {
        val keys get() = fields.keys

        /** With a field changed, or taken out when `value` is null. */
        fun with(key: String, value: Json?): Obj = Obj(LinkedHashMap(fields).apply { if (value == null) remove(key) else put(key, value) })
    }

    companion object {
        /** Reads JSON text, or null when it is not JSON, or is nested deeper than any answer or queue is. */
        fun read(text: String): Json? = Reader(text).document()

        fun number(value: Int): Json = Num(value.toDouble())

        fun list(values: Collection<String>): Json = Arr(values.map(::Text))
    }

    private class Reader(private val text: String) {
        private var at = 0

        /** What ends the reading of text that is not JSON. */
        private class NotJson : Exception() {
            override fun fillInStackTrace() = this
        }

        fun document(): Json? =
            try {
                value(0).also {
                    skipSpace()
                    if (at != text.length) throw NotJson()
                }
            } catch (_: NotJson) {
                null
            }

        private val next get() = if (at < text.length) text[at] else null

        private fun skipSpace() {
            while (at < text.length && text[at] in " \n\r\t") at += 1
        }

        private fun take(c: Char): Boolean {
            skipSpace()
            if (next != c) return false
            at += 1
            return true
        }

        private fun word(word: String, value: Json): Json {
            if (!text.startsWith(word, at)) throw NotJson()
            at += word.length
            return value
        }

        private fun value(depth: Int): Json {
            if (depth >= 64) throw NotJson()
            skipSpace()
            return when (next) {
                'n' -> word("null", Null)
                't' -> word("true", Bool(true))
                'f' -> word("false", Bool(false))
                '"' -> Text(string())
                '[' -> array(depth)
                '{' -> fields(depth)
                else -> Num(number())
            }
        }

        private fun array(depth: Int): Json {
            at += 1
            val values = ArrayList<Json>()
            if (take(']')) return Arr(values)
            while (true) {
                values += value(depth + 1)
                if (take(']')) return Arr(values)
                if (!take(',')) throw NotJson()
            }
        }

        private fun fields(depth: Int): Json {
            at += 1
            val fields = LinkedHashMap<String, Json>()
            if (take('}')) return Obj(fields)
            while (true) {
                skipSpace()
                if (next != '"') throw NotJson()
                val key = string()
                if (!take(':')) throw NotJson()
                fields[key] = value(depth + 1)
                if (take('}')) return Obj(fields)
                if (!take(',')) throw NotJson()
            }
        }

        private fun digits() {
            val start = at
            while (at < text.length && text[at] in '0'..'9') at += 1
            if (at == start) throw NotJson()
        }

        private fun number(): Double {
            val start = at
            if (next == '-') at += 1
            if (next == '0') at += 1 else digits()
            if (next == '.') {
                at += 1
                digits()
            }
            if (next == 'e' || next == 'E') {
                at += 1
                if (next == '+' || next == '-') at += 1
                digits()
            }
            return text.substring(start, at).toDouble()
        }

        private fun string(): String {
            at += 1
            val out = StringBuilder()
            while (true) {
                val c = next ?: throw NotJson()
                at += 1
                when {
                    c == '"' -> return out.toString()
                    c < ' ' -> throw NotJson()
                    c != '\\' -> out.append(c)
                    else -> {
                        val escape = next ?: throw NotJson()
                        at += 1
                        when (escape) {
                            '"', '\\', '/' -> out.append(escape)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000c')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                val hex = text.substring(at, minOf(at + 4, text.length))
                                if (hex.length < 4 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) throw NotJson()
                                at += 4
                                out.append(hex.toInt(16).toChar())
                            }
                            else -> throw NotJson()
                        }
                    }
                }
            }
        }
    }
}

internal val Json?.text: String? get() = (this as? Json.Text)?.value
internal val Json?.number: Double? get() = (this as? Json.Num)?.value
internal val Json?.bool: Boolean? get() = (this as? Json.Bool)?.value
internal val Json?.array: List<Json>? get() = (this as? Json.Arr)?.values
internal val Json?.obj: Json.Obj? get() = this as? Json.Obj

internal operator fun Json?.get(key: String): Json? = obj?.fields?.get(key)

/** The fields that have a value, in order. */
internal fun obj(vararg fields: Pair<String, Json?>): Json.Obj {
    val out = LinkedHashMap<String, Json>()
    for ((key, value) in fields) if (value != null) out[key] = value
    return Json.Obj(out)
}

internal val String?.json: Json? get() = this?.let(Json::Text)
internal val Boolean.json: Json get() = Json.Bool(this)

/** The value as JSON text. */
internal val Json.written: String get() = StringBuilder().also { write(this, it) }.toString()

private fun write(json: Json, out: StringBuilder) {
    when (json) {
        Json.Null -> out.append("null")
        is Json.Bool -> out.append(json.value)
        is Json.Num -> {
            val value = json.value
            when {
                value.isNaN() || value.isInfinite() -> out.append("null")
                value % 1.0 == 0.0 && value > -1e15 && value < 1e15 -> out.append(value.toLong())
                else -> out.append(value)
            }
        }
        is Json.Text -> write(json.value, out)
        is Json.Arr -> {
            out.append('[')
            json.values.forEachIndexed { i, value ->
                if (i > 0) out.append(',')
                write(value, out)
            }
            out.append(']')
        }
        is Json.Obj -> {
            out.append('{')
            json.fields.entries.forEachIndexed { i, (key, value) ->
                if (i > 0) out.append(',')
                write(key, out)
                out.append(':')
                write(value, out)
            }
            out.append('}')
        }
    }
}

/** Whether the character is half a pair of surrogates alone, which is not text, and which UTF-8 has no way to write. */
private fun String.isHalfPair(i: Int): Boolean =
    this[i].isHighSurrogate() && getOrNull(i + 1)?.isLowSurrogate() != true || this[i].isLowSurrogate() && getOrNull(i - 1)?.isHighSurrogate() != true

/** False when the text holds half a pair of surrogates, as when an emoji is cut in two. */
internal val String.isWellFormed: Boolean get() = indices.none(::isHalfPair)

private fun write(text: String, out: StringBuilder) {
    out.append('"')
    text.forEachIndexed { i, c ->
        when {
            c == '"' -> out.append("\\\"")
            c == '\\' -> out.append("\\\\")
            c == '\n' -> out.append("\\n")
            c == '\r' -> out.append("\\r")
            c == '\t' -> out.append("\\t")
            c < ' ' || text.isHalfPair(i) -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            else -> out.append(c)
        }
    }
    out.append('"')
}
