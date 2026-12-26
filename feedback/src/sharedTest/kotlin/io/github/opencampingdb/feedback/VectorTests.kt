package io.github.opencampingdb.feedback

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opencampingdb.places.Place
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Date
import kotlin.io.encoding.Base64

/** What `@opencampingdb/ocdb-js/feedback` answers, written by `scripts/make-feedback-vectors.mjs` of ocdb-swift. */
@RunWith(AndroidJUnit4::class)
class VectorTests {
    /** Holds `answer` to every case of a table, and shows the first few that differ. */
    private fun hold(table: String, answer: (Json) -> Json) {
        val cases = vectors[table].array.orEmpty()
        assertTrue(table, cases.isNotEmpty())
        val wrong = cases.mapNotNull { one ->
            val (input, expected) = one.array!!
            val given = answer(input)
            if (given == expected) null else "${input.written}\n  gives ${given.written}\n  not   ${expected.written}"
        }
        assertTrue("${wrong.size} of ${cases.size} in $table differ:\n${wrong.take(8).joinToString("\n")}", wrong.isEmpty())
    }

    private fun text(value: String?): Json = value.json ?: Json.Null

    private fun Json.at(i: Int) = array!![i]

    private fun number(value: Long?): Json = value?.let { Json.Num(it.toDouble()) } ?: Json.Null

    @Test fun openingHours() {
        hold("hoursProblem") { text(OpeningHours.problem(it.text!!)) }
        hold("openMonths") { text(OpeningHours.openMonths(it.text!!)) }
        hold("withoutOpenMonths") { text(OpeningHours.withoutOpenMonths(it.text!!)) }
        hold("withOpenMonths") { text(OpeningHours.withOpenMonths(it.at(0).text!!, it.at(1).text!!)) }
        hold("monthsInRange") { range -> Json.Arr(OpeningHours.monthsIn(range.text!!).map(Json::number)) }
    }

    @Test fun charges() {
        fun json(charge: Charge) = obj("amount" to Json.Num(charge.amount), "currency" to charge.currency.json, "unit" to charge.unit.json, "per" to charge.per?.value.json)
        hold("charge") { Charge.read(it.text!!)?.let(::json) ?: Json.Null }
        hold("chargeConditions") { input -> ChargeCondition.read(input.text!!)?.map { obj("charge" to json(it.charge), "condition" to it.condition.json) }?.let { Json.Arr(it) } ?: Json.Null }
    }

    @Test fun texts() {
        // The order the package finds them in.
        fun json(found: Set<ContactDetail>) = Json.list(found.sorted().map { it.value })
        hold("contactDetails") { json(ContactDetail.find(it.text!!)) }
        hold("contactDetailsInHours") { json(ContactDetail.findInHours(it.text!!)) }
        hold("tidyName") { text(FeedbackText.tidyName(it.text!!)) }
        hold("tidyText") { text(FeedbackText.tidyText(it.text!!)) }
        hold("tidyCaption") { text(FeedbackText.tidyCaption(it.text!!)) }
        hold("textProblem") { text(FeedbackText.problem(it.text!!)?.value) }
        hold("formatPhone") { text(FeedbackText.formatPhone(it.text!!)) }
    }

    @Test fun links() {
        hold("contactProblem") { text(FeedbackLinks.contactProblem(it.at(0).text!!, it.at(1))) }
        hold("sourceProblem") { text(FeedbackLinks.sourceProblem(it.at(0).text!!, it.at(1).text)) }
        hold("evidenceProblem") { text(FeedbackLinks.evidenceProblem(it.text!!)) }
        hold("endpoint") { FeedbackOptions.isIntakeEndpoint(it.text!!).json }
    }

    @Test fun facts() {
        hold("factValue") { input ->
            val name = input.at(0).text!!
            val value = input.at(1)
            val words = value.text?.let { FactRules.freeWords(name, it) }.orEmpty()
            Json.Arr(listOf(FactRules.reportable[name]?.invoke(value)?.json ?: Json.Null, FactRules.owned[name]?.invoke(value)?.json ?: Json.Null, Json.list(words)))
        }
        val lists = listOf(FactName.reportable, FactName.ownerSettable, FactName.contacts, FactName.siteFeatures)
        assertEquals(vectors["factNames"].array!!.take(4), lists.map { names -> Json.list(names.map { it.value }) })
        assertEquals(
            vectors["consent"],
            Json.list(listOf(FeedbackConsent.TITLE, FeedbackConsent.TEXT, FeedbackConsent.LEARN_MORE_URL, FeedbackConsent.OWNER_TERMS_URL, FeedbackConsent.OWNER_TERMS_SUMMARY)),
        )
    }

    @Test fun submissions() {
        val now = vectors["now"].number!!.toLong()
        hold("submission") {
            when (val result = Validation.submission(it, now)) {
                is Validation.Result.Valid -> obj("value" to result.value)
                is Validation.Result.Refused -> obj("errors" to Json.list(result.problems))
            }
        }
        hold("addressProblems") { Json.list(Validation.addressProblems(it, "address")) }
        hold("takenMonth") { text(PhotoDetails.monthOfExif(it.text!!, Date(now))) }
    }

