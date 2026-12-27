package io.github.opencampingdb.places

import android.database.Cursor
import org.json.JSONObject

/** The parts of a place a map or a list shows. Read the rest with [Places.get]. */
public class PlaceSummary internal constructor(
    public val id: String,
    /** The place's own name, or null when it has none. See [displayName] for what to show. */
    public val name: String?,
    /** A description of a place to stay that has no name. Show it as a description, never as the place's name. */
    public val label: PlaceLabel?,
    public val kind: Kind,
    public val group: PlaceGroup,
    public val location: Location,
    public val status: PlaceStatus,
    /** [PlaceStanding.SHOWN] for a place a traveller added, or another source lists, that nobody has found there yet: say so. */
    public val standing: PlaceStanding?,
    /** Who may go in: the `entry` fact. */
    public val entry: Facts.Entry?,
    /** Where the status came from. [FactSource.RULE] with a closed status means it is closed going by its name. */
    public val statusSource: FactSource?,
) {
    /** What to show for the place: its name, else its Label, else its kind's label. */
    public val displayName: DisplayName get() = displayName(name, label, kind)

    private val values get() = listOf(id, name, label, kind, group, location, status, standing, entry, statusSource)

    override fun equals(other: Any?): Boolean = other is PlaceSummary && values == other.values

    override fun hashCode(): Int = id.hashCode()

    override fun toString(): String =
        describe("PlaceSummary", listOf("id", "name", "label", "kind", "group", "location", "status", "standing", "entry", "statusSource"), values)
}

/** How many places a call to [Places.counts] found. */
public class PlaceCounts internal constructor(
    /** How many places there are, as many as [Places.list] gives. */
    public val total: Int,
    /** How many more there would be if [Where.includeUnknown] named every filter: places left out only because they do not say. */
    public val unknown: Int,
    /** How many of [total] there are of each kind. A kind with none is not here. */
    public val byKind: Map<Kind, Int>,
    /** The answers of the places in [total] to each fact asked about. */
    public val byFact: Map<YesNoFact, Answers>,
) {
    public class Answers internal constructor(
        public val yes: Int,
        public val no: Int,
        /** How many places do not say. */
        public val unknown: Int,
    ) {
        override fun equals(other: Any?): Boolean = other is Answers && yes == other.yes && no == other.no && unknown == other.unknown

        override fun hashCode(): Int = 31 * (31 * yes + no) + unknown

        override fun toString(): String = "Answers(yes=$yes, no=$no, unknown=$unknown)"
    }

    private val values get() = listOf(total, unknown, byKind, byFact)

    override fun equals(other: Any?): Boolean = other is PlaceCounts && values == other.values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String = "PlaceCounts(total=$total, unknown=$unknown, byKind=$byKind, byFact=$byFact)"
}

/** How many places a search matches. */
public class SearchCounts internal constructor(
    /** As many as [Places.search] finds with no limit. */
    public val total: Int,
    /** How many more places in the bounds match the text, that the kinds, groups or filters leave out. */
    public val hidden: Int,
) {
    override fun equals(other: Any?): Boolean = other is SearchCounts && total == other.total && hidden == other.hidden

    override fun hashCode(): Int = 31 * total + hidden

    override fun toString(): String = "SearchCounts(total=$total, hidden=$hidden)"
}

/** A row of the `places` table, for a query of [COLUMNS]. */
internal class PlaceRow(row: Cursor) {
    val row = row.getLong(0)
    val id = row.textOrNull(1)
    val kind = row.textOrNull(2)
    val group = row.textOrNull(3)
    private val lat = row.doubleOrNull(4)
    private val lon = row.doubleOrNull(5)
    private val name = row.textOrNull(6)
    private val status = row.textOrNull(7)
    private val standing = row.textOrNull(8)

    /** The whole record, or null when it is not text, or too long, or not asked for. */
    val text = row.textOrNull(9)

    /** What the record says, or null when it cannot be read. */
    val record: PlaceRecord? by lazy(LazyThreadSafetyMode.NONE) { text?.let(PlaceRecord::read) }

    /**
     * Null when the row does not hold what it should, as every release's does.
     *
     * @param shared The one copy to keep of a word many places have.
     */
    fun summary(shared: (String) -> String): PlaceSummary? {
        return PlaceSummary(
            id ?: return null,
            name,
            record?.label?.let { (text, from) -> PlaceLabel(JSONObject().put("text", text).put("from", shared(from))) },
            Kind(shared(kind ?: return null)),
            PlaceGroup(shared(group ?: return null)),
            Location(lat ?: return null, lon ?: return null),
            PlaceStatus(shared(status ?: return null)),
            standing?.let { PlaceStanding(shared(it)) },
            record?.entry?.let { Facts.Entry(shared(it)) },
            record?.statusSource?.let { FactSource(shared(it)) },
        )
    }

    companion object {
        val COLUMNS = "rowid, ${SearchIndex.COLUMNS}, ${listOf("status", "standing").joinToString { "CASE WHEN length($it) <= 10000 THEN $it END" }}"
    }
}
