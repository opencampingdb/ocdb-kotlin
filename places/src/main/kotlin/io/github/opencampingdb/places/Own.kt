package io.github.opencampingdb.places

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * A place of the app's own, laid beside the release's: see [Places.setOwn].
 *
 * Facts and fields hold what JSON can: null, a Boolean, a number, a String, a List, or a Map with String keys.
 */
public class OwnPlace(
    /** 1 to 200 letters, digits or signs, with no spaces, such as `local_1`. Never reuse one. */
    public val id: String,
    public val kind: Kind,
    public val location: Location,
    public val name: String? = null,
    /** The facts, by their names in the release, such as `mapOf("drinking_water" to true)`. */
    public val facts: Map<String, Any?> = emptyMap(),
    /**
     * Any other field of a place's record, by its name in the release, such as `description`, `status` or `state`.
     * A [kind] this package does not know needs a `group` here.
     */
    public val fields: Map<String, Any?> = emptyMap(),
) {
    private val values get() = listOf(id, kind, location, name, facts, fields)

    override fun equals(other: Any?): Boolean = other is OwnPlace && values == other.values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String = describe("OwnPlace", listOf("id", "kind", "location", "name", "facts", "fields"), values)
}

/** A change of the app's own to one place, of the release or its own: see [Places.setOwn]. */
public class PlaceEdit(
    /** The place's id. One it had before a merge will do, and so will one that [OwnData.links] leads to it. */
    public val id: String,
    /**
     * The fields of the place's record to change, by their names in the release.
     *
     * `facts`, `fact_sources` and `fact_dates` change only the entries they name. Any other field is replaced whole.
     * `null` takes a fact or a field off. A changed fact, `name`, `location`, `status` or `description` gets the
     * source `feedback` and no date, unless `fact_sources` and `fact_dates` say otherwise. A `kind` this package does
     * not know needs a `group` too.
     */
    public val changes: Map<String, Any?> = emptyMap(),
    /** True leaves the place out of every read, `get` included, as if there were no such place. Null says nothing. */
    public val isHidden: Boolean? = null,
) {
    private val values get() = listOf(id, changes, isHidden)

    override fun equals(other: Any?): Boolean = other is PlaceEdit && values == other.values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String = describe("PlaceEdit", listOf("id", "changes", "isHidden"), values)
}

/**
 * What an app lays over the release. The app keeps it, as the package holds it only in memory: see [Places.setOwn].
 *
 * As JSON it is what the JavaScript and Swift packages take: `{"places": [{"id", "kind", "location", ...}],
 * "edits": [{"id", "hidden", "changes"}], "links": {}}`, with any part left out.
 */
