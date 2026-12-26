package io.github.opencampingdb.feedback

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opencampingdb.places.Kind
import io.github.opencampingdb.places.Location
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private fun options(
    transport: FeedbackTransport,
    storage: FeedbackStorage = Memory(),
    endpoint: String = "https://intake.example.org",
    appKey: String = "example-key",
    appVersion: String = "1.0",
    timeout: Duration = 30.seconds,
    maxQueueLength: Int = 100,
    maxBatchSize: Int = 50,
    deviceId: String? = null,
    attest: (suspend (AttestationRequest) -> Map<String, String>)? = null,
    onAttestationRejected: (suspend (AttestationRefusal) -> Unit)? = null,
    onAnswered: (suspend (Answer) -> Unit)? = null,
) = FeedbackOptions(
    endpoint, appKey, appVersion, storage, transport, timeout, maxQueueLength, maxBatchSize = maxBatchSize, deviceId = deviceId, attest = attest, onAttestationRejected = onAttestationRejected,
    onAnswered = onAnswered,
).also { it.now = { vectorsNow } }

private val here = PlaceTarget.Id(PLACE)

private suspend fun FeedbackClient.close(ref: String? = null, wait: Boolean = true, about: PlaceTarget = here) = report(Report.closed(), about, consent = true, ref = ref, wait = wait)

/** What the sessions cannot show: the public calls' own shapes, calls made at once, and time limits. */
@RunWith(AndroidJUnit4::class)
class ClientTests {
    @Test fun eachReportIsSentAsItsFactorySays() = runTest {
        val location = Location(-30.12345678, 150.0)
        val web = "https://park.nsw.gov.au"
        val reports = listOf(
            Report.fact(FactName.SHOWERS, true, FirstHand.SAYS_SO, note = "Hot") to """{"kind":"fact","fact":"showers","value":true,"first_hand":"says_so","note":"Hot"}""",
            Report.fact(FactName.WEBSITE, web, source = "$web/x") to """{"kind":"fact","fact":"website","value":"$web","source":"$web/x"}""",
            Report.fact(FactName.ADDRESS, PlaceAddress(street = "Main Street", state = "NSW")) to """{"kind":"fact","fact":"address","value":{"street":"Main Street","state":"NSW"}}""",
            Report.doubt(FactName.PETS, FirstHand.SEEN_NEARBY) to """{"kind":"doubt","fact":"pets","first_hand":"seen_nearby"}""",
            Report.clear(FactName.SHOWERS) to """{"kind":"clear","fact":"showers"}""",
            Report.contact(FactName.PHONE, ContactReportReason.WRONG) to """{"kind":"contact","fact":"phone","reason":"wrong"}""",
            Report.closed(FirstHand.SAYS_SO, "https://example.com/news") to """{"kind":"closed","first_hand":"says_so","source":"https://example.com/news"}""",
            Report.reopened() to """{"kind":"reopened"}""",
            Report.wrongLocation(location) to """{"kind":"wrong_location"}""",
            Report.name("River Bend") to """{"kind":"name","value":"River Bend"}""",
            Report.description("Quiet sites.") to """{"kind":"description","value":"Quiet sites."}""",
            Report.kind(Kind.CAMPGROUND) to """{"kind":"kind","place_kind":"campground"}""",
            Report.remove(RemovalReason.PRIVATE_LAND) to """{"kind":"remove","reason":"private_land"}""",
            Report.commonsMismatch("Camp.jpg") to """{"kind":"commons_mismatch","file":"Camp.jpg"}""",
            Report.other("The gate is stiff") to """{"kind":"other","note":"The gate is stiff"}""",
        )
        val intake = Intakes()
        val client = FeedbackClient(options(intake))
        for ((report, _) in reports) assertTrue("$report", client.report(report, here, consent = true, contributor = CONTRIBUTOR) is SubmitResult.Sent)
        val bodies = intake.bodies
        assertEquals(reports.map { Json.read(it.second) }, bodies.map { it["report"] })
        assertEquals(listOf(Json.read("""{"lat":-30.123457,"lon":150}""")), bodies.mapNotNull { it["location"] })
        assertEquals(Location(-30.123457, 150.0), location.asSent)
        for (body in bodies) {
            assertEquals(listOf(PLACE, CONTRIBUTOR, "1.0", "report"), listOf("place", "contributor", "app_version", "type").map { body[it].text })
            assertEquals(true, body["consent"].bool)
        }
    }

