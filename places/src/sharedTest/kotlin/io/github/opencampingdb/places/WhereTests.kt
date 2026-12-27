package io.github.opencampingdb.places

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Calendar
import java.util.GregorianCalendar

private val KNOWN = setOf("cost", "dogs", "month", "has", "hasNot", "vehicle", "roads", "minNights", "nearWater", "states", "ids", "notIds", "confirmedOnly", "includeUnknown")

/** The filters of a shared case. */
internal fun filters(json: JSONObject): Where {
    assertTrue(KNOWN.containsAll(json.keys().asSequence().toSet()))
    fun set(key: String) = json.optJSONArray(key)?.strings()?.toSet()
    fun word(key: String) = if (json.has(key)) json.getString(key).uppercase() else null
    fun number(key: String) = if (json.has(key)) json.getInt(key) else null
    return Where(
        cost = word("cost")?.let(Where.Cost::valueOf),
        dogs = word("dogs")?.let(Where.Dogs::valueOf),
        month = number("month"),
        has = set("has").orEmpty().map(::YesNoFact).toSet(),
        hasNot = set("hasNot").orEmpty().map(::YesNoFact).toSet(),
        vehicle = word("vehicle")?.let(Where.Vehicle::valueOf),
        roads = word("roads")?.let { mapOf("2WD" to Where.Roads.TWO_WHEEL_DRIVE).getValue(it) },
        minNights = number("minNights"),
        nearWater = json.optJSONObject("nearWater")?.let { Where.NearWater(Where.NearWater.Kind.valueOf(it.getString("kind").uppercase()), it.getInt("withinM")) },
        states = set("states"),
        ids = set("ids"),
        notIds = set("notIds").orEmpty(),
        confirmedOnly = json.optBoolean("confirmedOnly"),
        includeUnknown = set("includeUnknown").orEmpty().map { Where.UnknownFilter.valueOf(it.uppercase()) }.toSet(),
    )
}

/** The fixture's first place with these fields instead. */
private fun camp(fields: Map<String, Any?>): JSONObject = fixturePlaces()[0].apply { for ((key, value) in fields) put(key, value ?: JSONObject.NULL) }

private fun at(lat: Double, lon: Double) = JSONObject().put("lat", lat).put("lon", lon)

@RunWith(AndroidJUnit4::class)
class WhereTests {
    private val route = listOf(Location(-35.1, 149.0), Location(-34.0, 149.0))

    /** The cases are the same in the JavaScript and Swift packages. */
    @Test fun givesTheSamePlacesFromEveryCall() = test {
        val fixture = JSONObject(fixture("where.json").decodeToString())
        // As whole records, a kilometre apart to the north, every other one called Wattle.
        val records = fixture.getJSONArray("places").objects().mapIndexed { i, place ->
            val record = camp(
                mapOf(
                    "kind" to if (place.optString("group") != "overnight") "dump_point" else if (i % 3 == 0) "free_camp" else "campground",
                    "name" to if (i % 2 == 1) "Wattle $i" else null,
                    "location" to at(-35 + i / 111.0, 149.0),
                    "state" to if (i % 2 == 1) "NSW" else "QLD",
                ),
            )
            for (key in place.keys()) record.put(key, place.get(key))
            record
        }
        val order = records.map { it.getString("id") }
        val places = opened(release(places = records)).places
        val cases = fixture.getJSONArray("cases").objects()
        assertTrue(cases.size > 40)
        for (one in cases) {
            val name = one.getString("name")
            val where = filters(one.getJSONObject("where"))
            val ids = one.getJSONArray("ids").strings().toSet()
            val inOrder = order.filter { it in ids }
            assertEquals("$name, list", ids.sorted(), places.list(where = where).map { it.id })
            assertEquals("$name, counts", ids.size, places.counts(where = where).total)
            assertEquals("$name, near", inOrder, places.near(-35.0, 149.0, radiusKm = 500.0, limit = 1000, where = where).map { it.place.id })
            assertEquals("$name, near, 3", inOrder.take(3), places.near(-35.0, 149.0, radiusKm = 500.0, limit = 3, where = where).map { it.place.id })
            assertEquals("$name, along", inOrder, places.along(route, limit = 1000, where = where).map { it.place.id })
            val named = order.filterIndexed { i, id -> i % 2 == 1 && id in ids }
            assertEquals("$name, search", named.sorted(), places.search("wattle", limit = 1000, where = where).map { it.place.id }.sorted())
            assertEquals("$name, countSearch", SearchCounts(named.size, order.size / 2 - named.size), places.countSearch("wattle", where = where))
        }
    }

