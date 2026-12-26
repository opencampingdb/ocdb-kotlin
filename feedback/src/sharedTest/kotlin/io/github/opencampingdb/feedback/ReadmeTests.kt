package io.github.opencampingdb.feedback

import android.content.Context
import io.github.opencampingdb.places.Place

/** The README's code. Compiling is the test, so nothing here runs. */
@Suppress("unused")
private object Readme {
    suspend fun quickstart(context: Context, place: Place, hasAgreed: Boolean) {
        val feedback = FeedbackClient(
            FeedbackOptions(
                endpoint = "https://ocdb-feedback-intake.scrytch.workers.dev",
                appKey = "ocdb-test-0000000000000000",
                appVersion = "1.0.0",
                storage = FileFeedbackStorage(context),
                onAnswered = { answer ->
                    // What became of each item, now or on a later flush. `ref` is your own record's id.
                    val outcome = answer.outcome
                    if (outcome is Answer.Outcome.Sent) println("${answer.ref} ${outcome.id} ${outcome.decision}")
                },
            ),
        )

        val report = Report.fact(FactName.SHOWERS, true, FirstHand.SAYS_SO)
        when (val result = feedback.report(report, about = PlaceTarget.Id(place.id), consent = hasAgreed, ref = "draft-1")) {
            is SubmitResult.Sent -> println(if (result.decision == ItemDecision.Live) "Shown to everyone at once" else "Sent, and checked before it shows")
            SubmitResult.Queued -> println("Saved. It goes when there is a connection")
            is SubmitResult.Rejected -> println("Refused ${result.httpStatus}")
        }
    }

    suspend fun playIntegrityToken(requestHash: String): String = requestHash

    fun attest(context: Context) = FeedbackOptions(
        endpoint = "https://intake.example.org",
        appKey = "example-key",
        appVersion = "1.0.0",
        storage = FileFeedbackStorage(context),
        attest = { request -> mapOf("x-attest-platform" to "android", "x-attest-token" to playIntegrityToken(request.sha256)) },
    )

    fun savedPhoto(key: String): PhotoFiles? = null.also { println(key) }

    fun forgetPhoto(key: String) = println(key)

    suspend fun photos(context: Context, feedback: FeedbackClient, place: Place, full: ByteArray, thumbnail: ByteArray, contributor: String, hasAgreed: Boolean) {
        val photos = PhotoClient(
            FeedbackOptions(endpoint = "https://photos.example.org", appKey = "example-key", appVersion = "1.0.0", storage = FileFeedbackStorage(context)),
            object : NewPlacePhotos {
                override suspend fun status(ref: String) = feedback.newPlace(ref)
                override suspend fun load(key: String) = savedPhoto(key)
                override suspend fun onSettled(settled: PhotoSettled) = forgetPhoto(settled.key)
            },
        )
        val sent = photos.send(PhotoFiles(full, thumbnail), of = PlaceTarget.Id(place.id), contributor, consent = hasAgreed, PhotoDetails(caption = "The river sites"))
        println(sent)
    }
}