    @Test fun theOtherCallsAreSentAsTheirTypesSay() = runTest {
        val intake = Intakes()
        val client = FeedbackClient(options(intake))
        val new = NewPlace(
            Location(-30.0, 150.0), "River Bend", Kind.CAMPGROUND, "0412 345 678", "https://example.com", "camp@example.com", PlaceAddress(street = "Main Street"), "Quiet.",
            FactValue.Text("donation"), "Small",
        )
        val review = "rev_${"0".repeat(26)}"
        client.addPlace(new, consent = true, contributor = CONTRIBUTOR)
        client.review(Review(5, "2026-10", "Shady", visitedNearby = true), here, consent = true, contributor = CONTRIBUTOR, contributorProof = "a.b")
        client.check(PlaceCheck("2026-11-14", stillThere = false, nearby = true), here, consent = true)
        client.reportReview(review, ReviewReportReason.OFF_TOPIC, PLACE, consent = true)
        client.eraseReviews(CONTRIBUTOR, consent = true, contributorProof = "a.b")
        client.withdraw(PLACE, consent = true)
        val facts = client.reportFacts(listOf(Fact(FactName.SHOWERS, true), Fact(FactName.PETS, "leashed")), here, consent = true, firstHand = FirstHand.SAYS_SO, ref = "edit")
        assertEquals(listOf(FactName.SHOWERS, FactName.PETS), facts.map { it.name })
        val fields = intake.bodies.map { body -> obj(*listOf("type", "place", "location", "report", "review", "check", "review_report", "contributor_proof").map { it to body[it] }.toTypedArray()) }
        val expected = listOf(
            """
            {"type":"report","place":null,"location":{"lat":-30,"lon":150},"report":{"kind":"new_place","name":"River Bend","place_kind":"campground",
             "contacts":{"phone":"0412 345 678","website":"https://example.com","email":"camp@example.com"},"address":{"street":"Main Street"},"description":"Quiet.","fee":"donation","note":"Small"}}
            """,
            """{"type":"review","place":"$PLACE","review":{"stars":5,"text":"Shady","visited":"2026-10","visited_nearby":true},"contributor_proof":"a.b"}""",
            """{"type":"check","place":"$PLACE","check":{"visited":"2026-11-14","still_there":false,"nearby":true}}""",
            """{"type":"review_report","place":"$PLACE","review_report":{"review":"$review","reason":"off_topic"}}""",
            """{"type":"review_erasure","place":null,"contributor_proof":"a.b"}""",
            """{"type":"withdraw","place":"$PLACE"}""",
            """{"type":"report","place":"$PLACE","report":{"kind":"fact","fact":"showers","value":true,"first_hand":"says_so"}}""",
            """{"type":"report","place":"$PLACE","report":{"kind":"fact","fact":"pets","value":"leashed","first_hand":"says_so"}}""",
        )
        assertEquals(expected.map(Json::read), fields)
    }

