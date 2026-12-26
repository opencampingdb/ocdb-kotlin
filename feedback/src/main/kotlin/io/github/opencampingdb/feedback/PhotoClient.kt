package io.github.opencampingdb.feedback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.util.Date
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.minutes

/** A photo's two files, both upright JPEGs. */
public class PhotoFiles(
    /** About 1600 px on the long side, up to 1.5 MB. */
    public val full: ByteArray,
    /** About 400 px on the long side, up to 200 KB. */
    public val thumbnail: ByteArray,
)

/** A photo's details. */
public data class PhotoDetails(
    val focus: Focus? = null,
    /** Up to 200 characters. It is tidied onto one line. */
    val caption: String? = null,
    /** The month it was taken, `YYYY-MM`. See [monthOfExif]. */
    val taken: String? = null,
) {
    /** The point to keep in view when the photo is shown cropped, each value 0 to 1 from the top left. */
    public data class Focus(val x: Double, val y: Double) {
        /** Rounded to 3 decimal places, as it is sent. */
        internal val json: Json get() = obj("x" to Json.Num(Validation.thousandths(x)), "y" to Json.Num(Validation.thousandths(y)))
        internal val isValid get() = x in 0.0..1.0 && y in 0.0..1.0
    }

    /** What is wrong with the details, or empty when they can be sent. */
    public val problems: List<String> get() = focusProblems + problems(System.currentTimeMillis())

    internal val focusProblems get() = if (focus?.isValid == false) listOf("focus must have x and y, each a number from 0 to 1") else emptyList()

    internal fun problems(now: Long): List<String> =
        listOfNotNull(json["caption"].text?.let(Validation::captionProblem)?.let { "caption $it" }, taken?.let { Validation.takenProblem(it, now) }?.let { "taken $it" })

    /** As it is sent. */
    internal val json: Json.Obj
        get() = obj("focus" to focus?.takeIf { it.isValid }?.json, "caption" to caption?.let(FeedbackText::tidyCaption)?.takeIf { it.isNotEmpty() }.json, "taken" to taken.json)

    public companion object {
        private val exifMonth = Pattern("^\\s*(\\d{4})[:-](\\d{2})")

        /**
         * The month in the Exif `DateTimeOriginal` of the original file, such as `2026:11:03 14:22:01`, or an ISO date.
         * Null when it cannot be read, is before 1990 or is in the future.
         */
        @JvmStatic
        public fun monthOfExif(text: String, now: Date = Date()): String? {
            val found = exifMonth.first(text) ?: return null
            return "${found.groups[1]}-${found.groups[2]}".takeIf { Validation.takenProblem(it, now.time) == null }
        }
    }
}

/** What a photo upload came to. */
public sealed interface PhotoResult {
    /** The photo service has it, under this `pho_` id. It is private until it is accepted. */
    public data class Sent(val id: String) : PhotoResult

    /** Its new place has no id yet, so it goes on a later `flush`. Keep the files until [NewPlacePhotos.onSettled]. */
    public data object Waiting : PhotoResult

    /** The service refused it. With status 0 and the error `erased`, [PhotoClient.erasePhotos] was called for its contributor before it went. */
    public data class Rejected(val httpStatus: Int, val error: String?) : PhotoResult

    /** The service takes photos only from a newer version of the app. */
    public data class UpdateRequired(val minimum: String?) : PhotoResult

    /**
     * It was not sent. Keep the files and try again later, as photos are never queued. Also the answer while an earlier
     * request to erase the contributor's photos has not gone, as it would be erased with them.
     */
    public data object Offline : PhotoResult
}

/** What became of a photo that waited for its new place. The app can delete its files. */
public data class PhotoSettled(
    /** The app's own key for the files. */
    val key: String,
    /** The ref of the new place it waited for. */
    val newPlace: String,
    val outcome: Outcome,
) {
    public sealed interface Outcome {
        public data class Sent(val id: String, val place: String) : Outcome

        /** The new place was dropped or refused. */
        public data object NewPlaceDropped : Outcome

        /** [NewPlacePhotos.load] gave null. */
        public data object FilesMissing : Outcome

        /** The files cannot be sent, such as one that is not a JPEG. */
        public data object InvalidFiles : Outcome

        public data class Rejected(val httpStatus: Int, val error: String?) : Outcome

        /** It waited longer than [FeedbackOptions.maxQueueAge]. */
        public data object Expired : Outcome

        /** [PhotoClient.erasePhotos] was called for its contributor before it went. */
        public data object Erased : Outcome
    }
}