    @Test fun readsTheMonthNowWhenGivenNone() = test {
        val months = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
        val now = GregorianCalendar().get(Calendar.MONTH)
        fun seasonal(id: String, month: Int) = camp(mapOf("id" to id, "facts" to JSONObject().put("pets", "seasonal").put("pets_months", months[month % 12])))
        val places = opened(release(places = listOf(seasonal(Id.NAMED_CAMP, now), seasonal(Id.ADDED, now + 1)))).places
        assertEquals(listOf(Id.NAMED_CAMP), places.list(where = Where(dogs = Where.Dogs.ALLOWED)).map { it.id })
    }

    @Test fun refusesFiltersThatMakeNoSense() = test {
        val places = opened().places
        val refused = IllegalArgumentException::class.java
        for (
            bad in listOf(
                Where(month = 0), Where(month = 13), Where(has = setOf(YesNoFact("toilets') = 1 OR ('1"))), Where(hasNot = setOf(YesNoFact(""))), Where(minNights = -1),
                Where(nearWater = Where.NearWater(Where.NearWater.Kind.WATER, 301)), Where(nearWater = Where.NearWater(Where.NearWater.Kind.ANY, 5001)),
                Where(nearWater = Where.NearWater(Where.NearWater.Kind.BEACH, -1)),
            )
        ) {
            assertThrows(refused) { places.near(0.0, 0.0, where = bad) }
            assertThrows(refused) { places.along(route, where = bad) }
            assertThrows(refused) { places.search("a", where = bad) }
            assertThrows(refused) { places.countSearch("a", where = bad) }
            assertThrows(refused) { places.list(where = bad) }
            assertThrows(refused) { places.counts(where = bad) }
        }
        assertThrows(refused) { places.counts(setOf(YesNoFact("toilets') --"))) }
        for (bounds in listOf(Bounds(1.0, 0.0, 0.0, 1.0), Bounds(0.0, 0.0, 1.0, 181.0), Bounds(Double.NaN, 0.0, 1.0, 1.0))) {
            assertThrows(refused) { places.list(bounds) }
            assertThrows(refused) { places.counts(bounds = bounds) }
            assertThrows(refused) { places.search("a", bounds = bounds) }
            assertThrows(refused) { places.countSearch("a", bounds) }
        }
    }
}

@RunWith(AndroidJUnit4::class)
class SummaryTests {
    private val free = Where(cost = Where.Cost.FREE)

    private fun records(): List<JSONObject> {
        fun place(id: String, lon: Double, vararg rest: Pair<String, Any?>) =
            camp(mapOf("id" to id, "name" to "Wattle $id", "facts" to JSONObject(), "fact_sources" to JSONObject(), "location" to at(0.0, lon)) + rest)
        return listOf(
            place("d", 179.0, "status" to "closed"),
            place(
                "a", 179.0, "facts" to JSONObject().put("toilets", true).put("fee", false).put("entry", "permit"), "standing" to "shown",
                "fact_sources" to JSONObject().put("status", "rule"),
            ),
            place("c", -179.0, "facts" to JSONObject().put("toilets", false)),
            place("b", 0.0, "name" to null, "label" to JSONObject().put("text", "Campground by Black Bobs Creek").put("from", "nearest_waterway")),
        )
    }

    @Test fun givesWhatAMapShows() = test {
        val places = opened(release(places = records())).places
        val (a, b, c) = places.list().also { assertEquals(listOf("a", "b", "c"), it.map { place -> place.id }) }
        assertEquals(listOf(PlaceStanding.SHOWN, Facts.Entry.PERMIT, FactSource.RULE, Kind.FREE_CAMP), listOf(a.standing, a.entry, a.statusSource, a.kind))
        assertEquals(Location(0.0, 179.0), a.location)
        assertEquals(DisplayName("Wattle a", DisplayName.Source.NAME), a.displayName)
        assertEquals(DisplayName("Campground by Black Bobs Creek", DisplayName.Source.LABEL), b.displayName)
        assertEquals(places["b"]?.label, b.label)
        assertEquals(listOf(null, null, null, null), listOf(c.standing, c.entry, c.statusSource, c.label))
        assertEquals(places.list(), places.list())
        assertEquals(listOf("a", "b", "c", "d"), places.list(includeClosed = true).map { it.id })
        assertEquals(emptyList<PlaceSummary>(), places.list(kinds = emptySet()) + places.list(groups = setOf(PlaceGroup.UTILITY)))
    }

