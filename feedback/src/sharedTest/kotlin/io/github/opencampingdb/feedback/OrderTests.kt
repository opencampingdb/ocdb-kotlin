package io.github.opencampingdb.feedback

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opencampingdb.places.Location
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

private const val ELSEWHERE = "ocdb_01JBXK3M8Q4R5S6T7V8W9X0YZB"
private const val ANOTHER = "another_0123456789"
private const val HOUR = 3_600_000L
private const val WAITING = "ocdb.photos.waitingphotos"

private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

private val jpeg = bytes(0xff, 0xd8, 0xff, 0xda, 0, 2, 1, 2, 3, 0xff, 0xd9)

/** Storage in which one key can fail. */
private class Disk : FeedbackStorage {
    val values = ConcurrentHashMap<String, String>()

    @Volatile var failsWriting: String? = null

    @Volatile var failsReading: String? = null

    override suspend fun get(key: String): String? = if (key == failsReading) throw IOException("could not be read") else values[key]

    override suspend fun set(key: String, value: String) {
        if (key == failsWriting) throw IOException("full")
        values[key] = value
    }

    override suspend fun remove(key: String) {
        if (key == failsWriting) throw IOException("full")
        values.remove(key)
    }
}

/** An intake that takes everything, or answers as told, and remembers what came in which order. */
private class Service : FeedbackTransport {
    val arrived = CopyOnWriteArrayList<String>()

    @Volatile var isOffline = false

    @Volatile var answer: FeedbackResponse? = null

    /** What the intake always fails on. */
    @Volatile var fails: String? = null

    @Volatile var tries = 0

    /** While set, photos wait for it. */
    @Volatile var gate: CompletableDeferred<Unit>? = null

    @Volatile var isHolding = false

    override suspend fun send(request: FeedbackRequest): FeedbackResponse {
        if (isOffline) throw IOException("offline")
        answer?.let { return it }
        if (request.url.endsWith("/v1/photos")) {
            gate?.let {
                isHolding = true
                it.await()
            }
            arrived += "photo"
            return response(202, obj("id" to "pho_01JBXK3M8Q4R5S6T7V8W9X0YZA".json))
        }
        val body = Json.read(request.body!!.decodeToString())
        body["items"].array?.let { return response(200, obj("items" to Json.Arr(it.map(::take)))) }
        return take(body).let { response(it["status"].number!!.toInt(), it) }
    }

    private fun take(item: Json?): Json {
        val value = item["review"]["stars"] ?: item["report"]["value"] ?: item["photo_vote"]["vote"]
        val name = listOfNotNull(item["type"].text, value?.written?.trim('"')).joinToString(" ")
        if (name == fails) {
            tries += 1
            return obj("status" to Json.number(500))
        }
        arrived += name
        return obj("status" to Json.number(202), "id" to "fb_01JBXK3M8Q4R5S6T7V8W9X0Y${10 + arrived.size}".json)
    }
}

/** What must hold when things sent at different times meet on the way. */
@RunWith(AndroidJUnit4::class)
class OrderTests {
    private val service = Service()
    private val disk = Disk()
    private val answers = CopyOnWriteArrayList<Answer>()

    @Volatile private var clock = 1_794_700_000_000

    private fun options(maxBatchSize: Int = 50) =
        FeedbackOptions("https://intake.example.org", "example-key", "1.0.0", disk, service, maxBatchSize = maxBatchSize, onAnswered = { answers += it }).also { it.now = { clock } }

    private suspend fun FeedbackClient.review(stars: Int, of: PlaceTarget = PlaceTarget.Id(PLACE), contributor: String = CONTRIBUTOR, ref: String? = null) =
        review(Review(stars, "2026-10"), of, consent = true, contributor = contributor, ref = ref)

    private suspend fun FeedbackClient.showers(value: Boolean, place: String = PLACE) = report(Report.fact(FactName.SHOWERS, value), PlaceTarget.Id(place), consent = true)

    @Test fun aReviewIsNotSentAfterTheRequestToEraseIt() = runTest {
        val client = FeedbackClient(options())
        service.isOffline = true
        client.addPlace(NewPlace(Location(-30.0, 150.0)), consent = true, ref = "new")
        client.review(1, ref = "one")
        client.review(2, of = PlaceTarget.New("new"), ref = "two")
        client.review(3, contributor = ANOTHER)
        client.eraseReviews(CONTRIBUTOR, consent = true)
        clock += 5000
        // One written after the request stays.
        client.review(4)
        service.isOffline = false
        clock += 24 * HOUR
        client.flush()
        client.flush()
        assertEquals(listOf("report", "review 3", "review_erasure", "review 4"), service.arrived)
        assertEquals(0, client.pending())
        assertEquals(listOf("one", "two"), answers.filter { it.outcome == Answer.Outcome.Dropped }.map { it.ref })
    }

