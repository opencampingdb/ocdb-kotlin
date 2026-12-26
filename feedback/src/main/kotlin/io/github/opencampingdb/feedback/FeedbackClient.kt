package io.github.opencampingdb.feedback

/**
 * Sends what travellers and owners say about places to an Open Camping DB intake.
 *
 * Reports, reviews and checks are saved before they are sent, so nothing is
 * lost offline: call [flush] when the app comes to the foreground or gets a
 * connection. Keep one client for the app, as two over the same storage would
 * each save over the other's queue. Cancelling a call that queues does not take
 * the item back: it is still saved and sent.
 *
 * Every call that sends takes `consent`: pass true only once the traveller has
 * agreed to [FeedbackConsent.TEXT]. Each throws a [FeedbackException] when
 * something cannot be sent as it is, and the storage's own exception when it cannot
 * be saved. Nothing is queued then.
 *
 * @throws FeedbackException.Options when an option cannot be used.
 */
public class FeedbackClient(options: FeedbackOptions) {
    internal val intake = Intake(options, "ocdb.feedback")

    // Travellers

    /**
     * Reports something about a place.
     *
     * @param contributor the signed-in traveller's account as a keyed hash, 16 to 128 letters, digits, `_` and `-`. Never a name or email.
     * @param ref the app's own id for this, up to 100 characters. It comes back in [FeedbackOptions.onAnswered] and is never sent.
     * @param wait false to answer [SubmitResult.Queued] as soon as it is saved, and send it without waiting.
     */
    public suspend fun report(report: Report, about: PlaceTarget, consent: Boolean, contributor: String? = null, ref: String? = null, wait: Boolean = true): SubmitResult =
        submit("report", obj("place" to about.json, "location" to report.location?.json, "report" to report.body), contributor, consent, ref, wait)

    /**
     * Adds a place that is not in the data. Its id is [PlaceId.ofNewPlace] of
     * the id it is sent under. Give it a `ref` to send reports, checks and
     * photos of it before then, with [PlaceTarget.New].
     */
    public suspend fun addPlace(place: NewPlace, consent: Boolean, contributor: String? = null, ref: String? = null, wait: Boolean = true): SubmitResult =
        submit("report", obj("place" to Json.Null, "location" to place.location.json, "report" to place.json), contributor, consent, ref, wait)

    /**
     * Sends a traveller's edit of one place: every fact they set, in one
     * request. Nothing is queued when any fact is refused. Each fact's ref is
     * `<ref>:<fact>`, so `ref` is up to 90 characters.
     */
    public suspend fun reportFacts(
        facts: List<Fact>,
        about: PlaceTarget,
        consent: Boolean,
        firstHand: FirstHand? = null,
        source: String? = null,
        contributor: String? = null,
        ref: String? = null,
        wait: Boolean = true,
    ): List<FactResult> {
        if (ref != null && ref.length !in 1..90) throw FeedbackException.Invalid(listOf("ref must be 1 to 90 characters"))
        val given = HashSet<FactName>()
        facts.find { !given.add(it.name) }?.let { throw FeedbackException.Invalid(listOf("${it.name} is given twice")) }
        val calls = facts.map { fact ->
            val body = Report.fact(fact, firstHand, source).body
            Intake.Call(obj("place" to about.json, "report" to body, "contributor" to contributor.json), ref?.let { "$it:${fact.name}" }, consent)
        }
        return facts.zip(intake.run { intake.submit(calls, "report", wait) }) { fact, result -> FactResult(fact.name, result) }
    }

    /**
     * Sends a review.
     *
     * @param contributorProof a proof from the app's server that the account is this contributor, with which a review replaces their earlier one without a person.
     */
    public suspend fun review(
        review: Review,
        of: PlaceTarget,
        consent: Boolean,
        contributor: String? = null,
        contributorProof: String? = null,
        ref: String? = null,
        wait: Boolean = true,
    ): SubmitResult = submit("review", obj("place" to of.json, "review" to review.json, "contributor_proof" to contributorProof.json), contributor, consent, ref, wait)

    /** Says whether a place is still there. */
    public suspend fun check(check: PlaceCheck, of: PlaceTarget, consent: Boolean, contributor: String? = null, ref: String? = null, wait: Boolean = true): SubmitResult =
        submit("check", obj("place" to of.json, "check" to check.json), contributor, consent, ref, wait)

    /** Reports a published review, by its `rev_` id. */
    public suspend fun reportReview(review: String, reason: ReviewReportReason, of: String, consent: Boolean, contributor: String? = null, ref: String? = null): SubmitResult =
        submit("review_report", obj("place" to of.json, "review_report" to obj("review" to review.json, "reason" to reason.value.json)), contributor, consent, ref)

