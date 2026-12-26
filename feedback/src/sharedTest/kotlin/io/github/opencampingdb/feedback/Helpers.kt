package io.github.opencampingdb.feedback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.fail
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.seconds

/** What `@opencampingdb/ocdb-js/feedback` answers. Another file of cases can be given to the tests on the JVM. */
internal val vectors: Json? by lazy {
    val given = System.getenv("OCDB_VECTORS")
    Json.read(if (given.isNullOrEmpty()) Memory::class.java.getResource("/fixtures/vectors.json")!!.readText() else File(given).readText())
}

internal val vectorsNow get() = vectors["now"].number!!.toLong()

/** The photo files of the vectors, which hold a location. */
internal val photoFiles get() = PhotoFiles(Base64.decode(vectors["files"]["full"].text!!), Base64.decode(vectors["files"]["thumb"].text!!))

internal const val PLACE = "ocdb_01JBXK3M8Q4R5S6T7V8W9X0YZA"
internal const val CONTRIBUTOR = "contributor_0123456789"

/** Runs a test, which fails when it takes over 30 seconds. */
internal fun runTest(work: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30.seconds, work) }

internal suspend fun waitUntil(condition: () -> Boolean) {
    while (!condition()) delay(1)
}

/** Fails unless `work` throws a [T], which it gives. */
internal suspend inline fun <reified T : Throwable> assertThrown(work: suspend () -> Unit): T {
    try {
        work()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    fail("no ${T::class.java.simpleName} was thrown")
    throw IllegalStateException()
}

internal fun response(status: Int, body: Json) = FeedbackResponse(status, body.written.encodeToByteArray())

/** Storage that can be full, or fail to remove the queue. */
internal class Memory : FeedbackStorage {
    val values = ConcurrentHashMap<String, String>()

    @Volatile var isFull = false

    @Volatile var keepsQueue = false

    /** The refs in the stored feedback queue. */
    val refs get() = Json.read(values["ocdb.feedback.queue"].orEmpty()).array.orEmpty().map { it["ref"].text }

    override suspend fun get(key: String): String? = values[key]

    override suspend fun set(key: String, value: String) {
        if (isFull) throw IOException("full")
        values[key] = value
    }

    override suspend fun remove(key: String) {
        if (keepsQueue && key == "ocdb.feedback.queue") throw IOException("kept")
        values.remove(key)
    }
}

/** An intake that gives these answers in turn, null for none, and then takes everything. */
internal class Intakes(vararg answers: FeedbackResponse?, private val delayMs: Long = 0) : FeedbackTransport {
    private val answers = ArrayDeque(answers.toList())
    val requests = CopyOnWriteArrayList<FeedbackRequest>()

    /** The body of each request, the items of a batch one by one. */
    val bodies get() = requests.mapNotNull { request -> request.body?.let { Json.read(it.decodeToString()) } }.flatMap { it["items"].array ?: listOf(it) }

    override suspend fun send(request: FeedbackRequest): FeedbackResponse {
        val (number, answer) = synchronized(answers) {
            requests += request
            requests.size to if (answers.isEmpty()) null else Result.success(answers.removeFirst())
        }
        if (delayMs > 0) delay(delayMs)
        if (answer != null) return answer.getOrThrow() ?: throw IOException("offline")
        fun id(i: Int): Json = obj("status" to Json.number(202), "id" to "fb_${"0".repeat(24)}${10 + number * 10 % 90 + i}".json)
        val items = Json.read(request.body?.decodeToString().orEmpty())["items"].array
        return if (items == null) response(202, id(0)) else response(200, obj("items" to Json.Arr(items.indices.map(::id))))
    }
}

/** An intake whose first request, or another, waits until `release`. */
internal class SlowIntake(private val holding: Int = 1) : FeedbackTransport {
    val count = AtomicInteger()
    val reached = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()

    override suspend fun send(request: FeedbackRequest): FeedbackResponse {
        val id = count.incrementAndGet()
        if (id == holding) {
            reached.complete(Unit)
            release.await()
        }
        return response(202, obj("id" to "fb_${"0".repeat(25)}$id".json))
    }
}

/** An intake that never answers, and does not stop when cancelled. */
internal class HungIntake : FeedbackTransport {
    val release = CompletableDeferred<Unit>()

    override suspend fun send(request: FeedbackRequest): FeedbackResponse {
        hang(release)
        throw IOException("released")
    }
}

/** Waits for `release`, whether cancelled or not. */
internal suspend fun hang(release: CompletableDeferred<Unit>) {
    while (!release.isCompleted) {
        try {
            release.await()
        } catch (_: CancellationException) {
            Thread.sleep(1)
        }
    }
}