    @Test fun ownersRequestsAreSentAtOnce() = runTest {
        val answer = response(202, obj("id" to "fb_1".json, "code" to "OCDB-7KQ2".json, "token" to "secret".json))
        val intake = Intakes(answer, answer, answer, answer, null)
        val client = FeedbackClient(options(intake))
        val owner = OwnerContact("Bo", "bo@example.com")
        val claim = client.claimPlace(PLACE, owner, "https://example.com", termsAccepted = true)
        assertEquals(listOf("fb_1", "OCDB-7KQ2", "secret"), listOf(claim.id, claim.code, claim.token))
        assertFalse("secret" in claim.toString())
        val listing = OwnerListing(Location(-30.0, 150.0), "Farm", listOf(Fact(FactName.PHONE, "0412 345 678")), "Quiet.")
        client.listPlace(listing, owner, "https://example.com", termsAccepted = true)
        val token = "t".repeat(43)
        val closed = OwnerUpdate.Status.TemporarilyClosed("2027-01-01")
        assertEquals("fb_1", client.updatePlace(PLACE, OwnerUpdate(listOf(Fact(FactName.SHOWERS, false)), "", closed, "Farm", Location(-30.0, 150.0)), token, termsAccepted = true))
        val open = OwnerUpdate(status = OwnerUpdate.Status.Open)
        client.updatePlace(PLACE, open, token, termsAccepted = true)
        val bodies = intake.bodies
        assertEquals(Json.read("""{"proof_url":"https://example.com"}"""), bodies[0]["claim"])
        assertEquals(Json.read("""{"name":"Bo","email":"bo@example.com"}"""), bodies[0]["owner"])
        assertEquals(Json.read("""{"name":"Farm","description":"Quiet.","facts":{"phone":"0412 345 678"}}"""), bodies[1]["listing"])
        assertEquals(Json.Null, bodies[1]["place"])
        assertEquals(
            Json.read("""{"facts":{"showers":false},"description":"","status":"temporarily_closed","reopens":"2027-01-01","name":"Farm","location":{"lat":-30,"lon":150}}"""),
            bodies[2]["update"],
        )
        assertEquals(Json.read("""{"status":"open"}"""), bodies[3]["update"])
        assertThrown<FeedbackException.Unreachable> { client.updatePlace(PLACE, open, token, termsAccepted = true) }
        assertThrown<FeedbackException.OwnerTermsRequired> { client.updatePlace(PLACE, open, token, termsAccepted = false) }
        assertEquals(0, client.pending())
    }

    @Test fun notWaitingAnswersQueuedAndTellsLater() = runTest {
        val heard = CopyOnWriteArrayList<String?>()
        val client = FeedbackClient(options(Intakes(delayMs = 50), onAnswered = { heard += it.ref }))
        assertEquals(SubmitResult.Queued, client.close("a", wait = false))
        waitUntil { heard.isNotEmpty() }
        assertEquals(listOf("a"), heard)
        assertEquals(0, client.pending())
        assertThrown<FeedbackException.Invalid> { client.report(Report.fact(FactName.SHOWERS, "x"), here, consent = true, wait = false) }
    }

    @Test fun nothingIsSentWithoutConsent() = runTest {
        val intake = Intakes()
        assertThrown<FeedbackException.ConsentRequired> { FeedbackClient(options(intake)).report(Report.closed(), here, consent = false) }
        assertThrown<FeedbackException.ConsentRequired> { PhotoClient(options(intake)).send(photoFiles, here, CONTRIBUTOR, consent = false) }
        assertTrue(intake.requests.isEmpty())
    }

    @Test fun callsMadeTogetherLoseNothing() = runTest {
        val intake = Intakes(delayMs = 1)
        val heard = CopyOnWriteArrayList<String?>()
        val client = FeedbackClient(options(intake, onAnswered = { heard += it.ref }))
        val results = List(40) { i -> async { client.report(Report.other("Note $i here"), here, consent = true, ref = "r$i") } }.awaitAll()
        assertTrue(results.all { it is SubmitResult.Sent })
        assertEquals(40, intake.bodies.size)
        assertEquals(40, intake.bodies.mapTo(HashSet()) { it["report"]["note"] }.size)
        waitUntil { heard.size == 40 }
        assertEquals(40, heard.toSet().size)
        assertTrue(client.queuedRefs().isEmpty())
    }

    @Test fun aCancelledCallStillSendsWhatItSaved() = runTest {
        val intake = SlowIntake()
        val heard = CopyOnWriteArrayList<String?>()
        val client = FeedbackClient(options(intake, onAnswered = { heard += it.ref }))
        val call = async { client.close("a") }
        intake.reached.await()
        call.cancel()
        call.join()
        intake.release.complete(Unit)
        waitUntil { heard.isNotEmpty() }
        assertEquals(0, client.pending())
    }

