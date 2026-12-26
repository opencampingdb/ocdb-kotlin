package io.github.opencampingdb.feedback

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger

/**
 * Plays the sessions in the vectors: the same calls, clock and answers must
 * give the same requests, results, news to the app and stored queue as the
 * JavaScript package.
 */
@RunWith(AndroidJUnit4::class)
class SessionTests {
    @Test fun answerAsTheJavaScriptPackage() = runBlocking {
        val sessions = vectors["sessions"].array.orEmpty()
        assertTrue(sessions.isNotEmpty())
        val wrong = sessions.mapIndexedNotNull { number, script -> Player(script).play()?.let { "session $number, $it" } }
        assertTrue("${wrong.size} of ${sessions.size} differ:\n${wrong.take(4).joinToString("\n")}", wrong.isEmpty())
    }
}

private class Player(private val script: Json) {
    private val isPhotos = script["photos"].bool!!

    // What a session changes as it goes, guarded by `this`.
    private val stored = LinkedHashMap<String, String>()
    private var failures = 0
    private val answers = ArrayDeque<Json>()
    private val requests = ArrayList<Json>()
    private val told = ArrayList<Json>()
    private var clock = vectorsNow
    private var status: Json? = null
    private val uuids = AtomicInteger()

    private val storage = object : FeedbackStorage {
        override suspend fun get(key: String) = synchronized(this@Player) { stored[key] }

        override suspend fun set(key: String, value: String) = synchronized(this@Player) {
            if (failures > 0) {
                failures -= 1
                throw IOException("full")
            }
            stored[key] = value
        }

        override suspend fun remove(key: String) {
            synchronized(this@Player) { stored.remove(key) }
        }
    }

    private val transport = object : FeedbackTransport {
        override suspend fun send(request: FeedbackRequest): FeedbackResponse {
            val isUpload = request.headers["content-type"] == "application/octet-stream"
            val body = request.body?.let { if (isUpload) obj("sha256" to sha256(it).json) else Json.read(it.decodeToString()) } ?: Json.Null
            val headers = Json.Obj(request.headers.mapValues { Json.Text(it.value) })
            val answer = synchronized(this@Player) {
                requests += obj("url" to request.url.json, "method" to request.method.json, "headers" to headers, "body" to body)
                answers.removeFirstOrNull()
            }
            val status = answer["status"].number ?: throw IOException("offline")
            val given = answer["body"]
            return FeedbackResponse(status.toInt(), (given.text ?: given?.written.orEmpty()).encodeToByteArray(), answer["retryAfter"].text)
        }
    }

    private fun tell(news: Json) = synchronized(this) {
        told += news
    }

    private val options
        get() = FeedbackOptions(
            "https://intake.example.org/base/", "example-key", "1.2.3", storage, transport,
            maxQueueLength = script["maxQueueLength"].number!!.toInt(),
            maxBatchSize = script["maxBatchSize"].number!!.toInt(),
            attest = if (script["attests"].bool == true) { request -> mapOf("x-attest-assertion" to request.sha256) } else null,
            humanCheck = if (script["humanCheck"].bool == true) { request -> "human ${request.sha256}" } else null,
            onAnswered = { tell(json(it)) },
            onAttestationRejected = { refusal ->
                tell(obj("error" to refusal.problem.value.json, "reason" to refusal.reason?.value.json, "details" to Json.list(refusal.details).takeIf { refusal.details.isNotEmpty() }))
            },
            onQueueUnreadable = { tell(obj("keptAt" to it.json)) },
        ).also {
            it.now = { synchronized(this) { clock } }
            it.makeUuid = { "00000000-0000-4000-8000-${uuids.incrementAndGet().toString().padStart(12, '0')}" }
            it.random = { 0.25 }
        }

