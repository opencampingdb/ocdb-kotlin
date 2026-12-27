package io.github.opencampingdb.places

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * An open Open Camping DB release, kept in a folder on the device.
 *
 * ```kotlin
 * val places = Places.open(context)
 * for (near in places.near(-33.87, 151.21, radiusKm = 30.0, groups = setOf(PlaceGroup.OVERNIGHT))) {
 *     println("${near.place.displayName.text} ${near.distanceKm}")
 * }
 * println(places.attribution)
 * ```
 *
 * [update] swaps in a newer release in place, so one `Places` serves the life
 * of an app. It may be used from any thread. The calls that read places block
 * while they read, so make them off the main thread, such as on
 * `Dispatchers.IO`. After [close] they throw [IllegalStateException].
 */
public class Places private constructor(private val updater: Updater) : Closeable {
    // The release

    /** What the open release is, and where the copy came from. */
    public val info: ReleaseInfo get() = open().info

    /** The open release's `data_version`. Reports sent about a place should name it. */
    public val dataVersion: String get() = info.dataVersion

    /** The attribution line to show wherever the data appears. Link it to [Attribution.LINKS]. */
    public val attribution: String get() = info.attribution ?: Attribution.TEXT

    /** The result of the last check to finish, the download [open] waited for included, or null before one has. */
    public val lastUpdate: UpdateResult? get() = updater.lastUpdate

    /**
     * Checks for a newer release and, when there is one, downloads, checks,
     * stores and opens it. Never throws but when its coroutine is cancelled:
     * the last good copy stays open when it fails.
     *
     * When a read has found the open copy damaged, it downloads the whole
     * database, even of the same release.
     *
     * With `holdsUpdates`, a newer release waits for [swapIn] and the status is [UpdateResult.Status.READY].
     *
     * Once a day is plenty. Calls made while one runs share it, whatever version they name. Cancelling the
     * calling coroutine stops the run, unless another call, or the check
     * [open] started, is also waiting for it.
     *
     * @param knownDataVersion The newest release the app has heard of, such as the recent list names. When it is the
     *   newest one here, open or waiting for [swapIn], no request is made, unless a read has found that copy damaged.
     */
    public suspend fun update(knownDataVersion: String? = null): UpdateResult = updater.update(knownDataVersion)

    /** The release that waits for [swapIn], or null when none does. Only `holdsUpdates` makes one wait. */
    public val waitingVersion: String? get() = updater.copies.waiting?.info?.dataVersion

    /**
     * Swaps in the release that waits, so that every read after it answers from that one.
     *
     * @return False when none waits. A read already running finishes on the old one.
     */
    public fun swapIn(): Boolean = updater.swapIn()

    /** Stops a check that is running and closes the database. The files stay for the next [open]. */
    override fun close(): Unit = updater.close()

    // The app's own data

    /**
     * Lays the app's own places, edits and links over the release, in place of those laid before.
     *
     * Every read then answers with them, and so it does from each release swapped in later. `OwnData()` takes them all
     * off. The package keeps them in memory only, so give them to [open] as `own` at each launch.
     *
     * ```kotlin
     * places.setOwn(
     *     OwnData(
     *         places = listOf(OwnPlace("local_1", Kind.FREE_CAMP, Location(-35.1, 149.2), name = "Creek Flat", facts = mapOf("toilets" to true))),
     *         edits = listOf(PlaceEdit("ocdb_01J00000000000000000000001", mapOf("name" to "New name", "facts" to mapOf("showers" to true, "fee" to null)))),
     *         links = mapOf("local_2" to "ocdb_01J00000000000000000000008"),
     *     ),
     * )
     * ```
     *
     * This only checks and copies the data. The first read after it, and after a [swapIn] that follows it, lays the
     * data, and other reads wait for that: it can take some seconds on a phone when there are thousands of edits.
     * [open] and updates lay it over a release before anything reads that.
     *
     * @throws IllegalArgumentException when something in it is not right. Nothing changes then.
     */
    public fun setOwn(data: OwnData) {
        updater.own = CheckedOwn(data)
    }

