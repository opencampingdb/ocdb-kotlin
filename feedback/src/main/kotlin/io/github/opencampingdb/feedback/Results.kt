package io.github.opencampingdb.feedback

import io.github.opencampingdb.places.OpenValue
import java.security.MessageDigest
import java.util.Date

/** Why something was not sent. Nothing was queued. */
public sealed class FeedbackException(message: String) : Exception(message) {
    /** `consent` was false. Show [FeedbackConsent.TEXT], or the app's own photo terms, and ask first. */
    public class ConsentRequired internal constructor() : FeedbackException("Sending needs consent, given after the traveller agreed to it.")

    /** `termsAccepted` was false. */
    public class OwnerTermsRequired internal constructor() : FeedbackException("The owner must accept the owner terms first.")

    /** The submission would be refused, for these reasons. */
    public class Invalid internal constructor(public val problems: List<String>) : FeedbackException("It is not valid: ${problems.joinToString("; ")}")

    /** The options a client was made with cannot be used. */
    public class Options internal constructor(problem: String) : FeedbackException(problem)

    /** The intake could not be reached. Try again when online. */
    public class Unreachable internal constructor() : FeedbackException("The intake could not be reached. Nothing was sent. Try again when online.")

    /** The intake refused a request that is never queued: an owner's, a hero photo or `progress`. */
    public class Refused internal constructor(public val httpStatus: Int, public val details: List<String>) :
        FeedbackException("The intake refused it with $httpStatus${if (details.isEmpty()) "" else ": ${details.joinToString("; ")}"}")
}

/** Why an item is held. More may come. */
@JvmInline
public value class HeldReason(override val value: String) : OpenValue {
    override fun toString(): String = value

    public companion object {
        /** Not from an attested install, so a person reads it, or another source has to agree. */
        public val NOT_ATTESTED: HeldReason = HeldReason("not_attested")

        /** The place's owner set the value. */
        public val OWNER_VALUE: HeldReason = HeldReason("owner_value")

        /** Another source sent a different value within 90 days. */
        public val DISAGREEMENT: HeldReason = HeldReason("disagreement")
        public val LINK_CHECK: HeldReason = HeldReason("link_check")
        public val TEXT_CHECK: HeldReason = HeldReason("text_check")

        /** A contact report from one source, or with none attested. */
        public val UNCONFIRMED: HeldReason = HeldReason("unconfirmed")

        /** A new place sent without a contributor. */
        public val NO_CONTRIBUTOR: HeldReason = HeldReason("no_contributor")

        /** The contributor has had 50 live changes this UTC day. */
        public val DAILY_CAP: HeldReason = HeldReason("daily_cap")

        /** The AI check flagged free text. */
        public val AI_CHECK: HeldReason = HeldReason("ai_check")

        /** A check could not run, so the item waits. */
        public val CHECK_UNAVAILABLE: HeldReason = HeldReason("check_unavailable")

        /** The intake does not have the place yet. */
        public val UNKNOWN_PLACE: HeldReason = HeldReason("unknown_place")
        public val BLOCKED: HeldReason = HeldReason("blocked")

        /** A contact report or doubt about a fact the place does not have. */
        public val NO_VALUE: HeldReason = HeldReason("no_value")
        public val INVALID_VALUE: HeldReason = HeldReason("invalid_value")

        /** One traveller doubts the fact, so a reviewer reads it. The fact stays. */
        public val SINGLE_DOUBT: HeldReason = HeldReason("single_doubt")

        /** A doubt about a fact from OpenStreetMap or the owner, which doubts never take down. */
        public val PROTECTED_SOURCE: HeldReason = HeldReason("protected_source")

        /** A value doubts took down, which returns when two new travellers confirm it. */
        public val TAKEN_DOWN: HeldReason = HeldReason("taken_down")

        /** `pets_months` for a place whose `pets` is not `seasonal`. */
        public val NOT_SEASONAL: HeldReason = HeldReason("not_seasonal")

        /** A charge that is unusually high, or far from the place's current one. */
        public val UNLIKELY_CHARGE: HeldReason = HeldReason("unlikely_charge")

        /** A Commons photo that is not of the place. Hide it for this traveller at once. */
        public val COMMONS_REPORT: HeldReason = HeldReason("commons_report")

        /** A `clear` of a value the intake cannot tie to this install. */
        public val NOT_OWN_VALUE: HeldReason = HeldReason("not_own_value")

        /** Given on progress alone: the AI reviewer was unsure and its budget is spent, so a person decides. */
        public val AI_CAP: HeldReason = HeldReason("ai_cap")

        /** Nearly the same text as three other sources sent in the last 30 days. */
        public val REPEATED_TEXT: HeldReason = HeldReason("repeated_text")

        /** A contact the automatic checks have not passed yet. */
        public val CONTACT_CHECK: HeldReason = HeldReason("contact_check")

        /** From a network on the intake's blocklist. */
        public val NETWORK_REPUTATION: HeldReason = HeldReason("network_reputation")

        /** Not attested, with a source link the next run reads. */
        public val SOURCE_LINK: HeldReason = HeldReason("source_link")

        /** Sources disagree about the place, so no fact on it changes for now. */
        public val DISPUTED: HeldReason = HeldReason("disputed")

        /** A new place in water, on a major road or in a building. */
        public val IMPLAUSIBLE_LOCATION: HeldReason = HeldReason("implausible_location")

        /** A doubt about a fact while a new value for it waits for a second source. */
        public val WAITING_VALUE: HeldReason = HeldReason("waiting_value")

        /** Past the contributor's first 50 new places this UTC day. */
        public val NEW_PLACE_CAP: HeldReason = HeldReason("new_place_cap")

        /** A photo: the contributor's first, which a person looks at. */
        public val FIRST_PHOTO: HeldReason = HeldReason("first_photo")

        /** A photo: the same file was sent for another place. */
        public val SAME_FILE: HeldReason = HeldReason("same_file")

        /** A photo: rated likely adult or violent, or very likely racy. */
        public val SAFE_SEARCH: HeldReason = HeldReason("safesearch")

        /** A photo: hidden after reports until a person decides. */
        public val REPORTED: HeldReason = HeldReason("reported")
    }
}

