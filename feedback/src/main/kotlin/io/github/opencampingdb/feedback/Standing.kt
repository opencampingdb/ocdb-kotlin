package io.github.opencampingdb.feedback

import io.github.opencampingdb.places.PlaceStanding
import java.util.Date

/** Taken back by the traveller who added it, and shown to nobody. On the recent list alone: a release never has one. */
public val PlaceStanding.Companion.WITHDRAWN: PlaceStanding get() = PlaceStanding("withdrawn")

/** What is known about a new place, to work out where it stands. */
public data class NewPlaceEvidence(
    val added: Date,
    val adder: Adder,
    val checks: List<Check> = emptyList(),
    val reports: List<Report> = emptyList(),
    /** When the adder deleted the place, if they did. */
    val withdrawnAt: Date? = null,
    /** The id of an existing place within 150 m in the same group, if any. */
    val duplicateOf: String? = null,
    val moderation: Moderation? = null,
) {
    /** The install that added the place. */
    public data class Adder(
        val device: String,
        /** The independent source it came from (a client network), when known. Evidence from one source counts once. */
        val source: String? = null,
        val isBlocked: Boolean = false,
    )

    /** A "Were you here?" answer. */
    public data class Check(
        val device: String,
        val source: String?,
        /** False for "No, it's not there", which counts as a report. */
        val stillThere: Boolean,
        val nearby: Boolean,
        val at: Date,
    )

    public data class Report(val device: String, val source: String?, val at: Date)

    /** A person's latest decision. */
    public sealed interface Moderation {
        public val at: Date

        public data class Restored(override val at: Date) : Moderation

        public data class Hidden(override val at: Date) : Moderation
    }

    /** Where the place stands at `now`, by the rule the intake and the data use. Anything dated later has not happened yet. */
    public fun standing(now: Date = Date()): PlaceStanding {
        val withdrawn = withdrawnAt?.takeIf { it <= now }
        // Within a day the adder can take the place back outright. After that it is one more report.
        if (withdrawn != null && withdrawn.time - added.time <= Timestamp.DAY) return PlaceStanding.WITHDRAWN

        val decision = moderation?.takeIf { it.at <= now }
        if (decision is Moderation.Hidden) return PlaceStanding.HIDDEN
        val restored = decision?.at

        // A restore wipes the slate: only what came after it counts against the place.
        fun counts(at: Date) = at <= now && (restored == null || at > restored)

        val checks = checks.filter { it.at <= now }
        val against = reports.filter { counts(it.at) }.mapTo(HashSet()) { it.source ?: it.device }
        checks.filter { !it.stillThere && counts(it.at) }.mapTo(against) { it.source ?: it.device }
        val adding = adder.source ?: adder.device
        if (withdrawn != null && counts(withdrawn)) against += adding

        // The adder never confirms their own place, by device or by source.
        val confirming = checks.filter { it.stillThere && it.nearby && it.device != adder.device }.mapTo(HashSet()) { it.source ?: it.device } - against - adding
        val isConfirmed = confirming.size >= CHECKS_TO_CONFIRM

        return when {
            restored == null && adder.isBlocked -> PlaceStanding.HIDDEN
            against.size >= (if (isConfirmed) REPORTS_TO_HIDE_CONFIRMED else REPORTS_TO_HIDE) -> PlaceStanding.HIDDEN
            restored == null && duplicateOf != null -> PlaceStanding.HELD
            isConfirmed -> PlaceStanding.CONFIRMED
            else -> PlaceStanding.SHOWN
        }
    }

    public companion object {
        /** Still-there checks from other sources near the place that confirm it. */
        public const val CHECKS_TO_CONFIRM: Int = 2

        /** Reports from different sources that hide a place. */
        public const val REPORTS_TO_HIDE: Int = 2

        /** Reports from different sources that hide a confirmed place. */
        public const val REPORTS_TO_HIDE_CONFIRMED: Int = 3
    }
}
