package io.github.opencampingdb.places

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPOutputStream

const val MANIFEST_URL = "https://example.org/releases/latest/download/manifest.json"

/** Ids in the fixture, by what the tests use them for. */
object Id {
    const val NAMED_CAMP = "ocdb_01J00000000000000000000001"
    const val LABELLED = "ocdb_01J00000000000000000000002"
    const val TOILET = "ocdb_01J00000000000000000000003"
    const val DUMP_POINT = "ocdb_01J00000000000000000000004"
    const val CARAVAN_PARK = "ocdb_01J00000000000000000000005"
    const val KEPT = "ocdb_01J00000000000000000000006"
    const val UNKNOWN_KIND = "ocdb_01J00000000000000000000007"
    const val FAR_AWAY = "ocdb_01J00000000000000000000008"
    const val ADDED = "ocdb_01J00000000000000000000010"
    const val MERGED = "ocdb_01J00000000000000000000099"
    const val REMOVED = "ocdb_01J00000000000000000000077"
}

fun fixture(name: String): ByteArray = checkNotNull(Id::class.java.getResourceAsStream("/fixtures/$name")) { "no fixture $name" }.use { it.readBytes() }

private fun ndjson(name: String) = fixture(name).decodeToString().lines().filter { it.isNotBlank() }.map(::JSONObject)

fun fixturePlaces(): List<JSONObject> = ndjson("places.ndjson")

/** The fixture's places with the named camp renamed and one place added, as release 2 has them. */
fun release2Places(): List<JSONObject> {
    val places = fixturePlaces()
    val added = JSONObject(places[0].toString()).put("id", Id.ADDED).put("name", "New Camp")
    places[0].put("name", "Wattle Flat Camping Area")
    return places + added
}

/** Release n is made on the nth of December 2026. */
fun dataVersion(n: Int): String = "202612${padded(n, 2)}T000000Z-${padded(n, 7)}"

fun padded(n: Int, width: Int): String = n.toString().padStart(width, '0')

fun gzip(data: ByteArray): ByteArray = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(data) } }.toByteArray()

