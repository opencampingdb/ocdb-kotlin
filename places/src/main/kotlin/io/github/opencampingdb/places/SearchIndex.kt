package io.github.opencampingdb.places

import android.database.Cursor
import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.io.StringReader
import java.text.Normalizer
import java.util.Locale

/**
 * The words to search places by, held in memory for one release.
 *
 * The JavaScript and Swift packages rank with the same rules, so an app finds
 * the same places on every platform. Keep the three in step.
 */
internal class SearchIndex private constructor(private val entries: List<Entry>, private val words: ByteArray) {
    /**
     * One place's words are those of `words` from [name] up to [end]: its
     * name's, then its Label's from [label], then from [other] its kind's
     * label, suburb, nearest town and state. Each word has a space before it.
     */
    private class Entry(
        val row: Long,
        val id: String,
        val kind: String,
        val group: String,
        val lat: Double,
        val lon: Double,
        val name: Int,
        val label: Int,
        val other: Int,
        val end: Int,
    )

    class Found(val row: Long, val distanceKm: Double?)

    private class Match(val rank: Int, val distanceKm: Double?, val entry: Entry)

    /**
     * Every place all the words lead to, best first.
     *
     * Each word must start a word of the place. The order is: the whole name,
     * a name that starts with the text, a name with every word, a Label with
     * every word, then the rest. Within each, the nearest to `near` comes
     * first, or without one, by the words of the name.
     */
    fun search(text: String, near: Location?, kinds: Set<Kind>?, groups: Set<PlaceGroup>?): List<Found> {
        val folded = Words().apply { fold(text) }.toByteArray()
        val wanted = folded.decodeToString().split(' ').drop(1).distinct().map { it.encodeToByteArray() }
        if (wanted.isEmpty()) return emptyList()
        val wantedKinds = kinds?.mapTo(HashSet()) { it.value }
        val wantedGroups = groups?.mapTo(HashSet()) { it.value }
        val found = ArrayList<Match>()
        for (entry in entries) {
            if (wantedKinds != null && entry.kind !in wantedKinds || wantedGroups != null && entry.group !in wantedGroups) continue
            val rank = rank(entry, wanted, folded) ?: continue
            found += Match(rank, near?.let { Geometry.distanceKm(it.lat, it.lon, entry.lat, entry.lon) }, entry)
        }
        found.sortWith { a, b ->
            var order = a.rank.compareTo(b.rank)
            if (order == 0 && a.distanceKm != null && b.distanceKm != null) order = a.distanceKm.compareTo(b.distanceKm)
            if (order == 0) order = compareWords(a.entry, b.entry)
            if (order == 0) a.entry.id.compareTo(b.entry.id) else order
        }
        return found.map { Found(it.entry.row, it.distanceKm) }
    }

    private fun rank(entry: Entry, wanted: List<ByteArray>, text: ByteArray): Int? {
        fun hasAll(from: Int, to: Int) = wanted.all { startsAWord(it, from, to) }
        if (!hasAll(entry.name, entry.end)) return null
        if (!hasAll(entry.name, entry.label)) return if (hasAll(entry.label, entry.other)) 3 else 4
        val length = entry.label - entry.name
        if (length < text.size || !text.indices.all { words[entry.name + it] == text[it] }) return 2
        return if (length == text.size) 0 else 1
    }

    private fun startsAWord(word: ByteArray, from: Int, to: Int): Boolean {
        for (start in from until to - word.size) {
            if (words[start] != SPACE) continue
            var i = 0
            while (i < word.size && words[start + 1 + i] == word[i]) i += 1
            if (i == word.size) return true
        }
        return false
    }

    /** By the bytes of the words, which is by code point. */
    private fun compareWords(a: Entry, b: Entry): Int {
        for (i in 0 until minOf(a.end - a.name, b.end - b.name)) {
            val order = (words[a.name + i].toInt() and 0xff).compareTo(words[b.name + i].toInt() and 0xff)
            if (order != 0) return order
        }
        return (a.end - a.name).compareTo(b.end - b.name)
    }

    /** Words as UTF-8, each after a space. */
    private class Words {
        private var bytes = ByteArray(64)
        var size = 0
            private set

        fun toByteArray() = bytes.copyOf(size)

        fun add(byte: Int) {
            if (size == bytes.size) bytes = bytes.copyOf(size * 2)
            bytes[size++] = byte.toByte()
        }

        fun add(other: ByteArray) = other.forEach { add(it.toInt()) }

