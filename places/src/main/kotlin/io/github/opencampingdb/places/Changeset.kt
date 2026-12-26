package io.github.opencampingdb.places

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Applies the changesets a release publishes, which are in the format of
 * SQLite's session extension (https://www.sqlite.org/sessionintro.html).
 *
 * The SQLite in Android does not offer that extension to apps, so this reads
 * the format and makes each change with a plain statement. It is as strict as
 * the extension with every conflict aborting: each change must find the row it
 * was made from, exactly as it was.
 */
internal object Changeset {
    class Malformed(message: String) : Exception(message)

    /** Applies changesets in order, in one transaction. When it throws, nothing was changed. */
    fun apply(files: List<File>, database: SQLiteDatabase) {
        database.beginTransactionNonExclusive()
        try {
            for (file in files) {
                DataInputStream(file.inputStream().buffered()).use { input ->
                    val applier = Applier(database, Reader(input, file.length()))
                    try {
                        applier.run()
                    } finally {
                        applier.finish()
                    }
                }
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    /** The most bytes one value may hold: over a thousand times the largest record. */
    private const val LARGEST = 8 shl 20

    private fun quoted(name: String) = "\"${name.replace("\"", "\"\"")}\""

    /** A null in a row, as against a value the changeset leaves out. */
    private object Null

    /** Text as its bytes: bound as a string, Android would lose a byte order mark at its start. */
    private class Text(val bytes: ByteArray)

    /** Where a value is bound. */
    private fun place(value: Any?) = if (value is Text) "CAST(? AS TEXT)" else "?"

    /** A table a changeset changes. */
    private class Table(val name: String, val columns: List<String>, val isKey: List<Boolean>) {
        /** The condition that finds the one row a change was made from, over the columns it gives. */
        fun matching(old: List<Any?>) = old.indices.filter { old[it] != null }.joinToString(" AND ") { "${quoted(columns[it])} ${if (isKey[it]) "=" else "IS"} ${place(old[it])}" }
    }

    private class Applier(private val database: SQLiteDatabase, private val reader: Reader) {
        /** Statements by their SQL, as a changeset makes few kinds of change many times. */
        private val statements = HashMap<String, SQLiteStatement>()

        fun finish() = statements.values.forEach { it.close() }

        fun run() {
            var table: Table? = null
            while (!reader.isAtEnd) {
                val operation = reader.byte()
                if (operation == 'T'.code) {
                    table = readTable()
                    continue
                }
                val at = table ?: throw Malformed("the changeset starts with no table")
                reader.byte() // Whether a trigger or foreign key made the change, which does not matter here.
                when (operation) {
                    18 -> insert(at)
                    9 -> delete(at)
                    23 -> update(at)
                    else -> throw Malformed("the changeset has an unknown operation $operation")
                }
            }
        }

        private fun readTable(): Table {
            val keys = reader.bytes(reader.length()).map { it.toInt() != 0 }
            val name = reader.name()
            // The pragma as a statement, as the SQLite of Android 7 has no function for it.
            val columns = database.rows("PRAGMA table_info(${quoted(name)})") { (it.textOrNull(1) ?: "") to ((it.longOrNull(5) ?: 0) > 0) }
            if (columns.isEmpty() || name.startsWith("sqlite_", ignoreCase = true)) throw Malformed("the changeset changes a table the database does not have")
            if (columns.map { it.second } != keys || true !in keys) throw Malformed("the changeset's table $name has other columns")
            return Table(name, columns.map { it.first }, keys)
        }

        private fun insert(table: Table) {
            val values = reader.values(table.columns.size).map { it ?: throw Malformed("an insert into ${table.name} lacks a value") }
            // SQLite would make up a number for a null INTEGER PRIMARY KEY.
            if (values.indices.any { table.isKey[it] && values[it] === Null }) throw Malformed("an insert into ${table.name} has a null key")
            change("INSERT INTO ${quoted(table.name)} (${table.columns.joinToString(", ", transform = ::quoted)}) VALUES (${values.joinToString(", ", transform = ::place)})", values, table)
        }

        private fun delete(table: Table) {
            val old = reader.values(table.columns.size).map { it ?: throw Malformed("a delete from ${table.name} lacks a value") }
            change("DELETE FROM ${quoted(table.name)} WHERE ${table.matching(old)}", old, table)
        }

        private fun update(table: Table) {
            val old = reader.values(table.columns.size)
            val new = reader.values(table.columns.size)
            val set = new.indices.filter { new[it] != null }
            if (set.isEmpty() || table.isKey.indices.any { table.isKey[it] && old[it] == null }) throw Malformed("an update of ${table.name} lacks a value")
            val assignments = set.joinToString(", ") { "${quoted(table.columns[it])} = ${place(new[it])}" }
            change("UPDATE ${quoted(table.name)} SET $assignments WHERE ${table.matching(old)}", set.mapNotNull { new[it] } + old.filterNotNull(), table)
        }

        private fun change(sql: String, values: List<Any>, table: Table) {
            val statement = statements.getOrPut(sql) { database.compileStatement(sql) }
            statement.clearBindings()
            values.forEachIndexed { offset, value ->
                val index = offset + 1
                when (value) {
                    is Long -> statement.bindLong(index, value)
                    is Double -> statement.bindDouble(index, value)
                    is Text -> statement.bindBlob(index, value.bytes)
                    is ByteArray -> statement.bindBlob(index, value)
                    else -> statement.bindNull(index)
                }
            }
            if (statement.executeUpdateDelete() != 1) throw Malformed("a change to ${table.name} met a conflict")
        }
    }

    /** Reads a changeset, checking every length against what is left. */
    private class Reader(private val input: DataInputStream, private var left: Long) {
        val isAtEnd get() = left == 0L

        private fun take(count: Int) {
            if (count > left) throw Malformed("the changeset stops short")
            left -= count
        }

        private inline fun <T> reading(count: Int, read: () -> T): T {
            take(count)
            return try {
                read()
            } catch (_: EOFException) {
                throw Malformed("the changeset stops short")
            }
        }

        fun byte(): Int = reading(1) { input.readUnsignedByte() }

        fun bytes(count: Int): ByteArray = reading(count) { ByteArray(count).also(input::readFully) }

        /** A length, as one of SQLite's variable-length integers: seven bits a byte, most significant first. */
        fun length(): Int {
            var value = 0L
            // Five bytes hold any length SQLite allows, which is under 2^31.
            repeat(5) {
                val next = byte()
                value = (value shl 7) or (next and 0x7f).toLong()
                if (next < 0x80) {
                    if (value > Int.MAX_VALUE) throw Malformed("the changeset has a length out of range")
                    return value.toInt()
                }
            }
            throw Malformed("the changeset has a length out of range")
        }

        /** The length of a value, which is held in memory whole. */
        private fun valueLength(): Int = length().also { if (it > LARGEST) throw Malformed("the changeset has a value of $it bytes") }

        /** A name ending in a zero byte. */
        fun name(): String {
            val bytes = java.io.ByteArrayOutputStream()
            while (true) {
                val next = byte()
                if (next == 0) return text(bytes.toByteArray())
                bytes.write(next)
            }
        }

        /** A row of values, null where the changeset leaves one out as unchanged. */
        fun values(count: Int): List<Any?> = List(count) { value() }

        private fun value(): Any? =
            when (val type = byte()) {
                0 -> null
                1 -> reading(8) { input.readLong() }
                2 -> Double.fromBits(reading(8) { input.readLong() })
                3 -> Text(bytes(valueLength()))
                4 -> bytes(valueLength())
                5 -> Null
                else -> throw Malformed("the changeset has a value of unknown type $type")
            }

        private fun text(bytes: ByteArray): String =
            try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                throw Malformed("the changeset has a name that is not UTF-8")
            }
    }
}