    @Test fun aVoteIsNotSentAfterTheRequestToEraseIt() = runTest {
        val photos = PhotoClient(options())
        service.isOffline = true
        photos.vote(PhotoVote.HELPFUL, PhotoTarget.Photo("pho_01JBXK3M8Q4R5S6T7V8W9X0YZA"), PLACE, CONTRIBUTOR, consent = true)
        service.isOffline = false
        clock += 5000
        photos.erasePhotos(CONTRIBUTOR, consent = true)
        clock += 24 * HOUR
        photos.flush()
        assertEquals(listOf("photo_erasure"), service.arrived)
    }

    @Test fun whatIsWrittenAfterARequestToEraseGoesInALaterFlush() = runTest {
        val client = FeedbackClient(options())
        service.isOffline = true
        client.eraseReviews(CONTRIBUTOR, consent = true)
        clock += HOUR
        client.review(4)
        // A correction to the same place waits with it, and others do not.
        client.showers(true)
        client.showers(false, ELSEWHERE)
        service.isOffline = false
        service.fails = "review_erasure"
        clock += 24 * HOUR
        client.flush()
        assertEquals(listOf("report false"), service.arrived)
        service.fails = null
        clock += 24 * HOUR
        client.flush()
        assertEquals(listOf("report false", "review_erasure"), service.arrived)
        client.flush()
        assertEquals(listOf("report false", "review_erasure", "review 4", "report true"), service.arrived)
    }

    @Test fun aCorrectionFollowsWhatItCorrects() = runTest {
        val client = FeedbackClient(options())
        service.isOffline = true
        client.showers(true)
        client.showers(true, ELSEWHERE)
        clock += 5000
        service.isOffline = false
        client.showers(false)
        // The other place's waits for its own time.
        assertEquals(listOf("report true", "report false"), service.arrived)
        assertEquals(1, client.pending())
    }

    @Test fun oneThatAlwaysFailsDoesNotHoldUpOtherPlaces() = runTest {
        val client = FeedbackClient(options(maxBatchSize = 1))
        service.fails = "report true"
        client.showers(true)
        client.showers(false)
        for (stars in 1..3) client.review(stars, of = PlaceTarget.Id(ELSEWHERE))
        repeat(20) {
            clock += 3 * HOUR
            client.flush()
        }
        assertEquals(listOf("review 1", "review 2", "review 3"), service.arrived)
        assertEquals(2, client.pending())
        assertTrue("${service.tries}", service.tries < 20)
    }

    @Test fun aCorrectionWaitsWithWhatTheIntakeAskedToWait() = runTest {
        service.isOffline = true
        FeedbackClient(options()).showers(true)
        // As an intake that asked for a minute left it.
        val stored = Json.read(disk.values["ocdb.feedback.queue"]!!).array!![0].obj!!
        val until = Json.Num(clock + 60_000.0)
        disk.values["ocdb.feedback.queue"] = Json.Arr(listOf(stored.with("nextAttemptAt", until).with("intakeWaitUntil", until))).written
        service.isOffline = false
        val client = FeedbackClient(options())
        assertEquals(SubmitResult.Queued, client.showers(false))
        client.flush(ignoringBackoff = true)
        assertEquals(emptyList<String>(), service.arrived)
        clock += 61_000
        client.flush()
        assertEquals(listOf("report true", "report false"), service.arrived)
    }

    @Test fun aStoredDeviceIdThatIsNotOneIsMadeAgain() = runTest {
        disk.values["ocdb.feedback.device"] = "damaged"
        FeedbackClient(options()).showers(true)
        assertEquals(1, service.arrived.size)
        assertEquals(36, UUID.fromString(disk.values["ocdb.feedback.device"]).toString().length)
    }

    // Photos of a new place

    @Volatile private var status: NewPlaceStatus = NewPlaceStatus.Waiting

    /** While set, the app is looking a new place up. */
    @Volatile private var looking: CompletableDeferred<Unit>? = null
    private val settled = CopyOnWriteArrayList<PhotoSettled>()
    private val outcomes get() = settled.map { it.outcome::class.java.simpleName }