public class OwnData(
    /** Places the release does not have. One is left out once the release has its id, or the id [links] gives for it. */
    public val places: List<OwnPlace> = emptyList(),
    /** Changes, in order: of two to the same field the later counts. One to a place there is not is kept, as a later release may have it. */
    public val edits: List<PlaceEdit> = emptyList(),
    /** The ids that other ids now stand for, such as `mapOf("local_1" to "ocdb_...")` once a place the app sent has its id. */
    public val links: Map<String, String> = emptyMap(),
) {
    /**
     * The data as JSON, for the app to keep.
     *
     * @throws IllegalArgumentException when it holds something JSON cannot.
     */
    public fun toJson(): String {
        val out = JSONObject()
        fun list(name: String, items: List<JSONObject>) {
            if (items.isNotEmpty()) out.put(name, JSONArray(items))
        }
        list(
            "places",
            places.mapIndexed { i, place ->
                val fields = json(place.fields, "places[$i]") as JSONObject
                fields.put("id", place.id).put("kind", place.kind.value).put("location", place.location.json()).putOpt("name", place.name)
                if (place.facts.isNotEmpty()) fields.put("facts", json(place.facts, "places[$i].facts"))
                fields
            },
        )
        list(
            "edits",
            edits.mapIndexed { i, edit ->
                val fields = JSONObject().put("id", edit.id).putOpt("hidden", edit.isHidden)
                if (edit.changes.isNotEmpty()) fields.put("changes", json(edit.changes, "edits[$i].changes"))
                fields
            },
        )
        if (links.isNotEmpty()) out.put("links", json(links, "links"))
        return out.toString()
    }

    private val values get() = listOf(places, edits, links)

    override fun equals(other: Any?): Boolean = other is OwnData && values == other.values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String = describe("OwnData", listOf("places", "edits", "links"), values)

    public companion object {
        /**
         * Reads what [toJson] wrote, or an app wrote in JavaScript or Swift.
         *
         * @throws IllegalArgumentException when the text is not that, or has a name in it that is no part of own data.
         */
        @JvmStatic
        public fun fromJson(json: String): OwnData {
            val all =
                try {
                    jsonObject(json)
                } catch (error: JsonError) {
                    throw IllegalArgumentException("own data: ${error.message}")
                }
            all.allow("own data", "places", "edits", "links")
            fun items(name: String): List<JSONObject> {
                if (all.isNull(name)) return emptyList()
                val items = all.opt(name) as? JSONArray ?: throw IllegalArgumentException("own data: $name must be an array")
                return List(items.length()) { items.opt(it) as? JSONObject ?: throw IllegalArgumentException("own data: $name[$it] must be an object") }
            }
            val places = items("places").mapIndexed { i, item ->
                val at = "own data: places[$i]"
                val point = item.optJSONObject("location")
                val location = Location(requireNotNull(point?.known("lat", ::double)) { "$at.location must have a lat" }, requireNotNull(point.known("lon", ::double)) { "$at.location must have a lon" })
                val name = if (item.isNull("name")) null else item.string("name", at)
                val others = item.keys().asSequence().filter { it !in OWN_FIELDS }.associateWith { plain(item.get(it), "$at.$it") }
                OwnPlace(item.string("id", at), Kind(item.string("kind", at)), location, name, item.entries("facts", at), others)
            }
            val edits = items("edits").mapIndexed { i, item ->
                val at = "own data: edits[$i]"
                item.allow(at, "id", "hidden", "changes")
                require(!item.has("hidden") || item.get("hidden") is Boolean) { "$at.hidden must be true or false" }
                PlaceEdit(item.string("id", at), item.entries("changes", at), item.opt("hidden") as? Boolean)
            }
            val links = if (all.isNull("links")) emptyMap() else requireNotNull(all.known("links") { map(it, ::text) }) { "own data: links must hold an id for each id" }
            return OwnData(places, edits, links)
        }

        private fun JSONObject.allow(at: String, vararg names: String) {
            for (name in keys()) require(name in names) { "$at: $name is not a part of it" }
        }

        private fun JSONObject.string(name: String, at: String) = requireNotNull(known(name, ::text)) { "$at.$name must be a text" }

        private fun JSONObject.entries(name: String, at: String): Map<String, Any?> {
            if (!has(name)) return emptyMap()
            val entries = requireNotNull(optJSONObject(name)) { "$at.$name must be an object" }
            return entries.keys().asSequence().associateWith { plain(entries.get(it), "$at.$name") }
        }
    }
}

/** The fields of an own place that have a place of their own. */
private val OWN_FIELDS = setOf("id", "kind", "location", "name", "facts")

/** Levels of lists and maps in a field: more than any record has, and few enough for every reader of JSON. */
private const val DEEPEST = 64

private fun Location.json() = JSONObject().put("lat", requireFinite(lat, "location")).put("lon", requireFinite(lon, "location"))

private fun requireFinite(number: Double, at: String): Double = number.also { require(it.isFinite()) { "$at holds a number JSON cannot" } }

/** A value the app gave as `org.json` has it: a copy, so a later change to what the app gave changes nothing here. */
private fun json(value: Any?, at: String, left: Int = DEEPEST + 1): Any {
    if (value is Map<*, *> || value is List<*>) require(left > 0) { "$at holds lists or maps more than $DEEPEST deep" }
    return when (value) {
        null -> JSONObject.NULL
        is Boolean, is String, is Int, is Long -> value
        // Whole, or SQLite and other readers would take it for a decimal number.
        is Number -> requireFinite(value.toString().toDoubleOrNull() ?: value.toDouble(), at).let { if (it % 1.0 == 0.0 && it in -9e18..9e18) it.toLong() else it }
        is Map<*, *> -> JSONObject().also { out ->
            for ((key, item) in value) out.put(key as? String ?: throw IllegalArgumentException("$at has a key that is not a text"), json(item, at, left - 1))
        }
        is List<*> -> JSONArray().also { out -> for (item in value) out.put(json(item, at, left - 1)) }
        else -> throw IllegalArgumentException("$at holds a ${value.javaClass.name}, which is not a JSON value")
    }
}