    @Test fun givesUpOnARequestOrProofThatNeverAnswers() = runTest {
        val hung = HungIntake()
        val client = FeedbackClient(options(hung, timeout = 50.milliseconds))
        assertEquals(SubmitResult.Queued, client.close())
        assertThrown<FeedbackException.Unreachable> { client.progress(listOf("fb_${"0".repeat(26)}")) }
        hung.release.complete(Unit)

        val intake = Intakes()
        val release = CompletableDeferred<Unit>()
        val unproven = options(intake, timeout = 50.milliseconds, attest = {
            hang(release)
            emptyMap()
        })
        assertEquals(SubmitResult.Queued, FeedbackClient(unproven).close())
        release.complete(Unit)
        assertTrue(intake.requests.isEmpty())
    }

    @Test fun savesANewItemWhileAFlushWaitsForTheIntake() = runTest {
        val intake = SlowIntake()
        val storage = Memory()
        val heard = CopyOnWriteArrayList<Answer>()
        val client = FeedbackClient(options(intake, storage, maxQueueLength = 1, onAnswered = { heard += it }))
        val first = async { client.close("a") }
        intake.reached.await()
        assertEquals(SubmitResult.Queued, client.close("b", wait = false))
        assertEquals(listOf("a", "b"), storage.refs)
        // A failed save meanwhile takes nothing from the flush. The item being sent is not dropped to make room.
        storage.isFull = true
        assertThrown<IOException> { client.close("x", wait = false) }
        storage.isFull = false
        assertEquals(SubmitResult.Queued, client.close("c", wait = false))
        assertEquals(listOf("a", "c"), storage.refs)
        assertEquals(2, client.pending())
        intake.release.complete(Unit)
        assertTrue(first.await() is SubmitResult.Sent)
        waitUntil { heard.size == 3 }
        // Two calls can tell of them at the same moment, in either order.
        assertEquals(setOf("a", "b", "c"), heard.mapTo(HashSet()) { it.ref })
        assertEquals(Answer.Outcome.Dropped, heard.single { it.ref == "b" }.outcome)
        assertEquals(2, intake.count.get())
        assertTrue(storage.refs.isEmpty())
    }

    @Test fun aFailedSaveNeitherLosesNorTellsWrongly() = runTest {
        val storage = Memory()
        val heard = CopyOnWriteArrayList<Answer>()
        // The save after the send fails. The item was saved before it, so it is queued.
        val attest: suspend (AttestationRequest) -> Map<String, String> = {
            storage.isFull = true
            emptyMap()
        }
        val client = FeedbackClient(options(Intakes(null, null, null), storage, maxQueueLength = 1, attest = attest, onAnswered = { heard += it }))
        assertEquals(SubmitResult.Queued, client.close("a"))
        assertEquals(listOf("a"), storage.refs)
        assertThrown<IOException> { client.close("b") }
        storage.isFull = false
        assertEquals(listOf("a"), client.queuedRefs())
        assertThrown<IOException> { client.flush(ignoringBackoff = true) }
        assertTrue(heard.isEmpty())
    }

    @Test fun theAppsHooksMaySendAndFlush() = runTest {
        val told = CopyOnWriteArrayList<String?>()
        lateinit var client: FeedbackClient
        val refusal = response(401, obj("error" to "attestation_invalid".json))
        client = FeedbackClient(
            options(
                Intakes(refusal),
                onAttestationRejected = {
                    told += "refused"
                    client.flush(ignoringBackoff = true)
                    client.close("again")
                },
                onAnswered = {
                    told += it.ref
                    if (it.ref == "a") client.close("after")
                },
            ),
        )
        assertTrue(client.close("a") is SubmitResult.Sent)
        assertEquals(listOf("refused", "a", "after", "again"), told)
    }

    @Test fun whatTheAppsHooksThrowStopsNothing() = runTest {
        val client = FeedbackClient(options(Intakes(), onAnswered = { throw NotImplementedError() }))
        assertTrue(client.close("a") is SubmitResult.Sent)
        assertTrue(client.close("b") is SubmitResult.Sent)
        assertTrue(client.queuedRefs().isEmpty())
        val unproven = FeedbackClient(options(Intakes(), attest = { throw NoClassDefFoundError() }))
        assertEquals(SubmitResult.Queued, unproven.close("a"))
        assertEquals(1, unproven.flush(ignoringBackoff = true).remaining)
    }

