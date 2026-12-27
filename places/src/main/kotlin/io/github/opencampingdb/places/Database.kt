package io.github.opencampingdb.places

import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import java.io.File

/** Opens a database that exists. */
internal fun openDatabase(file: File, readOnly: Boolean): SQLiteDatabase {
    // Without this flag Android adds a table of its own to a database it may write.
    val flags = SQLiteDatabase.NO_LOCALIZED_COLLATORS or if (readOnly) SQLiteDatabase.OPEN_READONLY else SQLiteDatabase.OPEN_READWRITE
    // Android's own handler deletes a file it finds damaged. What happens to a file here is the updater's to say.
    val database = SQLiteDatabase.openDatabase(file.path, null, flags, DatabaseErrorHandler { })
    // Android 9 and later may turn write-ahead logging on, which would stay with the file and leave others beside it.
    if (!readOnly) {
        database.disableWriteAheadLogging()
        // Some versions keep an empty journal beside the file once a write is done.
        database.rows("PRAGMA journal_mode = DELETE") { }
    }
    return database
}

/** Whether the file is not a database SQLite can read at all, or lacks a table, as against failing for a moment, as "database is locked". */
internal val SQLiteException.isBroken: Boolean get() = this is SQLiteDatabaseCorruptException || message.orEmpty().contains("no such table")

/** Every row a query answers, each read by `read`. Values are bound as what they are: `rawQuery` would bind numbers as text. */
internal fun <T> SQLiteDatabase.rows(sql: String, values: List<Any> = emptyList(), read: (Cursor) -> T): List<T> {
    val factory = SQLiteDatabase.CursorFactory { _, driver, table, query ->
        values.forEachIndexed { index, value ->
            when (value) {
                is Double -> query.bindDouble(index + 1, value)
                is Long -> query.bindLong(index + 1, value)
                else -> query.bindString(index + 1, value as String)
            }
        }
        SQLiteCursor(driver, table, query)
    }
    return rawQueryWithFactory(factory, sql, null, "").use { cursor ->
        val out = ArrayList<T>()
        while (cursor.moveToNext()) out += read(cursor)
        out
    }
}

/** Every row a query answers, with SQLite's errors as this package's own. */
internal fun <T> SQLiteDatabase.query(sql: String, values: List<Any> = emptyList(), read: (Cursor) -> T): List<T> =
    try {
        rows(sql, values, read)
    } catch (error: SQLiteException) {
        throw PlacesException("the database could not be read: ${error.message}", error)
    } catch (error: IllegalStateException) {
        // What Android 7 and 8 throw for a row they cannot fit in memory.
        throw PlacesException("the database could not be read: ${error.message}", error)
    }

/** How many places are read at a time. SQLite takes 999 `?` on every Android. */
internal const val PAGE = 500

/** The record, or null when it is over 60 times the longest there is: Android fails to read a row over 2 MB. */
internal const val RECORD = "CASE WHEN length(record) <= 400000 THEN record END"

/** A condition that a column holds one of up to [PAGE] keys. */
internal fun among(column: String, keys: List<Any>): String = "$column IN (${keys.joinToString(", ") { "?" }})"

/** A column's text, or null when it holds something else. */
internal fun Cursor.textOrNull(column: Int): String? = if (getType(column) == Cursor.FIELD_TYPE_STRING) getString(column) else null

internal fun Cursor.longOrNull(column: Int): Long? = if (getType(column) == Cursor.FIELD_TYPE_INTEGER) getLong(column) else null

internal fun Cursor.doubleOrNull(column: Int): Double? =
    when (getType(column)) {
        Cursor.FIELD_TYPE_FLOAT, Cursor.FIELD_TYPE_INTEGER -> getDouble(column)
        else -> null
    }

/**
 * One open database file.
 *
 * An update can swap in another while this one is being read: the connection
 * closes, and a file that has been replaced goes, when the last reader is done.
 */