/** A value `org.json` read as an app gives it. */
private fun plain(value: Any, at: String, left: Int = DEEPEST): Any? =
    when (value) {
        JSONObject.NULL -> null
        is JSONObject -> {
            require(left > 0) { "$at holds arrays or objects more than $DEEPEST deep" }
            value.keys().asSequence().associateWith { plain(value.get(it), at, left - 1) }
        }
        is JSONArray -> {
            require(left > 0) { "$at holds arrays or objects more than $DEEPEST deep" }
            List(value.length()) { plain(value.get(it), at, left - 1) }
        }
        else -> value
    }

/**
 * Own data once checked: a copy, so a later change to what the app gave changes nothing here.
 *
 * The JavaScript and Swift packages lay it by the same rules. Keep the three in step.
 *
 * @throws IllegalArgumentException naming what is not right.
 */
internal class CheckedOwn(own: OwnData) {
    class Edit(val id: String, val isHidden: Boolean?, val changes: JSONObject)

    /** By id, as the changes that make each from a blank record. */
    val places = LinkedHashMap<String, JSONObject>()
    val edits: List<Edit>
    val links: Map<String, String> = LinkedHashMap(own.links)

    /** When it was laid, for the `updated` of places given without one. */
    val at: String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    val isEmpty get() = places.isEmpty() && edits.isEmpty() && links.isEmpty()

    init {
        own.places.forEachIndexed { i, place ->
            val at = "setOwn: places[$i]"
            require(place.id.length in 1..200 && place.id.all { it in '!'..'~' }) { "$at.id must be 1 to 200 letters, digits or signs with no spaces" }
            for (name in OWN_FIELDS) require(name !in place.fields) { "$at.fields must not hold $name, which has a place of its own" }
            val changes = json(place.fields, at) as JSONObject
            changes.put("kind", place.kind.value).put("location", place.location.json()).putOpt("name", place.name).put("facts", json(place.facts, at))
            places[place.id] = checked(changes, at)
        }
        edits = own.edits.mapIndexed { i, edit -> Edit(edit.id, edit.isHidden, checked(json(edit.changes, "setOwn: edits[$i].changes") as JSONObject, "setOwn: edits[$i].changes")) }
    }

    /** Checks what every record must hold, and fills in the group of a new kind. */
    private fun checked(changes: JSONObject, at: String): JSONObject {
        require(!changes.has("id")) { "$at.id cannot be changed" }
        for (name in listOf("kind", "group", "status", "updated")) require(!changes.has(name) || !(changes.get(name) as? String).isNullOrEmpty()) { "$at.$name must be a text" }
        for (name in listOf("name", "state", "standing")) require(changes.isNull(name) || changes.get(name) is String) { "$at.$name must be a text or null" }
        for (name in PARTS) {
            require(!changes.has(name) || changes.get(name) is JSONObject) { "$at.$name must be an object" }
            if (name != "facts") changes.part(name).run { for (key in keys()) require(isNull(key) || get(key) is String) { "$at.$name must hold texts" } }
        }
        if (changes.has("location")) {
            val point = changes.part("location")
            require((point.known("lat", ::double) ?: Double.NaN) in -90.0..90.0 && (point.known("lon", ::double) ?: Double.NaN) in -180.0..180.0) {
                "$at.location must have a lat between -90 and 90 and a lon between -180 and 180"
            }
        }
        if (changes.has("kind") && !changes.has("group")) {
            val kind = changes.getString("kind")
            val group = requireNotNull(knownKinds[kind]) { "$at must have a group, as this package does not know the kind $kind" }.second
            changes.put("group", group.value)
        }
        return changes
    }

    companion object {
        val NONE = CheckedOwn(OwnData())
    }
}