fun sha256(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

fun assertThrows(type: Class<out Throwable>, message: String = "", body: () -> Unit) {
    try {
        body()
    } catch (error: Throwable) {
        assertTrue("threw $error $message", type.isInstance(error))
        return
    }
    fail("nothing was thrown $message")
}

/** Runs a test, then closes what it opened and removes its folders. */
internal fun test(body: suspend TestScope.() -> Unit) {
    val scope = TestScope()
    try {
        runBlocking { withTimeout(60_000) { scope.body() } }
    } finally {
        scope.finish()
    }
}

/** A folder and what the package keeps in it. */
class TestFolder(val file: File) {
    val files: List<String> get() = file.list().orEmpty().sorted()
    val databases: List<String> get() = files.filter { it.endsWith(".db") }

    /** What the package keeps in the folder, and anything else named. */
    fun expected(vararg others: String): List<String> = (listOf("database.json", "last-check.json", named()) + others).sorted()

    /** The file `database.json` names. */
    fun named(): String = JSONObject(File(file, "database.json").readText()).getString("file")

    fun write(name: String, text: String) = File(file, name).writeText(text)
}

/** Runs SQL, one statement at a time, on a database it makes if need be. */
fun makeDatabase(file: File, sql: List<String>, body: (SQLiteDatabase) -> Unit = { }) {
    if (!file.exists()) file.createNewFile()
    openDatabase(file, readOnly = false).use { database ->
        sql.forEach(database::execSQL)
        body(database)
    }
}

/** The tables of the data repository's pipeline/database.py that the package reads, at layout 3. */
private val schema = listOf(
    """CREATE TABLE release (id INTEGER PRIMARY KEY CHECK (id = 1), data_version TEXT NOT NULL, release TEXT NOT NULL, generated TEXT NOT NULL,
    format_version INTEGER NOT NULL, format_minor INTEGER NOT NULL, layout_version INTEGER NOT NULL, licence TEXT NOT NULL, attribution TEXT NOT NULL)""",
    """CREATE TABLE places (id TEXT PRIMARY KEY NOT NULL, name TEXT, kind TEXT NOT NULL, "group" TEXT NOT NULL, lat REAL NOT NULL, lon REAL NOT NULL,
    status TEXT NOT NULL, state TEXT, standing TEXT, rating_count INTEGER, rating_mean REAL, updated TEXT NOT NULL, record TEXT NOT NULL)""",
    "CREATE TABLE merged (id TEXT PRIMARY KEY NOT NULL, merged_into TEXT NOT NULL)",
    "CREATE INDEX places_kind ON places (kind)",
    "CREATE INDEX places_group ON places (\"group\")",
    "CREATE INDEX places_lat_lon ON places (lat, lon)",
)

/** A release with its SQLite database and changesets, made in `folder` from the fixture. */
class TestRelease(
    private val folder: File,
    n: Int = 1,
    places: List<JSONObject> = fixturePlaces(),
    merged: List<JSONObject> = ndjson("merged.ndjson"),
    /** Earlier releases to make changesets from. */
    from: List<TestRelease> = emptyList(),
    daily: List<TestRelease> = emptyList(),
    /** A release whose changesets are listed too, as the data repository does. */
    carry: TestRelease? = null,
    layout: Int = 3,
    formatVersion: Int = 13,
    /** The format and layout the manifest gives, when they are to differ from the database's. */
    manifestFormat: Int = formatVersion,
    manifestLayout: Int = layout,
    val dataVersion: String = dataVersion(n),
    manifestVersion: String = dataVersion,
    generated: String = "2026-12-${padded(n, 2)}T00:00:00Z",
    edit: (JSONObject) -> Unit = { },
) {
    val files = HashMap<String, ByteArray>()
    private val tag = "data-202612${padded(n, 2)}T000000Z"
    val databaseUrl = "https://example.org/releases/$tag/ocdb.sqlite.gz"
    val changesetUrls = ArrayList<String>()

    /** The unpacked database. */
    val database = File(folder, "ocdb.sqlite")
    val manifest = JSONObject(fixture("manifest.json").decodeToString())

    init {
        makeDatabase(database, schema) { db ->
            db.beginTransaction()
            db.execSQL(
                "INSERT INTO release VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any>(dataVersion, tag, generated, formatVersion, 5, layout, manifest.getString("licence"), manifest.getString("attribution")),
            )
            for (place in places) {
                val location = place.getJSONObject("location")
                db.execSQL(
                    "INSERT INTO places VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL, ?, ?)",
                    arrayOf<Any?>(
                        place.getString("id"), place.opt("name") as? String, place.getString("kind"), place.getString("group"), location.getDouble("lat"),
                        location.getDouble("lon"), place.getString("status"), place.opt("state") as? String, place.opt("standing") as? String,
                        place.getString("updated"), place.toString(),
                    ),
                )
            }
            for (line in merged) db.execSQL("INSERT INTO merged VALUES (?, ?)", arrayOf(line.getString("id"), line.getString("merged_into")))
            db.setTransactionSuccessful()
            db.endTransaction()
        }
        manifest.put("data_version", manifestVersion).put("release", tag).put("generated", generated)
            .put("format_version", manifestFormat).put("layout_version", manifestLayout).put("database", publish(database.readBytes(), databaseUrl))
        val changesets = JSONArray(carry?.manifest?.getJSONArray("changesets")?.toString() ?: "[]")
        for ((list, day) in listOf(from to false, daily to true)) {
            for (previous in list) {
                val url = "https://example.org/releases/$tag/changeset-${if (day) "day-" else ""}${previous.dataVersion}.bin.gz"
                changesets.put(publish(makeChangeset(previous.database, database), url).put("from", previous.dataVersion).put("to", dataVersion).put("day", day))
                changesetUrls += url
            }
        }
        manifest.put("changesets", changesets)
        edit(manifest)
    }

    private fun publish(data: ByteArray, url: String): JSONObject {
        val packed = gzip(data)
        files[url] = packed
        return JSONObject().put("file", url.substringAfterLast('/')).put("url", url).put("sha256", sha256(packed)).put("bytes", packed.size).put("unpacked_bytes", data.size)
    }

    /** The release as an app ships it. */
    fun bundled(gzipped: Boolean = false): BundledRelease {
        val text = manifest.toString()
        return BundledRelease({ text.byteInputStream() }, { if (gzipped) ByteArrayInputStream(files.getValue(databaseUrl)) else database.inputStream() })
    }
}

/**
 * The changeset that turns one database into another, in the format of
 * SQLite's session extension. `changeset.bin` in the fixtures is one the extension itself made.
 */
private fun makeChangeset(old: File, new: File): ByteArray {
    val bytes = ByteArrayOutputStream()
    val out = DataOutputStream(bytes)
    fun rows(file: File, table: String): List<List<Any?>> =
        openDatabase(file, readOnly = true).use { database ->
            database.rows("SELECT * FROM $table") { row ->
                List(row.columnCount) {
                    when (row.getType(it)) {
                        Cursor.FIELD_TYPE_NULL -> null
                        Cursor.FIELD_TYPE_INTEGER -> row.getLong(it)
                        Cursor.FIELD_TYPE_FLOAT -> row.getDouble(it)
                        else -> row.getString(it)
                    }
                }
            }
        }
    fun put(value: Any?) {
        when (value) {
            null -> out.write(5)
            is Long -> { out.write(1); out.writeLong(value) }
            is Double -> { out.write(2); out.writeDouble(value) }
            else -> {
                val text = (value as String).encodeToByteArray()
                out.write(3)
                generateSequence(text.size) { (it ushr 7).takeIf { rest -> rest > 0 } }.toList().asReversed().let { groups ->
                    groups.forEachIndexed { index, group -> out.write((group and 0x7f) or if (index < groups.lastIndex) 0x80 else 0) }
                }
                out.write(text)
            }
        }
    }
    for (table in listOf("release", "places", "merged")) {
        val before = rows(old, table)
        val after = rows(new, table)
        val columns = (before + after).first().size
        out.write('T'.code)
        out.write(columns)
        repeat(columns) { out.write(if (it == 0) 1 else 0) }
        out.write(table.encodeToByteArray() + 0)
        for ((operation, changed) in listOf(9 to before - after.toSet(), 18 to after - before.toSet())) {
            for (row in changed) {
                out.write(operation)
                out.write(0)
                row.forEach(::put)
            }
        }
    }
    return bytes.toByteArray()
}

/** A fake server: serves what is published on it and records each request. */
class Server : ReleaseDownloader {
    private val files = HashMap<String, ByteArray>()
    private val damaged = HashSet<String>()
    private val asked = CopyOnWriteArrayList<String>()

    @Volatile var isOffline = false

    /** While held, requests wait. */
    @Volatile var isHeld = false

    val requests: List<String> get() = asked.toList()

    fun forgetRequests() = asked.clear()

    /** The url answers with its last byte changed, as a damaged download would. */
    fun damage(url: String) = synchronized(this) { damaged += url }

    fun repair(url: String) = synchronized(this) { damaged -= url }

    fun serve(url: String, data: ByteArray) = synchronized(this) { files[url] = data }

    fun publish(release: TestRelease): TestRelease {
        release.files.forEach(::serve)
        serve(MANIFEST_URL, release.manifest.toString().encodeToByteArray())
        return release
    }

    override suspend fun fetch(url: String): ByteArray {
        asked += url
        while (isHeld) delay(2)
        return synchronized(this) {
            if (isOffline) throw IOException("the network is off")
            val data = files[url] ?: throw IOException("$url: HTTP 404")
            if (url in damaged) data.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 0xff).toByte() } else data
        }
    }

    override suspend fun download(url: String, file: File) = file.writeBytes(fetch(url))
}