    /**
     * The place as the release has it, without the app's own data, following merges and the app's links. Null for a
     * place of the app's own. For telling when the release has caught up with an edit.
     *
     * @throws PlacesException when the database or the place's record cannot be read.
     */
    public fun released(id: String): Place? = read { release, laid -> inRelease(release.database, laid.follow(id))?.let { record(release.database, it) } }

    // Places

    /**
     * The place with this id, following a merged id to the place it became.
     * Null when the id was removed, or the app hides it.
     *
     * @throws PlacesException when the database or the place's record cannot be read.
     */
    public operator fun get(id: String): Place? =
        read { release, laid ->
            val now = resolve(release.database, laid, id) ?: return null
            laid.places[now]?.text?.let(Place::fromRecord) ?: record(release.database, now)
        }

    /**
     * The id a stored id points at now: itself, the place it was merged
     * into, or where the app's own links lead. Null when it was removed or the app hides it. Use it to move a saved favourite or note.
     *
     * @throws PlacesException when the database cannot be read.
     */
    public fun resolveId(id: String): String? = read { release, laid -> resolve(release.database, laid, id) }

    /**
     * Places within a distance of a point, nearest first. One whose record
     * cannot be read, which no release should hold, is left out. [get] throws for it.
     *
     * @param radiusKm How far to look, in kilometres.
     * @param kinds Only these kinds. Null means every kind.
     * @param groups Only these groups, such as [PlaceGroup.OVERNIGHT] for places to stay. Null means every group.
     * @param limit The most places to return.
     * @param includeClosed Whether to include places whose [Place.status] is [PlaceStatus.CLOSED].
     * @param where Only places that pass these filters, such as `Where(cost = Where.Cost.FREE)`. Null means no filters.
     * @throws IllegalArgumentException when a number is out of range.
     * @throws PlacesException when the database cannot be read.
     */
    public fun near(latitude: Double, longitude: Double, radiusKm: Double = 25.0, kinds: Set<Kind>? = null, groups: Set<PlaceGroup>? = null, limit: Int = 50, includeClosed: Boolean = false, where: Where? = null): List<NearbyPlace> {
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0) { "near: latitude must be between -90 and 90 and longitude between -180 and 180" }
        require(radiusKm >= 0 && radiusKm.isFinite()) { "near: radiusKm must be a number 0 or more" }
        require(limit >= 0) { "near: limit must be 0 or more" }
        val filter = Filter("near", where = where, includeClosed = includeClosed)
        // Copies, which another thread cannot change meanwhile.
        val onlyKinds = kinds?.toSet()
        val onlyGroups = groups?.toSet()
        if (limit == 0 || onlyKinds?.isEmpty() == true || onlyGroups?.isEmpty() == true) return emptyList()