        /**
         * Adds the words of a text: lower case, without accents or
         * apostrophes, and "Mt" as "mount" and "BIG4" as "big 4", which signs and maps write both ways.
         */
        fun fold(text: String) {
            var start = -1
            fun end() {
                fun isWord(word: ByteArray) = size - start == word.size && word.indices.all { bytes[start + it] == word[it] }
                if (start >= 0 && isWord(MT)) {
                    size = start
                    add(MOUNT)
                } else if (start >= 0 && isWord(BIG4)) {
                    size -= 1
                    add(SPACE.toInt())
                    add('4'.code)
                }
                start = -1
            }
            fun begin() {
                if (start >= 0) return
                add(SPACE.toInt())
                start = size
            }
            if (text.all { it.code < 0x80 }) {
                for (letter in text) {
                    when (letter) {
                        in '0'..'9', in 'a'..'z' -> { begin(); add(letter.code) }
                        in 'A'..'Z' -> { begin(); add(letter.code + 0x20) }
                        '\'', '`' -> { }
                        else -> end()
                    }
                }
            } else {
                val plain = Normalizer.normalize(text.filter { it !in APOSTROPHES }, Normalizer.Form.NFKD).lowercase(Locale.ROOT)
                    // Whether a sigma ends its word is read in another way on each platform.
                    .replace('\u03c2', '\u03c3')
                var i = 0
                while (i < plain.length) {
                    val point = plain.codePointAt(i)
                    val length = Character.charCount(point)
                    when (Character.getType(point).toByte()) {
                        Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER, Character.MODIFIER_LETTER, Character.OTHER_LETTER,
                        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER,
                        -> { begin(); add(plain.substring(i, i + length).encodeToByteArray()) }
                        Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> { }
                        else -> end()
                    }
                    i += length
                }
            }
            end()
        }
    }

    /** The texts of a record that places are searched by, besides the name. */
    private class Texts {
        var label: String? = null
        var suburb: String? = null
        var town: String? = null
        var state: String? = null

        /** Reads only what is wanted, which is far quicker than the whole record. False when it is not JSON. */
        fun read(record: String): Boolean =
            try {
                JsonReader(StringReader(record)).use { json ->
                    json.fields { name ->
                        when (name) {
                            "label" -> json.fields { if (it == "text") label = json.text() else json.skipValue() }
                            "facts" -> json.fields { fact ->
                                when (fact) {
                                    "address" -> json.fields { part ->
                                        when (part) {
                                            "suburb" -> suburb = json.text()
                                            "state" -> state = json.text()
                                            else -> json.skipValue()
                                        }
                                    }
                                    "locality" -> json.fields { if (it == "name") town = json.text() else json.skipValue() }
                                    else -> json.skipValue()
                                }
                            }
                            else -> json.skipValue()
                        }
                    }
                }
                true
            } catch (_: IOException) {
                false
            } catch (_: IllegalStateException) {
                false
            } catch (_: NumberFormatException) {
                // For `\u` and four letters that are not hex digits.
                false
            }

        /** Calls `read` at the value of each field, or passes over what is not an object. */
        private inline fun JsonReader.fields(read: (String) -> Unit) {
            if (peek() != JsonToken.BEGIN_OBJECT) return skipValue()
            beginObject()
            while (hasNext()) read(nextName())
            endObject()
        }

        private fun JsonReader.text(): String? = if (peek() == JsonToken.STRING) nextString() else null.also { skipValue() }
    }

    /** Takes the places one row at a time: the rowid, the columns of [COLUMNS], then the record. */
    class Builder {
        private val entries = ArrayList<Entry>()
        private val words = Words()
        private val kinds = HashMap<String, Pair<String, ByteArray>>()
        private val groups = HashMap<String, String>()

        fun add(row: Cursor) {
            val kind = row.textOrNull(2) ?: return
            val group = row.textOrNull(3) ?: return
            val texts = Texts()
            if (!texts.read(row.textOrNull(7) ?: return)) return
            // One copy of each kind and group for all the places of it.
            val (kindValue, kindWords) = kinds.getOrPut(kind) { kind to Words().apply { fold(Kind(kind).label) }.toByteArray() }
            val name = words.size
            row.textOrNull(6)?.let(words::fold)
            val label = words.size
            texts.label?.let(words::fold)
            val other = words.size
            words.add(kindWords)
            for (text in listOf(texts.suburb, texts.town, texts.state)) text?.let(words::fold)
            entries += Entry(
                row.getLong(0), row.textOrNull(1) ?: return, kindValue, groups.getOrPut(group) { group }, row.doubleOrNull(4) ?: return, row.doubleOrNull(5) ?: return,
                name, label, other, words.size,
            )
        }

        fun build() = SearchIndex(entries.apply { trimToSize() }, words.toByteArray())
    }

    companion object {
        /** Without any so long that Android could not read its row, which would stop the search of every other place. */
        val COLUMNS = listOf("id", "kind", "\"group\"", "lat", "lon", "name").joinToString { "CASE WHEN length($it) <= 10000 THEN $it END" }
        private const val SPACE = ' '.code.toByte()
        private val MT = "mt".encodeToByteArray()
        private val BIG4 = "big4".encodeToByteArray()
        private val MOUNT = "mount".encodeToByteArray()

        /** What people type and sign writers paint for an apostrophe. */
        private const val APOSTROPHES = "'`\u00b4\u2018\u2019\u02bb\u02bc\u2032"
    }
}