    private fun photos(maxBatchSize: Int = 50) = PhotoClient(
        options(maxBatchSize),
        object : NewPlacePhotos {
            override suspend fun status(ref: String): NewPlaceStatus {
                looking?.await()
                return status
            }

            override suspend fun load(key: String) = PhotoFiles(jpeg, jpeg)

            override suspend fun onSettled(settled: PhotoSettled) {
                this@OrderTests.settled += settled
            }
        },
    )

    private suspend fun PhotoClient.wait(key: String, contributor: String = CONTRIBUTOR) =
        assertEquals(PhotoResult.Waiting, send(PhotoFiles(jpeg, jpeg), PlaceTarget.New("new"), contributor, consent = true, key = key))

    @Test fun aWaitingPhotoIsNotSentAfterTheRequestToEraseIt() = runTest {
        val photos = photos()
        photos.wait("one")
        photos.wait("two", ANOTHER)
        photos.erasePhotos(CONTRIBUTOR, consent = true)
        assertEquals(listOf(PhotoSettled("one", "new", PhotoSettled.Outcome.Erased)), settled)
        assertEquals(listOf("two"), photos.waitingPhotoKeys())
        status = NewPlaceStatus.Sent(PLACE)
        photos.flush()
        assertEquals(listOf("photo_erasure", "photo"), service.arrived)
    }

    @Test fun aRequestToEraseIsSavedWhileAPhotoUploads() = runTest {
        val photos = photos()
        photos.wait("one")
        photos.wait("two")
        status = NewPlaceStatus.Sent(PLACE)
        val gate = CompletableDeferred<Unit>().also { service.gate = it }
        val uploading = async { photos.flush() }
        waitUntil { service.isHolding }
        assertEquals(SubmitResult.Queued, photos.erasePhotos(CONTRIBUTOR, consent = true))
        assertTrue("photo_erasure" in disk.values["ocdb.photos.queue"]!!)
        assertEquals(listOf("Erased", "Erased"), outcomes)
        // Neither does another flush send it before the photo.
        val flushing = async { photos.flush() }
        gate.complete(Unit)
        uploading.await()
        flushing.await()
        photos.flush()
        assertEquals(listOf("photo", "photo_erasure"), service.arrived)
        assertEquals(2, settled.size)
        assertEquals(emptyList<String>(), photos.waitingPhotoKeys())
    }

    @Test fun aRequestToEraseFollowsAPhotoSentAtOnce() = runTest {
        for (isCancelled in listOf(false, true)) {
            val photos = photos()
            service.arrived.clear()
            service.isHolding = false
            val gate = CompletableDeferred<Unit>().also { service.gate = it }
            val sending = async { photos.send(PhotoFiles(jpeg, jpeg), PlaceTarget.Id(PLACE), CONTRIBUTOR, consent = true) }
            waitUntil { service.isHolding }
            assertEquals(SubmitResult.Queued, photos.erasePhotos(CONTRIBUTOR, consent = true))
            if (isCancelled) sending.cancel() else gate.complete(Unit)
            // The end of the upload sends it, with no flush of the app's own.
            waitUntil { service.arrived.lastOrNull() == "photo_erasure" }
            assertEquals(if (isCancelled) 1 else 2, service.arrived.size)
        }
    }

    @Test fun aRefusedRequestToEraseLeavesTheWaitingPhotos() = runTest {
        val photos = photos()
        photos.wait("one")
        assertThrown<FeedbackException.Invalid> { photos.erasePhotos(CONTRIBUTOR, consent = true, contributorProof = "damaged") }
        assertEquals(listOf("one"), photos.waitingPhotoKeys())
        assertEquals(emptyList<PhotoSettled>(), settled)
    }

    @Test fun aWaitingPhotoOutlivesAnAnswerThatIsNotTheServices() = runTest {
        val photos = photos()
        photos.wait("one")
        status = NewPlaceStatus.Sent(PLACE)
        for ((code, body) in listOf(403 to "<html>blocked</html>", 302 to "")) {
            service.answer = FeedbackResponse(code, body.encodeToByteArray())
            photos.flush()
            assertEquals(listOf("one"), photos.waitingPhotoKeys())
        }
        service.answer = response(403, obj("error" to "blocked".json))
        photos.flush()
        assertEquals(listOf(PhotoSettled.Outcome.Rejected(403, "blocked")), settled.map { it.outcome })
    }

    @Test fun aSettledPhotoIsToldOnceWhenTheListCannotBeSaved() = runTest {
        val photos = photos()
        photos.wait("one")
        status = NewPlaceStatus.Sent(PLACE)
        disk.failsWriting = WAITING
        assertThrown<IOException> { photos.flush() }
        disk.failsWriting = null
        photos.flush()
        assertEquals(1, settled.size)
        assertEquals(listOf("photo"), service.arrived)
        assertEquals(emptyList<String>(), photos.waitingPhotoKeys())
        assertNull(disk.values[WAITING])
    }

