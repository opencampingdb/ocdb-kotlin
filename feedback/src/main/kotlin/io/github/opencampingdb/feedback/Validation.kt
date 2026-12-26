package io.github.opencampingdb.feedback

/**
 * The checks on what is sent, the same as the intake's own (`validate.ts` of
 * `@opencampingdb/ocdb-js/feedback`), so a refusal is known before anything is queued.
 * A change to one goes in the other.
 */
internal class Validation private constructor(private val now: Long) {
    /** What came of the checks. */
    sealed interface Result {
        /** The submission with only the fields the intake knows, as it is sent. */
        class Valid(val value: Json.Obj) : Result

        class Refused(val problems: List<String>) : Result
    }

    /** Problems found so far. */
    private val problems = ArrayList<String>()

    private fun need(condition: Boolean, problem: String) {
        if (!condition) problems += problem
    }

    /** An object as it is built. A field given no value is left out. */
    private class Fields {
        val map = LinkedHashMap<String, Json>()

        operator fun get(key: String) = map[key]

        operator fun set(key: String, value: Json?) {
            if (value != null) map[key] = value
        }

        fun copy(from: Json.Obj, vararg keys: String) = apply { for (key in keys) set(key, from[key]) }

        val json get() = Json.Obj(map)
    }

    // Submissions

    private fun check(json: Json): Result {
        val input = json.obj ?: return Result.Refused(listOf("body must be a JSON object"))
        for (key in input.keys) need(key in KNOWN, "unknown field $key")
        val type = input["type"].text
        if (type == "fee") return Result.Refused(listOf("fee reports are no longer collected: send the price the place publishes as a charge fact report"))
        if (type !in FEEDBACK_TYPES && type !in OWNER_TYPES || type == null) return refused("type must be one of ${(FEEDBACK_TYPES + OWNER_TYPES).joinToString(", ")}")
        // An owner's request has its own rules, which pass over a field they do not know.
        if (type in OWNER_TYPES) return Validation(now).owner(input, type)
        for (other in BODIES) if (other != type && !(other == "token" && type == "photo_hero")) need(input[other] == null, "$other is not allowed when type is $type")
        need(input["consent"].bool == true, "consent must be true")
        checkSender(input)
        val contributor = input["contributor"]
        need(contributor == null || contributor.text?.let(::isContributor) == true, "contributor must be 16 to 128 characters of letters, digits, _ and -")
        val place = input["place"]
        need(place == Json.Null || isPlaceId(place), "place must be an Open Camping DB id (ocdb_<ulid>) or null")
        val location = input["location"]?.let(::checkLocation)

        val value = Fields().copy(input, "place", "device", "contributor", "app_version")
        value["consent"] = true.json
        value["location"] = location
        value["type"] = type.json

        if (type in setOf("photo", "photo_erasure", "photo_removal", "photo_vote", "review_erasure")) need(contributor != null, "contributor is required for a $type")
        val proof = input["contributor_proof"]
        val isProof = proof.text?.let { it.length <= MAX_PROOF_LENGTH && proofText.matches(it) } == true
        if (proof != null) {
            if (type !in setOf("photo_erasure", "photo_removal", "review_erasure", "review")) {
                problems += "contributor_proof is not allowed when type is $type"
            } else {
                need(isProof, "contributor_proof must be a proof token from the app's server (<payload>.<signature>, base64url)")
            }
        }

        when (type) {
            "photo_erasure", "review_erasure" -> {
                need(place == Json.Null, "place must be null for a $type")
                need(input["location"] == null, "location is not allowed on a $type")
            }
            "report" -> {
                val report = checkReport(input["report"])
                value[type] = report
                report["kind"].text?.let { kind ->
                    val isNew = kind == "new_place"
                    need(!isNew || place == Json.Null, "place must be null for a new_place report")
                    need(!isNew || input["location"] != null, "location is required for a new_place report")
                    need(isNew || place != Json.Null, "place is required unless report.kind is new_place")
                    need(input["location"] == null || isNew || kind == "wrong_location", "location is only allowed on new_place and wrong_location reports")
                }
            }
            else -> {
                need(place != Json.Null, "place is required for a $type")
                need(input["location"] == null, "location is not allowed on a $type")
                if (type == "photo_hero") {
                    need(input["token"].text?.let(token::matches) == true, "token must be the 43 character token from the claim")
                    value["token"] = input["token"]
                }
                value[type] = when (type) {
                    "review" -> checkReview(input[type])
                    "review_report" -> checkContentReport(input[type], type, "review", "rev", reviewId, ReviewReportReason.entries.map { it.value })
                    "photo" -> checkPhoto(input[type])
                    "photo_report" -> checkContentReport(input[type], type, "photo", "pho", photoId, PhotoReportReason.entries.map { it.value })
                    "photo_removal" -> checkRemoval(input[type])
                    "photo_vote" -> checkVote(input[type])
                    "photo_hero" -> checkHero(input[type])
                    "check" -> checkCheck(input[type])
                    else -> null
                }
            }
        }
        if (isProof) value["contributor_proof"] = proof
        return finished(value)
    }

