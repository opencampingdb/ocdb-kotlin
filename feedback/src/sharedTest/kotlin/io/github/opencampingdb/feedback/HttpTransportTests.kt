package io.github.opencampingdb.feedback

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.InputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** [HttpTransport] against a server on this device. */
@RunWith(AndroidJUnit4::class)
class HttpTransportTests {
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    private val base = "http://127.0.0.1:${server.localPort}"

    /** The head and body of each request. */
    private val requests = CopyOnWriteArrayList<Pair<String, ByteArray>>()

    /** Answers each request with the text, or never when it is null. */
    private fun answer(text: String?) {
        thread(isDaemon = true) {
            try {
                while (true) {
                    val socket = server.accept()
                    requests += read(socket.getInputStream())
                    if (text == null) continue
                    socket.getOutputStream().write(text.encodeToByteArray())
                    socket.close()
                }
            } catch (_: IOException) {
                // The test is over.
            }
        }
    }

    private fun read(input: InputStream): Pair<String, ByteArray> {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { if (it < 0) throw IOException() }.toChar())
        val length = Regex("content-length: (\\d+)", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)?.toInt() ?: 0
        val body = ByteArray(length)
        var at = 0
        while (at < length) at += input.read(body, at, length - at)
        return head.toString() to body
    }

    @After fun close() = server.close()

    @Test fun sendsARequestAsItIs() = runTest {
        answer("HTTP/1.1 202 Accepted\r\nContent-Length: 2\r\n\r\n{}")
        val body = ByteArray(100_000) { it.toByte() }
        val response = HttpTransport().send(FeedbackRequest("$base/v1/photos", "POST", mapOf("x-app-key" to "k", "content-type" to "application/octet-stream"), body))
        assertEquals(202, response.status)
        assertEquals("{}", response.body.decodeToString())
        val (head, sent) = requests.single()
        assertTrue(head, head.startsWith("POST /v1/photos HTTP/1.1\r\n"))
        for (line in listOf("x-app-key: k", "content-type: application/octet-stream", "user-agent: ocdb-kotlin")) assertTrue(head, head.lowercase().contains("\r\n$line\r\n"))
        assertArrayEquals(body, sent)
        HttpTransport().send(FeedbackRequest("$base/v1/feedback/progress?ids=a,b", "GET", emptyMap(), null))
        assertTrue(requests[1].first.startsWith("GET /v1/feedback/progress?ids=a,b HTTP/1.1\r\n"))
    }

    @Test fun givesARefusalWithItsBody() = runTest {
        answer("HTTP/1.1 429 Too Many Requests\r\nRetry-After: 30\r\nContent-Length: 13\r\n\r\n{\"error\":\"x\"}")
        val response = HttpTransport().send(FeedbackRequest(base, "POST", emptyMap(), ByteArray(1)))
        assertEquals(listOf("429", "30", "{\"error\":\"x\"}"), listOf("${response.status}", response.retryAfter, response.body.decodeToString()))
    }

    @Test fun givesTheBodyOfAnUnauthorisedAnswer() = runTest {
        answer("HTTP/1.1 401 Unauthorized\r\nContent-Length: 13\r\n\r\n{\"error\":\"x\"}")
        val response = HttpTransport().send(FeedbackRequest(base, "POST", emptyMap(), ByteArray(1)))
        assertEquals(401, response.status)
        // The JVM keeps this one body to itself. Android does not.
        if (System.getProperty("java.vm.name") == "Dalvik") assertEquals("{\"error\":\"x\"}", response.body.decodeToString())
    }

    @Test fun sendsOnceWhenTheConnectionBreaks() = runTest {
        answer("")
        assertThrown<IOException> { HttpTransport().send(FeedbackRequest(base, "POST", emptyMap(), ByteArray(1))) }
        delay(50)
        assertEquals(1, requests.size)
    }

    @Test fun doesNotFollowARedirect() = runTest {
        answer("HTTP/1.1 307 Temporary Redirect\r\nLocation: $base/elsewhere\r\nContent-Length: 0\r\n\r\n")
        assertEquals(307, HttpTransport().send(FeedbackRequest(base, "POST", emptyMap(), ByteArray(1))).status)
        assertEquals(1, requests.size)
    }

    @Test fun stopsWhenCancelled() = runTest {
        answer(null)
        val call = async { HttpTransport().send(FeedbackRequest(base, "POST", emptyMap(), ByteArray(1))) }
        waitUntil { requests.isNotEmpty() }
        delay(50)
        call.cancel()
        // The test's own limit is below the read's, so it fails if the read goes on.
        call.join()
    }

    @Test fun noServerIsAnError() = runTest {
        server.close()
        assertThrown<IOException> { HttpTransport().send(FeedbackRequest(base, "POST", emptyMap(), ByteArray(1))) }
    }
}
