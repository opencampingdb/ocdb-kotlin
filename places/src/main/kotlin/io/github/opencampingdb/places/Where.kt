package io.github.opencampingdb.places

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale

/**
 * Which places to answer with. Every filter given must hold.
 *
 * [cost], [dogs], [has], [hasNot], [vehicle], [roads], [minNights] and
 * [nearWater] narrow places to stay (the [PlaceGroup.OVERNIGHT] group) only:
 * any other place, such as a dump point, passes them. Ask for that group to
 * get places to stay alone.
 *
 * A fact a place does not have is not known, never "no". [cost], [dogs] and
 * [has] leave such a place out unless [includeUnknown] names them. [hasNot],
 * [vehicle], [roads] and [minNights] keep it, so a place they let through may
 * only not say: never show it as suitable or safe because it passed.
 *
 * The JavaScript and Swift packages filter by the same rules. Keep the three in step.
 *
 * It keeps copies of the sets it is given.
 *
 * @property month The month [dogs] asks about, 1 to 12. Null means the device's month now.
 * @property vehicle Leaves out places that say they do not take this vehicle.
 *   A place that says nothing about a camper trailer, motorhome or big rig is
 *   read by what it says about caravans. With [roads], one for off-road caravans only is left out too, but not for a tent.
 * @property minNights Leaves out places whose stay limit is shorter than this
 *   many nights. A limit of 12 to 24 hours is one night. One that cannot be read counts as not known.
 * @property confirmedOnly Leaves out places a traveller added, or another source lists, that nobody has found there yet.
 */
public class Where(
    public val cost: Cost? = null,
    public val dogs: Dogs? = null,
    public val month: Int? = null,
    has: Set<YesNoFact> = emptySet(),
    hasNot: Set<YesNoFact> = emptySet(),
    public val vehicle: Vehicle? = null,
    public val roads: Roads? = null,
    public val minNights: Int? = null,
    public val nearWater: NearWater? = null,
    states: Set<String>? = null,
    ids: Set<String>? = null,
    notIds: Set<String> = emptySet(),
    public val confirmedOnly: Boolean = false,
    includeUnknown: Set<UnknownFilter> = emptySet(),
) {
    /** Places that say yes to every one of these facts, such as toilets and showers. */
    public val has: Set<YesNoFact> = has.toSet()

    /** Leaves out places that say yes to any of these facts, such as [YesNoFact.CROCODILES]. A place that does not say stays. */
    public val hasNot: Set<YesNoFact> = hasNot.toSet()

    /** Only these states and territories, such as `setOf("NSW", "ACT")`. */
    public val states: Set<String>? = states?.toSet()

    /** Only the places with these ids. An id a place had before a merge finds nothing: pass saved ids through [Places.resolveId] first. */
    public val ids: Set<String>? = ids?.toSet()

    /** Leaves out the places with these ids, passed through [Places.resolveId] first as for [ids]. */
    public val notIds: Set<String> = notIds.toSet()

    /** Which of these filters also let in places that do not say. */
    public val includeUnknown: Set<UnknownFilter> = includeUnknown.toSet()

    public enum class Cost {
        /** Free, or by donation. */
        FREE,
        PAID,
    }

    public enum class Dogs {
        /** Yes, on a lead, or seasonal with [month] in its months. A seasonal place whose months are not known does not say. */
        ALLOWED,

        /** A plain no. */
        NOT_ALLOWED,
    }

    /** A vehicle, with the facts that say whether a place takes it, the first with a value counting. */
    public enum class Vehicle(internal vararg val facts: String) {
        TENT("tents"),
        CAMPER_TRAILER("camper_trailers", "caravans"),
        CARAVAN("caravans"),
        MOTORHOME("motorhomes", "caravans"),
        BIG_RIG("big_rigs", "caravans"),
    }

    public enum class Roads {
        /** Leaves out places that say they need an AWD or 4WD. */
        TWO_WHEEL_DRIVE,
    }

    /**
     * Water the release has measured to be near a place.
     *
     * @property withinM How near, in metres: up to 5,000, or 300 for [Kind.WATER], as far as the release measures. It
     *   measures bays and lakes only to 300 m and rivers to 200 m, so past 300 m [Kind.ANY] finds only more beaches and boat ramps.
     */
    public class NearWater(public val kind: Kind, public val withinM: Int) {
        public enum class Kind {
            /** Any of the others, or a place that says it has swimming. */
            ANY,

            /** A beach or bay. */
            BEACH,

            /** A named river, creek or lake. */
            WATER,

            /** A place that says a boat ramp is nearby counts at any distance, and one that says none is does not count for its nearest ramp. */
            BOAT_RAMP,
        }

        override fun equals(other: Any?): Boolean = other is NearWater && kind == other.kind && withinM == other.withinM

        override fun hashCode(): Int = 31 * kind.hashCode() + withinM

        override fun toString(): String = "NearWater(kind=$kind, withinM=$withinM)"
    }

    /** The filters that leave out a place that does not say, and can let it in: see [includeUnknown]. */
    public enum class UnknownFilter { COST, DOGS, HAS }

    private val values
        get() = listOf(cost, dogs, month, has, hasNot, vehicle, roads, minNights, nearWater, states, ids, notIds, confirmedOnly, includeUnknown)

    override fun equals(other: Any?): Boolean = other is Where && values == other.values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String =
        describe(
            "Where",
            listOf("cost", "dogs", "month", "has", "hasNot", "vehicle", "roads", "minNights", "nearWater", "states", "ids", "notIds", "confirmedOnly", "includeUnknown"),
            values,
        )
}