    @Test fun aSentPlaceIsKnownAfterTheAppClosesMidFlush() = runTest {
        val intake = SlowIntake(holding = 2)
        val storage = Memory()
        val options = options(intake, storage, maxBatchSize = 1)
        val client = FeedbackClient(options)
        client.addPlace(NewPlace(Location(-30.0, 150.0), "River Bend"), consent = true, ref = "np", wait = false)
        val second = async { client.close("a", about = PlaceTarget.New("np")) }
        intake.reached.await()
        client.close("b", wait = false)
        assertEquals(listOf("a", "b"), storage.refs)
        assertEquals(NewPlaceStatus.Sent("ocdb_${"0".repeat(25)}1"), FeedbackClient(options).newPlace("np"))
        intake.release.complete(Unit)
        second.await()
    }

    @Test fun anItemSentBeforeAFailedSaveIsNotSentAgain() = runTest {
        val intake = Intakes()
        val storage = Memory()
        val heard = CopyOnWriteArrayList<String?>()
        val client = FeedbackClient(options(intake, storage, onAnswered = { heard += it.ref }))
        storage.keepsQueue = true
        client.close("a")
        assertThrown<FeedbackException.Invalid> { client.close(about = PlaceTarget.Id("nowhere")) }
        storage.keepsQueue = false
        client.flush()
        assertEquals(listOf("a"), heard)
        assertEquals(1, intake.requests.size)
        assertTrue(storage.refs.isEmpty())
    }

    @Test fun aFactGivenTwiceIsRefused() = runTest {
        val facts = listOf(Fact(FactName.SHOWERS, true), Fact(FactName.SHOWERS, false))
        val error = assertThrown<FeedbackException.Invalid> { FeedbackClient(options(Intakes())).reportFacts(facts, here, consent = true) }
        assertEquals(listOf("showers is given twice"), error.problems)
    }

    @Test fun aStoredCountPastAnIntegerIsRead() = runTest {
        val storage = Memory()
        storage.set("ocdb.feedback.queue", """[{"localId":"x","body":{"type":"check"},"attempts":1e300}]""")
        assertEquals(1_000_000, FeedbackClient(options(Intakes(), storage)).queueSummary().mostAttempts)
    }

    @Test fun aRefusalSaysWhetherTheKeyIsDone() = runTest {
        fun refusal(reason: String) = response(401, obj("error" to "attestation_invalid".json, "reason" to reason.json))
        val heard = CopyOnWriteArrayList<AttestationRefusal>()
        val intake = Intakes(refusal("bad_signature"), refusal("new_reason"))
        val client = FeedbackClient(options(intake, attest = { mapOf("x-attest-platform" to "android") }, onAttestationRejected = { heard += it }))
        assertEquals(SubmitResult.Queued, client.close())
        client.flush(ignoringBackoff = true)
        assertEquals(listOf(true, false), heard.map { it.isKeyUnusable })
        assertEquals("new_reason", heard.last().reason?.value)
    }

    @Test fun optionsThatCannotBeUsedAreRefused() = runTest {
        val intake = Intakes()
        val bad = listOf(
            options(intake, endpoint = "http://intake.example.org"), options(intake, appKey = ""), options(intake, appVersion = ""), options(intake, maxBatchSize = 51),
            options(intake, timeout = 0.seconds), options(intake, deviceId = "me"),
        )
        for (one in bad) {
            assertThrown<FeedbackException.Options> { FeedbackClient(one) }
            assertThrown<FeedbackException.Options> { PhotoClient(one) }
        }
    }