    private val newPlaces = object : NewPlacePhotos {
        override suspend fun status(ref: String): NewPlaceStatus =
            when (ref) {
                "gone" -> NewPlaceStatus.Dropped
                "lost" -> NewPlaceStatus.Unknown
                else -> synchronized(this@Player) { status["place"].text }?.let(NewPlaceStatus::Sent) ?: NewPlaceStatus.Waiting
            }

        override suspend fun load(key: String): PhotoFiles? =
            when (key) {
                "missing" -> null
                "broken" -> throw IOException("broken")
                "bad" -> PhotoFiles(photoFiles.thumbnail, "no".encodeToByteArray())
                else -> photoFiles
            }

        override suspend fun onSettled(settled: PhotoSettled) {
            val outcome = when (val outcome = settled.outcome) {
                is PhotoSettled.Outcome.Sent -> obj("status" to "sent".json, "id" to outcome.id.json, "place" to outcome.place.json)
                PhotoSettled.Outcome.NewPlaceDropped -> dropped("new_place_dropped")
                PhotoSettled.Outcome.FilesMissing -> dropped("photo_missing")
                PhotoSettled.Outcome.Expired -> dropped("expired")
                PhotoSettled.Outcome.Erased -> dropped("erased")
                PhotoSettled.Outcome.InvalidFiles -> dropped("rejected", 0, "invalid_files")
                is PhotoSettled.Outcome.Rejected -> dropped("rejected", outcome.httpStatus, outcome.error)
            }
            tell(obj("key" to settled.key.json, "newPlace" to settled.newPlace.json, "outcome" to outcome))
        }

        private fun dropped(reason: String, httpStatus: Int? = null, error: String? = null) =
            obj("status" to "dropped".json, "reason" to reason.json, "httpStatus" to httpStatus?.let(Json::number), "error" to error.json)
    }

    private var feedback: FeedbackClient? = null
    private var photos: PhotoClient? = null

    private fun start() {
        if (isPhotos) photos = PhotoClient(options, newPlaces) else feedback = FeedbackClient(options)
    }

    /** Plays every step. Gives the first difference, or null. */
    suspend fun play(): String? {
        start()
        for ((number, step) in script["steps"].array!!.withIndex()) {
            synchronized(this) {
                clock += step["advance"].number!!.toLong()
                step["store"].text?.let { stored[if (isPhotos) "ocdb.photos.queue" else "ocdb.feedback.queue"] = it }
                failures = if (step["failures"] == null) 0 else 1
                answers.clear()
                answers += step["answers"].array!!
                requests.clear()
                told.clear()
                status = step["status"]
            }
            if (step["restart"] != null) start()
            val call = step["call"].text!!
            var result: Json? = null
            var thrown: Json? = null
            try {
                result = result(call, step["args"].array!!)
            } catch (error: FeedbackException) {
                thrown = json(error, call)
            } catch (_: IOException) {
                thrown = obj("name" to "Error".json)
            }
            // The app is told of an unreadable queue in its own time.
            val news = step["told"].array!!
            repeat(200) { if (synchronized(this) { told.size } < news.size) delay(1) }
            fun sorted(told: List<Json>) = Json.Arr(told.sortedBy { it["keptAt"] != null })
            val given = synchronized(this) {
                listOf(
                    "requests" to Json.Arr(requests.toList()), "result" to result, "thrown" to thrown, "told" to sorted(told),
                    "stored" to Json.Obj(stored.mapValues { Json.read(it.value) ?: Json.Text(it.value) }),
                )
            }
            for ((part, value) in given) {
                val wanted = if (part == "told") sorted(news) else step[part]
                if (value != wanted) return "step $number, $call ${step["args"]?.written}, $part:\n  gives ${value?.written}\n  not   ${wanted?.written}"
            }
        }
        return null
    }

