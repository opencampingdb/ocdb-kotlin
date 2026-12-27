package io.github.opencampingdb.places

import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.io.StringReader

/** Calls `read` at the value of each field, or passes over what is not an object. */
internal inline fun JsonReader.fields(read: (String) -> Unit) {
    if (peek() != JsonToken.BEGIN_OBJECT) return skipValue()
    beginObject()
    while (hasNext()) read(nextName())
    endObject()
}

/** The text at the reader, or null when it holds something else, which is passed over. */
internal fun JsonReader.text(): String? = if (peek() == JsonToken.STRING) nextString() else null.also { skipValue() }

/** Runs `read` on the text. False when it is not JSON. */
internal inline fun readJson(text: String, read: JsonReader.() -> Unit): Boolean =
    try {
        JsonReader(StringReader(text)).use {
            it.read()
            it.peek() == JsonToken.END_DOCUMENT
        }
    } catch (_: IOException) {
        false
    } catch (_: IllegalStateException) {
        false
    } catch (_: NumberFormatException) {
        // For `\u` and four letters that are not hex digits.
        false
    }

/** What filters, maps and counts need of a record. Reading only this is far quicker than the whole of it. */
internal class PlaceRecord private constructor() {
    /** The Label's text, and what it comes from. */
    var label: Pair<String, String>? = null
        private set
    var entry: String? = null
        private set
    var statusSource: String? = null
        private set

    /**
     * The facts that have a value: a Boolean, a [Near], a text for those a
     * filter reads the text of, and [OTHER] for anything else.
     */
    val facts: Map<String, Any> get() = known
    private val known = HashMap<String, Any>()

    /** What a place is near. */
    class Near(val distanceM: Double?, val type: String?)

    private fun JsonReader.readLabel() {
        var text: String? = null
        var from: String? = null
        fields {
            when (it) {
                "text" -> text = text()
                "from" -> from = text()
                else -> skipValue()
            }
        }
        label = Pair(text ?: return, from ?: return)
    }

    private fun JsonReader.readFact(name: String) {
        when (peek()) {
            JsonToken.NULL -> skipValue()
            JsonToken.BOOLEAN -> known[name] = nextBoolean()
            JsonToken.STRING ->
                when (name) {
                    "entry" -> {
                        entry = nextString()
                        known[name] = OTHER
                    }
                    in TEXTS -> known[name] = nextString()
                    else -> readOther(name)
                }
            JsonToken.BEGIN_OBJECT -> if (name.startsWith("nearest_")) known[name] = readNear() else readOther(name)
            else -> readOther(name)
        }
    }

    private fun JsonReader.readOther(name: String) {
        known[name] = OTHER
        skipValue()
    }

    private fun JsonReader.readNear(): Near {
        var distance: Double? = null
        var type: String? = null
        fields {
            when {
                it == "distance_m" && peek() == JsonToken.NUMBER -> distance = nextDouble()
                it == "type" -> type = text()
                else -> skipValue()
            }
        }
        return Near(distance, type)
    }

    companion object {
        private val OTHER = Any()

        /** The facts whose text a filter reads. */
        private val TEXTS = setOf("fee", "pets", "pets_months", "tents", "camper_trailers", "caravans", "motorhomes", "big_rigs", "access", "max_stay")

        /** Null for a record that is not JSON, which no release should hold. */
        fun read(record: String): PlaceRecord? {
            val out = PlaceRecord()
            val isJson =
                readJson(record) {
                    fields { name ->
                        when (name) {
                            "label" -> with(out) { readLabel() }
                            "facts" -> fields { fact -> with(out) { readFact(fact) } }
                            "fact_sources" -> fields { if (it == "status") out.statusSource = text() else skipValue() }
                            else -> skipValue()
                        }
                    }
                }
            return out.takeIf { isJson }
        }
    }
}