/** What the intake decided about an item when it was sent. */
public sealed interface ItemDecision {
    /** It shows at once, on the recent list. */
    public data object Live : ItemDecision

    /** It waits, for the reason when the intake gave one. */
    public data class Held(val reason: HeldReason?) : ItemDecision

    /** It is decided later. */
    public data object Later : ItemDecision

    public companion object {
        internal fun of(answer: Json?): ItemDecision =
            when (answer["state"].text) {
                "live" -> Live
                "held" -> Held(answer["held_reason"].text?.let(::HeldReason))
                else -> Later
            }
    }
}

/** What a report, review, check or other queued submission came to. */
public sealed interface SubmitResult {
    /** The intake has it, under this id. */
    public data class Sent(val id: String, val decision: ItemDecision) : SubmitResult

    /** It is saved, and goes on a later `flush`. */
    public data object Queued : SubmitResult

    /** The intake refused it, or with 0 it was dropped unsent, as [Answer] says. */
    public data class Rejected(val httpStatus: Int) : SubmitResult
}

/** What one fact of an edit came to. */
public data class FactResult(val name: FactName, val result: SubmitResult)

/** What became of a queued item, as [FeedbackOptions.onAnswered] is told. */
public data class Answer(
    /** The `ref` the submission was given, when it had one. */
    val ref: String?,
    /** The submission's type, such as `report` or `check`. */
    val type: String,
    val outcome: Outcome,
) {
    public sealed interface Outcome {
        public data class Sent(val id: String, val decision: ItemDecision) : Outcome

        /** The intake refused it. */
        public data class Refused(val httpStatus: Int) : Outcome

        /** Dropped unsent: it grew too old, or the queue was full. */
        public data object Dropped : Outcome

        /** Dropped unsent: the new place it waited for was dropped or refused. */
        public data object NewPlaceDropped : Outcome
    }
}

public data class FlushResult(val sent: Int, val dropped: Int, val remaining: Int)

/** How the queue stands, in counts and times only, so it can go to an error tracker. */
public class QueueSummary internal constructor(
    public val items: Int,
    /** Items tried at least once. */
    public val tried: Int,
    public val oldestQueuedAt: Date?,
    public val mostAttempts: Int,
    /** The submission types in the queue, sorted. */
    public val types: List<String>,
    /** When the next item is due, or null when none is waiting for a time. */
    public val nextAttemptAt: Date?,
    /** The end of the longest wait the intake asked for, when one is not over. */
    public val intakeWaitUntil: Date?,
    public val waitingForNewPlace: Int,
) {
    override fun toString(): String =
        "QueueSummary(items=$items, tried=$tried, oldestQueuedAt=${oldestQueuedAt.written}, mostAttempts=$mostAttempts, types=$types, " +
            "nextAttemptAt=${nextAttemptAt.written}, intakeWaitUntil=${intakeWaitUntil.written}, waitingForNewPlace=$waitingForNewPlace)"
}

internal val Date?.written: String? get() = this?.let { Timestamp.text(it.time) }

/** Where a new place stands. */
public sealed interface NewPlaceStatus {
    /** Still to be sent. */
    public data object Waiting : NewPlaceStatus

    /** Sent, with its `ocdb_` id. */
    public data class Sent(val place: String) : NewPlaceStatus

