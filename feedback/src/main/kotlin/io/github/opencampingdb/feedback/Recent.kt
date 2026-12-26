package io.github.opencampingdb.feedback

import io.github.opencampingdb.places.Kind
import io.github.opencampingdb.places.Location
import io.github.opencampingdb.places.Place
import io.github.opencampingdb.places.PlaceStanding
import io.github.opencampingdb.places.PlacesException
import java.util.Date

/** What an intake's `GET /v1/places/recent` answers: what has changed since the last data release. */
public class RecentList private constructor(
    /** Places travellers have just added. */
    public val places: List<RecentPlace>,
    /** Changes to released places that are already live. See [withRecentChanges]. */
    public val changes: List<RecentChange>,
    /** Values waiting for a second source. See [unconfirmedValues]. */
    public val unconfirmedValues: List<UnconfirmedValue>,
    /** The newest data release the intake knows of, by its `data_version`. */
    public val releaseDataVersion: String?,
) {
    public companion object {
        /**
         * Reads the answer. An entry this version cannot read is left out.
         *
         * @throws FeedbackException.Invalid when it is not a recent list.
         */
        @JvmStatic
        public fun read(json: String): RecentList {
            val list = Json.read(json)
            val places = list["places"].array ?: throw FeedbackException.Invalid(listOf("the recent list could not be read"))
            return RecentList(
                places.mapNotNull(RecentPlace::read),
                list["changes"].array.orEmpty().mapNotNull(RecentChange::read),
                list["unconfirmed_values"].array.orEmpty().mapNotNull(UnconfirmedValue::read),
                list["release"]["data_version"].text,
            )
        }
    }
}

/** A new place, shown until a data release has it. */
public class RecentPlace private constructor(public val id: String, public val location: Location, public val standing: PlaceStanding, public val added: Date, private val json: Json) {
    public val kind: Kind? = json["kind"].text?.let(::Kind)
    public val name: String? = json["name"].text

    /** The hashed id of who added it, so an app can hide what a hidden contributor added. */
    public val contributor: String? = json["contributor"].text
    public val description: String? = json["description"].text
    public val fee: FactValue? = FactValue.of(json["fee"])

    /** The contact facts and the address. */
    public val contacts: Map<FactName, FactValue> =
        LinkedHashMap<FactName, FactValue>().apply { for ((name, value) in json["contacts"].obj?.fields.orEmpty()) FactValue.of(value)?.let { put(FactName(name), it) } }

    /** When it went into the data. It is listed for 7 days after that whatever its standing. */
    public val inDataAt: Date? = json["in_data_at"].time

    override fun equals(other: Any?): Boolean = other is RecentPlace && json == other.json

    override fun hashCode(): Int = id.hashCode()

    override fun toString(): String = "RecentPlace(id=$id, kind=$kind, name=$name, standing=$standing)"

    internal companion object {
        fun read(json: Json): RecentPlace? {
            val lat = json["location"]["lat"].number?.takeIf { it in -90.0..90.0 } ?: return null
            val lon = json["location"]["lon"].number?.takeIf { it in -180.0..180.0 } ?: return null
            return RecentPlace(json["id"].text ?: return null, Location(lat, lon), PlaceStanding(json["standing"].text ?: return null), json["added"].time ?: return null, json)
        }
    }
}

/** A change to a released place that went live when it was sent. */
public class RecentChange private constructor(
    public val place: String,
    public val fact: FactName,
    /** The new value, or null when the change takes the fact down. */
    public val value: FactValue?,
    /** When the intake accepted it, UTC, as the intake wrote it. */
    public val accepted: String,
    /** When it went into the data, or null until it has. */
    public val inDataAt: Date?,
) {
    private val values get() = listOf(place, fact, value, accepted, inDataAt)

    override fun equals(other: Any?): Boolean = other is RecentChange && values == other.values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String = "RecentChange(place=$place, fact=$fact, value=$value, accepted=$accepted)"

    internal companion object {
        fun read(json: Json): RecentChange? {
            val value = FactValue.of(json["value"])
            if (value == null && json["value"] != Json.Null) return null
            return RecentChange(json["place"].text ?: return null, FactName(json["fact"].text ?: return null), value, json["accepted"].text ?: return null, json["in_data_at"].time)
        }
    }
}

/** A reported value that waits for a second source. Show it as "a traveller reported this, not confirmed yet" and ask the traveller to confirm it. */
public class UnconfirmedValue private constructor(
    public val place: String,
    public val fact: FactName,
    public val value: FactValue,
    /** When the intake received the first report of it. */
    public val received: Date?,
    /** How many independent sources reported it. */
    public val sources: Int,
) {
    private val values get() = listOf(place, fact, value, received, sources)

    override fun equals(other: Any?): Boolean = other is UnconfirmedValue && values == other.values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String = "UnconfirmedValue(place=$place, fact=$fact, value=$value, sources=$sources)"

    internal companion object {
        fun read(json: Json): UnconfirmedValue? {
            val sources = json["sources"].number?.takeIf { it % 1.0 == 0.0 && it in 0.0..1e9 }?.toInt() ?: 1
            return UnconfirmedValue(json["place"].text ?: return null, FactName(json["fact"].text ?: return null), FactValue.of(json["value"]) ?: return null, json["received"].time, sources)
        }
    }
}

/**
 * The place with the recent changes to it laid over, in the order they were
 * accepted. Changes to other places, and changes the release with this
 * `dataVersion` already has, are left out.
 */
public fun Place.withRecentChanges(changes: List<RecentChange>, dataVersion: String): Place {
    val release = Timestamp.dataVersion(dataVersion)
    val applying = changes.filter { it.place == id && (release == null || it.inDataAt == null || it.inDataAt.time >= release) }.sortedBy { it.accepted }
    val old = Json.read(record).obj
    if (applying.isEmpty() || old == null) return this
    var facts = old["facts"].obj ?: obj()
    var sources = old["fact_sources"].obj ?: obj()
    var dates = old["fact_dates"].obj ?: obj()
    for (change in applying) {
        val name = change.fact.value
        val isGone = change.value == null
        facts = facts.with(name, change.value?.json)
        sources = sources.with(name, "feedback".json.takeIf { !isGone })
        dates = dates.with(name, change.accepted.json.takeIf { !isGone })
    }
    return try {
        Place.fromRecord(old.with("facts", facts).with("fact_sources", sources).with("fact_dates", dates).written)
    } catch (_: PlacesException) {
        this
    }
}

/** The unconfirmed values for the place, without any it already has. Ask it of the place with [withRecentChanges] laid over. */
public fun Place.unconfirmedValues(values: List<UnconfirmedValue>): List<UnconfirmedValue> {
    val mine = values.filter { it.place == id }
    if (mine.isEmpty()) return mine
    val facts = Json.read(record)["facts"]
    return mine.filter { facts[it.fact.value] != it.value.json }
}