/** A folder where chosen steps fail. */
internal class FaultyStore(folder: File) : FileStore(folder) {
    @Volatile var failsApply = false
    @Volatile var applyError: Exception = Changeset.Malformed("the apply failed")
    @Volatile var failsUnpack = false
    @Volatile var space: Long? = null
    @Volatile var failsPointer = false

    /** The pointer is written, then the write reports a failure. */
    @Volatile var failsPointerAfter = false
    @Volatile var failsPointerRead = false

    /** Milliseconds each unpacking takes longer. */
    @Volatile var unpackDelay = 0L
    @Volatile var failsOpen: (String) -> Boolean = { false }
    val applied = CopyOnWriteArrayList<Int>()

    override fun write(name: String, bytes: ByteArray) {
        if (failsPointer && name == "database.json") throw IOException("disk full")
        super.write(name, bytes)
        if (failsPointerAfter && name == "database.json") throw IOException("the write failed")
    }

    override fun read(name: String): ByteArray? {
        if (failsPointerRead && name == "database.json") throw IOException("not permitted")
        return super.read(name)
    }

    override fun gunzip(from: String, to: String, limit: Long?) {
        Thread.sleep(unpackDelay)
        if (failsUnpack) throw IOException("write failed: ENOSPC (No space left on device)")
        super.gunzip(from, to, limit)
    }