    private fun refused(problem: String): Result = Result.Refused(problems + problem)

    private fun finished(value: Fields): Result {
        lineProblems(value.json, "")
        return if (problems.isEmpty()) Result.Valid(value.json) else Result.Refused(problems)
    }

    private fun checkSender(input: Json.Obj) {
        need(input["device"].text?.let(uuid::matches) == true, "device must be a UUID")
        need(input["app_version"].text?.length in 1..32, "app_version must be a string of 1 to 32 characters")
    }

    /** Every text must be whole, and everything but notes, review text and descriptions on one line. */
    private fun lineProblems(value: Json, path: String, isLong: Boolean = false) {
        when (value) {
            is Json.Text ->
                if (!value.value.isWellFormed) need(false, "$path must be well formed text") else need(isLong || !lineBreaks.matches(value.value), "$path must be on one line")
            is Json.Arr -> value.values.forEachIndexed { i, item -> lineProblems(item, "$path[$i]") }
            is Json.Obj -> {
                val isDescription = path == "report" && value["kind"].text == "description"
                for ((key, field) in value.fields) {
                    lineProblems(field, if (path.isEmpty()) key else "$path.$key", key == "note" || key == "text" || key == "description" || isDescription && key == "value")
                }
            }
            else -> Unit
        }
    }

    private fun checkLocation(value: Json): Json? {
        if (value !is Json.Obj) {
            problems += "location must be an object with lat and lon"
            return null
        }
        val lat = value["lat"].number
        val lon = value["lon"].number
        need(lat != null && lat in -90.0..90.0, "location.lat must be a number from -90 to 90")
        need(lon != null && lon in -180.0..180.0, "location.lon must be a number from -180 to 180")
        if (lat == null || lon == null) return null
        return obj("lat" to Json.Num(coordinate(lat)), "lon" to Json.Num(coordinate(lon)))
    }

    // Reports

    private fun checkText(value: Json?, field: String): Json? {
        if (value == null) return null
        val text = value.text
        need(text != null, "$field must be a string")
        need(text == null || text.length <= 2000, "$field must be at most 2000 characters")
        return value.takeIf { text != null }
    }

    private fun checkReport(json: Json?): Json.Obj? {
        val value = json.obj
        if (value == null) {
            problems += "report must be an object"
            return null
        }
        val kind = value["kind"].text
        if (kind == null || kind !in REPORT_KINDS) {
            problems += "report.kind must be one of ${REPORT_KINDS.joinToString(", ")}"
            return null
        }
        val out = Fields()
        out["kind"] = kind.json
        checkFact(value, kind, out)
        if (kind == "commons_mismatch") {
            val file = value["file"].text
            if (file == null || file.trimmed.isEmpty() || codePoints(file).size > 255 || file.any { it < ' ' || it == '\u007f' }) {
                problems += "report.file must be the Commons file name, 1 to 255 characters on one line"
            } else if (isCommonsFileName(file.trimmed)) {
                out["file"] = file.trimmed.json
            } else {
                problems += "report.file must be a Commons file name with its extension, without a File: prefix, markup, a link or an email address"
            }
        } else {
            need(value["file"] == null, "report.file is only allowed when report.kind is commons_mismatch")
        }
        value["first_hand"]?.let { firstHand ->
            if (kind !in FIRST_HAND_KINDS) {
                problems += "report.first_hand is only allowed when report.kind is ${FIRST_HAND_KINDS.dropLast(1).joinToString(", ")} or ${FIRST_HAND_KINDS.last()}"
            } else if (FirstHand.entries.none { it.value == firstHand.text }) {
                problems += "report.first_hand must be seen_nearby or says_so, or left out"
            } else {
                out["first_hand"] = firstHand
            }
        }
        value["source"]?.let { source ->
            if (kind != "fact" && kind != "closed" && kind != "remove") {
                problems += "report.source is only allowed when report.kind is fact, closed or remove"
            } else if (source.text?.let(::isPublicAddress) != true) {
                problems += "report.source must be an https address on a public website, up to 500 characters"
            } else {
                out["source"] = source
            }
        }
        out["note"] = checkText(value["note"], "report.note")
        checkNewPlace(value, kind, out)
        return out.json
    }