    @Test fun aPhotoIsToldThoughTheListCouldNotBeReadOnce() = runTest {
        val photos = photos()
        photos.wait("one")
        status = NewPlaceStatus.Sent(PLACE)
        val gate = CompletableDeferred<Unit>().also { service.gate = it }
        val uploading = async { runCatching { photos.flush() } }
        waitUntil { service.isHolding }
        disk.failsReading = WAITING
        gate.complete(Unit)
        assertTrue(uploading.await().exceptionOrNull() is IOException)
        disk.failsReading = null
        photos.flush()
        assertEquals(listOf("Sent"), outcomes)
        assertEquals(emptyList<String>(), photos.waitingPhotoKeys())
    }

    @Test fun aPhotoUnderTheKeyOfAnErasedOneIsSentToo() = runTest {
        val photos = photos()
        photos.wait("one")
        status = NewPlaceStatus.Sent(PLACE)
        val gate = CompletableDeferred<Unit>().also { service.gate = it }
        val uploading = async { photos.flush() }
        waitUntil { service.isHolding }
        photos.erasePhotos(CONTRIBUTOR, consent = true)
        clock += 5000
        status = NewPlaceStatus.Waiting
        photos.wait("one")
        gate.complete(Unit)
        uploading.await()
        assertEquals(listOf("one"), photos.waitingPhotoKeys())
        assertEquals(listOf("Erased"), outcomes)
        status = NewPlaceStatus.Sent(PLACE)
        photos.flush()
        assertEquals(2, service.arrived.count { it == "photo" })
        assertEquals(listOf("Erased", "Sent"), outcomes)
    }

    @Test fun noPhotoIsSentBeforeARequestToEraseThatIsStillQueued() = runTest {
        val photos = photos()
        suspend fun send() = photos.send(PhotoFiles(jpeg, jpeg), PlaceTarget.Id(PLACE), CONTRIBUTOR, consent = true)
        service.fails = "photo_erasure"
        assertEquals(SubmitResult.Queued, photos.erasePhotos(CONTRIBUTOR, consent = true))
        clock += HOUR
        assertEquals(PhotoResult.Offline, send())
        photos.wait("one")
        status = NewPlaceStatus.Sent(PLACE)
        photos.flush()
        assertEquals(emptyList<PhotoSettled>(), settled)
        assertEquals(emptyList<String>(), service.arrived)
        service.fails = null
        assertTrue(send() is PhotoResult.Sent)
        photos.flush()
        assertEquals(listOf("photo_erasure", "photo", "photo"), service.arrived)
        assertEquals(listOf("Sent"), outcomes)
    }

    @Test fun aRequestToEraseGoesPastAnItemThatAlwaysFails() = runTest {
        val photos = photos(maxBatchSize = 1)
        suspend fun vote(contributor: String) = photos.vote(PhotoVote.HELPFUL, PhotoTarget.Photo("pho_01JBXK3M8Q4R5S6T7V8W9X0YZA"), PLACE, contributor, consent = true)
        service.fails = "photo_vote helpful"
        vote(ANOTHER)
        service.isOffline = true
        vote(CONTRIBUTOR)
        photos.erasePhotos(CONTRIBUTOR, consent = true)
        service.isOffline = false
        clock += HOUR
        val tries = service.tries
        assertTrue(photos.send(PhotoFiles(jpeg, jpeg), PlaceTarget.Id(PLACE), CONTRIBUTOR, consent = true) is PhotoResult.Sent)
        assertEquals(listOf("photo_erasure", "photo"), service.arrived)
        assertEquals(tries, service.tries)
        // The vote from before the request is dropped by it, and the other stays.
        assertEquals(1, photos.pending())
    }

    /** The app hears what became of its items even when the call that sent them is cancelled. */
    @Test fun aCancelledPhotoStillTellsWhatItsFlushSettled() = runTest {
        for (wait in 0L..20L) {
            val photos = photos()
            answers.clear()
            service.isOffline = true
            photos.erasePhotos(CONTRIBUTOR, consent = true, ref = "erase")
            service.isOffline = false
            clock += HOUR
            val sending = async { photos.send(PhotoFiles(jpeg, jpeg), PlaceTarget.Id(PLACE), CONTRIBUTOR, consent = true) }
            withContext(Dispatchers.IO) { Thread.sleep(0, (wait * 40_000).toInt()) }
            sending.cancel()
            photos.flush(ignoringBackoff = true)
            waitUntil { answers.any { it.ref == "erase" } }
        }
    }

