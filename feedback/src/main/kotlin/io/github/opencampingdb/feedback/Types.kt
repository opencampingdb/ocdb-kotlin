package io.github.opencampingdb.feedback

import io.github.opencampingdb.places.Facts
import io.github.opencampingdb.places.Kind
import io.github.opencampingdb.places.Location

/** A place's street address. It has a `street` or, for a rural address, a named `place` instead. */
public data class PlaceAddress(
    val unit: String? = null,
    val houseNumber: String? = null,
    val street: String? = null,
    /** A named rural place used instead of a street. */
    val place: String? = null,
    val suburb: String? = null,
    /** The state or territory's abbreviation, such as `NSW`. */
    val state: String? = null,
    /** Four digits. */
    val postcode: String? = null,
) {
    /** The address a release holds, for a form to start from. */
    public constructor(address: Facts.Address) :
        this(address.unit, address.housenumber, address.street, address.place, address.suburb, address.state?.value, address.postcode)

    internal constructor(json: Json.Obj) :
        this(json["unit"].text, json["housenumber"].text, json["street"].text, json["place"].text, json["suburb"].text, json["state"].text, json["postcode"].text)

    internal val json: Json
        get() = obj(
            "unit" to unit.json, "housenumber" to houseNumber.json, "street" to street.json, "place" to place.json, "suburb" to suburb.json, "state" to state.json, "postcode" to postcode.json,
        )

    /** What is wrong with the address, or empty when it can be sent. */
    public val problems: List<String> get() = Validation.addressProblems(json, "address")
}

/** A fact's value: true or false, a text such as `leashed`, or an address. */
public sealed interface FactValue {
    public data class Bool(val value: Boolean) : FactValue

    public data class Text(val value: String) : FactValue

    public data class Address(val value: PlaceAddress) : FactValue

    public companion object {
        internal fun of(json: Json?): FactValue? =
            when (json) {
                is Json.Bool -> Bool(json.value)
                is Json.Text -> Text(json.value)
                is Json.Obj -> Address(PlaceAddress(json))
                else -> null
            }
    }
}

internal val FactValue.json: Json
    get() = when (this) {
        is FactValue.Bool -> value.json
        is FactValue.Text -> Json.Text(value)
        is FactValue.Address -> value.json
    }

/** One fact and its value. */
public data class Fact(val name: FactName, val value: FactValue) {
    public constructor(name: FactName, value: Boolean) : this(name, FactValue.Bool(value))

    public constructor(name: FactName, value: String) : this(name, FactValue.Text(value))

    public constructor(name: FactName, value: PlaceAddress) : this(name, FactValue.Address(value))
}

internal val List<Fact>.json: Json get() = obj(*map { it.name.value to it.value.json }.toTypedArray())

/** The place a submission is about. */
public sealed interface PlaceTarget {
    /** A place in the release, by its `ocdb_` id. */
    public data class Id(val id: String) : PlaceTarget

    /**
     * A place the traveller has just added, by the `ref` its `addPlace` was
     * given. The submission waits in the queue until the new place is sent,
     * then goes with its id. If the new place is dropped, so is this.
     */
    public data class New(val ref: String) : PlaceTarget
}

internal val PlaceTarget.json: Json
    get() = when (this) {
        is PlaceTarget.Id -> Json.Text(id)
        is PlaceTarget.New -> obj("newPlace" to ref.json)
    }

/** How a traveller knows what a report says. Never a location. */
public enum class FirstHand(public val value: String) {
    /** The app saw the phone near the place in the last 30 days. */
    SEEN_NEARBY("seen_nearby"),

    /** With location off, the traveller answered yes to "Are you at this place now, or were you here in the last month?". */
    SAYS_SO("says_so"),
}

/** Why a place should come down. */
public enum class RemovalReason(public val value: String) {
    NOT_THERE("not_there"),
    FAKE("fake"),
    OFFENSIVE("offensive"),
    PRIVATE_LAND("private_land"),
    DUPLICATE("duplicate"),
}

/** Why a contact on a place is reported: it reaches someone else or nobody, or it is spam. */
public enum class ContactReportReason(public val value: String) {
    WRONG("wrong"),
    SPAM("spam"),
}

public enum class ReviewReportReason(public val value: String) {
    SPAM_AD("spam_ad"),
    OFFENSIVE("offensive"),
    OFF_TOPIC("off_topic"),
    FAKE("fake"),
    PERSONAL_DETAILS("personal_details"),
}

