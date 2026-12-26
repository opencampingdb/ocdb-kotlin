package io.github.opencampingdb.feedback

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

/** A request to an intake. */
public class FeedbackRequest internal constructor(
    public val url: String,
    public val method: String,
    public val headers: Map<String, String>,
    public val body: ByteArray?,
)

/** An intake's answer, whatever its status. */
public class FeedbackResponse(
    public val status: Int,
    public val body: ByteArray,
    /** The `Retry-After` header. */
    public val retryAfter: String? = null,
)

/** Makes the package's requests. [HttpTransport] is the one it uses unless given another, for example to go through an app's own networking. */
public interface FeedbackTransport {
    /**
     * Sends a request once and gives the answer, whatever its status. Throws
     * when there is none, and stops when its coroutine is cancelled. It must not
     * follow a redirect to another host, which would get the app key and what
     * the traveller wrote.
     */
    public suspend fun send(request: FeedbackRequest): FeedbackResponse
}

/** Sends with [HttpURLConnection]. */
public class HttpTransport : FeedbackTransport {
    override suspend fun send(request: FeedbackRequest): FeedbackResponse =
        withContext(Dispatchers.IO) {
            val connection = URI(request.url).toURL().openConnection() as HttpURLConnection
            connection.requestMethod = request.method
            // An intake sends no redirect, and followed, a POST can become a GET whose answer looks like success.
            // The redirect is then the answer, which keeps the item to try again.
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 30_000
            // Counted from when the last of a photo is handed over, which on a weak signal is long before it has gone.
            // The client stops waiting for anything else after its own `timeout`.
            connection.readTimeout = 600_000
            // Android's own names the phone's model and build.
            connection.setRequestProperty("User-Agent", "ocdb-kotlin")
            for ((name, value) in request.headers) connection.setRequestProperty(name, value)
            coroutineScope {
                // A blocked read or write does not notice that it was cancelled, but fails once its connection goes.
                // Not on the IO threads, which may all be blocked.
                val watcher = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        connection.disconnect()
                    }
                }
                try {
                    request.body?.let { body ->
                        connection.doOutput = true
                        // Without it the body is kept and can be sent again unasked when a connection breaks, which would make two claims of one.
                        connection.setFixedLengthStreamingMode(body.size)
                        connection.outputStream.use { it.write(body) }
                    }
                    // Disconnecting before the request had begun did nothing.
                    if (!isActive) connection.disconnect()
                    ensureActive()
                    val status = connection.responseCode
                    if (status < 0) throw IOException("the answer is not HTTP")
                    FeedbackResponse(status, answer(connection, status), connection.getHeaderField("Retry-After"))
                } catch (error: Exception) {
                    connection.disconnect()
                    // A request stopped by the watcher was cancelled, and did not fail.
                    ensureActive()
                    throw error
                } finally {
                    watcher.cancel()
                }
            }
        }

    private fun answer(connection: HttpURLConnection, status: Int): ByteArray {
        val input = (if (status >= 400) connection.errorStream else connection.inputStream) ?: return ByteArray(0)
        val out = ByteArrayOutputStream()
        input.use {
            val chunk = ByteArray(1 shl 14)
            while (true) {
                val count = it.read(chunk)
                if (count < 0) return out.toByteArray()
                out.write(chunk, 0, count)
                if (out.size() > LARGEST_ANSWER) throw IOException("the answer is too large")
            }
        }
    }

    private companion object {
        /** Bytes. An answer is some hundreds, or for a full batch some thousands. */
        const val LARGEST_ANSWER = 8 shl 20
    }
}