    @Test fun aPhotoIsNotSentWhenItsPlaceWasBeingLookedUpAsTheRequestToEraseCame() = runTest {
        for (found in listOf(NewPlaceStatus.Waiting, NewPlaceStatus.Sent(PLACE))) {
            val photos = photos()
            service.arrived.clear()
            status = found
            val gate = CompletableDeferred<Unit>().also { looking = it }
            val sending = async(start = CoroutineStart.UNDISPATCHED) { photos.send(PhotoFiles(jpeg, jpeg), PlaceTarget.New("new"), CONTRIBUTOR, consent = true, key = "one") }
            photos.erasePhotos(CONTRIBUTOR, consent = true)
            gate.complete(Unit)
            assertEquals(PhotoResult.Rejected(0, "erased"), sending.await())
            status = NewPlaceStatus.Sent(PLACE)
            photos.flush()
            assertEquals(listOf("photo_erasure"), service.arrived)
            assertEquals(emptyList<String>(), photos.waitingPhotoKeys())
        }
    }

    @Test fun aPhotoLookedUpWhileTheRequestToEraseCouldNotGoIsErased() = runTest {
        val photos = photos()
        status = NewPlaceStatus.Sent(PLACE)
        service.isOffline = true
        val gate = CompletableDeferred<Unit>().also { looking = it }
        val sending = async(start = CoroutineStart.UNDISPATCHED) { photos.send(PhotoFiles(jpeg, jpeg), PlaceTarget.New("new"), CONTRIBUTOR, consent = true, key = "one") }
        assertEquals(SubmitResult.Queued, photos.erasePhotos(CONTRIBUTOR, consent = true))
        gate.complete(Unit)
        // Not offline, as the app would send it again, after the request.
        assertEquals(PhotoResult.Rejected(0, "erased"), sending.await())
    }

    @Test fun erasedPhotosAreToldWhenTheRequestCannotBeSaved() = runTest {
        val photos = photos()
        photos.wait("one")
        disk.failsWriting = "ocdb.photos.queue"
        assertThrown<IOException> { photos.erasePhotos(CONTRIBUTOR, consent = true) }
        assertEquals(listOf("Erased"), outcomes)
    }

    @Test fun aWaitingPhotoNeedsAContributorTheServiceTakes() = runTest {
        val error = assertThrown<FeedbackException.Invalid> { photos().wait("one", "me@example.com") }
        assertEquals(listOf("contributor must be 16 to 128 characters of letters, digits, _ and -"), error.problems)
        assertNull(disk.values[WAITING])
    }

    @Test fun metadataInAnOddSegmentIsRemoved() {
        val start = bytes(0xff, 0xd8)
        val picture = jpeg.copyOfRange(2, jpeg.size)
        for (marker in listOf(0xf0, 0x02, 0xbf)) {
            assertArrayEquals("$marker", start + picture, Jpeg.withoutMetadata(start + bytes(0xff, marker, 0, 14) + "Exif\u0000\u0000GPSxxx".encodeToByteArray() + picture))
        }
        // Decoders read none of these, or read them at one length only.
        for (marker in listOf(0xc8, 0xde, 0xdf, 0xdc, 0xdd)) {
            val file = start + bytes(0xff, marker, 0, 11) + "Exif\u0000\u0000GPS".encodeToByteArray() + picture
            assertEquals(listOf(Jpeg.Metadata.OTHER), Jpeg.metadata(file))
            assertArrayEquals("$marker", start + picture, Jpeg.withoutMetadata(file))
        }
        val restarts = start + bytes(0xff, 0xdd, 0, 4, 0, 8) + picture
        assertArrayEquals(restarts, Jpeg.withoutMetadata(restarts))
        assertArrayEquals(start + picture, Jpeg.withoutMetadata(start + bytes(0xff, 0xee, 0, 17) + "Adobe GPS -33.8".encodeToByteArray() + picture))
        val transform = start + bytes(0xff, 0xee, 0, 14) + "Adobe".encodeToByteArray() + bytes(0, 100, 0, 0, 0, 0, 1) + picture
        assertArrayEquals(transform, Jpeg.withoutMetadata(transform))
        // A second picture inside the first is not one that can be cleaned.
        assertEquals(listOf(Jpeg.Metadata.UNREADABLE), Jpeg.metadata(start + bytes(0xff, 0xd8) + picture))
    }
}
