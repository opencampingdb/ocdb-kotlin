package io.github.opencampingdb.places

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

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

/** Downloads with [HttpURLConnection]. */
public class HttpDownloader : ReleaseDownloader {
    override suspend fun fetch(url: String): ByteArray = request(url) { it.readBytes() }

    override suspend fun download(url: String, file: File) {
        request(url) { input -> file.outputStream().use { input.copyTo(it, 1 shl 16) } }
    }

    private suspend fun <T> request(url: String, read: (InputStream) -> T): T =
        withContext(Dispatchers.IO) {
            if (!isHttps(url)) throw IOException("$url is not https")
            // HttpURLConnection never follows a redirect from https to http: that is itself the answer, which is not 2xx.
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.useCaches = false
            connection.connectTimeout = 30_000
            connection.readTimeout = 60_000
            // Otherwise Android asks for gzip and unpacks what comes, and the size is not the manifest's.
            connection.setRequestProperty("Accept-Encoding", "identity")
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
                    connection.inputStream.use(read)
                } finally {
                    watcher.cancel()
                }
            }
        }
}