internal class OpenRelease private constructor(val file: String, val info: ReleaseInfo, val database: SQLiteDatabase, private val store: FileStore) {
    private var readers = 0
    private var isRetired = false
    private var isClosed = false
    private var removesFile = false
    private val searchLock = Any()
    private var search: SearchIndex? = null
    private val laidLock = Any()
    private var laid: Laid? = null

    /** Whether a read has found the file damaged, now or before the app was last closed. */
    @Volatile var isDamaged = false

    /** The words to search by, read by `make` the first time. Other threads that search meanwhile wait for them. */
    fun searchIndex(make: () -> SearchIndex): SearchIndex = synchronized(searchLock) { search ?: make().also { search = it } }

    /** The app's own data over this release, laid the first time it is asked for. Other threads that ask meanwhile wait for it, and then ask `newest` for what to lay. */
    fun laid(newest: () -> CheckedOwn): Laid =
        synchronized(laidLock) {
            val own = newest()
            laid?.takeIf { it.own === own } ?: Laid(own, database).also { laid = it }
        }

    /** Keeps the connection open until [release]. False when it has closed, or is about to, because another release took over. */
    fun acquire(): Boolean =
        synchronized(this) {
            if (!isRetired) readers += 1
            !isRetired
        }

    fun release() {
        synchronized(this) { readers -= 1 }
        closeIfDone()
    }

    /** Closes the connection once nothing reads it. The file stays. */
    fun retire() {
        synchronized(this) { isRetired = true }
        closeIfDone()
    }

    /** Removes the file once the connection has closed. */
    fun removeWhenClosed() {
        synchronized(this) { removesFile = true }
        closeIfDone()
    }

    /** Closes the connection and removes the file, once nothing reads it. */
    fun remove() {
        removeWhenClosed()
        retire()
    }

    private fun closeIfDone() {
        synchronized(this) {
            if (!isRetired || readers > 0) return
            if (!isClosed) {
                database.close()
                // The file may stay for a while yet, and these are large.
                search = null
                laid = null
            }
            isClosed = true
            if (removesFile) store.remove(file)
            removesFile = false
        }
    }

    companion object {
        /** Opens a database and reads its release row, refusing a format or layout this package does not read. */
        fun open(file: String, store: FileStore, source: ReleaseInfo.Source, layouts: List<Int>): OpenRelease {
            val database = store.open(file)
            try {
                return OpenRelease(file, info(database, source, layouts), database, store)
            } catch (error: Exception) {
                database.close()
                throw error
            }
        }

        private fun info(database: SQLiteDatabase, source: ReleaseInfo.Source, layouts: List<Int>): ReleaseInfo {
            val row = database.rows("SELECT data_version, format_version, layout_version, format_minor, release, generated, licence, attribution FROM release WHERE id = 1") {
                Row(it.textOrNull(0), it.longOrNull(1), it.longOrNull(2), it.longOrNull(3) ?: 0, (4..7).map(it::textOrNull))
            }.firstOrNull()
            if (row?.dataVersion == null || row.format == null || row.layout == null) throw ReleaseError(ReleaseError.Problem.PARSE, "the database has no release row")
            if (row.format > Places.SUPPORTED_FORMAT_VERSION) {
                throw ReleaseError(ReleaseError.Problem.FORMAT, "the database's format_version ${row.format} is newer than ${Places.SUPPORTED_FORMAT_VERSION}")
            }
            if (layouts.none { it.toLong() == row.layout }) throw ReleaseError(ReleaseError.Problem.FORMAT, "the database's layout_version ${row.layout} is not one this package reads")
            val (release, generated, licence, attribution) = row.texts
            return ReleaseInfo(row.dataVersion, row.format.toInt(), row.minor.toInt(), row.layout.toInt(), release, generated, licence, attribution, source)
        }

        private class Row(val dataVersion: String?, val format: Long?, val layout: Long?, val minor: Long, val texts: List<String?>)
    }
}