    @Test fun takesABoxAcrossLongitude180() = test {
        val places = opened(release(places = records())).places
        val bounds = Bounds(south = -1.0, west = 178.0, north = 1.0, east = -178.0)
        assertEquals(listOf("a", "c"), places.list(bounds).map { it.id })
        assertEquals(listOf("a", "c"), places.list(bounds, groups = setOf(PlaceGroup.OVERNIGHT)).map { it.id })
        assertEquals(listOf("a", "c"), places.search("wattle", bounds = bounds).map { it.place.id })
        assertEquals(listOf("b"), places.list(Bounds(-0.1, -1.0, 0.1, 1.0), kinds = setOf(Kind.FREE_CAMP)).map { it.id })
    }

    @Test fun countsAnswersKindsAndPlacesThatOnlyDoNotSay() = test {
        val places = opened(release(places = records())).places
        val camps = { n: Int -> mapOf(Kind.FREE_CAMP to n) }
        assertEquals(PlaceCounts(3, 0, camps(3), mapOf(YesNoFact.TOILETS to PlaceCounts.Answers(1, 1, 1))), places.counts(setOf(YesNoFact.TOILETS)))
        assertEquals(PlaceCounts(1, 2, camps(1), emptyMap()), places.counts(where = free))
        assertEquals(3, places.counts(where = Where(cost = Where.Cost.FREE, includeUnknown = setOf(Where.UnknownFilter.COST))).total)
    }

    @Test fun countsWhatASearchHides() = test {
        val places = opened(release(places = records())).places
        assertEquals(SearchCounts(1, 1), places.countSearch("wattle", where = free))
        assertEquals(SearchCounts(0, 2), places.countSearch("wattle", kinds = setOf(Kind.DUMP_POINT)))
        assertEquals(SearchCounts(0, 1), places.countSearch("wattle", Bounds(-1.0, -180.0, 1.0, -170.0), where = free))
        assertEquals(SearchCounts(0, 0), places.countSearch(""))
    }

    @Test fun doesNotStopAtARecordThatCannotBeRead() = test {
        for (damage in listOf("'{bad'", "'{\"x\":\"\\uZZZZ\"}'", "CAST(record AS BLOB)", "printf('%.*c', 3000000, 'x')")) {
            val opened = opened(release(places = records()))
            makeDatabase(File(opened.folder.file, opened.folder.named()), listOf("UPDATE places SET record = $damage WHERE id IN ('b', 'c')"))
            val where = Where(cost = Where.Cost.FREE, includeUnknown = setOf(Where.UnknownFilter.COST))
            assertEquals(damage, listOf("a"), opened.places.list(where = where).map { it.id })
            assertEquals(damage, listOf("a", "b", "c"), opened.places.list().map { it.id })
            assertEquals(damage, PlaceCounts.Answers(1, 0, 2), opened.places.counts(setOf(YesNoFact.TOILETS)).byFact[YesNoFact.TOILETS])
            assertEquals(damage, listOf("a"), opened.places.near(0.0, 179.0, where = where).map { it.place.id })
        }
    }

    @Test fun findsAFewPlacesAmongMany() = test {
        val records = (0 until 2500).map { i ->
            camp(mapOf("id" to "p${padded(i, 5)}", "location" to at(i / 1000.0, 0.0), "facts" to JSONObject().apply { if (i % 900 == 899) put("fee", true) }))
        }
        val places = opened(release(places = records)).places
        for (limit in listOf(2, 9)) {
            assertEquals(listOf("p00899", "p01799"), places.near(0.0, 0.0, radiusKm = 1000.0, limit = limit, where = Where(cost = Where.Cost.PAID)).map { it.place.id })
        }
        assertEquals(2500, places.near(0.0, 0.0, radiusKm = 1000.0, limit = 5000).size)
        val ids = records.map { it.getString("id") }
        assertEquals(ids.drop(1), places.list(where = Where(ids = ids.drop(1).toSet())).map { it.id })
        assertEquals(ids.take(1), places.list(where = Where(notIds = ids.drop(1).toSet())).map { it.id })
    }
}
