package io.github.opencampingdb.places

import android.database.Cursor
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

    /** A place found, `isOver` when it is of the index laid over this one. */
    class Found(val row: Long, val id: String, val distanceKm: Double?, val isOver: Boolean)

    private class Match(val rank: Int, val distanceKm: Double?, val entry: Entry, val index: SearchIndex)

    /**
     * Every place all the words lead to, best first.
     *
     * Each word must start a word of the place. The order is: the whole name,
     * a name that starts with the text, a name with every word, a Label with
     * every word, then the rest. Within each, the nearest to `near` comes
     * first, or without one, by the words of the name.
     *
     * @param over More places to search, ranked among these.
     * @param without The rows of the places of this index to leave out.
     */
    fun search(
        text: String,
        near: Location? = null,
        bounds: Bounds? = null,
        kinds: Set<Kind>? = null,
        groups: Set<PlaceGroup>? = null,
        over: SearchIndex? = null,
        without: Set<Long> = emptySet(),
    ): List<Found> {
        val folded = Words().apply { fold(text) }.toByteArray()
        val wanted = folded.decodeToString().split(' ').drop(1).distinct().map { it.encodeToByteArray() }
        if (wanted.isEmpty()) return emptyList()
        val wantedKinds = kinds?.mapTo(HashSet()) { it.value }
        val wantedGroups = groups?.mapTo(HashSet()) { it.value }
        val found = ArrayList<Match>()
        for (index in listOfNotNull(this, over)) for (entry in index.entries) {
            if (index === this && entry.row in without) continue
            if (wantedKinds != null && entry.kind !in wantedKinds || wantedGroups != null && entry.group !in wantedGroups) continue
            if (bounds != null && !bounds.contains(entry.lat, entry.lon)) continue
            val rank = index.rank(entry, wanted, folded) ?: continue
            found += Match(rank, near?.let { Geometry.distanceKm(it.lat, it.lon, entry.lat, entry.lon) }, entry, index)
        }
        found.sortWith { a, b ->
            var order = a.rank.compareTo(b.rank)
            if (order == 0 && a.distanceKm != null && b.distanceKm != null) order = a.distanceKm.compareTo(b.distanceKm)
            if (order == 0) order = compareWords(a, b)
            if (order == 0) a.entry.id.compareTo(b.entry.id) else order
        }
        return found.map { Found(it.entry.row, it.entry.id, it.distanceKm, it.index !== this) }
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
    private fun compareWords(a: Match, b: Match): Int {
        val (one, other) = a.entry to b.entry
        for (i in 0 until minOf(one.end - one.name, other.end - other.name)) {
            val order = (a.index.words[one.name + i].toInt() and 0xff).compareTo(b.index.words[other.name + i].toInt() and 0xff)
            if (order != 0) return order
        }
        return (one.end - one.name).compareTo(other.end - other.name)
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
            readJson(record) {
                fields { name ->
                    when (name) {
                        "label" -> fields { if (it == "text") label = text() else skipValue() }
                        "facts" -> fields { fact ->
                            when (fact) {
                                "address" -> fields { part ->
                                    when (part) {
                                        "suburb" -> suburb = text()
                                        "state" -> state = text()
                                        else -> skipValue()
                                    }
                                }
                                "locality" -> fields { if (it == "name") town = text() else skipValue() }
                                else -> skipValue()
                            }
                        }
                        else -> skipValue()
                    }
                }
            }
    }

    /** Takes the places one row at a time: the rowid, the columns of [COLUMNS], then the record. */
    class Builder {
        private val entries = ArrayList<Entry>()
        private val words = Words()
        private val kinds = HashMap<String, Pair<String, ByteArray>>()
        private val groups = HashMap<String, String>()

        fun add(row: Cursor) =
            add(row.getLong(0), row.textOrNull(1), row.textOrNull(2), row.textOrNull(3), row.doubleOrNull(4), row.doubleOrNull(5), row.textOrNull(6), row.textOrNull(7))

        fun add(row: PlaceRow) = add(row.row, row.id, row.kind, row.group, row.lat, row.lon, row.name, row.text)

        private fun add(row: Long, id: String?, kind: String?, group: String?, lat: Double?, lon: Double?, nameText: String?, record: String?) {
            if (id == null || kind == null || group == null || lat == null || lon == null) return
            val texts = Texts()
            if (!texts.read(record ?: return)) return
            // One copy of each kind and group for all the places of it.
            val (kindValue, kindWords) = kinds.getOrPut(kind) { kind to Words().apply { fold(Kind(kind).label) }.toByteArray() }
            val name = words.size
            nameText?.let(words::fold)
            val label = words.size
            texts.label?.let(words::fold)
            val other = words.size
            words.add(kindWords)
            for (text in listOf(texts.suburb, texts.town, texts.state)) text?.let(words::fold)
            entries += Entry(
                row, id, kindValue, groups.getOrPut(group) { group }, lat, lon, name, label, other, words.size,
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