    /** The part of a report that names a fact and its value, or a name or description. */
    private fun checkFact(value: Json.Obj, kind: String, out: Fields) {
        val name = value["fact"].text
        val names = FactRules.reportable.keys.joinToString(", ")
        when (kind) {
            "fact" -> {
                val isValid = FactRules.reportable[name]
                if (name == null || isValid == null) {
                    problems += "report.fact must be one of $names"
                    return
                }
                val given = value["value"]
                if (name in FactRules.RETIRED) {
                    problems += "report.fact ${FactRules.RETIRED[name]}"
                } else if (name == "address") {
                    val found = addressProblems(given, "report.value")
                    problems += found
                    if (found.isEmpty()) {
                        out["fact"] = name.json
                        out["value"] = trimmedAddress(given.obj!!)
                    }
                } else if (given != null && isValid(given)) {
                    out["fact"] = name.json
                    out["value"] = FactRules.stored(name, given)
                } else {
                    problems += "report.value ${FactRules.hoursProblem(name, given) ?: "is not a valid value for $name"}"
                }
            }
            "contact" -> {
                if (name in FactRules.CONTACTS) out["fact"] = name.json else problems += "report.fact must be one of ${FactRules.CONTACTS.joinToString(", ")}"
                need(value["value"] == null, "report.value is not allowed when report.kind is contact")
            }
            "doubt", "clear" -> {
                if (name !in FactRules.reportable || kind == "doubt" && name in FactRules.CONTACTS) {
                    problems += if (kind == "doubt") "report.fact must be a fact other than a contact or the address (use the contact kind for those)" else "report.fact must be one of $names"
                } else if (name in FactRules.RETIRED) {
                    problems += "report.fact ${FactRules.RETIRED[name]}"
                } else {
                    out["fact"] = value["fact"]
                }
                need(value["value"] == null, "report.value is not allowed when report.kind is $kind")
            }
            "name", "description" -> {
                val most = if (kind == "name") 300 else 500
                need(value["fact"] == null, "report.fact is only allowed when report.kind is fact, contact, doubt or clear")
                val text = value["value"].text
                if (text == null || text.trimmed.isEmpty() || text.length > most) {
                    problems += "report.value must be the $kind, 1 to $most characters"
                } else if (ContactDetail.find(text).isNotEmpty()) {
                    problems += "report.value must not hold an email address, phone number or link"
                } else {
                    out["value"] = text.trimmed.json
                }
            }
            else -> need(
                value["fact"] == null && value["value"] == null,
                "report.fact and report.value are only allowed when report.kind is fact, name or description, and report.fact on contact, doubt or clear",
            )
        }
    }

    /** The parts of a report that say why, and those that only a new place has. */
    private fun checkNewPlace(value: Json.Obj, kind: String, out: Fields) {
        val isNew = kind == "new_place"
        value["name"]?.let { if (isNew) out["name"] = checkNewPlaceName(it) else problems += "report.name is only allowed when report.kind is new_place" }
        need(kind != "kind" || value["place_kind"] != null, "report.place_kind is required when report.kind is kind")
        value["place_kind"]?.let { placeKind ->
            if (!isNew && kind != "kind") {
                problems += "report.place_kind is only allowed when report.kind is new_place or kind"
            } else if (placeKind.text?.let(kindCode::matches) != true) {
                problems += "report.place_kind must be a kind code from data/schema/kinds.json"
            } else {
                out["place_kind"] = placeKind
            }
        }
        if (kind == "remove" || kind == "contact") {
            val reasons = if (kind == "remove") RemovalReason.entries.map { it.value } else ContactReportReason.entries.map { it.value }
            if (value["reason"].text in reasons) out["reason"] = value["reason"] else problems += "report.reason must be one of ${reasons.joinToString(", ")}"
        } else {
            need(value["reason"] == null, "report.reason is only allowed when report.kind is remove or contact")
        }
        for (field in listOf("contacts", "address", "description", "fee")) {
            val given = value[field] ?: continue
            if (!isNew) {
                problems += "report.$field is only allowed when report.kind is new_place"
                continue
            }
            when (field) {
                "contacts" -> out[field] = checkContacts(given)
                "address" -> {
                    val found = addressProblems(given, "report.address")
                    problems += found
                    if (found.isEmpty()) out[field] = trimmedAddress(given.obj!!)
                }
                "description" -> {
                    val text = given.text
                    if (text == null || text.trimmed.isEmpty() || text.length > 500) {
                        problems += "report.description must be the description, 1 to 500 characters"
                    } else if (ContactDetail.find(text).isNotEmpty()) {
                        problems += "report.description must not hold an email address, phone number or link"
                    } else {
                        out[field] = text.trimmed.json
                    }
                }
                else -> if (FactRules.reportable.getValue("fee")(given)) out[field] = given else problems += "report.fee is not a valid value for fee"
            }
        }
    }

