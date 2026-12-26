package io.github.opencampingdb.feedback

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Where a client keeps its queue and device id between launches. Each value is a short text under a key. */
public interface FeedbackStorage {
    /** The value under a key, or null when there is none. */
    public suspend fun get(key: String): String?

    /** Saves a value, whole or not at all. */
    public suspend fun set(key: String, value: String)

    public suspend fun remove(key: String)
}

/**
 * Keeps each value in a file of its own, in a folder of the app's choice.
 * Leave the folder out of the app's backups, so a restored phone does not send
 * another's queue or share its device id. Use it from one process of the app.
 */
public class FileFeedbackStorage(private val folder: File) : FeedbackStorage {
    /** Keeps the files in the part of the app's own storage that is never backed up. */
    public constructor(context: Context) : this(File(context.noBackupFilesDir, "OpenCampingDBFeedback"))

    private fun file(key: String): File {
        // Letters, digits, dots, dashes and underscores stay. Anything else in a prefix must not name another folder.
        val name = key.encodeToByteArray().joinToString("") { byte ->
            val c = (byte.toInt() and 0xff).toChar()
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._") c.toString() else "%${c.code}"
        }
        return File(folder, "$name.txt")
    }

    override suspend fun get(key: String): String? =
        withContext(Dispatchers.IO) {
            val file = file(key)
            if (file.exists()) file.readText() else null
        }

    override suspend fun set(key: String, value: String) {
        withContext(Dispatchers.IO) {
            val file = file(key)
            folder.mkdirs()
            // Written beside it and then moved over it, so a crash leaves the old value or the new one.
            val written = File(folder, "${file.name}.new")
            try {
                FileOutputStream(written).use {
                    it.write(value.encodeToByteArray())
                    it.fd.sync()
                }
                if (!written.renameTo(file)) throw IOException("$file could not be saved")
            } catch (error: IOException) {
                // What a traveller wrote does not stay behind, nor take room on a full disk.
                written.delete()
                throw error
            }
        }
    }

    override suspend fun remove(key: String) {
        withContext(Dispatchers.IO) {
            val file = file(key)
            File(folder, "${file.name}.new").delete()
            if (!file.delete() && file.exists()) throw IOException("$file could not be removed")
        }
    }
}
