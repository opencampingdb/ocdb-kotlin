package io.github.opencampingdb.places

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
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
     * Once a day is plenty. Calls made while one runs share it. Cancelling the
     * calling coroutine stops the run, unless another call, or the check
     * [open] started, is also waiting for it.
     */
    public suspend fun update(): UpdateResult = updater.update()

    /** Stops a check that is running and closes the database. The files stay for the next [open]. */
    override fun close(): Unit = updater.close()

    // Places

    /**
     * The place with this id, following a merged id to the place it became.
     * Null when the id was removed.
     *
     * @throws PlacesException when the database or the place's record cannot be read.
     */
    public operator fun get(id: String): Place? =
        read { database ->
            val now = resolve(database, id) ?: return null
            val row = row(database, now) ?: return null
            // Not null, which says the place was removed.
            Place.fromRecord(row.record ?: throw PlacesException("the record of $now is not text that can be read"))
        }

    /**
     * The id a stored id points at now: itself, or the place it was merged
     * into. Null when it was removed. Use it to move a saved favourite or note.
     *
     * @throws PlacesException when the database cannot be read.
     */
    public fun resolveId(id: String): String? = read { resolve(it, id) }

    /**
     * Places within a distance of a point, nearest first. One whose record
     * cannot be read, which no release should hold, is left out. [get] throws for it.
     *
     * @param radiusKm How far to look, in kilometres.
     * @param kinds Only these kinds. Null means every kind.
     * @param groups Only these groups, such as [PlaceGroup.OVERNIGHT] for places to stay. Null means every group.
     * @param limit The most places to return.
     * @throws IllegalArgumentException when a number is out of range.
     * @throws PlacesException when the database cannot be read.
     */
    public fun near(latitude: Double, longitude: Double, radiusKm: Double = 25.0, kinds: Set<Kind>? = null, groups: Set<PlaceGroup>? = null, limit: Int = 50): List<NearbyPlace> {
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0) { "near: latitude must be between -90 and 90 and longitude between -180 and 180" }
        require(radiusKm >= 0 && radiusKm.isFinite()) { "near: radiusKm must be a number 0 or more" }
        require(limit >= 0) { "near: limit must be 0 or more" }
        if (limit == 0 || kinds?.isEmpty() == true || groups?.isEmpty() == true) return emptyList()

        val sql = StringBuilder("SELECT id, lat, lon FROM places WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?")
        val wanted = ArrayList<String>()
        for ((column, values) in listOf("kind" to kinds, "\"group\"" to groups)) {
            if (values == null) continue
            sql.append(" AND $column IN (${values.joinToString(", ") { "?" }})")
            values.mapTo(wanted) { it.value }
        }
        return read { database ->
            // By id, as a place on longitude 180 can be in both boxes.
            val found = HashMap<String, Double>()
            for (box in Geometry.boxes(latitude, longitude, radiusKm)) {
                query(database, sql.toString(), listOf(box.south, box.north, box.west, box.east) + wanted) { row ->
                    val id = row.textOrNull(0)
                    val lat = row.doubleOrNull(1)
                    val lon = row.doubleOrNull(2)
                    if (id != null && lat != null && lon != null) {
                        val distance = Geometry.distanceKm(latitude, longitude, lat, lon)
                        if (distance <= radiusKm) found[id] = distance
                    }
                }
            }
            // Sorted on distances and ids alone, so only the records of the places returned are read.
            found.entries.sortedWith(compareBy({ it.value }, { it.key })).asSequence()
                .mapNotNull { (id, distance) -> row(database, id)?.record?.let(::readable)?.let { NearbyPlace(it, distance) } }
                .take(limit).toList()
        }
    }

    /**
     * How many places the release holds.
     *
     * @throws PlacesException when the database cannot be read.
     */
    public fun count(): Int = read { database -> query(database, "SELECT count(*) FROM places") { it.getInt(0) }.first() }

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
        read { database ->
            // By rowid, which always moves on, whatever a damaged id holds.
            var last = Long.MIN_VALUE
            while (true) {
                // A few at a time, and read into places afterwards, so other threads' calls get their turn on the connection.
                val rows = query(database, "SELECT rowid, $RECORD FROM places WHERE rowid > ? ORDER BY rowid LIMIT 500", listOf(last)) { it.getLong(0) to it.textOrNull(1) }
                last = rows.lastOrNull()?.first ?: return
                for ((_, record) in rows) record?.let(::readable)?.let(action)
            }
        }
    }

    // Reading

    private fun open(): OpenRelease = updater.current ?: throw IllegalStateException("the places were closed")

    /** Runs `use` on the open release, which stays open until it is done. */
    private inline fun <T> read(use: (SQLiteDatabase) -> T): T {
        while (true) {
            val release = open()
            // One that has just been replaced: the new one is there by now.
            if (!release.acquire()) continue
            try {
                return use(release.database)
            } finally {
                release.release()
            }
        }
    }

    /** Every row a query answers, with SQLite's errors as this package's own. */
    private fun <T> query(database: SQLiteDatabase, sql: String, values: List<Any> = emptyList(), read: (Cursor) -> T): List<T> =
        try {
            database.rows(sql, values, read)
        } catch (error: SQLiteException) {
            throw PlacesException("the database could not be read: ${error.message}", error)
        } catch (error: IllegalStateException) {
            // What Android 7 and 8 throw for a row they cannot fit in memory.
            throw PlacesException("the database could not be read: ${error.message}", error)
        }

    private fun resolve(database: SQLiteDatabase, id: String): String? {
        if (query(database, "SELECT 1 FROM places WHERE id = ?", listOf(id)) { }.isNotEmpty()) return id
        return query(database, "SELECT p.id FROM merged m JOIN places p ON p.id = m.merged_into WHERE m.id = ?", listOf(id)) { it.textOrNull(0) }.firstOrNull()
    }

    /** A place's row. The record is null when it is not text, or too long. */
    private class Row(val record: String?)

    private fun row(database: SQLiteDatabase, id: String): Row? = query(database, "SELECT $RECORD FROM places WHERE id = ?", listOf(id)) { Row(it.textOrNull(0)) }.firstOrNull()

    /** The place, or null when its record is not one that can be read. */
    private fun readable(record: String): Place? =
        try {
            Place.fromRecord(record)
        } catch (_: PlacesException) {
            null
        }

    public companion object {
        /** The record, or null when it is over 60 times the longest there is: Android fails to read a row over 2 MB. */
        private const val RECORD = "CASE WHEN length(record) <= 400000 THEN record END"

        /** The newest `format_version` this package reads. Releases of this format or lower are read, whatever their `format_minor`. */
        public const val SUPPORTED_FORMAT_VERSION: Int = 13

        /** The database layouts (`layout_version`) this package reads. A release of any other layout is refused. */
        @JvmField
        public val SUPPORTED_LAYOUT_VERSIONS: List<Int> = listOf(3)

        /** Where the data repository publishes the newest release's manifest. */
        public const val DEFAULT_MANIFEST_URL: String = "https://github.com/opencampingdb/data/releases/latest/download/manifest.json"

        /** [open] checks for a newer release at most this often: one hour, as the data repository asks. [update] always checks. */
        public const val CHECK_INTERVAL_MS: Long = 60 * 60 * 1000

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
         *   there is already a copy, at most once an hour ([CHECK_INTERVAL_MS]).
         *   With false, nothing is fetched unless there is no copy at all, and you call [update] when you choose.
         * @param manifestUrl The manifest to follow. Must be https.
         * @param downloader Makes the requests. Defaults to [HttpDownloader].
         * @param rewriteUrl Changes a data file's url before it is fetched, for
         *   example to go through your own server. The result must be a valid https url. The
         *   manifest's own url for the file is checked first, and what is downloaded is always checked against the manifest.
         * @param onUpdate Called with the result each time a check finishes, the
         *   one opening starts included, but not the download that opening waits
         *   for. It is called on no particular thread, and not after [close].
         * @throws OpenException when there is no copy to open and none could be downloaded.
         * @throws IllegalArgumentException for a `manifestUrl` that is not https.
         */
        public suspend fun open(
            context: Context,
            folder: File? = null,
            bundled: BundledRelease? = null,
            checksForUpdates: Boolean = true,
            manifestUrl: String = DEFAULT_MANIFEST_URL,
            downloader: ReleaseDownloader = HttpDownloader(),
            rewriteUrl: ((String) -> String)? = null,
            onUpdate: ((UpdateResult) -> Unit)? = null,
        ): Places {
            val settings = Updater.Settings(bundled, manifestUrl, rewriteUrl, downloader, onUpdate)
            return open({ FileStore(folder ?: File(context.noBackupFilesDir, "opencampingdb")) }, settings, checksForUpdates)
        }

        internal suspend fun open(store: () -> FileStore, settings: Updater.Settings, checksForUpdates: Boolean): Places {
            require(Downloads.containing(settings.manifestUrl) != null) { "manifestUrl must be https, with no user name or relative parts" }
            val made =
                try {
                    withContext(Dispatchers.IO) { store() }
                } catch (error: IOException) {
                    throw OpenException(UpdateFailure.STORAGE, "the folder could not be made: ${error.message}")
                }
            val updater = Updater(made, settings)
            updater.open(checksForUpdates)
            return Places(updater)
        }
    }
}
