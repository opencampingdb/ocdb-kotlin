package io.github.opencampingdb.places

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

/**
 * Makes the package's requests. [HttpDownloader] is the one it uses unless
 * given another, for example to go through an app's own networking.
 *
 * Both calls follow redirects, to https alone, throw when the request fails or
 * the server answers other than 2xx, and stop when their coroutine is
 * cancelled. The package checks every file it downloads against the manifest's
 * size and SHA-256 itself, so a file must be kept as it came, not unpacked.
 */
public interface ReleaseDownloader {
    /** Fetches the manifest. It must not come from a cache. */
    public suspend fun fetch(url: String): ByteArray

    /** Downloads a file to `file`, in a folder that exists, replacing what is there. */
    public suspend fun download(url: String, file: File)
}

/**
 * Downloads with [HttpURLConnection]. That keeps and sends no cookies unless
 * the app has set a default `java.net.CookieHandler`, which it then uses for these requests too.
 */
public class HttpDownloader : ReleaseDownloader {
    override suspend fun fetch(url: String): ByteArray {
        val bytes = ByteArrayOutputStream()
        request(url) { chunk, count ->
            bytes.write(chunk, 0, count)
            if (bytes.size() > LARGEST_MANIFEST) throw IOException("$url is too large to be a manifest")
        }
        return bytes.toByteArray()
    }

    override suspend fun download(url: String, file: File) {
        withContext(Dispatchers.IO) { file.outputStream() }.use { output -> request(url) { chunk, count -> output.write(chunk, 0, count) } }
    }

    /** Calls `use` with each piece of what the server answers, on a thread that may block. */
    private suspend fun request(url: String, use: (ByteArray, Int) -> Unit) =
        withContext(Dispatchers.IO) {
            if (!isHttps(url)) throw IOException("$url is not https")
            // HttpURLConnection never follows a redirect from https to http: that is itself the answer, which is not 2xx.
            val connection = URI(url).toURL().openConnection() as HttpURLConnection
            connection.useCaches = false
            connection.connectTimeout = 30_000
            connection.readTimeout = 60_000
            // Otherwise Android asks for gzip and unpacks what comes, and the size is not the manifest's.
            connection.setRequestProperty("Accept-Encoding", "identity")
            // Android's own names the phone's model and build.
            connection.setRequestProperty("User-Agent", "ocdb-kotlin")
            coroutineScope {
                // A blocked read does not notice that it was cancelled, but fails once its connection goes.
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        connection.disconnect()
                    }
                }
                try {
                    val code = connection.responseCode
                    if (code !in 200..299) throw IOException("$url: HTTP $code")
                    val chunk = ByteArray(1 shl 16)
                    connection.inputStream.use { input ->
                        while (true) {
                            // Disconnecting before the request had begun did nothing.
                            ensureActive()
                            val count = input.read(chunk)
                            if (count < 0) break
                            use(chunk, count)
                        }
                    }
                } finally {
                    watcher.cancel()
                }
            }
        }

    private companion object {
        /** Bytes. A manifest is some tens of thousands. */
        const val LARGEST_MANIFEST = 8 shl 20
    }
}