/** The fields a change is laid into, rather than replacing whole. */
private val PARTS = listOf("facts", "fact_sources", "fact_dates")

/** The fields outside `facts` that `fact_sources` can name. */
private val SOURCED = setOf("name", "location", "status", "description")

/** The fields every record has, null where there is nothing. */
private val NULLABLE = setOf("name", "osm", "rating")

/** The object a field holds, or an empty one. */
private fun JSONObject.part(name: String): JSONObject = optJSONObject(name) ?: JSONObject()

/** A copy that may be changed. What it holds is shared, and is not. */
private fun JSONObject.copy() = JSONObject().also { for (name in keys()) it.put(name, get(name)) }

/** A record as JSON, or null when it lacks what [Place] cannot do without. */
private fun fieldsOfPlace(record: String): JSONObject? =
    try {
        jsonObject(record).takeIf { json ->
            val location = json.part("location")
            listOf("id", "kind", "group", "status", "updated").all { json.opt(it) is String } && json.opt("facts") is JSONObject &&
                location.known("lat", ::double) != null && location.known("lon", ::double) != null
        }
    } catch (_: JsonError) {
        null
    }

/** A place's record while changes are laid over it. */
private class Draft(
    val fields: JSONObject,
    /** The state the filters read, which most releases have beside the record and not in it. */
    val state: String?,
) {
    fun changedBy(changes: JSONObject): Draft {
        val out = fields.copy()
        var state = state
        val facts = fields.part("facts").copy()
        val sources = fields.part("fact_sources").copy()
        val dates = fields.part("fact_dates").copy()
        val rules = fields.part("fact_rules").copy()

        // What said where the old value came from does not hold for the new one.
        fun from(name: String, isTaken: Boolean) {
            if (isTaken) sources.remove(name) else sources.put(name, "feedback")
            dates.remove(name)
            rules.remove(name)
        }
        fun lay(entries: JSONObject, into: JSONObject) {
            for (name in entries.keys()) if (entries.isNull(name)) into.remove(name) else into.put(name, entries.get(name))
        }
        for (name in changes.keys()) {
            if (name in PARTS) continue
            val isTaken = changes.isNull(name)
            if (isTaken && name !in NULLABLE) out.remove(name) else out.put(name, changes.get(name))
            if (name == "state") state = changes.opt(name) as? String
            if (name in SOURCED) from(name, isTaken)
        }
        changes.part("facts").let { given ->
            lay(given, facts)
            for (name in given.keys()) from(name, given.isNull(name))
        }
        lay(changes.part("fact_sources"), sources)
        lay(changes.part("fact_dates"), dates)
        out.put("facts", facts).put("fact_sources", sources)
        if (out.has("fact_dates") || dates.length() > 0) out.put("fact_dates", dates)
        if (!changes.has("fact_rules") && (out.has("fact_rules") || rules.length() > 0)) out.put("fact_rules", rules)
        return Draft(out, state)
    }

    fun row(): PlaceRow {
        fun text(name: String) = fields.opt(name) as? String
        val location = fields.part("location")
        return PlaceRow(
            0, text("id"), text("kind"), text("group"), location.known("lat", ::double), location.known("lon", ::double),
            text("name"), text("status"), text("standing"), state, fields.toString(),
        )
    }
}

/**
 * Own data laid over one release: the release's places to leave out, and the places to read beside the others.
 *
 * @throws PlacesException when what it touches of the release cannot be read.
 */
internal class Laid(val own: CheckedOwn, release: SQLiteDatabase) {
    /** The places of the release that are hidden or changed, by id, and by their rows. */
    val replaced: Set<String>
    val replacedRows: Set<Long>

    /** The app's own places and the changed ones, by id. */
    val places: Map<String, PlaceRow>
    private val hidden = HashSet<String>()

    /** Where ids lead that the release does not know. */
    private val leads = HashMap<String, String>()

    /** [places] from south to north, to find those in a box quickly. */
    private val northward: List<PlaceRow>