/** A box on the map, in degrees. When [west] is more than [east], it crosses longitude 180. */
public class Bounds(public val south: Double, public val west: Double, public val north: Double, public val east: Double) {
    internal fun contains(lat: Double, lon: Double) = lat in south..north && if (west <= east) lon in west..east else lon >= west || lon <= east

    internal fun check(call: String) =
        require(south in -90.0..90.0 && north in -90.0..90.0 && south <= north && west in -180.0..180.0 && east in -180.0..180.0) {
            "$call: bounds must have south and north between -90 and 90, south no more than north, and west and east between -180 and 180"
        }

    private val values get() = listOf(south, west, north, east)

    override fun equals(other: Any?): Boolean = other is Bounds && values == other.values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String = "Bounds(south=$south, west=$west, north=$north, east=$east)"
}

/**
 * Which places to answer with: a condition on the database's `places` table
 * for what its columns hold, and checks here for ids and what the records say.
 * SQLite's own JSON functions are not on every Android.
 */
internal class Filter(
    /** Names the call in the error thrown for a filter that makes no sense. */
    call: String,
    private val bounds: Bounds? = null,
    kinds: Set<Kind>? = null,
    groups: Set<PlaceGroup>? = null,
    where: Where? = null,
    private val includeClosed: Boolean,
) {
    private val filters = where ?: Where()
    private val month = filters.month ?: (GregorianCalendar().get(Calendar.MONTH) + 1)
    private val kinds = kinds?.mapTo(HashSet()) { it.value }
    private val groups = groups?.mapTo(HashSet()) { it.value }
    private val conditions = ArrayList<String>()

    /** The columns that must hold one of a list, each with its `?`. */
    private val lists = ArrayList<String>()

    /** The values for the `?` of [sql] and [sqlByKey]. */
    val values = ArrayList<Any>()

    /** How many places to look up at a time: fewer when the filter has many values of its own, as SQLite takes 999 `?` in all. */
    val page: Int get() = (999 - values.size).coerceIn(1, PAGE)

    /** Whether the records of places to stay say if they pass. */
    val readsRecords =
        with(filters) { cost != null || dogs != null || has.isNotEmpty() || hasNot.isNotEmpty() || vehicle != null || roads != null || minNights != null || nearWater != null }

    /** Whether a filter leaves out places only because they do not say. */
    val leavesOutUnknown =
        with(filters) {
            cost != null && Where.UnknownFilter.COST !in includeUnknown || dogs != null && Where.UnknownFilter.DOGS !in includeUnknown ||
                has.isNotEmpty() && Where.UnknownFilter.HAS !in includeUnknown
        }

    init {
        bounds?.check(call)
        checkNames(filters.has, "$call: has")
        checkNames(filters.hasNot, "$call: hasNot")
        require(month in 1..12) { "$call: month must be from 1 to 12" }
        require(filters.minNights == null || filters.minNights >= 0) { "$call: minNights must be 0 or more" }
        filters.nearWater?.let {
            val most = if (it.kind == Where.NearWater.Kind.WATER) 300 else 5000
            require(it.withinM in 0..most) { "$call: nearWater.withinM must be from 0 to $most, as far as the release measures" }
        }

        if (!includeClosed) conditions += "status <> 'closed'"
        if (bounds != null) {
            conditions += "lat BETWEEN ? AND ? AND (lon >= ? ${if (bounds.west <= bounds.east) "AND" else "OR"} lon <= ?)"
            values.addAll(listOf(bounds.south, bounds.north, bounds.west, bounds.east))
        }
        if (filters.confirmedOnly) conditions += "coalesce(standing, 'confirmed') = 'confirmed'"
        for ((column, list) in listOf("kind" to this.kinds, "\"group\"" to this.groups, "state" to filters.states)) {
            if (list == null) continue
            lists += "$column IN (${list.joinToString(", ") { "?" }})"
            values.addAll(list)
        }
    }

    // With `+`, SQLite looks by position. It would otherwise read every place of the kind, which is quicker only for a tall box.
    val sql = conditionsWith(if (bounds != null && bounds.north - bounds.south < 1) "+" else "")

    /** For places looked up by id or rowid, which SQLite could otherwise pass over for the index of a kind, group or state. */
    val sqlByKey = conditionsWith("+")

    /** The only ids there can be, or null when any id may pass. */
    val ids = filters.ids?.filter(::takes)

    /** Whether the SQL alone says which places pass. */
    val isAllSql get() = !readsRecords && filters.ids == null && filters.notIds.isEmpty()

    private fun conditionsWith(noIndex: String) = (conditions + lists.map { noIndex + it } + "1").joinToString(" AND ")

    /** Whether a place of the app's own passes: what [sql], the ids and the record say of the release's. */
    fun takesOwn(row: PlaceRow): Boolean = holdsFor(row) && takes(row)

    /** The same without the record. */
    fun holdsFor(row: PlaceRow): Boolean =
        (includeClosed || row.status != PlaceStatus.CLOSED.value) &&
            (bounds == null || row.lat != null && row.lon != null && bounds.contains(row.lat, row.lon)) &&
            (!filters.confirmedOnly || row.standing == null || row.standing == PlaceStanding.CONFIRMED.value) &&
            (kinds == null || row.kind in kinds) && (groups == null || row.group in groups) && (filters.states == null || row.state in filters.states) &&
            takes(row.id.orEmpty())

    /** Whether the ids asked for let a place through. */
    fun takes(id: String) = (filters.ids == null || id in filters.ids) && id !in filters.notIds

    /**
     * Whether a place's record lets it through. One that cannot be read does not when it is asked something.
     *
     * @param withUnknown Whether to let in places every filter leaves out only because they do not say.
     */
    fun takes(row: PlaceRow, withUnknown: Boolean = false): Boolean = !readsRecords || row.group != PlaceGroup.OVERNIGHT.value || row.record?.let { takes(it.facts, withUnknown) } == true

    private fun takes(facts: Map<String, Any>, withUnknown: Boolean): Boolean {
        /** Whether an answer passes: null is not known. */
        fun passes(answer: Boolean?, filter: Where.UnknownFilter) = answer ?: (withUnknown || filter in filters.includeUnknown)

        val fee = facts["fee"]
        when (filters.cost) {
            Where.Cost.FREE -> if (!passes(fee?.let { it == false || it == "donation" }, Where.UnknownFilter.COST)) return false
            Where.Cost.PAID -> if (!passes(fee?.let { it == true }, Where.UnknownFilter.COST)) return false
            null -> { }
        }
        if (filters.dogs != null) {
            val pets = facts["pets"]
            val inMonth = if (pets == "seasonal") inMonths(facts["pets_months"]) else null
            val answer =
                when {
                    pets == null || pets == "seasonal" && inMonth == null -> null
                    filters.dogs == Where.Dogs.ALLOWED -> inMonth ?: (pets == "yes" || pets == "leashed")
                    else -> pets == "no"
                }
            if (!passes(answer, Where.UnknownFilter.DOGS)) return false
        }
        if (!filters.has.all { fact -> passes(facts[fact.value]?.let { it == true }, Where.UnknownFilter.HAS) }) return false
        if (filters.hasNot.any { facts[it.value] == true }) return false
        val easyRoads = filters.roads == Where.Roads.TWO_WHEEL_DRIVE
        if (filters.vehicle != null) {
            val takes = filters.vehicle.facts.firstNotNullOfOrNull { facts[it] }
            if (takes == false || easyRoads && takes == "offroad") return false
        }
        if (easyRoads && (facts["access"] == "4wd" || facts["access"] == "awd")) return false
        if (filters.minNights != null && (nights(facts["max_stay"]) ?: Double.POSITIVE_INFINITY) < filters.minNights) return false
        return filters.nearWater == null || isNear(filters.nearWater, facts)
    }

    /** Whether the month is in the ones a seasonal place takes dogs, or null when they cannot be read. */
    private fun inMonths(text: Any?): Boolean? {
        val parts = (text as? String ?: return null).replace(" ", "").lowercase(Locale.ROOT).split('-').map { MONTHS.indexOf(it) + 1 }
        if (parts.size > 2 || 0 in parts) return null
        val (from, to) = parts.first() to parts.last()
        return if (from <= to) month in from..to else month >= from || month <= to
    }

    /** A stay limit in nights, or null when there is none that can be read. */
    private fun nights(text: Any?): Double? {
        if (text !is String) return null
        if (text == "overnight") return 1.0
        if (text.length !in 2..7 || !text.dropLast(1).all { it in '0'..'9' }) return null
        val count = text.dropLast(1).toInt()
        return when {
            count == 0 -> null
            text.last() == 'h' -> if (count in 12..23) 1.0 else count / 24.0
            text.last() == 'd' -> count.toDouble()
            text.last() == 'w' -> count * 7.0
            else -> null
        }
    }

    private fun isNear(water: Where.NearWater, facts: Map<String, Any>): Boolean {
        fun within(fact: String, vararg types: String): Boolean {
            val near = facts[fact] as? PlaceRecord.Near ?: return false
            return near.distanceM != null && near.distanceM <= water.withinM && (types.isEmpty() || near.type in types)
        }
        fun beach() = within("nearest_beach") || within("nearest_feature", "beach", "bay")
        fun named() = within("nearest_waterway") || within("nearest_feature", "water")
        fun ramp() = facts["boat_ramp_nearby"] == true || facts["boat_ramp_nearby"] != false && within("nearest_boat_ramp")
        return when (water.kind) {
            Where.NearWater.Kind.BEACH -> beach()
            Where.NearWater.Kind.WATER -> named()
            Where.NearWater.Kind.BOAT_RAMP -> ramp()
            Where.NearWater.Kind.ANY -> facts["swimming"] == true || beach() || named() || ramp()
        }
    }

    companion object {
        private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

        /** The JavaScript and Swift packages refuse the same names, though these do not reach the SQL here. */
        fun checkNames(facts: Collection<YesNoFact>, call: String) =
            require(facts.all { it.value.length in 1..64 && it.value.all { letter -> letter in 'a'..'z' || letter in '0'..'9' || letter == '_' } }) { "$call must hold names of facts" }
    }
}