    private fun checkNewPlaceName(value: Json): Json? {
        val name = value.text
        if (name == null || name.trimmed.isEmpty() || name.length > 300) {
            problems += "report.name must be the name, 1 to 300 characters"
            return null
        }
        if (ContactDetail.find(name).isNotEmpty()) {
            problems += "report.name must not hold an email address, phone number or link"
            return null
        }
        FeedbackText.problem(FeedbackText.tidyName(name))?.let {
            problems += "report.name must pass the text checks (${it.value})"
            return null
        }
        return name.trimmed.json
    }

    private fun checkContacts(json: Json): Json? {
        val names = listOf("phone", "website", "email")
        val value = json.obj
        if (value == null || !names.containsAll(value.keys)) {
            problems += "report.contacts may hold only phone, website and email"
            return null
        }
        if (value.keys.isEmpty()) {
            problems += "report.contacts must hold at least one of phone, website and email"
            return null
        }
        val out = Fields()
        for (name in names) {
            val given = value[name] ?: continue
            if (FactRules.reportable.getValue(name)(given)) out[name] = given else problems += "report.contacts.$name is not a valid value for $name"
        }
        return out.json
    }

    // Reviews, checks and photos

    private fun fields(value: Json?, field: String): Json.Obj? = value.obj.also { need(it != null, "$field must be an object") }

    private fun known(value: Json.Obj, field: String, vararg names: String) {
        for (key in value.keys) need(key in names, "unknown field $field.$key")
    }

    private fun checkReview(json: Json?): Json? {
        val value = fields(json, "review") ?: return null
        need(value["stars"].number in STARS, "review.stars must be a whole number from 1 to 5")
        val text = checkText(value["text"].takeIf { it != Json.Null } ?: "".json, "review.text")
        val visited = value["visited"].text
        if (visited != null && isYearMonth(visited)) {
            need(visited <= latestDate(now).take(7), "review.visited must not be in the future")
        } else {
            problems += "review.visited must be YYYY-MM"
        }
        val nearby = value["visited_nearby"]
        need(nearby == null || nearby.bool == true, "review.visited_nearby must be true, or left out")
        return obj("stars" to value["stars"], "text" to (text ?: "".json), "visited" to value["visited"], "visited_nearby" to nearby)
    }

    private fun checkCheck(json: Json?): Json? {
        val value = fields(json, "check") ?: return null
        val visited = value["visited"].text
        if (visited != null && isDate(visited)) {
            need(visited <= latestDate(now), "check.visited must not be in the future")
        } else {
            problems += "check.visited must be YYYY-MM-DD"
        }
        need(value["still_there"].bool != null, "check.still_there must be true or false")
        need(value["nearby"] == null || value["nearby"].bool == true, "check.nearby must be true, or left out")
        return Fields().copy(value, "visited", "still_there", "nearby").json
    }

    /** A report of a published review or photo. */
    private fun checkContentReport(json: Json?, field: String, item: String, prefix: String, id: Pattern, reasons: List<String>): Json? {
        val value = fields(json, field) ?: return null
        need(value[item].text?.let(id::matches) == true, "$field.$item must be a $item id (${prefix}_<ulid>)")
        need(value["reason"].text in reasons, "$field.reason must be one of ${reasons.joinToString(", ")}")
        return Fields().copy(value, item, "reason").json
    }