    @Test fun helpersForAForm() {
        assertEquals(TextProblem.CONTACT, FeedbackText.firstProblem(null, "Quiet spot", "Call 0412 345 678"))
        assertNull(FeedbackText.firstProblem(null, "Quiet spot"))
        assertTrue(FactName.PETS.accepts(FactValue.Text("leashed")))
        assertFalse(FactName.PETS.accepts(FactValue.Text("cats")))
        assertTrue(PhotoDetails(PhotoDetails.Focus(0.5, 1.0), "Dusk", "2020-01").problems.isEmpty())
        assertEquals(3, PhotoDetails(PhotoDetails.Focus(2.0, 1.0), "xy ".repeat(70), "1980-01").problems.size)
    }
}

@RunWith(AndroidJUnit4::class)
class PhotoTests {
    private class New(val status: suspend (String) -> NewPlaceStatus, val onSettled: suspend () -> Unit = {}) : NewPlacePhotos {
        val settled = CopyOnWriteArrayList<PhotoSettled>()

        override suspend fun status(ref: String) = status.invoke(ref)

        override suspend fun load(key: String) = photoFiles

        override suspend fun onSettled(settled: PhotoSettled) {
            this.settled += settled
            onSettled.invoke()
        }
    }

    private val sent = response(202, obj("id" to "pho_1".json))
    private val expires = Timestamp.text(vectorsNow + 3_600_000)

    @Test fun aPhotoOfANewPlaceGoesOnceItHasAnId() = runTest {
        val feedback = FeedbackClient(options(Intakes(null)))
        feedback.addPlace(NewPlace(Location(-30.0, 150.0), "River Bend"), consent = true, contributor = CONTRIBUTOR, ref = "draft")
        val intake = Intakes(sent, delayMs = 20)
        val new = New(feedback::newPlace)
        val photos = PhotoClient(options(intake), new)
        assertEquals(PhotoResult.Waiting, photos.send(photoFiles, PlaceTarget.New("draft"), CONTRIBUTOR, consent = true, key = "one"))
        photos.flush()
        assertEquals(listOf("one"), photos.waitingPhotoKeys())

        feedback.flush(ignoringBackoff = true)
        val place = (feedback.newPlace("draft") as NewPlaceStatus.Sent).place
        // Flushes at the same time upload it once.
        List(2) { async { photos.flush() } }.awaitAll()
        assertEquals(listOf(PhotoSettled("one", "draft", PhotoSettled.Outcome.Sent("pho_1", place))), new.settled)
        assertEquals(1, intake.requests.size)
        assertTrue(photos.waitingPhotoKeys().isEmpty())
    }

    @Test fun theAppsHooksMayFlushAndAskAgain() = runTest {
        val refusal = response(401, obj("error" to "attestation_invalid".json))
        // The upload is refused, then the pass the hook asks for. The second refusal waits for the hook to end.
        val intake = Intakes(refusal, refusal, sent, response(200, obj("pass" to "p".json, "expires" to expires.json)))
        val refused = CopyOnWriteArrayList<AttestationRefusal>()
        var isSent = false
        lateinit var photos: PhotoClient
        val new = New({ if (isSent) NewPlaceStatus.Sent(PLACE) else NewPlaceStatus.Waiting }) { photos.flush() }
        photos = PhotoClient(
            options(intake, onAttestationRejected = {
                refused += it
                photos.photoPass()
                photos.flush()
            }),
            new,
        )
        photos.send(photoFiles, PlaceTarget.New("draft"), CONTRIBUTOR, consent = true, key = "one")
        isSent = true
        photos.flush()
        assertEquals(2, refused.size)
        assertEquals(4, intake.requests.size)
        assertEquals(listOf(PhotoSettled.Outcome.Sent("pho_1", PLACE)), new.settled.map { it.outcome })
    }

    @Test fun uploadsHoldNoMetadataAndWaitAsLongAsTheyNeed() = runTest {
        val intake = Intakes(sent, delayMs = 150)
        assertEquals(PhotoResult.Sent("pho_1"), PhotoClient(options(intake, timeout = 50.milliseconds)).send(photoFiles, PlaceTarget.Id(PLACE), CONTRIBUTOR, consent = true))
        val body = intake.requests.single().body!!
        assertArrayEquals(Jpeg.withoutMetadata(photoFiles.full) + Jpeg.withoutMetadata(photoFiles.thumbnail), body)
        assertTrue("GPS" in photoFiles.full.decodeToString())
        assertFalse("GPS" in body.decodeToString())
    }