    /**
     * Asks for every review the contributor sent to be removed, as when they delete their account. Kept however full the queue gets.
     *
     * @param contributorProof needed when the app key has a proof key. It lives at most an hour, so make it right before the call.
     */
    public suspend fun eraseReviews(contributor: String, consent: Boolean, contributorProof: String? = null, ref: String? = null): SubmitResult =
        submit("review_erasure", obj("place" to Json.Null, "contributor_proof" to contributorProof.json), contributor, consent, ref)

    /** Takes back a new place this install sent. After 24 hours it counts as one report instead. */
    public suspend fun withdraw(place: String, consent: Boolean, contributor: String? = null, ref: String? = null): SubmitResult =
        submit("withdraw", obj("place" to place.json), contributor, consent, ref)

    private suspend fun submit(type: String, input: Json.Obj, contributor: String?, consent: Boolean, ref: String?, waits: Boolean = true): SubmitResult =
        intake.run { intake.submit(listOf(Intake.Call(input.with("contributor", contributor.json), ref, consent)), type, waits) }.first()

    // Owners

    /**
     * Claims a place for its owner. Sent at once and never queued, as the token in the answer is given once.
     *
     * @param proofUrl an https page on the owner's own website or Facebook page where they will show the code.
     */
    public suspend fun claimPlace(place: String, owner: OwnerContact, proofUrl: String, termsAccepted: Boolean): OwnerClaim =
        claim("owner_claim", obj("place" to place.json, "owner" to owner.json, "claim" to obj("proof_url" to proofUrl.json)), termsAccepted)

    /** Lists a private property that is not in the data. Sent at once. */
    public suspend fun listPlace(listing: OwnerListing, owner: OwnerContact, proofUrl: String, termsAccepted: Boolean): OwnerClaim {
        val details = obj("name" to listing.name.json, "description" to listing.description.json, "facts" to listing.facts.json)
        val claim = obj("proof_url" to proofUrl.json)
        return claim("owner_listing", obj("place" to Json.Null, "location" to listing.location.json, "owner" to owner.json, "claim" to claim, "listing" to details), termsAccepted)
    }

    /** Sends an owner's change, with the token from their approved claim. Sent at once. Gives the intake's id for it. */
    public suspend fun updatePlace(place: String, update: OwnerUpdate, token: String, termsAccepted: Boolean): String =
        sendOwner("owner_update", obj("place" to place.json, "token" to token.json, "update" to update.json), termsAccepted)["id"].text.orEmpty()

    private suspend fun claim(type: String, input: Json.Obj, termsAccepted: Boolean): OwnerClaim {
        val answer = sendOwner(type, input, termsAccepted)
        return OwnerClaim(answer["id"].text.orEmpty(), answer["code"].text.orEmpty(), answer["token"].text.orEmpty())
    }

    private suspend fun sendOwner(type: String, input: Json.Obj, termsAccepted: Boolean): Json? {
        if (!termsAccepted) throw FeedbackException.OwnerTermsRequired()
        return intake.runWhileWanted { intake.sendNow(input.with("terms_accepted", true.json), type) }
    }

    // The queue

    /**
     * Sends the queued items that are due.
     *
     * @param ignoringBackoff tries every item now, but for a wait the intake itself asked for.
     */
    public suspend fun flush(ignoringBackoff: Boolean = false): FlushResult = intake.run { intake.flush(ignoringBackoff) }

    /** The number of items waiting to be sent. */
    public suspend fun pending(): Int = intake.run { intake.pending() }

    /** How the queue stands, with nothing a traveller wrote. */
    public suspend fun queueSummary(): QueueSummary = intake.run { intake.summary() }

    /** The `ref` of each item that is queued, or settled with [FeedbackOptions.onAnswered] not finished yet. */
    public suspend fun queuedRefs(): List<String> = intake.run { intake.queuedRefs() }

    /** Where the new place sent with this `ref` stands. Give it to a [PhotoClient] in [NewPlacePhotos.status]. */
    public suspend fun newPlace(ref: String): NewPlaceStatus = intake.run { intake.newPlace(ref) }

    /**
     * Where each contribution is, by the ids they were sent under. Asked at once and never queued.
     *
     * @throws FeedbackException.Unreachable when there is no answer.
     * @throws FeedbackException.Refused when the intake refuses.
     */
    public suspend fun progress(ids: List<String>): List<ContributionProgress> = intake.runWhileWanted { intake.progress("/v1/feedback/progress", ids, Validation.feedbackId) }
}
