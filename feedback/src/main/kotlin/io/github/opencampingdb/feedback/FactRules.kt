package io.github.opencampingdb.feedback

/**
 * The facts that can be sent, with the check for each value (`FACTS` and
 * `OWNER_FACTS` of `@opencampingdb/ocdb-js/feedback`).
 */
internal object FactRules {
    val SITE_FEATURES = listOf(
        "wheelchair", "generators", "motorhomes", "camper_trailers", "motorbikes", "big_rigs", "non_drinking_water", "laundry", "kitchen", "bbq", "drive_through",
        "ensuite_sites", "bins", "picnic_tables", "campfires", "cabins", "pub", "swimming", "fishing", "walking_tracks", "scenery", "wildlife", "playground", "games_room",
        "shade", "cycling_tracks", "offroad_tracks", "boat_ramp_nearby", "near_road", "telstra_signal", "mobile_signal", "wifi", "tv_reception", "pet_sitting", "fuel", "lpg",
        "car_wash", "vehicle_storage", "self_contained_only", "crocodiles", "sharks", "marine_stingers", "seasonal_closure", "dangerous_when_wet", "over_50s", "nudist",
    )
    val CONTACTS = listOf("website", "phone", "phone_2", "email", "facebook", "instagram", "tiktok", "x", "address")
    val RETIRED = mapOf("seasonal_closure" to "seasonal_closure is retired: send the months in opening_hours with withOpenMonths")
    private val BRANDS = listOf("aspen", "big4", "discovery", "family_parks", "gday", "ingenia", "kui", "nrma", "reflections", "tawk", "yha", "acc")

    private val isBool = { value: Json -> value.bool != null }

    private fun text(check: (String) -> Boolean) = { value: Json -> value.text?.let(check) ?: false }

    private fun oneOf(vararg values: String) = text { it in values }

    private fun boolOr(word: String) = { value: Json -> value.bool != null || value.text == word }

    private val pageText = Pattern("^https://[^\\s]+$")

    private fun page(most: Int) = text { it.length <= most && pageText.matches(it) }

    private val phoneText = Pattern("^\\+?[\\d ]{6,20}$")
    private val phone = text { value -> phoneText.matches(value) && value.count { it.isDigitAscii } >= 6 }
    private const val EMAIL_CHARACTER = "[^\\s@\\u001C-\\u001F\\u0085]"
    private val emailText = Pattern("^$EMAIL_CHARACTER{1,64}@$EMAIL_CHARACTER+\\.$EMAIL_CHARACTER{2,}$")
    private val stay = Pattern("^[1-9]\\d{0,2}[hdw]$")

    fun isEmail(text: String) = text.length <= 254 && emailText.matches(text)

    /** The check for each fact a report may name, in the order the JavaScript package lists them. */
    val reportable: Map<String, (Json) -> Boolean> = linkedMapOf(
        "fee" to boolOr("donation"),
        "power" to isBool,
        "tents" to isBool,
        "caravans" to boolOr("offroad"),
        "toilets" to isBool,
        "showers" to isBool,
        "drinking_water" to isBool,
        "dump_station" to isBool,
        "pets" to oneOf("yes", "no", "leashed", "seasonal"),
        "pets_months" to text(OpeningHours::isMonthRange),
        "access" to oneOf("2wd", "awd", "4wd", "unknown"),
        "entry" to oneOf("public", "customers", "permit", "private"),
        "vehicle_access" to oneOf("heavy_vehicles_only"),
        "max_stay" to text(stay::matches),
        // Its comments must hold no contact details.
        "opening_hours" to text { it.length <= 100 && OpeningHours.problem(it) == null && ContactDetail.findInHours(it).isEmpty() },
        "website" to page(300),
        "phone" to phone,
        "water_type" to oneOf("tank_fill", "fountain"),
        "toilet_type" to oneOf("flush", "pit", "chemical", "dry"),
        "hot_water" to isBool,
        "air" to isBool,
        "operator" to text { it.trimmed.length in 1..200 && ContactDetail.find(it).isEmpty() },
        "booking_required" to isBool,
        "charge" to text { Charge.read(it) != null },
        "charge_conditional" to text { ChargeCondition.read(it) != null && ContactDetail.find(it).isEmpty() },
        "charge_powered" to text { Charge.read(it) != null },
        *SITE_FEATURES.map { it to isBool }.toTypedArray(),
        "brand" to text { it in BRANDS },
        "address" to { value: Json -> Validation.addressProblems(value, "address").isEmpty() },
        "email" to text(::isEmail),
        "phone_2" to phone,
        "facebook" to page(500),
        "instagram" to page(500),
        "tiktok" to page(500),
        "x" to page(500),
    )

    /** The check for each fact an owner may set. */
    val owned: Map<String, (Json) -> Boolean> = reportable - listOf("access", "water_type") + ("booking_url" to page(300))

    /** For opening hours that are not in OSM's syntax, `is ` and the reason. */
    fun hoursProblem(name: String, value: Json?): String? = value.text?.takeIf { name == "opening_hours" && it.length <= 100 }?.let(OpeningHours::problem)?.let { "is $it" }

    /** A valid value as it is stored: the operator trimmed, every other value as it is. */
    fun stored(name: String, value: Json): Json = if (name == "operator") value.text?.trimmed.json ?: value else value

    private val comments = Pattern("\"([^\"]*)\"")

    /** The words a traveller chose in a value, tidied: the comments in opening hours, an operator, a charge's conditions and units. */
    fun freeWords(name: String, value: String): List<String> =
        when (name) {
            "opening_hours" -> comments.all(value).map { it.groups[1] }
            "operator" -> listOf(value)
            "charge", "charge_powered" -> listOf(Charge.read(value)?.unit)
            "charge_conditional" -> ChargeCondition.read(value).orEmpty().flatMap { listOf(it.condition, it.charge.unit) }
            else -> emptyList()
        }.filterNotNull().map(FeedbackText::tidyText).filter { it.isNotEmpty() }
}