    private fun checkRemoval(json: Json?): Json? {
        val value = fields(json, "photo_removal") ?: return null
        known(value, "photo_removal", "photo")
        need(value["photo"].text?.let(photoId::matches) == true, "photo_removal.photo must be a photo id (pho_<ulid>)")
        return Fields().copy(value, "photo").json
    }

    /** The photo or Commons file a vote or a hero choice names. */
    private fun checkPhotoTarget(value: Json.Obj, field: String) {
        if (value["photo"] != null) {
            need(value["photo"].text?.let(photoId::matches) == true, "$field.photo must be a photo id (pho_<ulid>)")
        } else if (value["commons"] != null) {
            need(value["commons"].text?.let(::isCommonsFileName) == true, "$field.commons must be a Commons file name, without File:")
        }
    }

    private fun checkVote(json: Json?): Json? {
        val value = fields(json, "photo_vote") ?: return null
        known(value, "photo_vote", "photo", "commons", "vote", "helpful")
        if (value["photo"] != null && value["commons"] != null) {
            problems += "photo_vote takes photo or commons, not both"
        } else if (value["photo"] == null && value["commons"] == null) {
            problems += "photo_vote needs photo or commons"
        } else {
            checkPhotoTarget(value, "photo_vote")
        }
        var vote = value["vote"]
        // An older SDK sends helpful: true or false, read as helpful or none.
        if (value["helpful"] != null) {
            val helpful = value["helpful"].bool
            if (vote != null) {
                problems += "photo_vote takes vote or helpful, not both"
            } else if (helpful != null) {
                vote = (if (helpful) "helpful" else "none").json
            } else {
                problems += "photo_vote.helpful must be true or false"
            }
        } else {
            need(PhotoVote.entries.any { it.value == vote.text }, "photo_vote.vote must be helpful, not_helpful or none")
        }
        return Fields().copy(value, "photo", "commons").also { it["vote"] = vote }.json
    }

    private fun checkHero(json: Json?): Json? {
        val value = fields(json, "photo_hero") ?: return null
        val choices = arrayOf("photo", "commons", "none")
        known(value, "photo_hero", *choices)
        val given = choices.filter { value[it] != null }
        when {
            given.isEmpty() -> problems += "photo_hero needs one of photo, commons or none"
            given.size > 1 -> problems += "photo_hero takes one of photo, commons or none"
            given[0] == "none" -> need(value["none"].bool == true, "photo_hero.none must be true")
            else -> checkPhotoTarget(value, "photo_hero")
        }
        return Fields().copy(value, *choices).json
    }

    private fun isFocus(json: Json): Boolean {
        val value = json.obj
        return value != null && value.keys.size == 2 && listOf("x", "y").all { key -> value[key].number?.let { it in 0.0..1.0 && thousandths(it) == it } == true }
    }

    private fun checkPhoto(json: Json?): Json? {
        val value = fields(json, "photo") ?: return null
        val names = arrayOf("full_sha256", "full_bytes", "thumb_sha256", "thumb_bytes", "focus", "caption", "taken")
        known(value, "photo", *names)
        need(value["focus"]?.let(::isFocus) != false, "photo.focus must be an object with only x and y, each a number from 0 to 1 with at most 3 decimal places")
        value["caption"]?.let { caption -> (if (caption is Json.Text) captionProblem(caption.value) else "must be a string")?.let { problems += "photo.caption $it" } }
        value["taken"]?.let { taken -> (if (taken is Json.Text) takenProblem(taken.value, now) else "must be YYYY-MM")?.let { problems += "photo.taken $it" } }
        for (name in listOf("full", "thumb")) need(value["${name}_sha256"].text?.let(sha256::matches) == true, "photo.${name}_sha256 must be a lower case hex SHA-256")
        for ((name, most) in listOf("full" to MAX_PHOTO_BYTES, "thumb" to MAX_THUMBNAIL_BYTES)) {
            val bytes = value["${name}_bytes"].number
            need(bytes != null && bytes % 1.0 == 0.0 && bytes in 1.0..most.toDouble(), "photo.${name}_bytes must be a whole number from 1 to $most")
        }
        return Fields().copy(value, *names).json
    }

    // Owners