    /** The vectors hold no half pairs, which Swift's text cannot. */
    @Test fun halfAnEmojiIsRefused() {
        fun problems(report: Json) = (Validation.submission(submissionWith(report), vectorsNow) as? Validation.Result.Refused)?.problems
        assertEquals(listOf("report.value must be well formed text"), problems(obj("kind" to "description".json, "value" to "Quiet \ud83c".json)))
        assertEquals(listOf("report.note must be well formed text"), problems(obj("kind" to "other".json, "note" to "\udfd5 is there".json)))
        assertEquals(null, problems(obj("kind" to "other".json, "note" to "\ud83c\udfd5 is there".json)))
        assertEquals(listOf(true, false), listOf("Camp \ud83c\udfd5.jpg", "Camp \ud83c.jpg").map(Validation::isCommonsFileName))
    }

    private fun submissionWith(report: Json) =
        obj("type" to "report".json, "place" to PLACE.json, "device" to "0123abcd-0000-4000-8000-00000000000a".json, "app_version" to "1".json, "consent" to true.json, "report" to report)

    @Test fun aHiddenCharacterDoesNotHideAHost() {
        fun problem(link: String) = FeedbackLinks.contactProblem(FactName.WEBSITE, FactValue.Text(link))
        for (host in listOf("bit.ly.", "bit\ufe0f.ly", "bit\u034f.ly", "bit\u2064.ly", "bit.ly\udb40\udd01")) assertEquals(host, "must not be a link shortener", problem("https://$host/x"))
        for (host in listOf("bit\u3164.ly", "bit\uffa0.ly", "\u2ff0.com", "\u2024com.x", "bit\ufe12ly.com", "\u05d0bit.ly", "bit\ufffd.ly", "a\u200db.com")) assertEquals(host, "must be an https address on a public website", problem("https://$host/x"))
        for (host in listOf("\u0915\u094d\u200d\u0937.com", "\u05d0\u05d11.com")) assertEquals(host, null, problem("https://$host"))
        assertEquals(null, FeedbackLinks.contactProblem(FactName.FACEBOOK, FactValue.Text("https://www.facebook.com./x")))
    }

    @Test fun aPlaceNowhereIsLeftOut() {
        fun places(lat: String) = RecentList.read("""{"places":[{"id":"$PLACE","location":{"lat":$lat,"lon":150},"standing":"new","added":"2026-11-01T00:00:00Z"}]}""").places.size
        assertEquals(listOf(1, 0, 0), listOf("-30", "91", "1e999").map(::places))
    }

    @Test fun times() {
        hold("dataVersionTime") { number(Timestamp.dataVersion(it.text!!)) }
        hold("time") { number(Timestamp.read(it.text!!)) }
        hold("timeText") { text(Timestamp.text(Math.floor(it.number!!).toLong())) }
    }

    @Test fun standings() {
        hold("standing") { input ->
            val adder = input["contributor"]
            val moderator = input["moderator"]
            val evidence = NewPlaceEvidence(
                input["added"].time!!,
                NewPlaceEvidence.Adder(adder["device"].text!!, adder["source"].text, adder["blocked"].bool!!),
                input["checks"].array!!.map { NewPlaceEvidence.Check(it["device"].text!!, it["source"].text, it["stillThere"].bool!!, it["nearby"].bool!!, it["day"].time!!) },
                input["reports"].array!!.map { NewPlaceEvidence.Report(it["device"].text!!, it["source"].text, it["day"].time!!) },
                input["withdrawnAt"].time,
                input["duplicateOf"].text,
                moderator["at"].time?.let { if (moderator["action"].text == "hide") NewPlaceEvidence.Moderation.Hidden(it) else NewPlaceEvidence.Moderation.Restored(it) },
            )
            text(evidence.standing(input["now"].time!!).value)
        }
    }

    @Test fun recentChanges() {
        val place = Place.fromRecord(vectors["recentPlace"]!!.written)
        hold("recentChanges") { input ->
            val list = RecentList.read(obj("places" to Json.Arr(emptyList()), "changes" to input.at(0), "unconfirmed_values" to input.at(2)).written)
            val changed = place.withRecentChanges(list.changes, input.at(1).text!!)
            obj("place" to Json.read(changed.record), "unconfirmed" to Json.list(changed.unconfirmedValues(list.unconfirmedValues).map { it.fact.value }))
        }
    }

    @Test fun jpegs() {
        hold("jpeg") { input ->
            val data = Base64.decode(input.text!!)
            obj(
                "size" to (Jpeg.size(data)?.let { Json.Arr(listOf(Json.number(it.width), Json.number(it.height))) } ?: Json.Null),
                "metadata" to Json.list(Jpeg.metadata(data).map { it.value }),
                "stripped" to Base64.encode(Jpeg.withoutMetadata(data)).json,
            )
        }
    }
}