/** A pass for the photo server's `x-photo-pass` header, or why there is none. */
public sealed interface PhotoPassResult {
    public data class Pass(val pass: String, val expires: Date) : PhotoPassResult {
        // Without the pass, which must not end up in a log.
        override fun toString(): String = "Pass(expires=${expires.written})"
    }

    public data class Rejected(val httpStatus: Int, val error: String?) : PhotoPassResult

    public data object Offline : PhotoPassResult
}

/** What a vote or a hero photo names. */
public sealed interface PhotoTarget {
    /** A published traveller photo, by its `pho_` id. */
    public data class Photo(val id: String) : PhotoTarget

    /** A Wikimedia Commons file matched to the place, its name without `File:`. */
    public data class Commons(val file: String) : PhotoTarget
}

private val PhotoTarget.field: Pair<String, Json?>
    get() = when (this) {
        is PhotoTarget.Photo -> "photo" to id.json
        is PhotoTarget.Commons -> "commons" to file.json
    }

/** A traveller's vote on a photo. */
public enum class PhotoVote(public val value: String) {
    HELPFUL("helpful"),
    NOT_HELPFUL("not_helpful"),

    /** Takes back an earlier vote. */
    NONE("none"),
}

/** A photo kept until its new place has an id. */
internal class WaitingPhoto(val key: String, val newPlace: String, val contributor: String, val queuedAt: Double, val details: Json.Obj) {
    val json: Json
        get() = Json.Obj(obj("key" to key.json, "newPlace" to newPlace.json, "contributor" to contributor.json, "queuedAt" to Json.Num(queuedAt)).fields + details.fields)

    /** As it is stored. */
    val entry: String by lazy { json.written }

    companion object {
        fun read(json: Json): WaitingPhoto? =
            WaitingPhoto(
                json["key"].text ?: return null, json["newPlace"].text ?: return null, json["contributor"].text ?: return null, json["queuedAt"].number ?: return null,
                obj("focus" to json["focus"], "caption" to json["caption"], "taken" to json["taken"]),
            )
    }
}

/**
 * What photos of a place still waiting for its id need from the app. Its calls run away from the main thread.
 * [status] and [load] run during a `flush`, so neither may wait for another of the same [PhotoClient]. [onSettled] may.
 */
public interface NewPlacePhotos {
    /** Where a new place stands: [FeedbackClient.newPlace]. When it throws, the photo stays for a later `flush`. */
    public suspend fun status(ref: String): NewPlaceStatus

    /** The files the app kept under a key, or null when it no longer has them. When it throws, the photo stays for a later `flush`. */
    public suspend fun load(key: String): PhotoFiles?

    /** Called once for each photo that waited, when it was sent or dropped. */
    public suspend fun onSettled(settled: PhotoSettled)
}

/**
 * Sends photos of places to an app's own photo service. Open Camping DB
 * itself holds none: the app's developer runs the service, with Open Camping
 * DB's photo kit (see `docs/photos.md` in opencampingdb/feedback-engine).
 *
 * Keep one client for the app. Every call that sends takes `consent`: pass true
 * only once the traveller has agreed to the app's photo terms. The calls throw as [FeedbackClient]'s do.
 *
 * @param options the photo service's own endpoint and app key.
 * @param newPlaces needed to send photos of a place the traveller has just added.
 * @throws FeedbackException.Options when an option cannot be used.
 */
public class PhotoClient(options: FeedbackOptions, private val newPlaces: NewPlacePhotos? = null) {
    internal val intake = Intake(options, "ocdb.photos")

    // Uploads