    private fun owner(input: Json.Obj, type: String): Result {
        val allowed = when (type) {
            "owner_claim" -> listOf("owner", "claim")
            "owner_listing" -> listOf("owner", "claim", "listing", "location")
            else -> listOf("token", "update")
        }
        for (key in OWNER_BODIES) if (key !in allowed) need(input[key] == null, "$key is not allowed when type is $type")
        need(input["terms_accepted"].bool == true, "terms_accepted must be true")
        checkSender(input)
        val value = Fields().copy(input, "device", "app_version", "terms_accepted", "type", "place")
        val needsPlace = "place is required: an Open Camping DB id (ocdb_<ulid>)"
        if (type == "owner_update") {
            need(isPlaceId(input["place"]), needsPlace)
            need(input["token"].text?.let(token::matches) == true, "token must be the 43 character token from the claim")
            value["token"] = input["token"]
            value["update"] = checkUpdate(input["update"])
            return finished(value)
        }
        val owner = checkOwner(input["owner"])
        value["owner"] = owner
        val proofUrl = input["claim"]["proof_url"]
        need(proofUrl.text?.let(::isPublicAddress) == true, "claim.proof_url must be an https address on a public website, up to 500 characters")
        if (proofUrl != null) value["claim"] = obj("proof_url" to proofUrl)
        if (type == "owner_listing") {
            need(input["place"] == Json.Null, "place must be null for an owner_listing")
            need(input["location"] != null, "location is required for an owner_listing")
            value["location"] = input["location"]?.let(::checkLocation)
            val listing = input["listing"].obj
            need(listing != null, "listing must be an object")
            val name = checkName(listing["name"], "listing.name")
            val description = checkDescription(listing["description"], "listing.description")
            val facts = checkOwnerFacts(listing["facts"].takeIf { it != Json.Null } ?: obj(), "listing.facts")
            need(facts["booking_url"] != null || facts["phone"] != null, "listing.facts needs a booking_url or phone so guests can book with the owner")
            value["listing"] = obj("name" to name, "description" to description, "facts" to facts)
            if (value["location"] == null || name == null) return Result.Refused(problems)
        } else {
            need(isPlaceId(input["place"]), needsPlace)
        }
        return if (owner == null) Result.Refused(problems) else finished(value)
    }

    private fun checkOwner(json: Json?): Json? {
        val value = json.obj
        if (value == null) {
            problems += "owner must be an object with name and email"
            return null
        }
        val name = value["name"].text
        val email = value["email"].text
        need(name != null && name.trimmed.isNotEmpty() && name.length <= 100, "owner.name must be 1 to 100 characters")
        need(email != null && FactRules.isEmail(email), "owner.email must be an email address")
        return obj("name" to name?.trimmed.json, "email" to email?.trimmed.json)
    }

    private fun checkOwnerFacts(json: Json, field: String): Json.Obj {
        val out = Fields()
        for ((name, given) in fields(json, field)?.fields.orEmpty()) {
            val isValid = FactRules.owned[name]
            when {
                name in FactRules.RETIRED -> problems += "$field.${FactRules.RETIRED[name]}"
                isValid == null -> problems += "$field.$name is not a fact an owner can set"
                isValid(given) -> out[name] = FactRules.stored(name, given)
                else -> problems += "$field.$name ${FactRules.hoursProblem(name, given) ?: "is not a valid value"}"
            }
        }
        return out.json
    }

    private fun checkDescription(value: Json?, field: String): Json? {
        if (value == null) return null
        val text = value.text
        if (text == null || text.length > 500) {
            problems += "$field must be text of at most 500 characters"
            return null
        }
        need(ContactDetail.find(text).isEmpty(), "$field must not hold an email address, phone number or link: use the phone, website and booking_url fields")
        return value
    }

    private fun checkName(value: Json?, field: String): Json? {
        val name = value.text
        if (name == null || name.trimmed.isEmpty() || name.length > 100) {
            problems += "$field must be 1 to 100 characters"
            return null
        }
        return name.trimmed.json
    }

    private fun checkUpdate(json: Json?): Json? {
        val value = fields(json, "update") ?: return null
        known(value, "update", "facts", "description", "status", "reopens", "name", "location")
        need(value.keys.isNotEmpty(), "update must change something")
        val out = Fields()
        out["facts"] = value["facts"]?.let { checkOwnerFacts(it, "update.facts") }
        out["description"] = checkDescription(value["description"], "update.description")
        val status = value["status"].text
        val isClosing = status == "temporarily_closed"
        need(value["status"] == null || status == "open" || isClosing, "update.status must be open or temporarily_closed")
        out["status"] = value["status"]
        need(!isClosing || value["reopens"] != null, "update.reopens is required when status is temporarily_closed")
        value["reopens"]?.let { reopens ->
            if (isClosing) {
                need(reopens.text?.let(::isDate) == true, "update.reopens must be YYYY-MM-DD")
                out["reopens"] = reopens
            } else {
                problems += "update.reopens is only allowed with status temporarily_closed"
            }
        }
        if (value["name"] != null) out["name"] = checkName(value["name"], "update.name")
        out["location"] = value["location"]?.let(::checkLocation)
        return out.json
    }