    private suspend fun result(call: String, args: List<Json>): Json {
        val input = args.firstOrNull()
        val consent = input["consent"].bool == true
        val intake = feedback?.intake ?: photos!!.intake

        suspend fun submit(calls: List<Intake.Call>, type: String) = intake.run { intake.submit(calls, type, waits = true) }

        // As the calls of the clients do, but with what their types would not take.
        suspend fun submit(type: String, vararg fields: Pair<String, Json?>): Json {
            val body = obj("place" to (input["place"] ?: Json.Null), *fields, "contributor" to input["contributor"], "contributor_proof" to input["contributorProof"])
            return json(submit(listOf(Intake.Call(body, input["ref"].text, consent)), type).single())
        }

        suspend fun sendNow(body: Json.Obj, type: String) = intake.runWhileWanted { intake.sendNow(body, type) }

        fun only(vararg keys: String) = obj(*keys.map { it to input[it] }.toTypedArray())

        fun ids(texts: Json) = texts.array!!.map { it.text!! }
        when (call) {
            "report" -> return submit("report", "location" to input["location"], "report" to input["report"])
            "review" -> return submit("review", "review" to input["review"])
            "check" -> return submit("check", "check" to input["check"])
            "reportReview" -> return submit("review_report", "review_report" to only("review", "reason"))
            "withdraw" -> return submit("withdraw")
            "eraseReviews" -> return submit("review_erasure")
            "reportPhoto" -> return submit("photo_report", "photo_report" to only("photo", "reason"))
            "votePhoto" -> return submit("photo_vote", "photo_vote" to only("photo", "commons", "vote"))
            "removePhoto" -> return submit("photo_removal", "photo_removal" to only("photo"))
            "erasePhotos" -> return json(photos!!.erasePhotos(input["contributor"].text!!, consent, input["contributorProof"].text, input["ref"].text))
            "reportFacts" -> {
                val facts = input["facts"].obj!!.fields
                val calls = facts.map { (name, value) ->
                    val report = obj("kind" to "fact".json, "fact" to name.json, "value" to value, "first_hand" to input["first_hand"])
                    Intake.Call(obj("place" to input["place"], "contributor" to input["contributor"], "report" to report), input["ref"].text?.let { "$it:$name" }, consent)
                }
                return Json.Arr(facts.keys.zip(submit(calls, "report")) { name, result -> obj("fact" to name.json, "result" to json(result)) })
            }
            "ownerClaim" -> {
                val owner = OwnerContact(input["owner"]["name"].text!!, input["owner"]["email"].text!!)
                val claim = feedback!!.claimPlace(input["place"].text!!, owner, input["proofUrl"].text!!, input["termsAccepted"].bool == true)
                return obj("id" to claim.id.json, "code" to claim.code.json, "token" to claim.token.json)
            }
            "ownerListing" -> {
                val body = obj(
                    "place" to Json.Null, "location" to input["location"], "owner" to input["owner"], "claim" to obj("proof_url" to input["proofUrl"]), "listing" to input["listing"],
                    "terms_accepted" to true.json,
                )
                val answer = sendNow(body, "owner_listing")
                return obj(*listOf("id", "code", "token").map { it to (answer[it] ?: "".json) }.toTypedArray())
            }
            "ownerUpdate" -> {
                val answer = sendNow(obj("place" to args[1]["place"], "token" to args[0], "update" to args[1]["update"], "terms_accepted" to true.json), "owner_update")
                return obj("id" to (answer["id"] ?: "".json))
            }
            "newPlace" -> return when (val status = intake.run { intake.newPlace(args[0].text!!) }) {
                NewPlaceStatus.Waiting -> obj("status" to "waiting".json)
                is NewPlaceStatus.Sent -> obj("status" to "sent".json, "place" to status.place.json)
                NewPlaceStatus.Dropped -> obj("status" to "dropped".json)
                NewPlaceStatus.Unknown -> obj("status" to "unknown".json)
            }
            "pending" -> return Json.number(feedback?.pending() ?: photos!!.pending())
            "queueSummary" -> {
                val summary = feedback?.queueSummary() ?: photos!!.queueSummary()
                fun time(date: Date?) = date?.let { Json.Num(it.time.toDouble()) } ?: Json.Null
                return obj(
                    "items" to Json.number(summary.items), "tried" to Json.number(summary.tried), "oldestQueuedAt" to time(summary.oldestQueuedAt),
                    "mostAttempts" to Json.number(summary.mostAttempts), "types" to Json.list(summary.types), "nextAttemptAt" to time(summary.nextAttemptAt),
                    "intakeWaitUntil" to time(summary.intakeWaitUntil), "waitingForNewPlace" to Json.number(summary.waitingForNewPlace),
                )
            }
            "flush" -> {
                val ignoringBackoff = input["ignoreBackoff"].bool == true
                val result = feedback?.flush(ignoringBackoff) ?: photos!!.flush(ignoringBackoff)
                return obj("sent" to Json.number(result.sent), "dropped" to Json.number(result.dropped), "remaining" to Json.number(result.remaining))
            }
            "queuedRefs" -> return obj("refs" to Json.list(feedback?.queuedRefs() ?: photos!!.queuedRefs()), "waitingPhotoKeys" to photos?.let { Json.list(it.waitingPhotoKeys()) })
            "progress" -> return json(feedback?.progress(ids(args[0])) ?: photos!!.progress(ids(args[0])))
        }
        val photos = photos!!
        return when (call) {
            "photoPass" -> json(photos.photoPass(renewing = input["renew"].bool == true))
            "setHeroPhoto" -> {
                val target = args[1]["photo"].text?.let(PhotoTarget::Photo) ?: args[1]["commons"].text?.let(PhotoTarget::Commons)
                obj("id" to photos.setHeroPhoto(target, args[1]["place"].text!!, args[0].text!!, consent = true).json)
            }
            "photo" -> {
                val focus = input["focus"]?.let { PhotoDetails.Focus(it["x"].number!!, it["y"].number!!) }
                val place = input["place"].text?.let(PlaceTarget::Id) ?: PlaceTarget.New(input["place"]["newPlace"].text!!)
                json(photos.send(photoFiles, place, input["contributor"].text!!, consent, PhotoDetails(focus, input["caption"].text, input["taken"].text), input["key"].text))
            }
            else -> throw AssertionError("no call $call")
        }
    }
}

