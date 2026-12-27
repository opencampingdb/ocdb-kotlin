package io.github.opencampingdb.places

/** What [Places.update] did. */
public class UpdateResult internal constructor(
    /** What happened. A later version may add to these, so a `when` over them needs an `else`. */
    public val status: Status,
    /** The release open after the call. */
    public val dataVersion: String,
    /** Set when [status] is [Status.FAILED]. */
    public val reason: UpdateFailure? = null,
    /**
     * Set when [status] is [Status.UPDATED], or [Status.READY] for a release this check got: false when the new release is
     * here but could not be stored (a full disk, say), so the next launch
     * starts from the older copy again, unless a later check can store it. [message] says why.
     */
    public val stored: Boolean? = null,
    /**
     * What went wrong, for a log rather than a person to read. It also says
     * when changesets did not apply and the whole database was downloaded instead.
     */
    public val message: String? = null,
    /** The release that waits for [Places.swapIn], if one does, whatever the [status]. */
    public val waitingVersion: String? = null,
) {
    public enum class Status {
        /** The latest release is the one already open, so nothing was downloaded. */
        UP_TO_DATE,

        /** A new release was checked, stored and opened. The same [Places] now answers from it: show it again. */
        UPDATED,

        /**
         * With `holdsUpdates` only: a new release was checked and stored, now or before, and waits for
         * [Places.swapIn]. [waitingVersion] names it.
         */
        READY,

        /**
         * The manifest names a release made before the open one (a stale or
         * re-pointed manifest), so nothing was downloaded and the open copy stays.
         */
        OLDER_RELEASE,

        /**
         * The release is of a format or database layout this version of the
         * package does not read, so the last good copy stays open. A newer version of the package may read it.
         */
        FORMAT_UNSUPPORTED,

        /** See [reason]. The last good copy stays open. */
        FAILED,
    }

    private val values get() = listOf(status, dataVersion, reason, stored, message, waitingVersion)

    override fun equals(other: Any?): Boolean = other is UpdateResult && values == other.values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String = describe("UpdateResult", listOf("status", "dataVersion", "reason", "stored", "message", "waitingVersion"), values)
}

/** Why an update failed. A later version may add to these, so a `when` over them needs an `else`. */
public enum class UpdateFailure {
    /** A request failed or was stopped, or the server answered other than 2xx. */
    NETWORK,

    /** The manifest could not be read, or names a file outside its own release downloads. */
    MANIFEST,

    /** A file's size or SHA-256 is not the manifest's. */
    CHECKSUM,

    /** A checked file did not unpack. */
    GUNZIP,

    /** A checked file did not read, or does not hold the release the manifest names. */
    PARSE,

    /** A file could not be written, read back or copied. */
    STORAGE,
}

/** Thrown by [Places.open] when there is no copy to open and none could be, or was to be, downloaded. */
public class OpenException internal constructor(
    /** Why the download failed, or null when [isFormatUnsupported] or [isNoCopy]. */
    public val reason: UpdateFailure?,
    message: String,
    /** Whether there is no copy, and [Places.open] was told not to download one. */
    public val isNoCopy: Boolean = false,
) : Exception(message) {
    /** Whether the latest release is of a format or layout this version of the package does not read. A newer version of the package may read it. */
    public val isFormatUnsupported: Boolean get() = reason == null && !isNoCopy
}

/** Thrown by the calls that read places when the database, or a record in it, could not be read. */
public class PlacesException internal constructor(message: String, cause: Throwable? = null) : Exception(message, cause)

/** What the open release is. */
public class ReleaseInfo internal constructor(
    /** The release's `data_version`, such as `20261201T000000Z-0123abc`. */
    public val dataVersion: String,
    public val formatVersion: Int,
    public val formatMinor: Int,
    public val layoutVersion: Int,
    /** The release tag, such as `data-20261202T203104Z`. */
    public val release: String?,
    /** When the release was made, UTC. */
    public val generated: String?,
    public val licence: String?,
    public val attribution: String?,
    /** Where the open copy came from. */
    public val source: Source,
) {
    public enum class Source { DOWNLOAD, STORAGE, BUNDLED }

    internal val id get() = ReleaseId(dataVersion, generated)

    private val values get() = listOf(dataVersion, formatVersion, formatMinor, layoutVersion, release, generated, licence, attribution, source)

    override fun equals(other: Any?): Boolean = other is ReleaseInfo && values == other.values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String =
        describe("ReleaseInfo", listOf("dataVersion", "formatVersion", "formatMinor", "layoutVersion", "release", "generated", "licence", "attribution", "source"), values)
}

/** A place and how far it is from the point asked about. */
public class NearbyPlace internal constructor(public val place: Place, public val distanceKm: Double) {
    override fun equals(other: Any?): Boolean = other is NearbyPlace && place == other.place && distanceKm == other.distanceKm

    override fun hashCode(): Int = 31 * place.hashCode() + distanceKm.hashCode()

    override fun toString(): String = "NearbyPlace(place=$place, distanceKm=$distanceKm)"
}

/** A place a search found. */
public class FoundPlace internal constructor(
    public val place: Place,
    /** How far it is from the point the search was given, or null when it was given none. */
    public val distanceKm: Double?,
) {
    override fun equals(other: Any?): Boolean = other is FoundPlace && place == other.place && distanceKm == other.distanceKm

    override fun hashCode(): Int = 31 * place.hashCode() + distanceKm.hashCode()

    override fun toString(): String = "FoundPlace(place=$place, distanceKm=$distanceKm)"
}

/** A place near a route. */
public class RoutePlace internal constructor(
    public val place: Place,
    /** How far it is from the nearest point of the route, in a straight line. */
    public val distanceKm: Double,
    /** How far along the route that point is, from the route's start. */
    public val alongKm: Double,
) {
    override fun equals(other: Any?): Boolean = other is RoutePlace && place == other.place && distanceKm == other.distanceKm && alongKm == other.alongKm

    override fun hashCode(): Int = 31 * (31 * place.hashCode() + distanceKm.hashCode()) + alongKm.hashCode()

    override fun toString(): String = "RoutePlace(place=$place, distanceKm=$distanceKm, alongKm=$alongKm)"
}
