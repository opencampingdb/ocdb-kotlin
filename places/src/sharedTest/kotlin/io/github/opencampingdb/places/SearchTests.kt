package io.github.opencampingdb.places

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SearchTests {
    /** The cases are the same in the JavaScript and Swift packages. */
    @Test fun findsAndRanksPlaces() = test {
        val fixture = JSONObject(fixture("search.json").decodeToString())
        val places = opened(release(places = fixture.getJSONArray("places").objects())).places
        val cases = fixture.getJSONArray("cases").objects()
        assertTrue(cases.size > 30)
        for (one in cases) {
            val near = one.optJSONObject("near")?.asLocation
            val found = places.search(one.getString("text"), near, one.kinds, one.groups, one.optInt("limit", 20), one.optBoolean("includeClosed"))
            assertEquals(one.getString("text"), one.getJSONArray("ids").strings(), found.map { it.place.id })
            assertTrue(found.all { (it.distanceKm == null) == (near == null) })
        }
    }

    @Test fun searchesTheReleaseThatIsOpen() = test {
        val opened = opened()
        assertEquals(listOf(Id.NAMED_CAMP), opened.places.search("wattle").map { it.place.id })
        val records = fixturePlaces().onEach { if (it.getString("id") == Id.NAMED_CAMP) it.put("name", "Banksia Flat Camp") }
        opened.server.publish(release(2, places = records))
        assertEquals(UpdateResult.Status.UPDATED, opened.places.update().status)
        assertEquals(emptyList<FoundPlace>(), opened.places.search("wattle"))
        assertEquals(listOf(Id.NAMED_CAMP), opened.places.search("banksia").map { it.place.id })
    }

    @Test fun passesOverRecordsThatCannotBeRead() = test {
        val opened = opened()
        val label = JSONObject(checkNotNull(opened.places[Id.CARAVAN_PARK]).record).put("label", 5)
        label.getJSONObject("facts").put("locality", listOf(1).let { org.json.JSONArray(it) })
        makeDatabase(
            File(opened.folder.file, opened.folder.named()),
            listOf(
                "UPDATE places SET record = CAST(record AS BLOB) WHERE id = '${Id.NAMED_CAMP}'",
                "UPDATE places SET record = '{' WHERE id = '${Id.DUMP_POINT}'",
                "UPDATE places SET record = '{}' WHERE id = '${Id.FAR_AWAY}'",
                "UPDATE places SET record = '${label.toString().replace("'", "''")}' WHERE id = '${Id.CARAVAN_PARK}'",
            ),
        )
        assertEquals(listOf(Id.LABELLED), opened.places.search("camp").map { it.place.id })
        assertEquals(listOf(Id.CARAVAN_PARK), opened.places.search("riverside").map { it.place.id })
    }

    @Test fun oneDamagedPlaceDoesNotStopTheSearch() = test {
        for (damage in listOf("record = '{\"x\":\"\\uZZZZ\"}'", "name = hex(zeroblob(1500000))", "kind = printf('%.*c', 3000000, 'x')", "lat = printf('%.*c', 3000000, 'x')")) {
            val opened = opened()
            makeDatabase(File(opened.folder.file, opened.folder.named()), listOf("UPDATE places SET $damage WHERE id = '${Id.DUMP_POINT}'"))
            assertEquals(damage, 3, opened.places.search("camp").size)
        }
    }

    @Test fun readsASigmaAnywhereInAWordAsOne() = test {
        val opened = opened()
        makeDatabase(File(opened.folder.file, opened.folder.named()), listOf("UPDATE places SET name = '\u039f\u0394\u039f\u03a3-LAKE' WHERE id = '${Id.DUMP_POINT}'"))
        for (text in listOf("\u039f\u0394\u039f\u03a3", "\u03bf\u03b4\u03bf\u03c2", "\u03bf\u03b4\u03bf\u03c3 lake")) assertEquals(text, listOf(Id.DUMP_POINT), opened.places.search(text).map { it.place.id })
    }

    @Test fun refusesAPointThatIsNotOnTheEarth() = test {
        val places = opened().places
        assertThrows(IllegalArgumentException::class.java) { places.search("camp", near = Location(91.0, 0.0)) }
        assertThrows(IllegalArgumentException::class.java) { places.search("camp", near = Location(0.0, Double.NaN)) }
        assertThrows(IllegalArgumentException::class.java) { places.search("camp", limit = -1) }
    }

    @Test fun manySearchesAtOnceShareOneIndex() = test {
        val places = opened().places
        val found = coroutineScope { (1..20).map { async(Dispatchers.IO) { places.search("camp").size } }.awaitAll() }
        assertEquals(List(20) { 3 }, found)
    }
}