public enum class PhotoReportReason(public val value: String) {
    SPAM_AD("spam_ad"),
    OFFENSIVE("offensive"),
    OFF_TOPIC("off_topic"),
    NOT_THIS_PLACE("not_this_place"),
    PERSONAL_DETAILS("personal_details"),
    COPYRIGHT("copyright"),

    /**
     * Child sexual abuse material, an intimate image shared without consent, or
     * terrorist or violent extremist material. The photo stops being served at
     * once, and a person decides.
     */
    ILLEGAL("illegal"),
}

/** What a traveller says about a place in the data. Make one with the calls below, such as `Report.fact(FactName.SHOWERS, true)`. */
public class Report private constructor(internal val body: Json.Obj, internal val location: Location?) {
    override fun equals(other: Any?): Boolean = other is Report && body == other.body && location == other.location

    override fun hashCode(): Int = 31 * body.hashCode() + location.hashCode()

    override fun toString(): String = "Report(${body.written}${location?.let { ", $it" }.orEmpty()})"

    public companion object {
        private fun report(kind: String, vararg fields: Pair<String, String?>, location: Location? = null) =
            Report(obj("kind" to kind.json, *fields.map { it.first to it.second.json }.toTypedArray()), location)

        /** A fact's value. `source` is a page that shows it, on a `.gov.au` host or the place's own website ([FeedbackLinks.sourceProblem]). */
        public fun fact(fact: Fact, firstHand: FirstHand? = null, source: String? = null, note: String? = null): Report =
            Report(
                obj("kind" to "fact".json, "fact" to fact.name.value.json, "value" to fact.value.json, "first_hand" to firstHand?.value.json, "source" to source.json, "note" to note.json),
                null,
            )

        public fun fact(name: FactName, value: Boolean, firstHand: FirstHand? = null, source: String? = null, note: String? = null): Report = fact(Fact(name, value), firstHand, source, note)

        public fun fact(name: FactName, value: String, firstHand: FirstHand? = null, source: String? = null, note: String? = null): Report = fact(Fact(name, value), firstHand, source, note)

        public fun fact(name: FactName, value: PlaceAddress, firstHand: FirstHand? = null, source: String? = null, note: String? = null): Report = fact(Fact(name, value), firstHand, source, note)

        /** A fact is wrong, and the traveller does not know the right value. For a contact or the address, send [contact] instead. */
        public fun doubt(name: FactName, firstHand: FirstHand? = null, note: String? = null): Report = report("doubt", "fact" to name.value, "first_hand" to firstHand?.value, "note" to note)

        /** Takes a value this install set off the place. A person decides any other. To say someone else's value is wrong, send a [doubt] or [contact]. */
        public fun clear(name: FactName, note: String? = null): Report = report("clear", "fact" to name.value, "note" to note)

        /** A contact or the address is wrong or spam. */
        public fun contact(name: FactName, reason: ContactReportReason, note: String? = null): Report = report("contact", "fact" to name.value, "reason" to reason.value, "note" to note)

        /** The place has closed. `source` is a public https page that shows it. */
        public fun closed(firstHand: FirstHand? = null, source: String? = null, note: String? = null): Report =
            report("closed", "first_hand" to firstHand?.value, "source" to source, "note" to note)

        /** A place the data has as closed is open. */
        public fun reopened(firstHand: FirstHand? = null, note: String? = null): Report = report("reopened", "first_hand" to firstHand?.value, "note" to note)

        /** The place is somewhere else. */
        public fun wrongLocation(location: Location? = null, firstHand: FirstHand? = null, note: String? = null): Report =
            report("wrong_location", "first_hand" to firstHand?.value, "note" to note, location = location)

        /** A better name. A person checks it. */
        public fun name(name: String, firstHand: FirstHand? = null, note: String? = null): Report = report("name", "value" to name, "first_hand" to firstHand?.value, "note" to note)

        /** A short description, up to 500 characters. A person checks it. */
        public fun description(description: String, note: String? = null): Report = report("description", "value" to description, "note" to note)

        /** What the place is. A person checks it. */
        public fun kind(kind: Kind, firstHand: FirstHand? = null, note: String? = null): Report = report("kind", "place_kind" to kind.value, "first_hand" to firstHand?.value, "note" to note)

        /** The place should come down. `source` is a public https page that shows why. */
        public fun remove(reason: RemovalReason, firstHand: FirstHand? = null, source: String? = null, note: String? = null): Report =
            report("remove", "reason" to reason.value, "first_hand" to firstHand?.value, "source" to source, "note" to note)

        /** A Wikimedia Commons photo shown for the place is not of it. Hide it for this traveller at once. `file` is as the release's `commons.ndjson.gz` names it. */
        public fun commonsMismatch(file: String, note: String? = null): Report = report("commons_mismatch", "file" to file, "note" to note)

        /** Anything else, up to 2,000 characters. */
        public fun other(note: String): Report = report("other", "note" to note)
    }
}