// As the JavaScript package writes them

private fun json(id: String, decision: ItemDecision): Array<Pair<String, Json?>> =
    when (decision) {
        ItemDecision.Live -> arrayOf("id" to id.json, "state" to "live".json)
        is ItemDecision.Held -> arrayOf("id" to id.json, "state" to "held".json, "heldReason" to decision.reason?.value.json)
        ItemDecision.Later -> arrayOf("id" to id.json)
    }

private fun json(result: SubmitResult): Json =
    when (result) {
        is SubmitResult.Sent -> obj("status" to "sent".json, *json(result.id, result.decision))
        SubmitResult.Queued -> obj("status" to "queued".json)
        is SubmitResult.Rejected -> obj("status" to "rejected".json, "httpStatus" to Json.number(result.httpStatus))
    }

private fun json(answer: Answer): Json {
    fun dropped(httpStatus: Int, reason: String? = null) = obj("kind" to "dropped".json, "httpStatus" to Json.number(httpStatus), "reason" to reason.json)
    val outcome = when (val outcome = answer.outcome) {
        is Answer.Outcome.Sent -> obj("kind" to "sent".json, *json(outcome.id, outcome.decision))
        is Answer.Outcome.Refused -> dropped(outcome.httpStatus)
        Answer.Outcome.Dropped -> dropped(0)
        Answer.Outcome.NewPlaceDropped -> dropped(0, "new_place_dropped")
    }
    return obj("ref" to answer.ref.json, "type" to answer.type.json, "outcome" to outcome)
}

private fun rejected(httpStatus: Int, error: String?) = obj("status" to "rejected".json, "httpStatus" to Json.number(httpStatus), "error" to error.json)

private fun json(result: PhotoPassResult): Json =
    when (result) {
        is PhotoPassResult.Pass -> obj("status" to "ok".json, "pass" to result.pass.json, "expires" to result.expires.written.json)
        is PhotoPassResult.Rejected -> rejected(result.httpStatus, result.error)
        PhotoPassResult.Offline -> obj("status" to "offline".json)
    }

private fun json(result: PhotoResult): Json =
    when (result) {
        is PhotoResult.Sent -> obj("status" to "sent".json, "id" to result.id.json)
        PhotoResult.Waiting -> obj("status" to "waiting".json)
        is PhotoResult.Rejected -> rejected(result.httpStatus, result.error)
        is PhotoResult.UpdateRequired -> obj("status" to "update_required".json, "minimum" to result.minimum.json)
        PhotoResult.Offline -> obj("status" to "offline".json)
    }

private fun json(progress: List<ContributionProgress>): Json {
    // The times as the sessions' intake writes them.
    fun time(date: Date?) = date.written?.replace(".000Z", "Z")?.replace(".500Z", ".5Z").json
    return Json.Arr(
        progress.map {
            obj(
                "id" to it.id.json, "state" to it.state.value.json, "reason" to it.reason.json, "held_reason" to it.heldReason?.value.json, "by" to it.refusedBy?.value.json,
                "place" to it.place.json, "received" to time(it.received), "decided_at" to time(it.decidedAt), "in_data_at" to time(it.inDataAt),
            )
        },
    )
}

private fun json(error: FeedbackException, call: String): Json {
    fun request(httpStatus: Int, details: List<String>) =
        obj("name" to (if (call == "progress") "ProgressRequestError" else "OwnerRequestError").json, "httpStatus" to Json.number(httpStatus), "details" to Json.list(details).takeIf { call != "progress" })
    return when (error) {
        is FeedbackException.ConsentRequired -> obj("name" to "ConsentRequiredError".json)
        is FeedbackException.OwnerTermsRequired -> obj("name" to "OwnerTermsRequiredError".json)
        is FeedbackException.Invalid -> obj("name" to "FeedbackValidationError".json, "errors" to Json.list(error.problems))
        is FeedbackException.Options -> obj("name" to "Error".json, "message" to error.message.json)
        is FeedbackException.Unreachable -> request(0, emptyList())
        is FeedbackException.Refused -> request(error.httpStatus, error.details)
    }
}
