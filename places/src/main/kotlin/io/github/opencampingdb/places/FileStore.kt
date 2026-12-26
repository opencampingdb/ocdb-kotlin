package io.github.opencampingdb.places

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/**
 * A folder of files the package keeps, each named by a plain file name.
 *
 * Open so tests can make one step fail.
 */
internal open class FileStore(val folder: File) {
    init {
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) throw IOException("$folder could not be made")
    }

    /** The folder's one path, however it was given. */
    val canonicalPath: String = folder.canonicalPath

    fun path(name: String): File = File(folder, name)

    open fun read(name: String): ByteArray? = path(name).let { if (it.exists()) it.readBytes() else null }

    /** Writes a small file, whole or not at all. */
    open fun write(name: String, bytes: ByteArray) {
        val temporary = path("$name.new")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            // Over the old file in one step.
            if (!temporary.renameTo(path(name))) throw IOException("$name could not be replaced")
        } catch (error: IOException) {
            temporary.delete()
            throw error
        }
    }

    fun exists(name: String): Boolean = path(name).exists()

    /** Removes a file, and its journals when it is a database. A file left behind takes space, and the next opening tidies it. */
    fun remove(name: String) {
        for (end in listOf("", "-journal", "-wal", "-shm")) path("$name$end").delete()
    }

    /** Copies a file, on the disk before anything names it. */
    open fun copy(from: String, to: String) {
        remove(to)
        path(from).inputStream().use { input -> store(to) { input.copyTo(it, CHUNK) } }
    }

    /** Bytes free for the package's files. */
    open fun space(): Long = folder.usableSpace

    fun list(): List<String> = folder.list()?.toList().orEmpty()

    /** Opens a database for reading. */
    open fun open(name: String): SQLiteDatabase = openDatabase(path(name), readOnly = true)

    /**
     * Applies changesets in order to a database, on a connection of its own,
     * and checks the whole file, as one damaged where no change was made would
     * otherwise be copied from release to release.
     */
    open fun apply(changesets: List<String>, name: String) {
        openDatabase(path(name), readOnly = false).use { Changeset.apply(changesets.map(::path), it) }
        checkPages(name)
    }

    /** Reads a whole database, and throws [SQLiteDatabaseCorruptException] when its pages do not hold together. */
    fun checkPages(name: String) {
        val found = open(name).use { database -> database.rows("PRAGMA quick_check(1)") { it.textOrNull(0) } }.firstOrNull()
        if (found != "ok") throw SQLiteDatabaseCorruptException("the database is damaged: $found")
    }

    /** The size in bytes and the SHA-256, as lower case hex, of a file. */
    fun check(name: String): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        path(name).inputStream().use { input ->
            input.eachChunk { chunk, count ->
                digest.update(chunk, 0, count)
                bytes += count
            }
        }
        return bytes to digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    /** Unpacks a gzip file, a piece at a time. Stops once it is larger than `limit`, the size the manifest gives, or than 1 GB, so a file cannot fill the disk. */
    open fun gunzip(from: String, to: String, limit: Long?) {
        path(from).inputStream().use { input -> unpack(input, to, minOf(limit ?: LARGEST, LARGEST)) }
    }

    /** Copies a database in, unpacking it first when it is a gzip file. */
    fun copyIn(from: InputStream, to: String) {
        val input = BufferedInputStream(from)
        input.mark(2)
        val isGzip = input.read() == 0x1f && input.read() == 0x8b
        input.reset()
        if (isGzip) unpack(input, to, LARGEST) else store(to) { input.copyTo(it, CHUNK) }
    }

    private fun unpack(from: InputStream, to: String, limit: Long) {
        var left = limit
        store(to) { output ->
            GZIPInputStream(from, CHUNK).eachChunk { chunk, count ->
                left -= count
                if (left < 0) throw ZipException("the file unpacks to more than it should")
                output.write(chunk, 0, count)
            }
        }
    }

    /** Writes a file and waits until it is on the disk, so a power cut cannot leave a file that is named half written. */
    private fun store(name: String, write: (OutputStream) -> Unit) {
        FileOutputStream(path(name)).use { output ->
            write(output)
            output.fd.sync()
        }
    }

    private inline fun InputStream.eachChunk(use: (ByteArray, Int) -> Unit) {
        val chunk = ByteArray(CHUNK)
        while (true) {
            val count = read(chunk)
            if (count < 0) return
            use(chunk, count)
        }
    }

    private companion object {
        /** Bytes read or written at a time, so a database is never held whole in memory. */
        const val CHUNK = 1 shl 16

        /** The most a file may unpack to, whatever the manifest says: over six times a release's database. */
        const val LARGEST = 1L shl 30
    }
}
