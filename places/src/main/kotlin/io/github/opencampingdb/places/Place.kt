package io.github.opencampingdb.places

import org.json.JSONObject

/** A point, in degrees (WGS 84). */
public class Location(public val lat: Double, public val lon: Double) {
    internal constructor(json: JSONObject) : this(json.needed("lat") { double(it) }, json.needed("lon") { double(it) })

    override fun equals(other: Any?): Boolean = other is Location && lat.compareTo(other.lat) == 0 && lon.compareTo(other.lon) == 0

    override fun hashCode(): Int = 31 * lat.hashCode() + lon.hashCode()

    override fun toString(): String = "Location(lat=$lat, lon=$lon)"
}

/** An OpenStreetMap object of a record that was merged into a place. */
public class MergedOsmObject internal constructor(json: JSONObject) {
    public val type: OsmElementType = json.needed("type") { text(it)?.let(::OsmElementType) }
    public val id: Long = json.needed("id") { long(it) }

    /** True when OSM draws this object as a separate part of the same place. */
    public val part: Boolean? = json.known("part") { it as? Boolean }

    override fun equals(other: Any?): Boolean = other is MergedOsmObject && type == other.type && id == other.id && part == other.part

    override fun hashCode(): Int = 31 * type.hashCode() + id.hashCode()

    override fun toString(): String = describe("MergedOsmObject", listOf("type", "id", "part"), listOf(type, id, part))
}

/**
 * A place in an Open Camping DB release.
 *
 * Fields and facts this version of the package does not know are not lost:
 * [record] holds the whole record as the release has it. Two places are equal
 * when their records are.
 */
public class Place private constructor(
    /** The whole record as the release has it, as JSON. */
    public val record: String,
    json: JSONObject,
) {
    /** `ocdb_` followed by a ULID. Assigned once and never reused, so it is safe to store. */
    public val id: String = json.needed("id") { text(it) }

    /** The place's own name, or null when it has none. See [displayName] for what to show. */
    public val name: String? = json.known("name") { text(it) }
    public val kind: Kind = json.needed("kind") { text(it)?.let(::Kind) }
    public val group: PlaceGroup = json.needed("group") { text(it)?.let(::PlaceGroup) }
    public val location: Location = json.needed("location") { record(it, ::Location) }
    public val status: PlaceStatus = json.needed("status") { text(it)?.let(::PlaceStatus) }

    /** When the record's content last changed, UTC, such as `2026-11-01T00:00:00Z`. */
    public val updated: String = json.needed("updated") { text(it) }

    /** Every fact is optional: a missing fact means not known, never no and never safe. */
    public val facts: Facts = json.needed("facts") { record(it, ::Facts) }

    /** Where each value came from, by the fact's name in the release, such as `drinking_water`. */
    public val factSources: Map<String, FactSource> = json.known("fact_sources") { map(it) { value -> text(value)?.let(::FactSource) } } ?: emptyMap()

    /** When each value was accepted, UTC, by the fact's name in the release. */
    public val factDates: Map<String, String> = json.known("fact_dates") { map(it, ::text) } ?: emptyMap()

    /** For each fact set by a rule, the rule's name. Show such a fact as what is usual for that kind of place, not as something anyone reported. */
    public val factRules: Map<String, String> = json.known("fact_rules") { map(it, ::text) } ?: emptyMap()

    /** The rating from travellers' reviews, or null when there are none. */
    public val rating: PlaceRating? = json.known("rating") { record(it, ::PlaceRating) }

    /** A description of a place to stay that has no name. Show it as a description, never as the place's name. */
    public val label: PlaceLabel? = json.known("label") { record(it, ::PlaceLabel) }

    /** The OpenStreetMap object the place comes from, or null when it is not from OpenStreetMap. */
    public val osm: OsmObject? = json.known("osm") { record(it, ::OsmObject) }

    /** OpenStreetMap objects of records merged into this one. */
    public val mergedOsm: List<MergedOsmObject> = json.known("merged_osm") { list(it) { item -> record(item, ::MergedOsmObject) } } ?: emptyList()

    /** Text from the place's verified owner. */
    public val description: String? = json.known("description") { text(it) }

    /** True when a person has approved the place's owner. */
    public val ownerVerified: Boolean? = json.known("owner_verified") { it as? Boolean }

    /** For a place that is temporarily closed, the date it reopens, `YYYY-MM-DD`. */
    public val reopens: String? = json.known("reopens") { text(it) }

    /** When a traveller last checked the place and found it there, UTC. */
    public val lastConfirmed: String? = json.known("last_confirmed") { text(it) }

    /** Where a place that a traveller added stands. Null on every other place. */
    public val standing: PlaceStanding? = json.known("standing") { text(it)?.let(::PlaceStanding) }

    /** What to show for the place: its name, else its Label, else its kind's label. */
    public val displayName: DisplayName
        get() {
            if (!name.isNullOrBlank()) return DisplayName(name, DisplayName.Source.NAME)
            val label = label?.text
            if (!label.isNullOrBlank()) return DisplayName(label, DisplayName.Source.LABEL)
            return DisplayName(kind.label, DisplayName.Source.KIND)
        }

    override fun equals(other: Any?): Boolean = other is Place && record == other.record

    override fun hashCode(): Int = id.hashCode()

    override fun toString(): String = "Place(id=$id, kind=$kind, displayName=${displayName.text})"

    public companion object {
        /**
         * Reads a place from its record in a release, one JSON object.
         *
         * @throws PlacesException when the text is not a place's record.
         */
        @JvmStatic
        public fun fromRecord(record: String): Place =
            try {
                Place(record, jsonObject(record))
            } catch (error: JsonError) {
                throw PlacesException("a place's record could not be read: ${error.message}")
            }
    }
}