        return read { release, laid ->
            // By id, as a place on longitude 180 can be in both boxes.
            val found = HashMap<String, Double>()
            locate(release.database, laid, latitude, longitude, radiusKm, onlyKinds, onlyGroups) { id, location ->
                val distance = Geometry.distanceKm(latitude, longitude, location.lat, location.lon)
                if (distance <= radiusKm) found[id] = distance
            }
            // Sorted on distances and ids alone, so few records are read beyond those of the places returned.
            val sorted = found.entries.sortedWith(compareBy({ it.value }, { it.key }))
            readable(release.database, sorted, "id", { it.key }, { laid.places[it.key] }, { it.key }, limit, filter).map { (at, place) -> NearbyPlace(place, at.value) }
        }
    }

    /**
     * Places near a route, in the order a traveller passes them. A place is
     * given once, at the point of the route nearest to it, the first when the
     * route comes as near again. One whose record cannot be read, which no
     * release should hold, is left out.
     *
     * It takes longer the more points the route has and the wider `withinKm` is.
     *
     * @param route The route's points in the order of travel: the detailed line
     *   a routing service answers, not only the towns on the way, as between
     *   two points the route is taken to run straight. One point is a route too.
     * @param withinKm How far from the route to look, in kilometres in a straight line.
     * @param fromKm Look only at the route from this far along it, such as how far the traveller has come.
     * @param kinds Only these kinds. Null means every kind.
     * @param groups Only these groups. Null means every group.
     * @param limit The most places to return.
     * @param includeClosed Whether to include places whose [Place.status] is [PlaceStatus.CLOSED].
     * @param where Only places that pass these filters, such as `Where(cost = Where.Cost.FREE)`. Null means no filters.
     * @throws IllegalArgumentException when the route has no points, or a number is out of range.
     * @throws PlacesException when the database cannot be read.
     */
    public fun along(
        route: List<Location>,
        withinKm: Double = 5.0,
        fromKm: Double = 0.0,
        kinds: Set<Kind>? = null,
        groups: Set<PlaceGroup>? = null,
        limit: Int = 100,
        includeClosed: Boolean = false,
        where: Where? = null,
    ): List<RoutePlace> {
        // A copy, which another thread cannot change after the checks.
        val points = route.toList()
        require(points.isNotEmpty()) { "along: route must have at least one point" }
        require(points.all { it.isOnEarth }) { "along: each point's lat must be between -90 and 90 and lon between -180 and 180" }
        require(withinKm >= 0 && withinKm.isFinite()) { "along: withinKm must be a number 0 or more" }
        require(fromKm >= 0 && fromKm.isFinite()) { "along: fromKm must be a number 0 or more" }
        require(limit >= 0) { "along: limit must be 0 or more" }
        val filter = Filter("along", where = where, includeClosed = includeClosed)
        // Copies, which another thread cannot change meanwhile.
        val onlyKinds = kinds?.toSet()
        val onlyGroups = groups?.toSet()
        if (limit == 0 || onlyKinds?.isEmpty() == true || onlyGroups?.isEmpty() == true) return emptyList()

        val line = Route(points, withinKm, fromKm)
        return read { release, laid ->
            val found = HashMap<String, Route.Nearest>()
            for (part in line.parts) {
                locate(release.database, laid, part.centre.lat, part.centre.lon, part.radiusKm, onlyKinds, onlyGroups) { id, location ->
                    val nearest = line.nearest(location, part)
                    val before = found[id]
                    if (nearest.distanceKm <= withinKm && (before == null || nearest.isNearerThan(before))) found[id] = nearest
                }
            }
            val sorted = found.entries.sortedWith(compareBy({ it.value.alongKm }, { it.value.distanceKm }, { it.key }))
            readable(release.database, sorted, "id", { it.key }, { laid.places[it.key] }, { it.key }, limit, filter).map { (at, place) -> RoutePlace(place, at.value.distanceKm, at.value.alongKm) }
        }
    }

    /**
     * Places by name, best match first.
     *
     * Every word of `text` must start a word of the place's name, Label, kind,
     * suburb, nearest town or state, in any order: "lake epp", "dump point
     * broome". Capitals, accents and punctuation do not matter, "Mt" finds
     * "Mount" and "BIG4" finds "Big 4". A match on the name comes before the
     * others, and one that starts with the text before that.
     *
     * The first search of each release reads the words of every place, which
     * can take a few seconds on a phone and some 30 MB of memory. Later
     * searches are quick. A search made as the screen opens gets it done early.
     *
     * @param text What the person typed. With no letters or digits in it, nothing is found.
     * @param near Of matches as good as each other, the nearest to this point comes first. Null sorts them by name.
     * @param kinds Only these kinds. Null means every kind.
     * @param groups Only these groups. Null means every group.
     * @param limit The most places to return.
     * @param includeClosed Whether to include places whose [Place.status] is [PlaceStatus.CLOSED].
     * @param where Only places that pass these filters, such as `Where(cost = Where.Cost.FREE)`. Null means no filters.
     * @param bounds Only places in this box, such as the map on screen. Null means places anywhere.
     * @throws IllegalArgumentException when a number is out of range.
     * @throws PlacesException when the database cannot be read.
     */
    public fun search(text: String, near: Location? = null, kinds: Set<Kind>? = null, groups: Set<PlaceGroup>? = null, limit: Int = 20, includeClosed: Boolean = false, where: Where? = null, bounds: Bounds? = null): List<FoundPlace> {
        require(near == null || near.isOnEarth) { "search: lat must be between -90 and 90 and lon between -180 and 180" }
        require(limit >= 0) { "search: limit must be 0 or more" }
        val filter = Filter("search", where = where, includeClosed = includeClosed)
        bounds?.check("search")
        // Copies, which another thread cannot change meanwhile.
        val onlyKinds = kinds?.toSet()
        val onlyGroups = groups?.toSet()
        if (limit == 0 || onlyKinds?.isEmpty() == true || onlyGroups?.isEmpty() == true) return emptyList()

        return read { release, laid ->
            val found = release.searchIndex { index(release.database) }.search(text, near, bounds, onlyKinds, onlyGroups, laid.searchIndex, laid.replacedRows)
            readable(release.database, found, "rowid", { it.row }, { if (it.isOver) laid.places[it.id] else null }, { it.id }, limit, filter).map { (at, place) -> FoundPlace(place, at.distanceKm) }
        }
    }

    /**
     * How many places a search matches, and how many more its filters hide.
     * The parameters are as for [search], and it is as slow the first time.
     *
     * @throws IllegalArgumentException when a number is out of range.
     * @throws PlacesException when the database cannot be read.
     */
    public fun countSearch(text: String, bounds: Bounds? = null, kinds: Set<Kind>? = null, groups: Set<PlaceGroup>? = null, where: Where? = null, includeClosed: Boolean = false): SearchCounts {
        val filter = Filter("countSearch", kinds = kinds, groups = groups, where = where, includeClosed = includeClosed)
        val everything = Filter("countSearch", includeClosed = includeClosed)
        bounds?.check("countSearch")
        return read { release, laid ->
            val (own, found) = release.searchIndex { index(release.database) }.search(text, bounds = bounds, over = laid.searchIndex, without = laid.replacedRows).partition { it.isOver }
            fun count(filter: Filter) =
                own.count { filter.takesOwn(laid.places.getValue(it.id)) } + found.filter { filter.takes(it.id) }.map { it.row }.chunked(PAGE).sumOf { rows ->
                    if (filter.readsRecords) {
                        rows(release.database, "rowid", rows, filter, readsRecords = true).count { filter.takes(it) }
                    } else {
                        release.database.query("SELECT count(*) FROM places WHERE ${among("rowid", rows)} AND ${filter.sqlByKey}", rows + filter.values) { it.getInt(0) }.first()
                    }
                }
            val total = count(filter)
            SearchCounts(total, if (kinds == null && groups == null && where == null) 0 else count(everything) - total)
        }
    }

    // Maps and counts

    /**
     * Every place the filters let through, in brief and by id, for a map or a list.
     *
     * Without `bounds` it covers the whole release, up to 100,000 places,
     * which takes seconds on a phone. So call it off the main thread.
     *
     * @param bounds Only places in this box. Null means places anywhere.
     * @param kinds Only these kinds. Null means every kind.
     * @param groups Only these groups, such as [PlaceGroup.OVERNIGHT] for places to stay. Null means every group.
     * @param where Only places that pass these filters, such as `Where(cost = Where.Cost.FREE)`. Null means no filters.
     * @param includeClosed Whether to include places whose [PlaceSummary.status] is [PlaceStatus.CLOSED].
     * @throws IllegalArgumentException when a number is out of range.
     * @throws PlacesException when the database cannot be read.
     */
    public fun list(bounds: Bounds? = null, kinds: Set<Kind>? = null, groups: Set<PlaceGroup>? = null, where: Where? = null, includeClosed: Boolean = false): List<PlaceSummary> {
        val filter = Filter("list", bounds, kinds, groups, where, includeClosed)
        val places = ArrayList<PlaceSummary>()
        // One copy of each kind, status and so on for all the places of it.
        val words = HashMap<String, String>()
        read { release, laid -> each(release.database, laid, filter, readsRecords = true) { row -> if (filter.takes(row)) row.summary { words.getOrPut(it) { it } }?.let(places::add) } }
        return places.apply { sortBy { it.id } }
    }

    /**
     * How many places the filters let through, by kind and by their answers to
     * `facts`, and how many more only do not say.
     *
     * The other parameters are as for [list]. Call it off the main thread, as
     * it reads the record of each place it counts when it is given `facts` or filters.
     *
     * @throws IllegalArgumentException when a number is out of range.
     * @throws PlacesException when the database cannot be read.
     */
    public fun counts(
        facts: Set<YesNoFact> = emptySet(),
        bounds: Bounds? = null,
        kinds: Set<Kind>? = null,
        groups: Set<PlaceGroup>? = null,
        where: Where? = null,
        includeClosed: Boolean = false,
    ): PlaceCounts {
        val filter = Filter("counts", bounds, kinds, groups, where, includeClosed)
        // A copy, which another thread cannot change after the check.
        val asked = facts.toList()
        Filter.checkNames(asked, "counts: facts")
        val yes = IntArray(asked.size)
        val no = IntArray(asked.size)
        val byKind = HashMap<Kind, Int>()
        var unknown = 0
        read { release, laid ->
            if (asked.isEmpty() && filter.isAllSql) {
                fun add(kind: String?, count: Int) {
                    val key = Kind(kind.orEmpty())
                    byKind[key] = (byKind[key] ?: 0) + count
                }
                val sql = "SELECT CASE WHEN length(kind) <= 10000 THEN kind END, count(*) FROM places WHERE"
                release.database.query("$sql ${filter.sql} GROUP BY kind", filter.values) { add(it.textOrNull(0), it.getInt(1)) }
                // Fewer at a time when the filter has many values of its own, as SQLite takes 999 `?` in all.
                for (some in laid.replaced.chunked((999 - filter.values.size).coerceIn(1, PAGE))) {
                    release.database.query("$sql ${among("id", some)} AND ${filter.sqlByKey} GROUP BY kind", some + filter.values) { add(it.textOrNull(0), -it.getInt(1)) }
                }
                for (row in laid.places.values) if (filter.takesOwn(row)) add(row.kind, 1)
                byKind.values.removeAll { it == 0 }
                return@read
            }
            each(release.database, laid, filter, readsRecords = asked.isNotEmpty() || filter.readsRecords) { row ->
                if (filter.takes(row)) {
                    val kind = Kind(row.kind.orEmpty())
                    byKind[kind] = (byKind[kind] ?: 0) + 1
                    asked.forEachIndexed { i, fact ->
                        when (row.record?.facts?.get(fact.value)) {
                            true -> yes[i] += 1
                            false -> no[i] += 1
                        }
                    }
                } else if (filter.leavesOutUnknown && filter.takes(row, withUnknown = true)) {
                    unknown += 1
                }
            }
        }
        val total = byKind.values.sum()
        return PlaceCounts(total, unknown, byKind, asked.withIndex().associate { (i, fact) -> fact to PlaceCounts.Answers(yes[i], no[i], total - yes[i] - no[i]) })
    }

    /**
     * How many places there are: the release's, with the app's own data over them.
     *
     * @throws PlacesException when the database cannot be read.
     */
    public fun count(): Int = read { release, laid -> release.database.query("SELECT count(*) FROM places") { it.getInt(0) }.first() - laid.replaced.size + laid.places.size }

    /**
     * Every place, by id.
     *
     * This reads every record, around 100,000 of them, which takes seconds and
     * more memory than many phones give an app. Use [near] and [get] where you
     * can, or [forEach] to go through them one at a time. A place whose record
     * cannot be read is left out, as from [near].
     *
     * @throws PlacesException when the database cannot be read.
     */
    public fun all(): List<Place> = ArrayList<Place>().also { places -> forEach { places += it } }.apply { sortBy { it.id } }

    /**
     * Calls `action` with every place, in no set order, holding only a few at
     * a time. A place whose record cannot be read is left out. All come from
     * the release that is open at the start, whatever [update] does meanwhile.
     *
     * @throws PlacesException when the database cannot be read.
     */
    public fun forEach(action: (Place) -> Unit) {
        // The release is held throughout, so an update cannot take it away half way.
        read { release, laid ->
            for (row in laid.places.values) row.text?.let(::readable)?.let(action)
            pages(release.database, RECORD, { if (it.getLong(0) in laid.replacedRows) null else it.textOrNull(1) }) { records -> for (record in records) record?.let(::readable)?.let(action) }
        }
    }

    // Reading

    private fun open(): OpenRelease = updater.copies.read ?: throw IllegalStateException("the places were closed")

    /** Runs `use` on the open release, which stays open until it is done, and the app's own data over it. */
    private inline fun <T> read(use: (OpenRelease, Laid) -> T): T {
        while (true) {
            val release = open()
            // One that has just been replaced: the new one is there by now.
            if (!release.acquire()) continue
            try {
                return use(release, release.laid { updater.own })
            } catch (error: PlacesException) {
                if (error.cause is SQLiteDatabaseCorruptException) updater.noteDamage(release)
                throw error
            } finally {
                release.release()
            }
        }
    }

    /** Every row of the places, a few at a time, so other threads' calls get their turn on the connection. */
    private fun <T> pages(database: SQLiteDatabase, columns: String, read: (Cursor) -> T, use: (List<T>) -> Unit) {
        // By rowid, which always moves on, whatever a damaged id holds.
        var last = Long.MIN_VALUE
        while (true) {
            val rows = database.query("SELECT rowid, $columns FROM places WHERE rowid > ? ORDER BY rowid LIMIT $PAGE", listOf(last)) { it.getLong(0) to read(it) }
            val next = rows.lastOrNull()?.first ?: return
            // A damaged file can answer rows out of order, which would never end.
            if (next <= last) throw SQLiteDatabaseCorruptException("its rows are out of order").let { PlacesException("the database could not be read: ${it.message}", it) }
            last = next
            use(rows.map { it.second })
        }
    }

    private fun index(database: SQLiteDatabase): SearchIndex {
        val index = SearchIndex.Builder()
        pages(database, "${SearchIndex.COLUMNS}, $RECORD", index::add) { }
        return index.build()
    }

    private val Location.isOnEarth get() = lat in -90.0..90.0 && lon in -180.0..180.0

    /**
     * Calls `use` with each place in the boxes around a circle: every one in
     * the circle, and some that are not. A place on longitude 180 can come twice.
     */
    private fun locate(
        database: SQLiteDatabase,
        laid: Laid,
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
        kinds: Set<Kind>?,
        groups: Set<PlaceGroup>?,
        use: (String, Location) -> Unit,
    ) {
        val sql = StringBuilder("SELECT id, lat, lon FROM places WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?")
        val wanted = ArrayList<String>()
        for ((column, values) in listOf("kind" to kinds, "\"group\"" to groups)) {
            if (values == null) continue
            // With `+`, SQLite looks by position. It would otherwise read every place of the kind, which is quicker only for a wide circle.
            sql.append(" AND ${if (radiusKm < 300) "+" else ""}$column IN (${values.joinToString(", ") { "?" }})")
            values.mapTo(wanted) { it.value }
        }
        for (box in Geometry.boxes(latitude, longitude, radiusKm)) {
            laid.inBox(box) { row, location ->
                if ((kinds == null || kinds.any { it.value == row.kind }) && (groups == null || groups.any { it.value == row.group })) row.id?.let { use(it, location) }
            }
            database.query(sql.toString(), listOf(box.south, box.north, box.west, box.east) + wanted) { row ->
                val id = row.textOrNull(0)
                val lat = row.doubleOrNull(1)
                val lon = row.doubleOrNull(2)
                if (id != null && lat != null && lon != null && id !in laid.replaced) use(id, Location(lat, lon))
            }
        }
    }

    /** The rows whose `column`, `id` or `rowid`, is one of up to [PAGE] keys and for which the filter's SQL holds, in no set order. */
    private fun rows(database: SQLiteDatabase, column: String, keys: List<Any>, filter: Filter, readsRecords: Boolean): List<PlaceRow> {
        val sql = "SELECT ${PlaceRow.COLUMNS}, ${if (readsRecords) RECORD else "NULL"} FROM places WHERE ${among(column, keys)} AND ${filter.sqlByKey}"
        return database.query(sql, keys + filter.values) { PlaceRow(it) }
    }

    /** Calls `use` with every row for which the filter's columns and ids hold, the app's own places among them. Records are read a few at a time, so other threads' calls get their turn on the connection. */
    private inline fun each(database: SQLiteDatabase, laid: Laid, filter: Filter, readsRecords: Boolean, use: (PlaceRow) -> Unit) {
        for (row in laid.places.values) if (filter.holdsFor(row)) use(row)
        filter.ids?.let { ids ->
            for (some in ids.filter { it !in laid.replaced }.chunked(PAGE)) rows(database, "id", some, filter, readsRecords).forEach(use)
            return
        }
        val found = database.query("SELECT rowid, CASE WHEN length(id) <= 10000 THEN id END FROM places WHERE ${filter.sql}", filter.values) { row -> row.getLong(0).takeIf { it !in laid.replacedRows && filter.takes(row.textOrNull(1).orEmpty()) } }
        for (some in found.filterNotNull().sorted().chunked(PAGE)) rows(database, "rowid", some, filter, readsRecords).forEach(use)
    }

    /**
     * The first `limit` of the places found that pass the filter, each found
     * by its `column`, `id` or `rowid`, or by `own` among the app's own. One whose record cannot be read is left out.
     */
    private fun <T> readable(database: SQLiteDatabase, found: List<T>, column: String, key: (T) -> Any, own: (T) -> PlaceRow?, id: (T) -> String, limit: Int, filter: Filter): List<Pair<T, Place>> {
        val places = ArrayList<Pair<T, Place>>()
        val wanted = found.filter { filter.takes(id(it)) }
        var at = 0
        var size = minOf(limit, PAGE)
        while (at < wanted.size && places.size < limit) {
            val some = wanted.subList(at, minOf(at + size, wanted.size))
            val rows = rows(database, column, some.filter { own(it) == null }.map(key), filter, readsRecords = true).associateBy<_, Any?> { if (column == "rowid") it.row else it.id }
            for (one in some) {
                if (places.size == limit) break
                val mine = own(one)
                val row = if (mine != null) mine.takeIf(filter::takesOwn) else rows[key(one)]?.takeIf { filter.takes(it) }
                val place = row?.text?.let(::readable) ?: continue
                places += one to place
            }
            at += some.size
            // More at a time where few pass, so a filter that leaves out most places takes few queries.
            size = minOf(size * 2, PAGE)
        }
        return places
    }

    /** The id a stored id points at now, with the app's own data over the release. */
    private fun resolve(database: SQLiteDatabase, laid: Laid, id: String): String? {
        val to = laid.follow(id)
        val now = if (to in laid.places) to else inRelease(database, to)
        return now?.takeIf { !laid.isHidden(it) }
    }

    /** The id a place of the release has now. */
    private fun inRelease(database: SQLiteDatabase, id: String): String? {
        if (database.query("SELECT 1 FROM places WHERE id = ?", listOf(id)) { }.isNotEmpty()) return id
        return database.query("SELECT p.id FROM merged m JOIN places p ON p.id = m.merged_into WHERE m.id = ?", listOf(id)) { it.textOrNull(0) }.firstOrNull()
    }

    /** The release's place with an id it has. */
    private fun record(database: SQLiteDatabase, id: String): Place? {
        // In a list, as a record that is not text, or too long, is null.
        val found = database.query("SELECT $RECORD FROM places WHERE id = ?", listOf(id)) { it.textOrNull(0) }.ifEmpty { return null }
        // Not null, which says the place was removed.
        return Place.fromRecord(found.first() ?: throw PlacesException("the record of $id is not text that can be read"))
    }

    /** The place, or null when its record is not one that can be read. */
    private fun readable(record: String): Place? =
        try {
            Place.fromRecord(record)
        } catch (_: PlacesException) {
            null
        }

    public companion object {
        /** The newest `format_version` this package reads. Releases of this format or lower are read, whatever their `format_minor`. */
        public const val SUPPORTED_FORMAT_VERSION: Int = 13

        /** The database layouts (`layout_version`) this package reads. A release of any other layout is refused. */
        @JvmField
        public val SUPPORTED_LAYOUT_VERSIONS: List<Int> = listOf(3)

        /** Where the data repository publishes the newest release's manifest. */
        public const val DEFAULT_MANIFEST_URL: String = "https://github.com/opencampingdb/data/releases/latest/download/manifest.json"

        /** [open] checks for a newer release at most this often: one hour, as the data repository asks. [update] always checks. */
        public const val CHECK_INTERVAL_MS: Long = 60 * 60 * 1000

        /** How long [open] waits after a check that could not store its release (a full disk, say), as each one downloads the same files. */
        internal const val CHECK_INTERVAL_WHEN_FULL_MS: Long = 24 * CHECK_INTERVAL_MS

        /**
         * Opens the newest release the device has, or downloads the latest one.
         *
         * With a copy in the folder or bundled with the app, it opens the newer
         * of the two at once, and then checks for a newer release without making
         * you wait. With no copy at all it downloads the latest release, about
         * 25 MB, and waits for it.
         *
         * Keep one `Places` per folder at a time, in one process: opening
         * tidies away files another one is still writing.
         *
         * @param folder Where the release is kept, a folder used for nothing
         *   else: the package removes files it takes for its own leftovers there.
         *   Defaults to one of its own under [Context.getNoBackupFilesDir], which the system never clears or backs up.
         * @param bundled A release shipped inside the app, so the first launch works with no network.
         * @param checksForUpdates Whether to check for a newer release when
         *   there is already a copy, at most once an hour ([CHECK_INTERVAL_MS]), or a day after one that found the disk full or could not store its release.
         *   With false, nothing is fetched unless there is no copy at all, and you call [update] when you choose.
         * @param downloadsWhenMissing Whether to download the latest release
         *   when there is no copy at all. With false, `open` throws an
         *   [OpenException] with [OpenException.isNoCopy] instead. With `checksForUpdates` false too, it makes no request.
         * @param holdsUpdates Whether a newer release that has been downloaded, checked and stored waits for [swapIn]
         *   rather than being swapped in at once, unless a read has found the open one damaged. The next launch opens
         *   the newer one either way. While one waits, a second database of about 150 MB is on disk.
         * @param own The app's own places and edits, laid over the release from the start: see [setOwn].
         * @param manifestUrl The manifest to follow. Must be https.
         * @param downloader Makes the requests. Defaults to [HttpDownloader].
         * @param rewriteUrl Changes a data file's url before it is fetched, for
         *   example to go through your own server. The result must be a valid https url. The
         *   manifest's own url for the file is checked first, and what is downloaded is always checked against the manifest.
         * @param onUpdate Called with the result each time a check finishes, the
         *   one opening starts included, but not the download that opening waits
         *   for. It is called on no particular thread, and not after [close].
         * @throws OpenException when there is no copy to open and none could be, or was to be, downloaded.
         * @throws IllegalArgumentException for a `manifestUrl` that is not https, or `own` data that is not right.
         */
        public suspend fun open(
            context: Context,
            folder: File? = null,
            bundled: BundledRelease? = null,
            checksForUpdates: Boolean = true,
            downloadsWhenMissing: Boolean = true,
            holdsUpdates: Boolean = false,
            own: OwnData = OwnData(),
            manifestUrl: String = DEFAULT_MANIFEST_URL,
            downloader: ReleaseDownloader = HttpDownloader(),
            rewriteUrl: ((String) -> String)? = null,
            onUpdate: ((UpdateResult) -> Unit)? = null,
        ): Places {
            val settings = Updater.Settings(bundled, manifestUrl, rewriteUrl, downloader, onUpdate, holdsUpdates = holdsUpdates, own = CheckedOwn(own))
            return open({ FileStore(folder ?: File(context.noBackupFilesDir, "opencampingdb")) }, settings, checksForUpdates, downloadsWhenMissing)
        }

        internal suspend fun open(store: () -> FileStore, settings: Updater.Settings, checksForUpdates: Boolean, downloadsWhenMissing: Boolean = true): Places {
            require(Downloads.containing(settings.manifestUrl) != null) { "manifestUrl must be https, with no user name or relative parts" }
            val made =
                try {
                    withContext(Dispatchers.IO) { store() }
                } catch (error: IOException) {
                    throw OpenException(UpdateFailure.STORAGE, "the folder could not be made: ${error.message}")
                }
            val updater = Updater(made, settings)
            updater.open(checksForUpdates, downloadsWhenMissing)
            return Places(updater)
        }
    }
}