    init {
        val asked = if (own.isEmpty) emptySet() else own.places.keys + own.edits.map { it.id } + own.links.keys + own.links.values
        /** For each id asked for that was merged, the id of the place it became. */
        val merged = HashMap<String, String>()
        /** The rows of the release's places with the ids asked for or merged into. */
        val known = HashMap<String, Long>()
        for (some in asked.chunked(PAGE)) {
            release.query("SELECT m.id, m.merged_into FROM merged m JOIN places p ON p.id = m.merged_into WHERE ${among("m.id", some)}", some) {
                val id = it.textOrNull(0)
                val into = it.textOrNull(1)
                if (id != null && into != null) merged[id] = into
            }
        }
        for (some in (asked + merged.values).chunked(PAGE)) {
            release.query("SELECT id, rowid FROM places WHERE ${among("id", some)}", some) { row -> row.textOrNull(0)?.let { known[it] = row.getLong(1) } }
        }

        /**
         * The id of the place an id leads to, hidden or not. A place of the release comes first, then what a link leads
         * to, then an own place: the last on the way, or the first by id of a ring.
         */
        fun lead(id: String, throughMerges: Boolean = true): String? {
            val way = LinkedHashSet<String>()
            var next: String? = id
            while (next != null && next !in way) {
                if (next in known) return next
                merged[next]?.let { return if (throughMerges) it else null }
                way += next
                next = own.links[next]
            }
            val ring = if (next == null) emptyList() else way.dropWhile { it != next }.filter { it in own.places }
            return ring.minOrNull() ?: way.lastOrNull { it in own.places }
        }

        val changes = HashMap<String, ArrayList<JSONObject>>()
        for (edit in own.edits) {
            // Hiding a place says nothing about the one it was merged into.
            if (edit.isHidden != null) lead(edit.id, throughMerges = false)?.let { if (edit.isHidden) hidden += it else hidden -= it }
            if (edit.changes.length() > 0) lead(edit.id)?.let { changes.getOrPut(it, ::ArrayList) += edit.changes }
        }
        val rows = HashMap<String, PlaceRow>()
        for ((id, given) in own.places) {
            if (id in known || id in hidden || lead(id) != id) continue
            val blank = JSONObject().put("id", id).put("name", JSONObject.NULL).put("osm", JSONObject.NULL).put("status", "open").put("rating", JSONObject.NULL).put("updated", own.at)
            rows[id] = changes[id].orEmpty().fold(Draft(blank, null).changedBy(given), Draft::changedBy).row()
        }
        // Records are slow to read, so only those that change are, a few at a time.
        for (some in changes.keys.filter { it in known && it !in hidden }.chunked(PAGE)) {
            release.query("SELECT id, state, $RECORD FROM places WHERE ${among("id", some)}", some) { row ->
                val id = row.getString(0)
                // One the package cannot read is left as it is.
                val fields = row.textOrNull(2)?.let(::fieldsOfPlace)
                if (fields != null) rows[id] = changes.getValue(id).fold(Draft(fields, fields.opt("state") as? String ?: row.textOrNull(1)), Draft::changedBy).row()
            }
        }
        replaced = (hidden + rows.keys).filterTo(HashSet()) { it in known }
        replacedRows = replaced.mapTo(HashSet()) { known.getValue(it) }
        places = rows
        northward = places.values.sortedBy { it.lat }
        for (id in own.links.keys + own.places.keys) if (id !in known && id !in merged) lead(id)?.let { leads[id] = it }
    }

    /** The words of the places. */
    val searchIndex: SearchIndex by lazy { SearchIndex.Builder().apply { places.values.forEach(::add) }.build() }

    /** Where an id leads that the release does not know, or the id itself. */
    fun follow(id: String): String = leads[id] ?: id

    fun isHidden(id: String): Boolean = id in hidden

    /** Calls `use` with each place in a box. */
    inline fun inBox(box: Geometry.Box, use: (PlaceRow, Location) -> Unit) {
        var low = 0
        var high = northward.size
        while (low < high) {
            val middle = (low + high) / 2
            if ((northward[middle].lat ?: 0.0) < box.south) low = middle + 1 else high = middle
        }
        for (i in low until northward.size) {
            val row = northward[i]
            val lat = row.lat ?: continue
            val lon = row.lon ?: continue
            if (lat > box.north) return
            if (lon in box.west..box.east) use(row, Location(lat, lon))
        }
    }
}
