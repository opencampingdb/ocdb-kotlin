package io.github.opencampingdb.places

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class FileTests {
    @Test fun unpacksGzipAndRefusesADamagedFile() = test {
        val store = FileStore(folder().file)
        val packed = store.path("a.gz")
        val data = ByteArray(8_000_000) { if (it < 3_000_000) (it * -1_640_531_535 ushr 13).toByte() else 0 }
        for (contents in listOf(data, ByteArray(0), data.copyOf(1 shl 20))) {
            packed.writeBytes(gzip(contents))
            store.gunzip("a.gz", "a", null)
            assertArrayEquals(contents, store.read("a"))
            assertEquals(packed.length() to sha256(packed.readBytes()), store.check("a.gz"))
        }
        // Two members one after another.
        packed.writeBytes(gzip("one".encodeToByteArray()) + gzip("two".encodeToByteArray()))
        store.gunzip("a.gz", "a", 6)
        assertEquals("onetwo", store.read("a")?.decodeToString())
        assertThrows(Exception::class.java) { store.gunzip("a.gz", "a", 5) }

        val whole = gzip(data)
        val damaged = whole.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0xff).toByte() }
        for (bad in listOf(damaged, whole.copyOf(whole.size - 9), ByteArray(0), "plain text".encodeToByteArray())) {
            packed.writeBytes(bad)
            assertThrows(Exception::class.java) { store.gunzip("a.gz", "a", null) }
        }
    }

    @Test fun replacesASmallFileWhole() = test {
        val store = FileStore(folder().file)
        assertNull(store.read("a.json"))
        for (text in listOf("one", "2")) {
            store.write("a.json", text.encodeToByteArray())
            assertEquals(text, store.read("a.json")?.decodeToString())
        }
        assertEquals(listOf("a.json"), store.list())
    }

    // Changesets

    /** Every row of the fixture's tables, each value with its type. */
    private fun contents(database: SQLiteDatabase): List<String> =
        listOf("\"values\"", "pairs", "numbered").flatMap { table ->
            database.rows("SELECT * FROM $table ORDER BY 1, 2") { row ->
                (0 until row.columnCount).joinToString("|") {
                    when (row.getType(it)) {
                        Cursor.FIELD_TYPE_NULL -> "null"
                        Cursor.FIELD_TYPE_BLOB -> "x" + row.getBlob(it).joinToString("") { byte -> "%02x".format(byte) }
                        Cursor.FIELD_TYPE_FLOAT -> "real ${row.getDouble(it)}"
                        Cursor.FIELD_TYPE_INTEGER -> "whole ${row.getLong(it)}"
                        else -> "text ${row.getString(it)}"
                    }
                }
            }
        }

    private fun statements(name: String) = fixture(name).decodeToString().split(";\n").filter { it.isNotBlank() }

    private fun <T> memory(sql: List<String>, use: (SQLiteDatabase) -> T): T =
        SQLiteDatabase.create(null).use { database ->
            sql.forEach(database::execSQL)
            use(database)
        }

    @Test fun appliesAChangesetSqliteItselfMade() = test {
        val file = File(folder().file, "changeset.bin").apply { writeBytes(fixture("changeset.bin")) }
        val expected = memory(statements("before.sql") + statements("changes.sql"), ::contents)
        assertEquals(10, expected.size)
        memory(statements("before.sql")) { database ->
            Changeset.apply(listOf(file), database)
            assertEquals(expected, contents(database))
            // A second time it conflicts, and changes nothing.
            assertThrows(Exception::class.java) { Changeset.apply(listOf(file), database) }
            assertEquals(expected, contents(database))
        }
    }

    @Test fun changesNothingWhenAChangesetIsDamaged() = test {
        val file = File(folder().file, "changeset.bin")
        val sql = statements("before.sql")
        val before = memory(sql, ::contents)
        val whole = fixture("changeset.bin")
        var refused = 0
        // Cut short everywhere near either end, where every kind of field is.
        for (length in (1 until 400) + (whole.size - 400 until whole.size)) {
            file.writeBytes(whole.copyOf(length))
            memory(sql) { database ->
                try {
                    // Cut between two changes, it is a shorter changeset and applies.
                    Changeset.apply(listOf(file), database)
                } catch (_: Changeset.Malformed) {
                    refused += 1
                    assertEquals(before, contents(database))
                }
            }
        }
        assertTrue("$refused", refused > 700)

        fun table(count: Int, name: String) = byteArrayOf('T'.code.toByte(), count.toByte(), 1) + ByteArray(count - 1) + name.encodeToByteArray() + 0
        fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
        for (bad in listOf(
            bytes('P'.code, 1, 1, 65, 0), // a patchset
            bytes(18, 0, 1), // no table
            bytes('T'.code, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff), // a length out of range
            table(2, "missing"), table(3, "numbered"), table(5, "sqlite_master"),
            table(2, "numbered") + bytes(99, 0), // an unknown operation
            table(2, "numbered") + bytes(18, 0, 5, 5), // a null key
            table(1, "x") + bytes(18, 0), bytes('T'.code, 1, 1, 0xff, 0), // a name that is not UTF-8
            table(2, "numbered") + bytes(23, 0, 0, 5, 0, 5), // an update that names no row
            table(2, "numbered") + bytes(18, 0, 3, 0x87, 0xff, 0xff, 0xff, 0x7f), // text longer than the file
        )) {
            file.writeBytes(bad)
            memory(sql) { database ->
                assertThrows(Changeset.Malformed::class.java, bad.contentToString()) { Changeset.apply(listOf(file), database) }
                assertEquals(before, contents(database))
            }
        }
    }

    @Test fun keepsTextByteForByte() = test {
        val folder = folder().file
        // A byte order mark at the start, which Android drops from text it binds, a zero byte, and a byte that is not UTF-8.
        val texts = listOf("efbbbf41", "410042", "ff41", "")
        val insert = File(folder, "insert.bin")
        val delete = File(folder, "delete.bin")
        val table = byteArrayOf('T'.code.toByte(), 2, 1, 0) + "words".encodeToByteArray() + 0
        fun rows(operation: Int) = texts.fold(table) { all, hex ->
            val text = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val value = byteArrayOf(3, text.size.toByte()) + text
            all + byteArrayOf(operation.toByte(), 0) + value + value
        }
        insert.writeBytes(rows(18))
        delete.writeBytes(rows(9))
        memory(listOf("CREATE TABLE words (id TEXT PRIMARY KEY NOT NULL, word TEXT)")) { database ->
            Changeset.apply(listOf(insert), database)
            val stored = database.rows("SELECT lower(hex(CAST(id AS BLOB))), lower(hex(CAST(word AS BLOB))), typeof(word) FROM words ORDER BY rowid") { listOf(it.getString(0), it.getString(1), it.getString(2)) }
            assertEquals(texts.map { listOf(it, it, "text") }, stored)
            Changeset.apply(listOf(delete), database)
            assertEquals(0, database.rows("SELECT count(*) FROM words") { it.getInt(0) }.first())
        }
    }

    // Paths and times

    private fun entry(from: String, to: String, day: Boolean = false, bytes: Long = 10, unpacked: Long? = 20) = ChangesetEntry(ManifestFile("$from-$to-$day", "", "", bytes, unpacked), from, to, day)

    @Test fun findsTheFewestChangesetsPreferringDailyOnes() {
        val list = listOf(entry("a", "b"), entry("b", "c"), entry("c", "d"), entry("a", "c", day = true), entry("a", "x"), entry("x", "d", day = true), entry("d", "a"), entry("a", "a"))
        assertEquals(emptyList<ChangesetEntry>(), ChangesetPath.shortest(list, "a", "a"))
        assertEquals(listOf("c"), ChangesetPath.shortest(list, "a", "c")?.map { it.to })
        assertEquals(2, ChangesetPath.shortest(list, "a", "d")?.size)
        assertEquals(listOf(true, true), ChangesetPath.shortest(list + entry("c", "d", day = true), "a", "d")?.map { it.day })
        assertNull(ChangesetPath.shortest(list, "z", "d"))
        assertNull(ChangesetPath.shortest(list, "a", "z"))
    }

    @Test fun takesAPathOnlyWhenItIsSmaller() {
        val database = ManifestFile("", "", "", 100, 1000)
        fun worth(vararg path: ChangesetEntry) = ChangesetPath.isWorthTaking(path.toList(), database)
        assertFalse(worth())
        assertTrue(worth(entry("a", "b", bytes = 99)))
        assertFalse(worth(entry("a", "b", bytes = 100)))
        assertFalse(worth(entry("a", "b", unpacked = 1000)))
        // One whose size is not given could be of any.
        assertFalse(worth(entry("a", "b"), entry("b", "c", unpacked = null)))
        val large = ManifestFile("", "", "", 100, 1L shl 30)
        val half = 32L shl 20
        assertTrue(ChangesetPath.isWorthTaking(listOf(entry("a", "b", unpacked = half), entry("b", "c", unpacked = half)), large))
        assertFalse(ChangesetPath.isWorthTaking(listOf(entry("a", "b", unpacked = half), entry("b", "c", unpacked = half + 1)), large))
        assertFalse(ChangesetPath.isWorthTaking(listOf(entry("a", "b"), entry("b", "c", unpacked = Long.MAX_VALUE)), large))
        assertTrue(worth(*Array(50) { entry("a", "b", bytes = 1, unpacked = 1) }))
        assertFalse(worth(*Array(51) { entry("a", "b", bytes = 1, unpacked = 1) }))
    }

    @Test fun readsReleaseTimes() {
        fun time(version: String, generated: String? = null) = ReleaseId(version, generated).time
        val expected = 1_796_083_200_000
        assertEquals(expected, time("20261201T000000Z-0000001"))
        assertEquals(expected, time("20261201T000000Z-0000001", "2020-01-01T00:00:00Z"))
        assertNull(time("20261301T000000Z-0000001"))
        assertNull(time("20260230T000000Z-0000001"))
        assertEquals(expected, time("20261201T250000Z-0000001", "2026-12-01T00:00:00Z"))
        assertEquals(expected, time("other", "2026-12-01T00:00:00.000Z"))
        assertEquals(expected, time("other", "2026-12-01T11:00:00+11:00"))
        assertEquals(expected, time("other", "2026-11-30T19:00:00-0500"))
        assertNull(time("other"))
        assertNull(time("20991201T000000Z-0000001"))
    }
}