    public data object Dropped : NewPlaceStatus

    /** No new place with that `ref` is known. */
    public data object Unknown : NewPlaceStatus
}

/** Where a contribution is. */
public class ContributionProgress internal constructor(public val id: String, given: Json?) {
    public enum class State(public val value: String) {
        /** The intake has it, and nothing is decided yet. */
        RECEIVED("received"),

        /** Live since it was sent, and not in the data yet. */
        LIVE("live"),

        /** It needs more reports, or its place is not in the data yet. */
        WAITING("waiting"),

        /** Accepted, and on its way into the data. */
        ACCEPTED("accepted"),

        /** A reviewer decides it. */
        HELD("held"),
        REFUSED("refused"),
        IN_DATA("in_data"),

        /** The intake has no record of it. */
        UNKNOWN("unknown"),
    }

    public enum class RefusedBy(public val value: String) {
        RULES("rules"),
        REVIEWER("reviewer"),
    }

    public val state: State = State.entries.find { it.value == given["state"].text } ?: State.UNKNOWN

    // Nothing else is read beside a state this version does not know.
    private val answer = given.takeIf { state != State.UNKNOWN }

    /** The engine's own words for the decision. */
    public val reason: String? = answer["reason"].text
    public val heldReason: HeldReason? = answer["held_reason"].text?.let(::HeldReason)
    public val refusedBy: RefusedBy? = RefusedBy.entries.find { state == State.REFUSED && it.value == answer["by"].text }

    /** The place it is about. For a new place merged into another, the other. */
    public val place: String? = answer["place"].text
    public val received: Date? = answer["received"].time
    public val decidedAt: Date? = answer["decided_at"].time

    /** When its change reached the data. Only with [State.IN_DATA]. */
    public val inDataAt: Date? = answer["in_data_at"].time

    /** Whether the release with this `dataVersion` already has the contribution's change. */
    public fun isIn(dataVersion: String): Boolean {
        val release = Timestamp.dataVersion(dataVersion)
        return state == State.IN_DATA && inDataAt != null && release != null && inDataAt.time <= release
    }

    override fun equals(other: Any?): Boolean = other is ContributionProgress && id == other.id && answer == other.answer

    override fun hashCode(): Int = 31 * id.hashCode() + answer.hashCode()

    override fun toString(): String = "ContributionProgress(id=$id, state=$state, reason=$reason, heldReason=$heldReason, place=$place)"
}

internal val Json?.time: Date? get() = text?.let(Timestamp::read)?.let(::Date)

// Attestation

/** The body an `attest` or `humanCheck` call proves. */
public class AttestationRequest internal constructor(
    /** The exact text that is sent. */
    public val body: String,
) {
    /** Its SHA-256, in lower case hex. */
    public val sha256: String = sha256(body.encodeToByteArray())
}

/** The intake refused an item's attestation. The item stays queued and is tried again. */
public class AttestationRefusal private constructor(
    public val problem: Problem,
    public val reason: Reason?,
    /** Readable text about what failed. */
    public val details: List<String>,
) {
    public enum class Problem(public val value: String) {
        REQUIRED("attestation_required"),
        INVALID("attestation_invalid"),
    }

    /** Why. More may come. */
    @JvmInline
    public value class Reason(override val value: String) : OpenValue {
        override fun toString(): String = value

        public companion object {
            public val UNKNOWN_KEY: Reason = Reason("unknown_key")
            public val WRONG_APP: Reason = Reason("wrong_app")
            public val BAD_SIGNATURE: Reason = Reason("bad_signature")
            public val COUNTER_NOT_INCREASED: Reason = Reason("counter_not_increased")
            public val CATEGORY_NOT_ACCEPTED: Reason = Reason("category_not_accepted")
            public val MALFORMED: Reason = Reason("malformed")
            public val INTEGRITY_NOT_MET: Reason = Reason("integrity_not_met")
        }
    }

    /** Whether the app's key can no longer be used. Drop it and register a new one only then. */
    public val isKeyUnusable: Boolean get() = reason == Reason.UNKNOWN_KEY || reason == Reason.WRONG_APP || reason == Reason.BAD_SIGNATURE

    override fun toString(): String = "AttestationRefusal(problem=$problem, reason=$reason, details=$details)"

    internal companion object {
        fun of(status: Int, answer: Json?): AttestationRefusal? {
            val problem = Problem.entries.find { status == 401 && it.value == answer["error"].text } ?: return null
            return AttestationRefusal(problem, answer["reason"].text?.let(::Reason), answer["details"].array.orEmpty().mapNotNull { it.text })
        }
    }
}

/** The SHA-256 of bytes, as lower case hex. */
internal fun sha256(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { (it.toInt() and 0xff or 0x100).toString(16).drop(1) }