    @Test fun aDamagedPhotoIsNotSent() = runTest {
        // A stray byte hides the metadata after it from what takes it out.
        val full = photoFiles.full
        val exif = full.copyOfRange(2, 4 + full[5])
        val scan = full.size - 8
        val damaged = full.copyOf(scan) + byteArrayOf(0) + exif + full.drop(scan)
        assertTrue("GPS" in Jpeg.withoutMetadata(damaged).decodeToString())
        val intake = Intakes()
        val photos = PhotoClient(options(intake), New({ NewPlaceStatus.Waiting }))
        for (place in listOf(PlaceTarget.Id(PLACE), PlaceTarget.New("draft"))) {
            val error = assertThrown<FeedbackException.Invalid> { photos.send(PhotoFiles(damaged, damaged), place, CONTRIBUTOR, consent = true, key = "one") }
            assertEquals(listOf("full", "thumb").map { "$it is damaged: decode it and encode it again" }, error.problems)
        }
        assertTrue(photos.waitingPhotoKeys().isEmpty())
        assertTrue(intake.requests.isEmpty())
    }

    @Test fun aPhotoThatCannotBeReadYetStays() = runTest {
        var isSent = false
        val new = New({ if (isSent) throw OutOfMemoryError() else NewPlaceStatus.Waiting })
        val photos = PhotoClient(options(Intakes()), new)
        photos.send(photoFiles, PlaceTarget.New("draft"), CONTRIBUTOR, consent = true, key = "one")
        isSent = true
        photos.flush()
        assertEquals(listOf("one"), photos.waitingPhotoKeys())
        assertTrue(new.settled.isEmpty())
    }

    @Test fun callsForAPassShareOneRequest() = runTest {
        val intake = Intakes(response(200, obj("pass" to "abc".json, "expires" to expires.json)), delayMs = 20)
        val photos = PhotoClient(options(intake))
        val passes = List(2) { async { photos.photoPass() } }.awaitAll() + photos.photoPass()
        assertEquals(List(3) { PhotoPassResult.Pass("abc", Date(vectorsNow + 3_600_000)) }, passes)
        assertEquals(1, intake.requests.size)
        assertFalse("abc" in passes.first().toString())
    }
}

@RunWith(AndroidJUnit4::class)
class StorageTests {
    private fun withFolder(work: suspend (File) -> Unit) {
        val folder = File(System.getProperty("java.io.tmpdir"), UUID.randomUUID().toString())
        try {
            runTest { work(folder) }
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test fun keepsValuesAcrossLaunches() = withFolder { folder ->
        val storage = FileFeedbackStorage(folder)
        assertNull(storage.get("ocdb.feedback.queue"))
        storage.remove("ocdb.feedback.queue")
        storage.set("ocdb.feedback.queue", "[1]")
        storage.set("ocdb.feedback.queue", "[2] é")
        storage.set("../a/b", "x")
        assertEquals("[2] é", FileFeedbackStorage(folder).get("ocdb.feedback.queue"))
        assertEquals("x", storage.get("../a/b"))
        assertEquals(2, folder.list()?.size)
        storage.remove("ocdb.feedback.queue")
        assertNull(storage.get("ocdb.feedback.queue"))
    }

    @Test fun aFailedSaveLeavesNothingBehind() = withFolder { folder ->
        val storage = FileFeedbackStorage(folder)
        // A folder where the file goes, which nothing can be moved over.
        File(folder, "key.txt/in the way").mkdirs()
        assertThrown<IOException> { storage.set("key", "Quiet spot") }
        assertEquals(listOf("key.txt"), folder.list()?.toList())
    }

    @Test fun aFolderThatCannotBeUsedIsAnError() = withFolder { file ->
        file.writeText("x")
        assertThrown<IOException> { FileFeedbackStorage(file).set("b", "a") }
    }
}