    override fun open(name: String): SQLiteDatabase {
        if (failsOpen(name)) throw SQLiteDatabaseLockedException("database is locked")
        return super.open(name)
    }

    override fun space(): Long = space ?: super.space()

    override fun apply(changesets: List<String>, name: String) {
        if (failsApply) throw applyError
        super.apply(changesets, name)
        applied += changesets.size
    }
}

internal class Launched(val places: Places, val store: FaultyStore)

/** A folder and server with one release downloaded and open. */
internal class Opened(val server: Server, val folder: TestFolder, val release: TestRelease, val places: Places, val store: FaultyStore)

internal class TestScope {
    private val folders = ArrayList<File>()
    private val opened = ArrayList<Places>()

    fun folder(): TestFolder {
        val file = File(System.getProperty("java.io.tmpdir"), "ocdb-tests-${UUID.randomUUID()}")
        check(file.mkdirs())
        folders += file
        return TestFolder(file)
    }

    fun release(
        n: Int = 1,
        places: List<JSONObject> = fixturePlaces(),
        merged: List<JSONObject> = ndjson("merged.ndjson"),
        from: List<TestRelease> = emptyList(),
        daily: List<TestRelease> = emptyList(),
        carry: TestRelease? = null,
        layout: Int = 3,
        formatVersion: Int = 13,
        manifestFormat: Int = formatVersion,
        manifestLayout: Int = layout,
        dataVersion: String = dataVersion(n),
        manifestVersion: String = dataVersion,
        generated: String = "2026-12-${padded(n, 2)}T00:00:00Z",
        edit: (JSONObject) -> Unit = { },
    ) = TestRelease(folder().file, n, places, merged, from, daily, carry, layout, formatVersion, manifestFormat, manifestLayout, dataVersion, manifestVersion, generated, edit)

    /** Opens the folder as a new launch of an app would. */
    suspend fun launch(
        folder: TestFolder,
        server: Server,
        bundled: BundledRelease? = null,
        checks: Boolean = false,
        downloads: Boolean = true,
        layouts: List<Int> = listOf(3),
        holds: Boolean = false,
        own: OwnData = OwnData(),
        rewrite: ((String) -> String)? = null,
        onUpdate: ((UpdateResult) -> Unit)? = null,
        faults: (FaultyStore) -> Unit = { },
    ): Launched {
        val store = FaultyStore(folder.file).also(faults)
        val places = Places.open({ store }, Updater.Settings(bundled, MANIFEST_URL, rewrite, server, onUpdate, layouts, holds, CheckedOwn(own)), checks, downloads)
        opened += places
        return Launched(places, store)
    }

    suspend fun opened(release: TestRelease = release(), holds: Boolean = false, faults: (FaultyStore) -> Unit = { }): Opened {
        val server = Server()
        val folder = folder()
        server.publish(release)
        val launched = launch(folder, server, holds = holds, faults = faults)
        server.forgetRequests()
        return Opened(server, folder, release, launched.places, launched.store)
    }

    /** The exception that opening threw. */
    suspend fun openFailure(folder: TestFolder, server: Server, downloads: Boolean = true, rewrite: ((String) -> String)? = null): OpenException {
        try {
            launch(folder, server, downloads = downloads, rewrite = rewrite)
        } catch (error: OpenException) {
            return error
        }
        throw AssertionError("it opened")
    }

    fun finish() {
        opened.forEach { it.close() }
        folders.forEach { it.deleteRecursively() }
    }
}

/** Waits for something that happens on another thread. */
suspend fun eventually(condition: () -> Boolean) {
    repeat(1000) { if (!condition()) delay(5) }
    assertTrue("it never happened", condition())
}

fun updated(n: Int): UpdateResult = UpdateResult(UpdateResult.Status.UPDATED, dataVersion(n), stored = true)
