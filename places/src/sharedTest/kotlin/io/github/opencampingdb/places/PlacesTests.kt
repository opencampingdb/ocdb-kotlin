package io.github.opencampingdb.places

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class PlacesTests {
    @Test fun followsAMergedId() = test {
        val places = opened().places
        assertEquals(Id.KEPT, places.resolveId(Id.MERGED))
        assertEquals(Id.KEPT, places[Id.MERGED]?.id)
        assertEquals(Id.KEPT, places.resolveId(Id.KEPT))
        assertNull(places[Id.REMOVED])
        assertNull(places.resolveId(Id.REMOVED))
        assertNull(places["' OR 1=1 --"])
    }

    @Test fun findsPlacesNearestFirst() = test {
        val places = opened().places
        fun ids(radiusKm: Double = 25.0, kinds: Set<Kind>? = null, groups: Set<PlaceGroup>? = null, limit: Int = 50) =
            places.near(-35.0, 149.0, radiusKm, kinds, groups, limit).map { it.place.id }
        val found = places.near(-35.0, 149.0, radiusKm = 5.0)
        assertEquals(listOf(Id.NAMED_CAMP, Id.LABELLED, Id.TOILET, Id.UNKNOWN_KIND), found.map { it.place.id })
        assertEquals(0.0, found[0].distanceKm, 0.0)
        assertEquals(1.43, found[1].distanceKm, 0.02)
        assertEquals(listOf(Id.KEPT, Id.DUMP_POINT), ids(30.0, kinds = setOf(Kind.DUMP_POINT, Kind.REST_AREA)))
        assertEquals(listOf(Id.NAMED_CAMP, Id.LABELLED, Id.UNKNOWN_KIND, Id.CARAVAN_PARK), ids(100.0, groups = setOf(PlaceGroup.OVERNIGHT)))
        assertEquals(listOf(Id.UNKNOWN_KIND), ids(100.0, setOf(Kind("hilltop_hut"), Kind.PUBLIC_TOILET), setOf(PlaceGroup.OVERNIGHT)))
        assertEquals(2, ids(100.0, limit = 2).size)
        assertEquals(emptyList<String>(), ids(limit = 0) + ids(kinds = emptySet()) + ids(groups = emptySet()))
        // 25 km unless told otherwise.
        assertTrue(Id.DUMP_POINT in places.near(-35.0, 149.0).map { it.place.id })
        assertFalse(Id.CARAVAN_PARK in places.near(-35.0, 149.0).map { it.place.id })
        assertEquals(8, places.near(-25.0, 140.0, radiusKm = 3000.0).size)
        assertEquals(8, places.near(-35.0, 149.0, radiusKm = 1e9).size)
    }

    @Test fun leavesOutClosedPlacesUnlessAskedForThem() = test {
        val status = mapOf(Id.NAMED_CAMP to "closed", Id.LABELLED to "reported_closed", Id.TOILET to "temporarily_closed")
        val records = fixturePlaces().onEach { record -> status[record.getString("id")]?.let { record.put("status", it) } }
        val places = opened(release(places = records)).places
        val shown = listOf(Id.LABELLED, Id.TOILET, Id.UNKNOWN_KIND)
        fun near(limit: Int = 50, includeClosed: Boolean) = places.near(-35.0, 149.0, radiusKm = 5.0, limit = limit, includeClosed = includeClosed).map { it.place.id }
        assertEquals(shown, places.near(-35.0, 149.0, radiusKm = 5.0).map { it.place.id })
        assertEquals(listOf(Id.LABELLED), near(limit = 1, includeClosed = false))
        assertEquals(listOf(Id.NAMED_CAMP) + shown, near(includeClosed = true))
        assertEquals(listOf(Id.NAMED_CAMP), near(limit = 1, includeClosed = true))
        assertEquals(PlaceStatus.CLOSED, places[Id.NAMED_CAMP]?.status)
        assertEquals(Id.NAMED_CAMP, places.resolveId(Id.NAMED_CAMP))
        assertEquals(8, places.count())
        assertEquals(8, places.all().size)
    }

    @Test fun leavesOutAPlaceWhoseRecordCannotBeRead() = test {
        val records = fixturePlaces().onEach { if (it.getString("id") == Id.NAMED_CAMP) it.remove("facts") }
        val places = opened(release(places = records)).places
        assertEquals(listOf(Id.LABELLED), places.near(-35.0, 149.0, radiusKm = 5.0, limit = 1).map { it.place.id })
        assertEquals(7, places.all().size)
        assertThrows(PlacesException::class.java) { places[Id.NAMED_CAMP] }
    }

    @Test fun readsPastRowsThatAreDamaged() = test {
        val first = opened()
        makeDatabase(
            File(first.folder.file, first.folder.named()),
            listOf("UPDATE places SET id = CAST(x'6fff' AS TEXT) WHERE id = '${Id.FAR_AWAY}'", "UPDATE places SET record = CAST(record AS BLOB) WHERE id = '${Id.TOILET}'"),
        )
        assertEquals(7, first.places.all().size)
        assertTrue(first.places.near(-35.0, 149.0, radiusKm = 5000.0).size in 6..7)
        // The place is there, so null, which says it was removed, would be wrong.
        assertThrows(PlacesException::class.java) { first.places[Id.TOILET] }
        assertEquals(Id.TOILET, first.places.resolveId(Id.TOILET))
    }

    @Test fun leavesOutARecordTooLongForAndroidToRead() = test {
        val records = fixturePlaces().onEach { if (it.getString("id") == Id.NAMED_CAMP) it.put("description", "long ".repeat(600_000)) }
        val places = opened(release(places = records)).places
        assertEquals(7, places.all().size)
        assertEquals(7, places.near(-25.0, 140.0, radiusKm = 3000.0).size)
        assertThrows(PlacesException::class.java) { places[Id.NAMED_CAMP] }
    }

    @Test fun refusesAPointThatIsNotOnTheEarth() = test {
        val places = opened().places
        val refused = IllegalArgumentException::class.java
        assertThrows(refused) { places.near(91.0, 0.0) }
        assertThrows(refused) { places.near(0.0, Double.NaN) }
        assertThrows(refused) { places.near(0.0, 0.0, radiusKm = -1.0) }
        assertThrows(refused) { places.near(0.0, 0.0, radiusKm = Double.POSITIVE_INFINITY) }
        assertThrows(refused) { places.near(0.0, 0.0, limit = -1) }
    }

    @Test fun findsWhatABruteForceSearchFindsNearThePolesAndAcrossLongitude180() = test {
        var seed = 7L
        fun random(): Double {
            seed = (seed * 1_103_515_245 + 12345) % 2_147_483_648
            return seed / 2_147_483_648.0
        }
        val template = fixturePlaces()[0].toString()
        fun place(id: String, lat: Double, lon: Double) = JSONObject(template).put("id", id).put("location", JSONObject().put("lat", lat).put("lon", lon))
        val records = List(400) { i ->
            val lat = when (i % 4) { 0 -> 85 + random() * 5; 1 -> -90 + random() * 5; else -> -90 + random() * 180 }
            val lon = if (i % 3 == 0) 179 + random() * 2 - (if (random() < 0.5) 360 else 0) else -180 + random() * 360
            place("ocdb_01J${padded(i, 23)}", lat, lon.coerceIn(-180.0, 180.0))
        } + listOf(place("east", -16.5, 180.0), place("west", -16.5, -180.0), place("pole", 90.0, 0.0))
        val places = opened(release(places = records)).places
        val all = places.all()
        assertEquals(403, all.size)
        val points = listOf(
            Triple(-16.5, 179.99, 5.0), Triple(-16.5, -179.99, 5.0), Triple(90.0, 0.0, 300.0), Triple(-90.0, 45.0, 500.0), Triple(89.9, 179.9, 50.0),
            Triple(0.0, 0.0, 20000.0), Triple(0.0, 180.0, 2000.0), Triple(0.0, -180.0, 2000.0), Triple(0.0, 0.0, 0.0),
        ) + List(200) { Triple(-90 + random() * 180, -180 + random() * 360, listOf(10.0, 200.0, 1500.0, 6000.0)[it % 4]) }
        for ((lat, lon, radius) in points) {
            val expected = all.filter { Geometry.distanceKm(lat, lon, it.location.lat, it.location.lon) <= radius }.map { it.id }.sorted()
            val found = places.near(lat, lon, radius, limit = 1000)
            assertEquals("$radius km of $lat, $lon", expected, found.map { it.place.id }.sorted())
            assertEquals(found.map { it.distanceKm }.sorted(), found.map { it.distanceKm })
        }
        assertEquals(listOf("east", "west"), places.near(-16.5, 179.99, radiusKm = 5.0).map { it.place.id })
    }

    @Test fun goesThroughMoreRowsThanItReadsAtATime() = test {
        val template = fixturePlaces()[0].toString()
        val places = opened(release(places = List(1001) { JSONObject(template).put("id", "ocdb_01J${padded(1000 - it, 23)}") })).places
        val all = places.all().map { it.id }
        assertEquals(1001, all.toSet().size)
        assertEquals(all.sorted(), all)
        assertEquals(1001, places.count())
    }

    @Test fun showsTheNameElseTheLabelElseTheKind() = test {
        val places = opened().places
        assertEquals(DisplayName("Wattle Flat Camp", DisplayName.Source.NAME), places[Id.NAMED_CAMP]?.displayName)
        assertEquals(DisplayName("Campground by Example Creek", DisplayName.Source.LABEL), places[Id.LABELLED]?.displayName)
        assertEquals(DisplayName("Public toilet", DisplayName.Source.KIND), places[Id.TOILET]?.displayName)
        assertEquals(DisplayName("Hilltop hut", DisplayName.Source.KIND), places[Id.UNKNOWN_KIND]?.displayName)
        assertEquals("Free camp", Kind.FREE_CAMP.label)
        assertEquals(PlaceGroup.OVERNIGHT, Kind.FREE_CAMP.group)
        assertNull(Kind("hilltop_hut").group)
        assertEquals("", Kind("").label)
        assertTrue(Kind.DUMP_POINT in Kind.all)
    }

    @Test fun readsThePartsOfARecord() = test {
        val places = opened().places
        val camp = checkNotNull(places[Id.NAMED_CAMP])
        assertEquals(true, camp.facts.toilets)
        assertEquals("yes", camp.facts.pets?.value)
        assertNull(camp.facts.showers)
        assertEquals(FactSource.OSM, camp.factSources["toilets"])
        assertEquals("node", camp.osm?.type?.value)
        assertEquals(1001L, camp.osm?.id)
        assertEquals(40.0, places[Id.LABELLED]?.facts?.nearestWaterway?.distanceM?.toDouble() ?: 0.0, 0.0)
        assertEquals("kind:public_toilet", places[Id.TOILET]?.factRules?.get("toilets"))
        assertEquals(4.5, places[Id.CARAVAN_PARK]?.rating?.mean ?: 0.0, 0.0)
        assertEquals(2000L, places[Id.KEPT]?.mergedOsm?.first()?.id)
        assertEquals(camp, places[Id.NAMED_CAMP])
        assertEquals(camp.facts, places[Id.NAMED_CAMP]?.facts)
        assertEquals(camp.facts.hashCode(), places[Id.NAMED_CAMP]?.facts.hashCode())
        assertNotEquals(camp, places[Id.TOILET])
    }

    @Test fun keepsWhatItDoesNotKnow() = test {
        val place = checkNotNull(opened().places[Id.UNKNOWN_KIND])
        assertEquals(Kind("hilltop_hut"), place.kind)
        assertEquals("a_new_source", place.factSources["future_fact"]?.value)
        assertNull(place.osm)
        assertEquals("shown", place.standing?.value)
        val record = JSONObject(place.record)
        assertEquals(1, record.getJSONObject("future_field").getInt("anything"))
        assertEquals("yes", record.getJSONObject("facts").getString("future_fact"))
    }

    @Test fun readsAPlaceWithOddFactsLosingOnlyThose() {
        fun place(facts: String) = Place.fromRecord(
            """{"id":"x","kind":"free_camp","group":"overnight","location":{"lat":1,"lon":2},"status":"open","updated":"2026-11-01T00:00:00Z","rating":"odd","name":null,"facts":$facts}""",
        )
        val odd = place(
            """{"toilets":"sometimes","fee":"donation","caravans":"on_tuesdays","pets":7,"showers":true,"fuels":["diesel","hydrogen"],"nearest_beach":{"name":"no distance"}}""",
        )
        assertNull(odd.name)
        assertNull(odd.facts.toilets)
        assertEquals("donation", odd.facts.fee?.value)
        assertEquals("on_tuesdays", odd.facts.caravans?.value)
        assertNull(odd.facts.pets)
        assertEquals(true, odd.facts.showers)
        assertEquals(listOf("diesel", "hydrogen"), odd.facts.fuels?.map { it.value })
        assertNull(odd.facts.nearestBeach)
        assertNull(odd.rating)
        assertEquals("no", place("""{"fee":false}""").facts.fee?.value)
        for (bad in listOf("""{"id":"x"}""", "", "[]", "{", "null")) assertThrows(PlacesException::class.java, bad) { Place.fromRecord(bad) }
        assertTrue(abs(odd.location.lat - 1) < 1e-12)
    }
}
