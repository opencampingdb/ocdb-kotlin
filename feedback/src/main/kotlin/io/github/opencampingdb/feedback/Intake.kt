package io.github.opencampingdb.feedback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.util.Date
import java.util.UUID
import kotlin.math.floor
import kotlin.math.pow
import kotlin.time.Duration

/**
 * The queue, and every request to an intake: the part both clients share.
 *
 * It follows `client.ts` of `@opencampingdb/ocdb-js/feedback` step for step, down to
 * the stored queue's fields, so both settle every answer the same way. A
 * change to one goes in the other.
 *
 * All of it runs in [scope], one step at a time, so what it holds in memory
 * needs no lock. Start every call from outside with [run] or [runWhileWanted].
 */
internal class Intake(val options: FeedbackOptions, prefix: String) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val prefix = options.storagePrefix ?: prefix
    private val base = options.endpoint.trimEnd('/')

    /** Cleared once the intake turns out to have no batch route. */
    private var hasBatchRoute = true

    init {
        options.check()
        try {
            URI(address("/v1/feedback")).toURL()
        } catch (_: Exception) {
            throw FeedbackException.Options("endpoint is not a URL")
        }
    }

    fun address(path: String) = base + path

    val now get() = options.now().toDouble()

    // Running

    /** Runs `work` to its end, whatever happens to the coroutine that asked: what it saves and sends must not stop half way. */
    suspend fun <T> run(work: suspend () -> T): T = scope.async { work() }.await()

    /** Runs `work` for as long as the coroutine that asked still wants it. */
    suspend fun <T> runWhileWanted(work: suspend () -> T): T {
        val running = scope.async { work() }
        try {
            return running.await()
        } finally {
            running.cancel()
        }
    }

    private val steps = Mutex()

    /** Flushes run one at a time too, and use [serial] only to read and save the queue, never during a request, so a new item is saved at once while a flush is under way. */
    private val flushes = Mutex()

    /**
     * Runs `work` after every earlier one is done.
     *
     * The queue in memory changes only once a save has gone through, or in a step that cannot fail, so work that fails leaves it right.
     */
    suspend fun <T> serial(work: suspend () -> T): T = steps.withLock { work() }

    /** What a call of the app's gives, or null when it throws or takes longer than it may, whether or not it stops when cancelled. */
    private suspend fun <T : Any> attempt(limit: Duration, call: suspend () -> T): T? {
        val calling = scope.async(Dispatchers.IO) {
            try {
                call()
            } catch (_: Throwable) {
                // An Error too, such as a class that shrinking took out of a library `attest` uses.
                null
            }
        }
        try {
            return withTimeoutOrNull(limit) { calling.await() }
        } finally {
            calling.cancel()
        }
    }

    /** Tells the app something. What it throws must not stop the queue. */
    suspend fun tell(call: suspend () -> Unit) {
        withContext(Dispatchers.IO) {
            try {
                call()
            } catch (_: Throwable) {
                // The app's own to know of.
            }
        }
    }

    // Storage

    private class Item(
        /** Kept across restarts and sent as the idempotency key, so an item the intake already took is not stored again. */
        val key: String,
        val ref: String?,
        val body: Json.Obj,
        val queuedAt: Double,
        val attempts: Double = 0.0,
        val nextAttemptAt: Double = 0.0,
        /** The end of a wait the intake asked for. */
        val intakeWaitUntil: Double? = null,
        /** The ref of the new place this waits for. While set, the body's place is a placeholder. */
        val waitsFor: String? = null,
    ) {
        val type = body["type"].text.orEmpty()
        val contributor get() = body["contributor"].text
        val isNewPlace get() = ref != null && type == "report" && body["report"]["kind"].text == "new_place"

        /** When its next try is due. `ignoresBackoff` leaves only a wait the intake asked for. */
        fun dueAt(ignoresBackoff: Boolean) = if (ignoresBackoff) intakeWaitUntil ?: 0.0 else nextAttemptAt

        /** The place it is about, once that has an id. */
        fun placeId(places: Map<String, Followed>) = if (waitsFor != null) places[waitsFor]?.place else body["place"].text

        fun copy(
            key: String = this.key,
            body: Json.Obj = this.body,
            queuedAt: Double = this.queuedAt,
            attempts: Double = this.attempts,
            nextAttemptAt: Double = this.nextAttemptAt,
            intakeWaitUntil: Double? = this.intakeWaitUntil,
            waitsFor: String? = this.waitsFor,
        ) = Item(key, ref, body, queuedAt, attempts, nextAttemptAt, intakeWaitUntil, waitsFor)

        val json
            get() = obj(
                "localId" to key.json, "ref" to ref.json, "body" to body, "queuedAt" to Json.Num(queuedAt), "attempts" to Json.Num(attempts), "nextAttemptAt" to Json.Num(nextAttemptAt),
                "intakeWaitUntil" to intakeWaitUntil?.let(Json::Num), "waitsFor" to waitsFor.json,
            )

        companion object {
            fun read(json: Json): Item? {
                val body = json["body"].obj
                if (body == null || body["type"].text == null) return null
                return Item(
                    json["localId"].text.orEmpty(), json["ref"].text, body, json["queuedAt"].number ?: 0.0, json["attempts"].number ?: 0.0, json["nextAttemptAt"].number ?: 0.0,
                    json["intakeWaitUntil"].number, json["waitsFor"].text,
                )
            }
        }
    }

    private var cachedQueue: List<Item>? = null

    private suspend fun readQueue(): List<Item> = cachedQueue ?: storedQueue().also { cachedQueue = it }

    private suspend fun storedQueue(): List<Item> {
        val key = "$prefix.queue"
        val text = options.storage.get(key)
        if (text.isNullOrEmpty()) return emptyList()
        val list = Json.read(text).array
        if (list == null) {
            // Moved aside before anything is saved over it, so the text is not lost.
            val kept = "$key.corrupt"
            options.storage.set(kept, text)
            options.storage.remove(key)
            options.onQueueUnreadable?.let { hook -> scope.launch { tell { hook(kept) } } }
            return emptyList()
        }
        // Every item needs a key the intake takes. One without gets a new one, kept from now on.
        val stored = list.mapNotNull(Item::read)
        val queue = stored.map { if (Validation.idempotencyKey.matches(it.key)) it else it.copy(key = newKey()) }
        if (queue != stored) writeQueue(queue)
        return queue
    }

    private suspend fun writeQueue(queue: List<Item>) {
        write("queue", if (queue.isEmpty()) null else Json.Arr(queue.map { it.json }))
        cachedQueue = queue
    }

    private suspend fun write(name: String, value: Json?) {
        if (value == null) options.storage.remove("$prefix.$name") else options.storage.set("$prefix.$name", value.written)
    }

    /** What became of a new place a ref names, kept so items queued later or after a restart can follow it. */
    private class Followed(
        /** Its id, or null when it was dropped. */
        val place: String?,
        val at: Double,
    )

    private var cachedNewPlaces: Map<String, Followed>? = null

    /** Whether [cachedNewPlaces] holds something storage does not. It is saved before the queue, so a sent place's id is never lost with its item. */
    private var hasUnsavedPlaces = false

    private suspend fun readNewPlaces(): Map<String, Followed> {
        cachedNewPlaces?.let { return it }
        val places = LinkedHashMap<String, Followed>()
        // A record that cannot be read is treated as empty.
        for ((ref, stored) in options.storage.get("$prefix.newplaces")?.let(Json::read).obj?.fields.orEmpty()) {
            val place = stored["place"].text
            if (place != null || stored["dropped"].bool == true) places[ref] = Followed(place, stored["at"].number ?: 0.0)
        }
        cachedNewPlaces = places
        return places
    }

    private suspend fun writeNewPlaces() {
        val places = cachedNewPlaces?.filterValues { now - it.at <= options.maxQueueAge.inWholeMilliseconds } ?: return
        cachedNewPlaces = places
        val stored = places.map { (ref, followed) -> ref to obj("place" to followed.place.json, "dropped" to true.json.takeIf { followed.place == null }, "at" to Json.Num(followed.at)) }
        write("newplaces", if (places.isEmpty()) null else obj(*stored.toTypedArray()))
        hasUnsavedPlaces = false
    }

    private var cachedDevice: String? = options.deviceId

    /** The install's id, a random UUID made the first time it is needed. */
    private suspend fun device(): String {
        cachedDevice?.let { return it }
        val key = "$prefix.device"
        // The intake refuses everything from an id that is not a UUID, so a damaged one is made again.
        val device = options.storage.get(key)?.takeIf(Validation.uuid::matches) ?: options.makeUuid().also { options.storage.set(key, it) }
        cachedDevice = device
        return device
    }

    suspend fun deviceId(): String = serial { device() }

    private fun newKey(): String = options.makeUuid().takeIf(Validation.idempotencyKey::matches) ?: UUID.randomUUID().toString()

    // Requests

    class Reply(
        val status: Int,
        val answer: Json?,
        /** The wait the intake asked for, in seconds. */
        val retryAfter: Double? = null,
    ) {
        val isTaken get() = status in 200..299
        val error get() = answer["error"].text
    }

    suspend fun attestation(body: String): Map<String, String>? {
        val attest = options.attest ?: return emptyMap()
        return attempt(options.timeout) { attest(AttestationRequest(body)) }
    }

    /** The answer to a request, or null when there was none in time. */
    suspend fun reply(request: FeedbackRequest, limit: Duration = options.timeout): Reply? {
        val response = attempt(limit) { options.transport.send(request) } ?: return null
        return Reply(response.status, Json.read(response.body.decodeToString()), response.retryAfter?.trimmed?.takeIf(seconds::matches)?.toDouble())
    }

    fun jsonHeaders(more: Map<String, String> = emptyMap()) = more + mapOf("content-type" to "application/json", "x-app-key" to options.appKey)

    /** Posts a body with its attestation or human check. Null when it could not be proven or sent: try again later. */
    private suspend fun post(path: String, body: String, key: String? = null): Reply? {
        var headers = jsonHeaders(attestation(body) ?: return null)
        options.humanCheck?.let { check ->
            val token = attempt(options.timeout) { check(AttestationRequest(body)) }
            if (token.isNullOrEmpty()) return null
            headers = headers + ("x-human-check" to token)
        }
        if (key != null) headers = headers + ("idempotency-key" to key)
        return reply(FeedbackRequest(address(path), "POST", headers, body.encodeToByteArray()))
    }

    private val refusals = ArrayDeque<AttestationRefusal>()
    private var isTellingRefusals = false

    /** Keeps a refused attestation for [tellRefusals]. */
    fun noteRefusal(reply: Reply) {
        val refusal = AttestationRefusal.of(reply.status, reply.answer)
        if (refusal != null && options.onAttestationRejected != null) refusals += refusal
    }

    /**
     * Tells the app of refused attestations, once the send that met them is over, so the app may call the client.
     * One call at a time, so two refusals do not both register a new key. A call made meanwhile leaves its refusal to the one telling.
     */
    suspend fun tellRefusals() {
        val hook = options.onAttestationRejected
        if (isTellingRefusals || hook == null) return
        isTellingRefusals = true
        try {
            while (true) {
                val refusal = refusals.removeFirstOrNull() ?: break
                tell { hook(refusal) }
            }
        } finally {
            isTellingRefusals = false
        }
    }

    // Settling answers

    private sealed interface Settled {
        class Sent(val id: String, val decision: ItemDecision) : Settled

        class Refused(val status: Int) : Settled

        /** Kept, and the flush stops. With the wait the intake asked for, in milliseconds. */
        class Kept(val wait: Double? = null) : Settled
    }

    /** What one item's answer means. No answer, 408, 429, 5xx and a refused assertion keep the item. The intake's own refusal drops it. */
    private fun settle(reply: Reply, notesRefusal: Boolean = true): Settled {
        // A 2xx without a readable body still means the intake has it.
        if (reply.isTaken) return Settled.Sent(reply.answer["id"].text.orEmpty(), ItemDecision.of(reply.answer))
        if (reply.status == 429) return Settled.Kept(reply.retryAfter?.takeIf { it > 0 }?.let { minOf(it * 1000, LONGEST_INTAKE_WAIT) })
        if (reply.status == 408 || reply.status >= 500) return Settled.Kept()
        // The next try brings a fresh assertion or token. Any other 401, such as an unknown app key, drops the item.
        if (AttestationRefusal.of(reply.status, reply.answer) != null) {
            if (notesRefusal) noteRefusal(reply)
            return Settled.Kept()
        }
        val error = reply.error
        if (reply.status == 401 && (error == "human_check_required" || error == "human_check_failed")) return Settled.Kept()
        // Anything but the intake's own words, such as a firewall's page, says nothing about the item.
        return if (error == null) Settled.Kept() else Settled.Refused(reply.status)
    }

    private suspend fun sendOne(item: Item): Settled = post("/v1/feedback", item.body.written, item.key)?.let(::settle) ?: Settled.Kept()

    /** What became of items sent together, or null when the intake takes no batch, or not this one, which says nothing of each item. */
    private suspend fun sendBatch(items: List<Item>): List<Settled>? {
        val body = obj("items" to Json.Arr(items.map { it.body }), "keys" to Json.list(items.map { it.key }))
        val reply = post("/v1/feedback/batch", body.written) ?: return items.map { Settled.Kept() }
        if (reply.status == 404 || reply.status == 405) {
            hasBatchRoute = false
            return null
        }
        if (reply.status == 400 || reply.status == 403 || reply.status == 413) return if (reply.error == null) items.map { Settled.Kept() } else null
        val answers = reply.answer["items"].array
        if (reply.status == 200 && answers?.size == items.size) {
            return answers.map { answer ->
                val status = answer["status"].number?.takeIf { it % 1.0 == 0.0 && it in 0.0..999.0 } ?: return@map Settled.Kept()
                settle(Reply(status.toInt(), answer, answer["retry_after"].number))
            }
        }
        return items.indices.map { settle(if (reply.isTaken) Reply(reply.status, null) else reply, notesRefusal = it == 0) }
    }

    // Answers

    /** The keys of the items a call is waiting on, with what became of each. */
    private val awaited = HashSet<String>()
    private val outcomes = HashMap<String, Answer.Outcome>()

    /** Answers for the app, told in order once the flush or save that settled them is over. */
    private val answers = ArrayDeque<Answer>()

    /** Answers the app has been given and has not finished with. */
    private val telling = LinkedHashMap<Int, Answer>()
    private var told = 0

    private fun record(item: Item, outcome: Answer.Outcome) {
        if (item.key in awaited) outcomes[item.key] = outcome
        // A new place's answer settles the items waiting for it.
        val places = cachedNewPlaces
        if (item.isNewPlace && places != null) {
            // One sent without a readable id cannot be followed, so its items are dropped too.
            val place = (outcome as? Answer.Outcome.Sent)?.let { PlaceId.ofNewPlace(it.id) }?.takeIf(Validation.placeId::matches)
            cachedNewPlaces = places + (item.ref!! to Followed(place, now))
            hasUnsavedPlaces = true
        }
        if (options.onAnswered != null) answers += Answer(item.ref, item.type, outcome)
    }

    private suspend fun tellAnswers() {
        val hook = options.onAnswered ?: return
        while (true) {
            val answer = answers.removeFirstOrNull() ?: return
            val number = ++told
            telling[number] = answer
            try {
                tell { hook(answer) }
            } finally {
                telling -= number
            }
        }
    }

    // Sending the queue

    /**
     * Sends the due items in order, in batches, until one has to be tried again.
     * `onlyErasureOf` sends that contributor's request to erase their photos and nothing else, so no other item is in its way.
     */
    suspend fun flush(ignoresBackoff: Boolean = false, onlyErasureOf: String? = null): FlushResult {
        try {
            return flushes.withLock { flushQueue(ignoresBackoff, onlyErasureOf) }
        } finally {
            tellRefusals()
            tellAnswers()
        }
    }

    /** The items a flush is sending or has settled, which a full queue does not drop. */
    private val sending = HashSet<String>()

    /** A flush as it goes, by the items' keys, as other calls change the queue while a request is under way. */
    private class Flush(val start: Double, val ignoresBackoff: Boolean, val onlyErasureOf: String?) {
        val done = HashSet<String>()
        val tried = HashSet<String>()

        /** The requests to erase it has met, as their type and contributor. */
        val erasing = HashSet<Pair<String, String?>>()

        /** What became of each item in this round. */
        val outcomes = HashMap<String, Answer.Outcome>()
        var sent = 0
        var dropped = 0
        var isStopped = false
    }

    private suspend fun flushQueue(ignoresBackoff: Boolean, onlyErasureOf: String?): FlushResult {
        val flush = Flush(now, ignoresBackoff, onlyErasureOf)
        try {
            serial { mendTimes(flush.start) }
            while (true) {
                val due = serial { nextDue(flush) }
                val results = send(due)
                serial { settle(due.map { it.key }.zip(results).toMap(), flush) }
                if (results.isEmpty()) break
            }
            return serial { save(flush) }
        } finally {
            sending.clear()
        }
    }

    /** The items to send in this round. Those too old, or whose new place was dropped, are settled unsent. */
    private suspend fun nextDue(flush: Flush): List<Item> {
        val queue = readQueue().toMutableList()
        val places = readNewPlaces()
        flush.outcomes.clear()
        val due = ArrayList<Item>()
        // The last item due by its own time, for each place.
        val lastDue = HashMap<String, Int>()
        queue.forEachIndexed { i, item -> if (item.dueAt(flush.ignoresBackoff) <= flush.start) item.placeId(places)?.let { lastDue[it] = i } }
        // The places with an item that must wait: those after it wait too, or an older report would follow its correction.
        val held = HashSet<String>()
        for (i in queue.indices) {
            var item = queue[i]
            if (item.type in ERASURE_OF.values) flush.erasing += item.type to item.contributor
            if (item.key in flush.done || item.key in flush.tried) continue
            var unsent: Answer.Outcome? = null
            val erasure = ERASURE_OF[item.type]
            if (flush.start - item.queuedAt > options.maxQueueAge.inWholeMilliseconds) {
                unsent = Answer.Outcome.Dropped
            } else if (erasure != null && item.contributor != null && queue.drop(i + 1).any { it.type == erasure && it.contributor == item.contributor }) {
                // Sent after the request to erase them, it would be a new review or vote.
                unsent = Answer.Outcome.Dropped
            } else if (flush.onlyErasureOf != null && (item.type != "photo_erasure" || item.contributor != flush.onlyErasureOf)) {
                continue
            } else if (erasure != null && (erasure to item.contributor) in flush.erasing) {
                // Sent after the request, it goes in a later flush: the intake erases what it receives in the same second.
                item.placeId(places)?.let { held += it }
                continue
            } else if (item.type == "photo_erasure" && item.contributor in uploads) {
                // A photo on its way would arrive after the request, and stay. The end of the upload sends it.
                hasHeldErasure = true
                continue
            } else if (item.waitsFor != null) {
                // Still waiting for its new place: kept unsent, and never in the way of the items after it.
                val followed = places[item.waitsFor] ?: continue
                if (followed.place != null) item = item.copy(body = item.body.with("place", followed.place.json), waitsFor = null) else unsent = Answer.Outcome.NewPlaceDropped
            }
            if (unsent != null) {
                flush.outcomes[item.key] = unsent
                flush.done += item.key
                flush.dropped += 1
                continue
            }
            if (item.intakeWaitUntil != null && item.intakeWaitUntil <= flush.start) item = item.copy(intakeWaitUntil = null)
            queue[i] = item
            val place = item.placeId(places)
            // One held back by the client's own backoff goes with a later one about its place, and before it.
            val goesAlong = item.intakeWaitUntil == null && place != null && (lastDue[place] ?: -1) > i
            if ((!goesAlong && item.dueAt(flush.ignoresBackoff) > flush.start) || place in held) {
                place?.let { held += it }
                continue
            }
            if (!flush.isStopped && due.size < options.maxBatchSize) due += item
        }
        cachedQueue = queue
        due.mapTo(sending) { it.key }
        return due
    }

    /** Records what became of a round's items, in queue order, and takes those that are settled out of the queue. */
    private suspend fun settle(results: Map<String, Settled>, flush: Flush) {
        for ((key, result) in results) {
            flush.tried += key
            when (result) {
                is Settled.Sent -> {
                    flush.outcomes[key] = Answer.Outcome.Sent(result.id, result.decision)
                    flush.sent += 1
                    flush.done += key
                }
                is Settled.Refused -> {
                    flush.outcomes[key] = Answer.Outcome.Refused(result.status)
                    flush.dropped += 1
                    flush.done += key
                }
                is Settled.Kept -> {
                    flush.isStopped = true
                    sending -= key
                }
            }
        }
        val queue = readQueue().map { item ->
            flush.outcomes[item.key]?.let { record(item, it) }
            val kept = results[item.key] as? Settled.Kept ?: return@map item
            val attempts = item.attempts + 1
            if (kept.wait == null) {
                item.copy(attempts = attempts, nextAttemptAt = flush.start + backoff(attempts, options.random()))
            } else {
                (now + kept.wait).let { item.copy(attempts = attempts, nextAttemptAt = it, intakeWaitUntil = it) }
            }
        }.toMutableList()
        // Later ones about a kept one's place wait with it. One due sooner would take it along, and one that always fails would then stop every flush.
        val places = readNewPlaces()
        for ((i, item) in queue.withIndex()) {
            val place = if (results[item.key] is Settled.Kept) item.placeId(places) ?: continue else continue
            for (j in i + 1 until queue.size) {
                val later = queue[j]
                if (results[later.key] !is Settled.Kept && later.placeId(places) == place) queue[j] = later.copy(nextAttemptAt = maxOf(later.nextAttemptAt, item.nextAttemptAt))
            }
        }
        cachedQueue = queue.filter { it.key !in flush.done }
    }

    private suspend fun save(flush: Flush): FlushResult {
        val kept = readQueue().filter { it.key !in flush.done }
        try {
            writeNewPlaces()
            writeQueue(kept)
        } catch (error: Exception) {
            // With nothing settled, the failed save is the answer. Otherwise the outcomes stand, and a later save, or a
            // resend under the same key after a restart, puts the stored queue right.
            if (flush.done.isEmpty()) throw error
            cachedQueue = kept
        }
        return FlushResult(flush.sent, flush.dropped, kept.size)
    }

    /** Sends items together, or one at a time up to the first that is kept. */
    private suspend fun send(due: List<Item>): List<Settled> {
        if (due.size > 1 && hasBatchRoute) sendBatch(due)?.let { return it }
        val results = ArrayList<Settled>()
        for (item in due) {
            results += sendOne(item)
            if (results.last() is Settled.Kept) break
        }
        return results
    }

    /** Mends times saved under a wrong clock, which would hold an item back for longer than any wait lasts. */
    private suspend fun mendTimes(now: Double) {
        cachedQueue = readQueue().map { item ->
            var next = item.nextAttemptAt
            var wait = item.intakeWaitUntil
            if (item.queuedAt > now) {
                next = minOf(next, now)
                wait = wait?.let { minOf(it, now) }
            }
            next = minOf(next, now + if (wait == null) LONGEST_BACKOFF else LONGEST_INTAKE_WAIT)
            wait = wait?.let { minOf(it, now + LONGEST_INTAKE_WAIT) }
            item.copy(queuedAt = minOf(item.queuedAt, now), nextAttemptAt = next, intakeWaitUntil = wait)
        }
    }

    // Queueing

    /** One submission, as the JavaScript package takes it: every field but those the client adds. */
    class Call(val input: Json.Obj, val ref: String?, val consent: Boolean)

    private fun item(call: Call, type: String, device: String, queue: List<Item>): Item {
        var body = call.input
        var waitsFor: String? = null
        val target = body["place"].obj
        if (target != null) {
            val ref = target["newPlace"].text
            if (ref == null || !isRef(ref)) throw FeedbackException.Invalid(listOf("place.newPlace must be the ref of a new_place report, 1 to $MAX_REF_LENGTH characters"))
            val followed = cachedNewPlaces?.get(ref)
            val place = when {
                followed != null -> followed.place ?: throw FeedbackException.Invalid(listOf("the new place $ref was dropped, so nothing can be sent about it"))
                queue.any { it.ref == ref && it.isNewPlace } -> PENDING_PLACE.also { waitsFor = ref }
                else -> throw FeedbackException.Invalid(listOf("no new_place report with the ref $ref is queued or was sent"))
            }
            body = body.with("place", place.json)
        }
        val checked = valid(body.with("consent", true.json), type, device)
        return Item(newKey(), call.ref, checked, now, waitsFor = waitsFor)
    }

    /** The submission as it is sent, once the intake's own checks pass. */
    private fun valid(body: Json.Obj, type: String, device: String): Json.Obj {
        val whole = body.with("type", type.json).with("device", device.json).with("app_version", options.appVersion.json)
        return when (val result = Validation.submission(whole, options.now())) {
            is Validation.Result.Valid -> result.value
            is Validation.Result.Refused -> throw FeedbackException.Invalid(result.problems)
        }
    }

    /**
     * Checks every call, queues them all with one save, and sends them in one flush. Nothing is queued when any is refused.
     * `alongside` runs once they are checked and before they are saved, with nothing else reading or saving meanwhile.
     */
    suspend fun submit(calls: List<Call>, type: String, waits: Boolean, alongside: suspend () -> Unit = { }): List<SubmitResult> {
        for (call in calls) {
            if (!call.consent) throw FeedbackException.ConsentRequired()
            if (call.ref != null && !isRef(call.ref)) throw FeedbackException.Invalid(listOf("ref must be a string of 1 to $MAX_REF_LENGTH characters"))
        }
        if (calls.isEmpty()) return emptyList()
        val keys = serial { queue(calls, type, waits, alongside) }
        // The items are saved, so a failed flush leaves them queued: an error here would have the app send them twice.
        val flushing = scope.async { flush() }
        if (!waits) return keys.map { SubmitResult.Queued }
        flushing.join()
        awaited -= keys.toSet()
        return keys.map { key ->
            when (val outcome = outcomes.remove(key)) {
                is Answer.Outcome.Sent -> SubmitResult.Sent(outcome.id, outcome.decision)
                is Answer.Outcome.Refused -> SubmitResult.Rejected(outcome.httpStatus)
                Answer.Outcome.Dropped, Answer.Outcome.NewPlaceDropped -> SubmitResult.Rejected(0)
                null -> SubmitResult.Queued
            }
        }
    }

    private suspend fun queue(calls: List<Call>, type: String, waits: Boolean, alongside: suspend () -> Unit): List<String> {
        val queue = readQueue().toMutableList()
        readNewPlaces()
        val device = device()
        val items = calls.map { item(it, type, device, queue) }
        alongside()
        queue += items
        val keys = items.map { it.key }
        // Past the limit the oldest item goes, but never an erasure: when only erasures are left, they all stay.
        // Items being sent are not counted, as they are on their way out.
        val pushedOut = ArrayList<Item>()
        while (queue.count { it.key !in sending } > options.maxQueueLength) {
            val oldest = queue.indexOfFirst { it.type !in ERASURES && it.key !in sending }
            if (oldest < 0) break
            pushedOut += queue.removeAt(oldest)
        }
        if (hasUnsavedPlaces) writeNewPlaces()
        writeQueue(queue)
        if (waits) awaited += keys
        // Only once the save has gone through, as a failed one leaves these items in the queue.
        for (item in pushedOut) record(item, Answer.Outcome.Dropped)
        if (pushedOut.isNotEmpty()) {
            try {
                writeNewPlaces()
            } catch (_: Exception) {
                // The items are saved, so this is left to the next flush, which saves it again.
            }
        }
        return keys
    }

    // Sent at once

    /** Checks and sends one submission that is never queued, and gives the intake's answer. */
    suspend fun sendNow(body: Json.Obj, type: String): Json? {
        val checked = valid(body, type, deviceId())
        val reply = reply(FeedbackRequest(address("/v1/feedback"), "POST", jsonHeaders(), checked.written.encodeToByteArray())) ?: throw FeedbackException.Unreachable()
        if (!reply.isTaken) throw FeedbackException.Refused(reply.status, reply.answer["details"].array.orEmpty().mapNotNull { it.text })
        return reply.answer
    }

    /** Where each contribution is, in the order asked. An id that is not one the intake knows is `unknown` without asking. */
    suspend fun progress(path: String, ids: List<String>, isId: Pattern): List<ContributionProgress> {
        val found = HashMap<String, Json>()
        for (part in ids.filter(isId::matches).distinct().chunked(MAX_PROGRESS_IDS)) {
            val request = FeedbackRequest(address("$path?ids=${part.joinToString(",")}"), "GET", mapOf("accept" to "application/json"), null)
            val reply = reply(request) ?: throw FeedbackException.Unreachable()
            val items = reply.answer["items"].array
            if (!reply.isTaken || items == null) throw FeedbackException.Refused(reply.status, emptyList())
            for (item in items) item["id"].text?.let { if (it in part) found[it] = item }
        }
        return ids.map { ContributionProgress(it, found[it]) }
    }

    // How things stand

    suspend fun pending(): Int = serial { readQueue().size }

    suspend fun newPlace(ref: String): NewPlaceStatus = serial {
        val followed = readNewPlaces()[ref]
        when {
            followed != null -> followed.place?.let(NewPlaceStatus::Sent) ?: NewPlaceStatus.Dropped
            readQueue().any { it.ref == ref && it.isNewPlace } -> NewPlaceStatus.Waiting
            else -> NewPlaceStatus.Unknown
        }
    }

    suspend fun queuedRefs(): List<String> = serial {
        // The queue first, as reading it may wait, and what is told meanwhile must not be missed.
        val queued = readQueue().map { it.ref }
        (queued + telling.values.map { it.ref } + answers.map { it.ref }).filterNotNull().distinct()
    }

    suspend fun summary(): QueueSummary = serial {
        val queue = readQueue()
        val now = now
        fun date(milliseconds: Double?) = milliseconds?.let { Date(it.toLong()) }
        val sendable = queue.filter { it.waitsFor == null }
        QueueSummary(
            items = queue.size,
            tried = queue.count { it.attempts > 0 },
            oldestQueuedAt = date(queue.minOfOrNull { it.queuedAt }),
            mostAttempts = queue.maxOfOrNull { it.attempts }?.coerceIn(0.0, 1e6)?.toInt() ?: 0,
            types = queue.map { it.type }.distinct().sorted(),
            nextAttemptAt = date(sendable.map { it.nextAttemptAt }.filter { it > now }.minOrNull()),
            intakeWaitUntil = date(sendable.mapNotNull { it.intakeWaitUntil }.filter { it > now }.maxOrNull()),
            waitingForNewPlace = queue.size - sendable.size,
        )
    }

    // Photos

    /** How many uploads are under way for each contributor. A request to erase their photos waits for them. */
    private val uploads = HashMap<String, Int>()
    private var hasHeldErasure = false

    /** Runs an upload. A request to erase the contributor's photos that was held back for it goes once it is over. */
    suspend fun <T> uploading(contributor: String, work: suspend () -> T): T {
        uploads[contributor] = (uploads[contributor] ?: 0) + 1
        try {
            return work()
        } finally {
            val left = uploads.getValue(contributor) - 1
            if (left > 0) uploads[contributor] = left else uploads -= contributor
            if (hasHeldErasure && left == 0) {
                hasHeldErasure = false
                // In the scope, as the call that sent the photo may be cancelled.
                scope.launch {
                    try {
                        flush()
                    } catch (_: Exception) {
                        // Left to the next flush.
                    }
                }
            }
        }
    }

    private val erasures = HashMap<String, Int>()

    /** How many times the contributor's photos were asked to be erased, to tell whether it was while one was on its way. */
    fun erasures(contributor: String): Int = erasures[contributor] ?: 0

    fun countErasure(contributor: String) {
        erasures[contributor] = erasures(contributor) + 1
    }

    /** Whether a request to erase the contributor's photos is still queued. A photo sent before it would go with the others. */
    suspend fun isErasureQueued(contributor: String): Boolean = serial { readQueue().any { it.type == "photo_erasure" && it.contributor == contributor } }

    /** Photos settled but still in the stored list, by the whole entry: a key alone can name another photo by now. */
    private val settledPhotos = HashSet<String>()
    val hasSettledPhotos get() = settledPhotos.isNotEmpty()

    /** Counts a photo as no longer waiting, until the list without it is saved. */
    fun settle(photo: WaitingPhoto) {
        settledPhotos += photo.entry
    }

    /** The photos waiting for a new place's id. The app keeps the files. */
    suspend fun waitingPhotos(): List<WaitingPhoto> =
        options.storage.get("$prefix.waitingphotos")?.let(Json::read).array.orEmpty().mapNotNull(WaitingPhoto::read).filter { it.entry !in settledPhotos }

    suspend fun isWaiting(photo: WaitingPhoto): Boolean = waitingPhotos().any { it.entry == photo.entry }

    suspend fun writeWaitingPhotos(photos: List<WaitingPhoto>) {
        write("waitingphotos", if (photos.isEmpty()) null else Json.Arr(photos.map { it.json }))
        settledPhotos.clear()
    }

    companion object {
        const val MAX_REF_LENGTH = 100
        private const val MAX_PROGRESS_IDS = 100

        /** The longest wait an intake's `Retry-After` sets: a day. */
        private const val LONGEST_INTAKE_WAIT = 86_400_000.0
        private const val LONGEST_BACKOFF = 6 * 3_600_000.0

        /** What takes back each kind of contribution. */
        private val ERASURE_OF = mapOf("review" to "review_erasure", "photo_vote" to "photo_erasure")

        /** Kept when the queue is full: requests to erase or remove what a contributor sent. */
        private val ERASURES = setOf("review_erasure", "photo_erasure", "photo_removal")

        /** Stands in for a new place's id in a waiting item, so the item validates. Never sent. */
        private const val PENDING_PLACE = "ocdb_00000000000000000000000000"

        private val seconds = Pattern("^\\d{1,15}(?:\\.\\d+)?$")

        fun isRef(text: String) = text.length in 1..MAX_REF_LENGTH

        fun backoff(attempts: Double, random: Double): Double {
            val ceiling = minOf(LONGEST_BACKOFF, 30_000 * 2.0.pow(maxOf(0.0, attempts - 1)))
            return floor(ceiling * (0.5 + random * 0.5) + 0.5)
        }
    }
}

/** Ids as Open Camping DB makes them. */
public object PlaceId {
    /** The id a new place has, from the id the intake answered its report with. */
    @JvmStatic
    public fun ofNewPlace(feedbackId: String): String = "ocdb_${feedbackId.removePrefix("fb_")}"
}