    /**
     * Uploads a photo at once. Its metadata, such as where it was taken, is removed first ([Jpeg.withoutMetadata]).
     * Cancelling the call stops the upload.
     *
     * @param key the app's own key for the files, up to 200 characters. Needed for a place with no id yet, whose photo goes on a later [flush].
     */
    public suspend fun send(files: PhotoFiles, of: PlaceTarget, contributor: String, consent: Boolean, details: PhotoDetails = PhotoDetails(), key: String? = null): PhotoResult {
        if (!consent) throw FeedbackException.ConsentRequired()
        return intake.runWhileWanted {
            val erasures = intake.erasures(contributor)
            when (of) {
                is PlaceTarget.Id -> upload(files, details.json, details.focusProblems, of.id, contributor, erasures)
                is PlaceTarget.New -> sendNew(files, details, of.ref, key, contributor, erasures)
            }
        }
    }

    private suspend fun sendNew(files: PhotoFiles, details: PhotoDetails, ref: String, key: String?, contributor: String, erasures: Int): PhotoResult {
        val problems = ArrayList<String>()
        if (!Intake.isRef(ref)) problems += "place.newPlace must be the ref of a new_place report, 1 to ${Intake.MAX_REF_LENGTH} characters"
        if (key?.length !in 1..200) problems += "key must be the app's own key for the files, 1 to 200 characters, for a new place"
        problems += details.focusProblems
        if (contributor.isEmpty()) {
            problems += "contributor is required for photos"
        } else if (!Validation.isContributor(contributor)) {
            problems += "contributor must be 16 to 128 characters of letters, digits, _ and -"
        }
        problems += details.problems(intake.options.now())
        if (problems.isNotEmpty() || key == null) throw FeedbackException.Invalid(problems)
        val newPlaces = newPlaces ?: throw FeedbackException.Options("photos of a new place need the photo client's newPlaces")
        when (val status = withContext(Dispatchers.IO) { newPlaces.status(ref) }) {
            is NewPlaceStatus.Sent -> return upload(files, details.json, emptyList(), status.place, contributor, erasures)
            NewPlaceStatus.Dropped -> throw FeedbackException.Invalid(listOf("the new place $ref was dropped, so its photo can't be sent"))
            NewPlaceStatus.Unknown -> throw FeedbackException.Invalid(listOf("no new_place report with the ref $ref is queued or was sent"))
            NewPlaceStatus.Waiting -> Unit
        }
        // Said now, while the app still has the photo open and can put it right.
        clean(files).third.let { if (it.isNotEmpty()) throw FeedbackException.Invalid(it) }
        val photo = WaitingPhoto(key, ref, contributor, intake.now, details.json)
        return intake.serial {
            if (intake.erasures(contributor) != erasures) return@serial ERASED
            val photos = intake.waitingPhotos()
            if (photos.none { it.key == key }) intake.writeWaitingPhotos(photos + photo)
            PhotoResult.Waiting
        }
    }