/** A place that is not in the data yet. */
public data class NewPlace(
    val location: Location,
    val name: String? = null,
    val kind: Kind? = null,
    val phone: String? = null,
    val website: String? = null,
    val email: String? = null,
    val address: PlaceAddress? = null,
    /** Up to 500 characters. */
    val description: String? = null,
    /** True when there is a charge, false when free, the text `donation` when payment is by donation. */
    val fee: FactValue? = null,
    /** The traveller's other words, up to 2,000 characters. Never published. */
    val note: String? = null,
) {
    internal val json: Json
        get() = obj(
            "kind" to "new_place".json, "name" to name.json, "place_kind" to kind?.value.json,
            "contacts" to obj("phone" to phone.json, "website" to website.json, "email" to email.json).takeIf { it.keys.isNotEmpty() },
            "address" to address?.json, "description" to description.json, "fee" to fee?.json, "note" to note.json,
        )
}

/** A traveller's review. */
public data class Review(
    /** 1 to 5. */
    val stars: Int,
    /** The month of the visit, `YYYY-MM`. */
    val visited: String,
    /** Up to 2,000 characters. May be empty. */
    val text: String = "",
    /** The app saw the phone near the place in the 60 days before. The location itself is never sent. */
    val visitedNearby: Boolean = false,
) {
    internal val json: Json get() = obj("stars" to Json.number(stars), "text" to text.json, "visited" to visited.json, "visited_nearby" to true.json.takeIf { visitedNearby })
}

/** Whether a place was still there when the traveller visited. */
public data class PlaceCheck(
    /** The day of the visit in the traveller's own time, `YYYY-MM-DD`. */
    val visited: String,
    val stillThere: Boolean,
    /** The app saw the phone near the place at the time. The location itself is never sent. */
    val nearby: Boolean = false,
) {
    internal val json: Json get() = obj("visited" to visited.json, "still_there" to stillThere.json, "nearby" to true.json.takeIf { nearby })
}

/** An owner's contact details. They stay in the private inbox and are never published. */
public data class OwnerContact(val name: String, val email: String) {
    // Without either, as they must not end up in a log.
    override fun toString(): String = "OwnerContact"

    internal val json: Json get() = obj("name" to name.json, "email" to email.json)
}

/** A private property, such as a farm stay, as its owner lists it. */
public data class OwnerListing(
    val location: Location,
    val name: String,
    /** Must have a [FactName.BOOKING_URL] or a [FactName.PHONE]. */
    val facts: List<Fact>,
    /** Up to 500 characters. */
    val description: String? = null,
)

/** What a verified owner changes about their place. Leave out what stays. */
public data class OwnerUpdate(
    val facts: List<Fact> = emptyList(),
    /** Up to 500 characters. An empty one removes it. */
    val description: String? = null,
    val status: Status? = null,
    /** A person checks a new name. */
    val name: String? = null,
    /** A person checks a new location. */
    val location: Location? = null,
) {
    public sealed interface Status {
        /** Ends a temporary closure early. */
        public data object Open : Status

        /** Closed until a day, `YYYY-MM-DD`. */
        public data class TemporarilyClosed(val reopens: String) : Status
    }

    internal val json: Json
        get() = obj(
            "facts" to facts.takeIf { it.isNotEmpty() }?.json,
            "description" to description.json,
            "status" to when (status) {
                Status.Open -> "open"
                is Status.TemporarilyClosed -> "temporarily_closed"
                null -> null
            }.json,
            "reopens" to (status as? Status.TemporarilyClosed)?.reopens.json,
            "name" to name.json,
            "location" to location?.json,
        )
}

/** The answer to an owner's claim or listing. Its values are empty when the intake took it but its answer could not be read: ask the owner to send it again. */
public class OwnerClaim internal constructor(
    public val id: String,
    /** The short code to show on the page at the proof address, such as `OCDB-7KQ2`. */
    public val code: String,
    /** Proves later changes come from the owner. It is given once, so keep it safe and show it to the owner straight away. */
    public val token: String,
) {
    // Without the token, which must not end up in a log.
    override fun toString(): String = "OwnerClaim(id=$id, code=$code)"
}

/** The location as it is sent, to 6 decimal places. Keep this one to match what was sent. */
public val Location.asSent: Location get() = Location(Validation.coordinate(lat), Validation.coordinate(lon))

internal val Location.json: Json get() = obj("lat" to Json.Num(lat), "lon" to Json.Num(lon))