    companion object {
        val placeId = Pattern("^ocdb_[0-9A-HJKMNP-TV-Z]{26}$")
        private val reviewId = Pattern("^rev_[0-9A-HJKMNP-TV-Z]{26}$")
        val photoId = Pattern("^pho_[0-9A-HJKMNP-TV-Z]{26}$")
        val feedbackId = Pattern("^fb_[0-9A-HJKMNP-TV-Z]{26}$")
        val uuid = Pattern("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", ignoresCase = true)
        val idempotencyKey = Pattern("^[A-Za-z0-9_\\-]{16,128}$")
        private val sha256 = Pattern("^[0-9a-f]{64}$")
        private val token = Pattern("^[A-Za-z0-9_\\-]{43}$")
        private val proofText = Pattern("^[A-Za-z0-9_\\-]+\\.[A-Za-z0-9_\\-]+$")
        private val yearMonth = Pattern("^(\\d{4})-(0[1-9]|1[0-2])$")
        private val date = Pattern("^(\\d{4})-(0[1-9]|1[0-2])-(0[1-9]|[12]\\d|3[01])$")
        private val kindCode = Pattern("^[a-z][a-z_]{1,39}$")
        private val lineBreaks = Pattern("[\\u0085\\u2028\\u2029]")
        private const val MAX_PROOF_LENGTH = 2048
        const val MAX_PHOTO_BYTES = 1_500_000
        const val MAX_THUMBNAIL_BYTES = 200_000

        private val FEEDBACK_TYPES =
            listOf("report", "review", "check", "review_report", "photo", "photo_report", "photo_erasure", "photo_removal", "photo_vote", "photo_hero", "review_erasure", "withdraw")
        private val OWNER_TYPES = listOf("owner_claim", "owner_listing", "owner_update")
        private val REPORT_KINDS =
            listOf("closed", "reopened", "fact", "wrong_location", "new_place", "other", "name", "description", "kind", "remove", "contact", "doubt", "clear", "commons_mismatch")
        private val FIRST_HAND_KINDS = listOf("fact", "doubt", "name", "closed", "reopened", "kind", "wrong_location", "remove")

        /** The fields that hold one type's own part. */
        private val BODIES = listOf(
            "report", "review", "check", "review_report", "photo", "photo_report", "photo_removal", "photo_vote", "photo_hero", "terms_accepted", "token", "owner", "claim", "listing", "update",
        )
        private val OWNER_BODIES = listOf(
            "report", "review", "check", "review_report", "photo", "photo_report", "photo_removal", "photo_vote", "photo_hero", "contributor", "contributor_proof", "token", "owner", "claim",
            "listing", "update", "location",
        )
        private val KNOWN = (BODIES + listOf("type", "place", "location", "device", "contributor", "app_version", "consent", "contributor_proof")).toSet()
        private val STARS = setOf(1.0, 2.0, 3.0, 4.0, 5.0)

        /** Checks a whole submission. */
        fun submission(input: Json, now: Long): Result = Validation(now).check(input)

        // Ids, dates and places

        fun isPlaceId(value: Json?): Boolean = value.text?.let(placeId::matches) == true

        fun isContributor(text: String): Boolean = idempotencyKey.matches(text)

        fun isDate(text: String): Boolean {
            val (year, month, day) = (date.first(text) ?: return false).groups.drop(1).map { it!!.toInt() }
            val isLeap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
            return day <= (if (month == 2 && !isLeap) 28 else OpeningHoursParser.MONTH_DAYS[month - 1])
        }

        fun isYearMonth(text: String): Boolean = yearMonth.matches(text)

        /**
         * The latest day a traveller can have reached, `YYYY-MM-DD`: the day
         * already started somewhere (UTC+14), as a visit is the traveller's own date.
         */
        fun latestDate(now: Long): String = Timestamp.text(now + 14 * Timestamp.HOUR).take(10)

        /** A latitude or longitude as it is sent: rounded to 6 decimal places, about 11 cm. */
        fun coordinate(value: Double): Double = Math.floor(value * 1e6 + 0.5) / 1e6

        fun thousandths(value: Double): Double = Math.floor(value * 1000 + 0.5) / 1000

        fun captionProblem(caption: String): String? =
            when {
                caption.trimmed.isEmpty() -> "must not be empty"
                caption.length > 200 -> "must be at most 200 characters"
                caption.any { it in "\r\n\u2028\u2029" } -> "must be one line"
                else -> null
            }

        fun takenProblem(taken: String, now: Long): String? =
            when {
                !isYearMonth(taken) -> "must be YYYY-MM"
                taken > latestDate(now).take(7) -> "must not be in the future"
                taken < "1990-01" -> "must not be before 1990-01"
                else -> null
            }

        // Addresses, links and files

        private val ADDRESS_TEXTS = listOf("unit", "housenumber", "street", "place", "suburb")
        private val STATES = listOf("NSW", "VIC", "QLD", "SA", "WA", "TAS", "NT", "ACT")
        private val anyLetter = Pattern("\\p{L}")
        private val fourDigits = Pattern("^\\d{4}$")

        fun addressProblems(json: Json?, field: String): List<String> {
            val value = json.obj ?: return listOf("$field must be an object")
            val problems = ArrayList<String>()
            for (key in value.keys) if (key !in ADDRESS_TEXTS && key != "state" && key != "postcode") problems += "unknown field $field.$key"
            if (value["street"] == null && value["place"] == null) problems += "$field must have a street or a place"
            for (name in ADDRESS_TEXTS) {
                val given = value[name] ?: continue
                val text = given.text
                if (text == null || text.trimmed.isEmpty() || text.length > 100) {
                    problems += "$field.$name must be 1 to 100 characters"
                } else if (ContactDetail.find(text).isNotEmpty()) {
                    problems += "$field.$name must not hold an email address, phone number or link"
                } else if (anyLetter.matches(text)) {
                    // A house number of digits alone is not text to check: it would read as keyboard mashing.
                    FeedbackText.problem(FeedbackText.tidyName(text))?.let { problems += "$field.$name must pass the text checks (${it.value})" }
                }
            }
            if (value["state"] != null && value["state"].text !in STATES) problems += "$field.state must be one of ${STATES.joinToString(", ")}"
            if (value["postcode"] != null && value["postcode"].text?.let(fourDigits::matches) != true) problems += "$field.postcode must be four digits"
            return problems
        }

        private fun trimmedAddress(value: Json.Obj): Json {
            val out = Fields()
            for (name in ADDRESS_TEXTS) out[name] = value[name].text?.trimmed.json
            return out.copy(value, "state", "postcode").json
        }

        private val localName = Pattern("\\.(local|localhost|internal|home|lan)$")
        private val numbers = Pattern("^[\\d.]+$")

        /** The address when it is https on a public host name. IP addresses and local names are refused. */
        fun publicAddress(text: String): WebAddress? {
            val address = (if (text.length <= 500) WebAddress.read(text) else null) ?: return null
            // A name may end in one dot, which means the same name.
            val host = address.host.removeSuffix(".")
            val isPublic = '.' in host && !localName.matches(host) && !numbers.matches(host) && !host.startsWith('[')
            return address.takeIf { isPublic && it.scheme == "https" && !it.hasUser && it.port == null }
        }

        fun isPublicAddress(text: String): Boolean = publicAddress(text) != null

        /** A host as Open Camping DB compares hosts: without final dots or a leading `www.`. */
        fun comparable(host: String): String = host.trimEnd('.').removePrefix("www.")

        private val filePrefix = Pattern("^(?:file|image)\\s*:", ignoresCase = true)
        private val fileMarkup = Pattern("[\\u0000-\\u001f\\u007f-\\u009f\\u2028\\u2029#<>\\[\\]\\{\\}|`]")
        private val fileExtension = Pattern("\\.[A-Za-z0-9]{2,5}$")

        fun isCommonsFileName(file: String): Boolean =
            file.isNotEmpty() && codePoints(file).size <= 255 && file == file.trimmed && !filePrefix.matches(file) && !fileMarkup.matches(file) && file.isWellFormed && fileExtension.matches(file) &&
                ContactDetail.find(file).none { it != ContactDetail.PHONE }
    }
}