    /** @param erasures how many requests to erase the contributor's photos there were when the app sent this one. */
    private suspend fun upload(files: PhotoFiles, details: Json.Obj, problems: List<String>, place: String, contributor: String, erasures: Int): PhotoResult {
        // First, as an app sends one answered offline again, and that one would follow the request.
        if (intake.erasures(contributor) != erasures) return ERASED
        if (intake.isErasureQueued(contributor)) {
            try {
                // To its end even when the app cancels this call, as the flush tells the app what became of its items.
                intake.run { intake.flush(ignoresBackoff = true, onlyErasureOf = contributor) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Asked below whether it went.
            }
            if (intake.isErasureQueued(contributor)) return PhotoResult.Offline
        }
        return intake.uploading(contributor) {
            if (intake.erasures(contributor) != erasures) ERASED else answer(files, details, problems, place, contributor)
        }.also { intake.tellRefusals() }
    }

    /** The files without their metadata, and why they cannot be sent. */
    private suspend fun clean(files: PhotoFiles): Triple<ByteArray, ByteArray, List<String>> = withContext(Dispatchers.Default) {
        val problems = ArrayList<String>()
        fun clean(name: String, file: ByteArray): ByteArray {
            val clean = Jpeg.withoutMetadata(file)
            if (!Jpeg.isJpeg(clean)) {
                problems += "$name is not a JPEG"
            } else if (Jpeg.metadata(clean).isNotEmpty()) {
                // What is left of a damaged file can still say where it was taken.
                problems += "$name is damaged: decode it and encode it again"
            }
            return clean
        }
        val full = clean("full", files.full)
        val thumbnail = clean("thumb", files.thumbnail)
        if (full.size > Validation.MAX_PHOTO_BYTES) problems += "full is over ${Validation.MAX_PHOTO_BYTES} bytes"
        if (thumbnail.size > Validation.MAX_THUMBNAIL_BYTES) problems += "thumb is over ${Validation.MAX_THUMBNAIL_BYTES} bytes"
        Triple(full, thumbnail, problems)
    }

    private suspend fun answer(files: PhotoFiles, details: Json.Obj, problems: List<String>, place: String, contributor: String): PhotoResult {
        val (full, thumbnail, found) = clean(files)
        if (found.isNotEmpty() || problems.isNotEmpty()) throw FeedbackException.Invalid(found + problems)

        val fullHash = sha256(full)
        val thumbnailHash = sha256(thumbnail)
        val device = intake.deviceId()
        val sizes = obj("full_sha256" to fullHash.json, "full_bytes" to Json.number(full.size), "thumb_sha256" to thumbnailHash.json, "thumb_bytes" to Json.number(thumbnail.size))
        val meta = obj(
            "type" to "photo".json, "place" to place.json, "contributor" to contributor.json, "device" to device.json, "app_version" to intake.options.appVersion.json, "consent" to true.json,
            "photo" to Json.Obj(sizes.fields + details.fields),
        )
        val text = when (val result = Validation.submission(meta, intake.options.now())) {
            is Validation.Result.Valid -> result.value.written
            is Validation.Result.Refused -> throw FeedbackException.Invalid(result.problems)
        }
        val attestation = intake.attestation(text) ?: return PhotoResult.Offline
        val headers = intake.jsonHeaders(attestation) + mapOf(
            "content-type" to "application/octet-stream",
            "x-photo-meta" to Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(text.encodeToByteArray()),
            // The same for the same photo of the same place, so one sent again after a lost answer is not stored again.
            "idempotency-key" to sha256("photo:$place:$contributor:$device:$fullHash:$thumbnailHash".encodeToByteArray()),
        )
        val reply = intake.reply(FeedbackRequest(intake.address("/v1/photos"), "POST", headers, full + thumbnail), LONGEST_UPLOAD) ?: return PhotoResult.Offline
        if (reply.isTaken) return PhotoResult.Sent(reply.answer["id"].text.orEmpty())
        if (reply.status == 403 && reply.error == "app_update_required") return PhotoResult.UpdateRequired(reply.answer["minimum"].text)
        intake.noteRefusal(reply)
        return PhotoResult.Rejected(reply.status, reply.error)
    }

    /** What the app has still to be told. */
    private val settled = ArrayDeque<PhotoSettled>()

    /** Uploads the waiting photos whose new place now has an id. One that cannot go now stays, without holding up the rest. */
    private suspend fun uploadWaiting() {
        try {
            for (photo in intake.serial { intake.waitingPhotos() }) {
                val outcome = outcome(photo) ?: continue
                intake.serial {
                    // One erased meanwhile has been told as such.
                    if (intake.isWaiting(photo)) {
                        settled += PhotoSettled(photo.key, photo.newPlace, outcome)
                        intake.settle(photo)
                    }
                }
            }
        } finally {
            // What is settled is taken off even when a later photo throws, so the app is told of each once.
            if (intake.hasSettledPhotos) intake.serial { intake.writeWaitingPhotos(intake.waitingPhotos()) }
        }
    }

    private suspend fun tellSettled() {
        while (true) {
            val photo = settled.removeFirstOrNull() ?: break
            newPlaces?.let { intake.tell { it.onSettled(photo) } }
        }
    }

    /** What became of a waiting photo, or null when it stays. */
    private suspend fun outcome(photo: WaitingPhoto): PhotoSettled.Outcome? {
        if (intake.now - photo.queuedAt > intake.options.maxQueueAge.inWholeMilliseconds) return PhotoSettled.Outcome.Expired
        val newPlaces = newPlaces ?: return null
        val place: String
        val files: PhotoFiles
        try {
            place = when (val status = withContext(Dispatchers.IO) { newPlaces.status(photo.newPlace) }) {
                is NewPlaceStatus.Sent -> status.place
                NewPlaceStatus.Waiting -> return null
                NewPlaceStatus.Dropped, NewPlaceStatus.Unknown -> return PhotoSettled.Outcome.NewPlaceDropped
            }
            if (intake.isErasureQueued(photo.contributor)) return null
            files = withContext(Dispatchers.IO) { newPlaces.load(photo.key) } ?: return PhotoSettled.Outcome.FilesMissing
        } catch (_: Throwable) {
            // An Error too, such as a file too large for the memory left.
            return null
        }
        val result = try {
            intake.uploading(photo.contributor) {
                // Asked once the upload counts as under way, so a request to erase it either takes it off first or follows it.
                if (intake.serial { intake.isWaiting(photo) }) answer(files, photo.details, emptyList(), place, photo.contributor) else null
            }
        } catch (_: FeedbackException.Invalid) {
            return PhotoSettled.Outcome.InvalidFiles
        }
        return when (result) {
            is PhotoResult.Sent -> PhotoSettled.Outcome.Sent(result.id, place)
            is PhotoResult.Rejected -> {
                val isPassing = result.httpStatus == 429 || result.httpStatus == 408 || result.httpStatus >= 500 || result.error?.startsWith("attestation") == true ||
                    // A page that is not the service's own, such as a firewall's or a redirect, says nothing about the photo.
                    result.error == null
                if (isPassing) null else PhotoSettled.Outcome.Rejected(result.httpStatus, result.error)
            }
            PhotoResult.Offline, PhotoResult.Waiting, is PhotoResult.UpdateRequired, null -> null
        }
    }

    // Passes

    private var current: PhotoPassResult.Pass? = null
    private var passRequest: Deferred<PhotoPassResult>? = null

    /**
     * A pass to send in `x-photo-pass` with every photo request. It is kept until five minutes before it ends, so ask before each request.
     *
     * @param renewing drops the kept pass, after the photo server answers `401 invalid_pass`.
     */
    public suspend fun photoPass(renewing: Boolean = false): PhotoPassResult = intake.run {
        if (renewing) current = null
        current?.takeIf { it.expires.time - intake.now > 300_000 } ?: run {
            val request = passRequest ?: intake.scope.async {
                try {
                    fetchPass()
                } finally {
                    passRequest = null
                }
            }.also { passRequest = it }
            request.await().also { intake.tellRefusals() }
        }
    }

    private suspend fun fetchPass(): PhotoPassResult {
        val body = obj(
            "type" to "photo_pass".json, "device" to intake.deviceId().json, "app_version" to intake.options.appVersion.json, "time" to Timestamp.text(intake.options.now()).json,
        ).written
        val attestation = intake.attestation(body) ?: return PhotoPassResult.Offline
        val request = FeedbackRequest(intake.address("/v1/photos/pass"), "POST", intake.jsonHeaders(attestation), body.encodeToByteArray())
        val reply = intake.reply(request) ?: return PhotoPassResult.Offline
        val pass = reply.answer["pass"].text
        val expires = reply.answer["expires"].time
        if (reply.status == 200 && pass != null && expires != null) return PhotoPassResult.Pass(pass, expires).also { current = it }
        intake.noteRefusal(reply)
        return PhotoPassResult.Rejected(reply.status, reply.error)
    }

    // Votes, reports and removals

    /** Reports a published photo. Queued and tried again, like feedback. */
    public suspend fun reportPhoto(photo: String, reason: PhotoReportReason, of: String, consent: Boolean, contributor: String? = null, ref: String? = null): SubmitResult =
        submit("photo_report", of, obj("photo" to photo.json, "reason" to reason.value.json), contributor, null, consent, ref)

    /** Votes on a photo. The traveller's latest vote counts. Keep their votes on the phone to show them. */
    public suspend fun vote(vote: PhotoVote, on: PhotoTarget, of: String, contributor: String, consent: Boolean, ref: String? = null): SubmitResult =
        submit("photo_vote", of, obj(on.field, "vote" to vote.value.json), contributor, null, consent, ref)

    /**
     * Asks for one of the contributor's own photos to be removed.
     *
     * @param contributorProof needed when the app key has a proof key. It lives at most an hour, so make it right before the call.
     */
    public suspend fun removePhoto(photo: String, of: String, contributor: String, consent: Boolean, contributorProof: String? = null, ref: String? = null): SubmitResult =
        submit("photo_removal", of, obj("photo" to photo.json), contributor, contributorProof, consent, ref)

    /**
     * Asks for every photo from the contributor to be removed. Call it before deleting their account.
     * Their photos still waiting for a new place are never sent: [NewPlacePhotos.onSettled] hears of each as [PhotoSettled.Outcome.Erased].
     * While one of their photos is uploading, the request is saved and goes once that is over: the answer is then [SubmitResult.Queued].
     */
    public suspend fun erasePhotos(contributor: String, consent: Boolean, contributorProof: String? = null, ref: String? = null): SubmitResult {
        val alongside: suspend () -> Unit = {
            intake.countErasure(contributor)
            val (erased, kept) = intake.waitingPhotos().partition { it.contributor == contributor }
            if (erased.isNotEmpty()) {
                intake.writeWaitingPhotos(kept)
                erased.mapTo(settled) { PhotoSettled(it.key, it.newPlace, PhotoSettled.Outcome.Erased) }
            }
        }
        return intake.run {
            try {
                submit("photo_erasure", null, null, contributor, contributorProof, consent, ref, alongside)
            } finally {
                // Also when the request could not be saved, as the photos are off the list by then.
                tellSettled()
            }
        }
    }

    /** Sets the place's hero photo for its verified owner, with the token from their approved claim, or clears it with null. Sent at once. */
    public suspend fun setHeroPhoto(photo: PhotoTarget?, of: String, token: String, consent: Boolean): String {
        if (!consent) throw FeedbackException.ConsentRequired()
        val body = obj("place" to of.json, "token" to token.json, "photo_hero" to obj(photo?.field ?: ("none" to true.json)), "consent" to true.json)
        return intake.runWhileWanted { intake.sendNow(body, "photo_hero") }["id"].text.orEmpty()
    }

    private suspend fun submit(
        type: String,
        place: String?,
        body: Json?,
        contributor: String?,
        proof: String?,
        consent: Boolean,
        ref: String?,
        alongside: suspend () -> Unit = { },
    ): SubmitResult {
        val input = obj("place" to (place.json ?: Json.Null), type to body, "contributor" to contributor.json, "contributor_proof" to proof.json)
        return intake.run { intake.submit(listOf(Intake.Call(input, ref, consent)), type, waits = true, alongside) }.first()
    }

    // The queue

    private var uploading: Deferred<Unit>? = null

    /** Sends the queued items that are due, then the photos whose new place now has an id. */
    public suspend fun flush(ignoringBackoff: Boolean = false): FlushResult = intake.run {
        val result = intake.flush(ignoringBackoff)
        // One upload of the waiting photos at a time. A flush during one waits for it, so each photo is settled once.
        val uploads = uploading ?: intake.scope.async {
            try {
                uploadWaiting()
            } finally {
                uploading = null
            }
        }.also { uploading = it }
        uploads.join()
        // Told once the uploads are over, so the app may flush again.
        intake.tellRefusals()
        tellSettled()
        uploads.await()
        result
    }

    /** The number of items waiting to be sent, without waiting photos. */
    public suspend fun pending(): Int = intake.run { intake.pending() }

    /** How the queue stands. Photos waiting for a new place are in [waitingPhotoKeys] instead. */
    public suspend fun queueSummary(): QueueSummary = intake.run { intake.summary() }

    /** The `ref` of each item that is queued, or settled with [FeedbackOptions.onAnswered] not finished yet. */
    public suspend fun queuedRefs(): List<String> = intake.run { intake.queuedRefs() }

    /** The `key` of each photo still waiting for its new place. Keep those files. */
    public suspend fun waitingPhotoKeys(): List<String> = intake.run { intake.serial { intake.waitingPhotos().map { it.key } } }

    /** Where each photo is, by the `pho_` ids they were sent under. A photo can leave [ContributionProgress.State.IN_DATA]: hidden after reports it is `HELD`, removed it is `REFUSED`. */
    public suspend fun progress(ids: List<String>): List<ContributionProgress> = intake.runWhileWanted { intake.progress("/v1/photos/progress", ids, Validation.photoId) }

    private companion object {
        /** For a photo that goes no further, such as when the signal is gone. */
        val LONGEST_UPLOAD = 30.minutes

        /** The answer for a photo whose contributor asked for their photos to be erased before it went. */
        val ERASED = PhotoResult.Rejected(0, "erased")
    }
}
