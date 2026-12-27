package io.github.opencampingdb.places

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)

internal fun JSONArray.strings(): List<String> = (0 until length()).map(::getString)

internal val JSONObject.asLocation get() = Location(getDouble("lat"), getDouble("lon"))

internal val JSONObject.kinds get() = optJSONArray("kinds")?.strings()?.map(::Kind)?.toSet()

internal val JSONObject.groups get() = optJSONArray("groups")?.strings()?.map(::PlaceGroup)?.toSet()

@RunWith(AndroidJUnit4::class)
class RouteTests {
    /** The cases are the same in the JavaScript and Swift packages. Their answers were found by trying points all along each route. */
    @Test fun findsPlacesInTheOrderARoutePassesThem() = test {
        val fixture = JSONObject(fixture("along.json").decodeToString())
        val places = opened(release(places = fixture.getJSONArray("places").objects())).places
        val cases = fixture.getJSONArray("cases").objects()
        assertTrue(cases.size > 20)
        for (one in cases) {
            val name = one.getString("route")
            val route = fixture.getJSONObject("routes").getJSONArray(name).objects().map { it.asLocation }
            val found = places.along(route, one.optDouble("withinKm", 5.0), one.optDouble("fromKm", 0.0), one.kinds, one.groups, one.optInt("limit", 100), one.optBoolean("includeClosed"))
            val wanted = one.getJSONArray("found").objects()
            val what = "$name ${one.opt("withinKm")} ${one.opt("fromKm")}"
            assertEquals(what, wanted.map { it.getString("id") }, found.map { it.place.id })
            for ((place, answer) in found.zip(wanted)) {
                assertEquals("$what ${place.place.id}", answer.getDouble("distanceKm"), place.distanceKm, 0.002)
                // Past a place nearest to a long straight, the point beside it is known less closely than the distance.
                assertEquals("$what ${place.place.id}", answer.getDouble("alongKm"), place.alongKm, 0.02)
            }
        }
    }

    @Test fun passesOverRecordsThatCannotBeRead() = test {
        val opened = opened()
        val here = checkNotNull(opened.places[Id.NAMED_CAMP]).location
        assertEquals(listOf(Id.NAMED_CAMP), opened.places.along(listOf(here), withinKm = 0.001).map { it.place.id })
        makeDatabase(File(opened.folder.file, opened.folder.named()), listOf("UPDATE places SET record = '{' WHERE id = '${Id.NAMED_CAMP}'"))
        assertEquals(emptyList<RoutePlace>(), opened.places.along(listOf(here), withinKm = 0.001))
        // The next one takes its place.
        assertEquals(1, opened.places.along(listOf(here), withinKm = 1000.0, limit = 1).size)
    }

    @Test fun refusesWhatIsNotARoute() = test {
        val places = opened().places
        val here = Location(-30.0, 150.0)
        assertEquals(emptyList<RoutePlace>(), places.along(listOf(here), fromKm = 1.0))
        for (call in listOf<() -> Unit>(
            { places.along(emptyList()) },
            { places.along(listOf(here, Location(-30.0, 181.0))) },
            { places.along(listOf(here, Location(Double.NaN, 150.0))) },
            { places.along(listOf(here), withinKm = -1.0) },
            { places.along(listOf(here), withinKm = Double.POSITIVE_INFINITY) },
            { places.along(listOf(here), fromKm = Double.NaN) },
            { places.along(listOf(here), limit = -1) },
        )) assertThrows(IllegalArgumentException::class.java) { call() }
    }
}
