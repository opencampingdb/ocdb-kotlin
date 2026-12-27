package io.github.opencampingdb.places

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors

private val route = listOf(Location(-35.5, 149.0), Location(-34.9, 149.0))

/** What each call answers, as the shared cases have it. */
private fun answers(places: Places): Map<String, List<String>> {
    val counts = places.counts(setOf(YesNoFact.TOILETS, YesNoFact.SHOWERS), groups = setOf(PlaceGroup.OVERNIGHT), where = Where(has = setOf(YesNoFact.TOILETS)))
    val search = places.countSearch("wattle", where = Where(cost = Where.Cost.FREE))
    return mapOf(
        "list" to places.list().map { it.id },
        "closed" to places.list(includeClosed = true).map { it.id },
        "near" to places.near(-35.0, 149.0, radiusKm = 100.0).map { it.place.id },
        "along" to places.along(route, withinKm = 10.0).map { it.place.id },
        "search" to places.search("wattle").map { it.place.id },
        "free" to places.list(groups = setOf(PlaceGroup.OVERNIGHT), where = Where(cost = Where.Cost.FREE)).map { it.id },
        "victoria" to places.list(where = Where(states = setOf("VIC", "QLD"))).map { it.id },
        "count" to listOf(counts.total, counts.unknown, counts.byFact.getValue(YesNoFact.TOILETS).yes, counts.byFact.getValue(YesNoFact.SHOWERS).unknown).map { "$it" },
        "countSearch" to listOf(search.total, search.hidden).map { "$it" },
        "size" to listOf("${places.count()}"),
    )
}

/** JSON as Kotlin's own values, which compare by what they hold. */
private fun value(json: Any?): Any? =
    when (json) {
        is JSONObject -> json.keys().asSequence().associateWith { value(json.get(it)) }
        is JSONArray -> List(json.length()) { value(json.get(it)) }
        is Number -> json.toDouble()
        JSONObject.NULL -> null
        else -> json
    }

/** A record less `updated`, which an own place has from when it was laid. */
private fun record(json: JSONObject?): Any? = json?.let { (value(it) as Map<*, *>) - "updated" }

private fun JSONObject.list(name: String): List<JSONObject> = getJSONArray(name).let { list -> List(list.length()) { list.getJSONObject(it) } }

/** Lists within one another. */
private fun nested(depth: Int): Any = (1 until depth).fold(emptyList<Any>()) { value, _ -> listOf(value) }

@RunWith(AndroidJUnit4::class)
class OwnTests {
    private val fixture = JSONObject(fixture("own.json").decodeToString())

    private fun TestScope.mine(n: Int = 1, more: List<JSONObject> = emptyList()) = release(n, fixture.list("places") + more, fixture.list("merged"))

    /** The cases are the same in the JavaScript and Swift packages. */
    @Test fun answersWithTheAppsOwnDataFromEveryCall() = test {
        val places = opened(mine()).places
        val states = fixture.list("places").associate { it.getString("id") to it.getString("state") }
        val before = answers(places)
        val cases = fixture.list("cases")
        assertTrue(cases.size > 25)
        for (one in cases) {
            val name = one.getString("name")
            val want = one.getJSONObject("want")
            places.setOwn(OwnData.fromJson(one.getJSONObject("own").toString()))
            for ((call, answer) in answers(places)) {
                val expected = want.get(call).let { list -> if (list is JSONArray) List(list.length()) { "${list.get(it)}" } else listOf("$list") }
                assertEquals("$name: $call", expected, answer)
            }
            val got = want.getJSONObject("got")
            for (id in got.keys()) {
                val expected = got.getJSONObject(id)
                assertEquals("$name: $id", expected.opt("id") as? String, places.resolveId(id))
                assertEquals("$name: $id", expected.opt("released") as? String, places.released(id)?.id)
                assertEquals("$name: $id", record(expected.optJSONObject("record")), record(places[id]?.let { JSONObject(it.record) }))
            }

            // As a release that holds the same places answers.
            val all = places.all()
            assertEquals(name, want.getJSONArray("closed").let { list -> List(list.length()) { list.getString(it) } }, all.map { it.id })
            val same = opened(release(places = all.map { JSONObject(it.record).apply { if (!has("state")) putOpt("state", states[it.id]) } }, merged = emptyList())).places
            val bounds = Bounds(south = -35.15, west = 148.0, north = -34.0, east = 150.0)
            for (where in listOf(Where(), Where(has = setOf(YesNoFact.TOILETS), includeUnknown = setOf(Where.UnknownFilter.HAS)), Where(notIds = setOf("ocdb_1", "local_1")), Where(ids = setOf("ocdb_1", "local_1")))) {
                for (closed in listOf(false, true)) {
                    fun check(call: String, read: (Places) -> Any) = assertEquals("$name: $call", read(same), read(places))
                    check("list") { it.list(bounds, where = where, includeClosed = closed) }
                    check("counts") { it.counts(setOf(YesNoFact.TOILETS), where = where, includeClosed = closed) }
                    check("counts by kind") { it.counts(where = where, includeClosed = closed) }
                    check("near") { from -> from.near(-35.0, 149.0, limit = 2, includeClosed = closed, where = where).map { it.place.id } }
                    check("along") { from -> from.along(route, limit = 2, includeClosed = closed, where = where).map { it.place.id } }
                    check("search") { from -> from.search("wattle", limit = 2, includeClosed = closed, where = where, bounds = bounds).map { it.place.id } }
                    check("countSearch") { it.countSearch("wattle", where = where, includeClosed = closed) }
                }
            }
        }
        places.setOwn(OwnData())
        assertEquals(before, answers(places))
    }

    @Test fun refusesWhatIsNotRightAndKeepsWhatWasLaidBefore() = test {
        val first = opened(mine())
        first.places.setOwn(OwnData(edits = listOf(PlaceEdit("ocdb_1", isHidden = true))))
        for (bad in fixture.list("bad")) assertThrows(IllegalArgumentException::class.java, "$bad") { first.places.setOwn(OwnData.fromJson("$bad")) }
        for (text in listOf(
            "[]", "", """{"place":[]}""", """{"places":[null]}""", """{"places":{}}""", """{"edits":[{"id":"a","name":"b"}]}""", """{"edits":[{"id":"a","hidden":1}]}""",
            """{"edits":[{"id":"a","changes":null}]}""", """{"links":{"a":1}}""", """{"edits":[{"id":"a","changes":{"x":${"[".repeat(400)}${"]".repeat(400)}}}]}""",
        )) assertThrows(IllegalArgumentException::class.java, text) { OwnData.fromJson(text) }
        val here = Location(0.0, 0.0)
        val ring = ArrayList<Any>().apply { add(this) }
        for ((i, bad) in listOf(
            OwnData(places = listOf(OwnPlace("a", Kind.FREE_CAMP, Location(Double.NaN, 0.0)))),
            OwnData(places = listOf(OwnPlace("a", Kind.FREE_CAMP, here, facts = mapOf("fee" to Double.POSITIVE_INFINITY)))),
            OwnData(places = listOf(OwnPlace("a", Kind.FREE_CAMP, here, fields = mapOf("name" to "A")))),
            OwnData(edits = listOf(PlaceEdit("a", mapOf("facts" to null)))),
            OwnData(edits = listOf(PlaceEdit("a", mapOf("x" to Any())))),
            OwnData(edits = listOf(PlaceEdit("a", mapOf("x" to mapOf(1 to 2))))),
            OwnData(edits = listOf(PlaceEdit("a", mapOf("x" to nested(65))))),
            OwnData(edits = listOf(PlaceEdit("a", mapOf("x" to ring)))),
        ).withIndex()) assertThrows(IllegalArgumentException::class.java, "$i") { first.places.setOwn(bad) }
        assertNull(first.places["ocdb_1"])
    }

    @Test fun takesValuesAsDeepAsTheLimitAndAnyText() = test {
        val places = opened(mine()).places
        val odd = "\"\\/\u0000\u001f\n\u2028é🏕\ufffe"
        val facts = mapOf("deep" to nested(63), odd to odd, "numbers" to listOf(1, -2.5, 1e-7, 1e300, 9007199254740991, 2.5f), "flags" to listOf(true, false, null, emptyMap<String, Any>()))
        places.setOwn(OwnData(edits = listOf(PlaceEdit("ocdb_1", mapOf("facts" to facts)))))
        val got = JSONObject(checkNotNull(places["ocdb_1"]).record).getJSONObject("facts")
        for (name in listOf("deep", odd, "flags")) assertEquals(facts[name], value(got.get(name)))
        assertEquals(listOf(1.0, -2.5, 1e-7, 1e300, 9007199254740991.0, 2.5), value(got.get("numbers")))
    }

    @Test fun keepsACopy() = test {
        val places = opened(mine()).places
        val facts = hashMapOf<String, Any?>("showers" to true)
        val mine = arrayListOf(OwnPlace("local_1", Kind.FREE_CAMP, Location(-35.0, 149.0), facts = facts))
        places.setOwn(OwnData(places = mine))
        mine.clear()
        facts["showers"] = false
        assertEquals(true, places["local_1"]?.facts?.showers)
    }

    @Test fun putsPlacesWithTheSameWordsInTheOrderOfTheirIds() = test {
        val camp = fixture.list("places")[0].toString()
        val places = opened(release(places = listOf("b", "d", "f").map { JSONObject(camp).put("id", it) }, merged = emptyList())).places
        places.setOwn(OwnData(listOf("a", "c", "e", "g").map { OwnPlace(it, Kind.FREE_CAMP, Location(-35.0, 149.0), name = "Wattle Flat") }))
        assertEquals(listOf("a", "b", "c", "d", "e", "f", "g"), places.search("wattle").map { it.place.id })
        assertEquals(listOf("a", "b", "c", "d", "e", "f", "g"), places.near(-35.0, 149.0).map { it.place.id })
    }

    @Test fun laysMoreEditsThanOneQueryTakes() = test {
        val camp = fixturePlaces()[0].toString()
        val places = opened(release(places = List(1200) { JSONObject(camp).put("id", "ocdb_${padded(it, 4)}") })).places
        val edits = List(1200) { PlaceEdit("ocdb_${padded(it, 4)}", mapOf("name" to "Camp $it"), isHidden = it % 3 == 0) }
        places.setOwn(OwnData(edits = edits))
        assertEquals(800, places.count())
        assertEquals(800, places.all().size)
        assertEquals(800, places.list().size)
        assertEquals(800, places.counts().total)
        assertEquals("Camp 1000", places["ocdb_1000"]?.name)
        assertEquals("ocdb_1000", places.search("camp 1000").single().place.id)
    }

    @Test fun laysTheSameDataOverEachReleaseSwappedIn() = test {
        val first = opened(mine())
        val mine = OwnPlace("ocdb_7", Kind.FREE_CAMP, Location(-35.0, 149.0), name = "Mine")
        first.places.setOwn(OwnData(listOf(mine), listOf(PlaceEdit("ocdb_7", mapOf("facts" to mapOf("showers" to true))))))
        assertEquals("Mine", first.places["ocdb_7"]?.name)
        first.server.publish(mine(2, listOf(JSONObject(fixture.list("places")[0].toString()).put("id", "ocdb_7").put("name", "Taken in"))))
        assertEquals(UpdateResult.Status.UPDATED, first.places.update().status)
        assertEquals("Taken in", first.places["ocdb_7"]?.name)
        assertEquals(true, first.places["ocdb_7"]?.facts?.showers)
        assertNull(first.places.released("ocdb_7")?.facts?.showers)
        assertEquals(5, first.places.count())
        val next = launch(first.folder, first.server, own = OwnData(edits = listOf(PlaceEdit("ocdb_7", isHidden = true)))).places
        assertEquals(4, next.count())
    }

    @Test fun survivesBeingWrittenDownByTheApp() {
        val own = OwnData(
            listOf(OwnPlace("local_1", Kind.FREE_CAMP, Location(-35.1, 149.2), "Flat", mapOf("fee" to 2.5, "notes" to listOf("a", 1, null)), mapOf("state" to "NSW"))),
            listOf(PlaceEdit("ocdb_1", mapOf("name" to null), isHidden = false), PlaceEdit("ocdb_2")),
            mapOf("a" to "b"),
        )
        assertEquals(own, OwnData.fromJson(own.toJson()))
        assertEquals(OwnData(), OwnData.fromJson("{}"))
        assertEquals("{}", OwnData().toJson())
    }

    @Test fun isReadAndLaidFromManyThreads() = test {
        val places = opened(mine()).places
        val threads = Executors.newFixedThreadPool(8)
        try {
            val found = threads.invokeAll(
                List(200) { i ->
                    Callable {
                        if (i % 5 == 0) places.setOwn(OwnData(edits = listOf(PlaceEdit(if (i % 2 == 0) "ocdb_1" else "ocdb_3", isHidden = true))))
                        places.search("wattle").size
                    }
                },
            )
            for (one in found) assertTrue(one.get() in 2..3)
        } finally {
            threads.shutdown()
        }
    }

    @Test fun readsTheSameOwnPlacesFromManyThreadsAtOnce() = test {
        val camp = fixturePlaces()[0].toString()
        val places = opened(release(places = List(300) { JSONObject(camp).put("id", "ocdb_${padded(it, 4)}") })).places
        val threads = Executors.newFixedThreadPool(8)
        try {
            repeat(300) { round ->
                places.setOwn(OwnData(edits = List(300) { PlaceEdit("ocdb_${padded(it, 4)}", mapOf("facts" to mapOf("toilets" to (it % 2 == round % 2)))) }))
                places.count()
                val start = CyclicBarrier(8)
                val found = threads.invokeAll(List(8) { Callable { start.await().let { places.list(where = Where(has = setOf(YesNoFact.TOILETS))).size } } })
                for (one in found) assertEquals(150, one.get())
            }
        } finally {
            threads.shutdown()
        }
    }

    // When a new release swaps in

    private val size = fixturePlaces().size

    /** Release n has n places more than release 1 less one. */
    private fun TestScope.growing(n: Int, from: List<TestRelease> = emptyList()): TestRelease {
        val camp = fixturePlaces()[0].toString()
        return release(n, fixturePlaces() + List(n - 1) { JSONObject(camp).put("id", "ocdb_extra$it") }, from = from)
    }

    private fun result(status: UpdateResult.Status, open: Int, waiting: Int? = null, stored: Boolean? = null) =
        UpdateResult(status, dataVersion(open), stored = stored, waitingVersion = waiting?.let(::dataVersion))

    @Test fun keepsANewReleaseWaitingUntilItIsSwappedIn() = test {
        val first = opened(growing(1), holds = true)
        val places = first.places
        assertNull(places.waitingVersion)
        assertFalse(places.swapIn())
        assertEquals(result(UpdateResult.Status.UP_TO_DATE, 1), places.update())
        first.server.publish(growing(2))
        assertEquals(result(UpdateResult.Status.READY, 1, 2, stored = true), places.update())
        assertEquals(size, places.count())
        assertEquals(dataVersion(2), places.waitingVersion)
        first.server.forgetRequests()
        assertEquals(result(UpdateResult.Status.READY, 1, 2), places.update())
        assertEquals(listOf(MANIFEST_URL), first.server.requests)
        assertEquals(2, first.folder.databases.size)
        assertTrue(places.swapIn())
        assertFalse(places.swapIn())
        assertEquals(size + 1, places.count())
        assertEquals(dataVersion(2), places.dataVersion)
        assertEquals(first.folder.expected(), first.folder.files)
        assertEquals(result(UpdateResult.Status.UP_TO_DATE, 2), places.update())
    }

    @Test fun finishesAReadOnTheReleaseItBeganWith() = test {
        val first = opened(growing(1), holds = true)
        first.server.publish(growing(2))
        first.places.update()
        val seen = ArrayList<String>()
        first.places.forEach {
            if (seen.isEmpty()) assertTrue(first.places.swapIn())
            seen += it.id
        }
        assertEquals(size, seen.size)
        assertEquals(size + 1, first.places.count())
        assertEquals(1, first.folder.databases.size)
    }

    @Test fun putsANewerReleaseInThePlaceOfTheOneThatWaits() = test {
        val first = opened(growing(1), holds = true)
        for (n in 2..3) {
            first.server.publish(growing(n))
            assertEquals(dataVersion(n), first.places.update().waitingVersion)
            assertEquals(size, first.places.count())
        }
        assertEquals(2, first.folder.databases.size)
        // One older than the one that waits is not taken, though newer than the one open.
        first.server.publish(growing(2))
        assertEquals(result(UpdateResult.Status.OLDER_RELEASE, 1, 3), first.places.update())
        first.server.isOffline = true
        assertEquals(dataVersion(3), first.places.update().waitingVersion)
        first.places.close()
        assertFalse(first.places.swapIn())
        // The next launch opens the newest, swapped in or not.
        assertEquals(size + 2, launch(first.folder, first.server, holds = true).places.count())
        assertEquals(first.folder.expected(), first.folder.files)
    }

    @Test fun appliesChangesetsToTheReleaseThatWaits() = test {
        val first = opened(growing(1), holds = true)
        val second = first.server.publish(growing(2, listOf(first.release)))
        assertEquals(UpdateResult.Status.READY, first.places.update().status)
        first.server.publish(growing(3, listOf(second)))
        assertEquals(UpdateResult.Status.READY, first.places.update().status)
        assertEquals(listOf(1, 1), first.store.applied.toList())
        assertTrue(first.places.swapIn())
        assertEquals(size + 2, first.places.count())
    }

    @Test fun storesOneThatWaitsOnALaterCheck() = test {
        val first = opened(growing(1), holds = true)
        first.store.failsPointer = true
        for (n in 2..3) {
            first.server.publish(growing(n))
            val result = first.places.update()
            assertEquals(listOf(UpdateResult.Status.READY, false, dataVersion(n)), listOf(result.status, result.stored, result.waitingVersion))
        }
        assertTrue(first.places.swapIn())
        // The one the pointer names, though nothing reads it, and the open one.
        assertEquals(2, first.folder.databases.size)
        first.server.isOffline = true
        first.server.forgetRequests()
        first.store.failsPointer = false
        assertEquals(UpdateResult.Status.UP_TO_DATE, first.places.update(knownDataVersion = dataVersion(3)).status)
        assertEquals(emptyList<String>(), first.server.requests)
        assertEquals(1, first.folder.databases.size)
        first.places.close()
        assertEquals(dataVersion(3), launch(first.folder, first.server).places.dataVersion)
    }

    @Test fun removesEveryFileItKeptWhileThePointerCouldNotBeWrittenOrRead() = test {
        val first = opened()
        first.store.failsPointer = true
        first.store.failsPointerRead = true
        for (n in 2..4) {
            first.server.publish(release(n))
            assertEquals(false, first.places.update().stored)
        }
        first.store.failsPointer = false
        first.store.failsPointerRead = false
        first.server.publish(release(5))
        assertEquals(true, first.places.update().stored)
        assertEquals(1, first.folder.databases.size)
    }

    @Test fun asksForNothingWhenTheAppNamesTheNewestReleaseItHas() = test {
        val first = opened(growing(1), holds = true)
        assertEquals(result(UpdateResult.Status.UP_TO_DATE, 1), first.places.update(dataVersion(1)))
        assertEquals(emptyList<String>(), first.server.requests)
        first.server.publish(growing(2))
        assertEquals(UpdateResult.Status.READY, first.places.update(dataVersion(2)).status)
        first.server.forgetRequests()
        assertEquals(UpdateResult.Status.READY, first.places.update(dataVersion(2)).status)
        assertEquals(emptyList<String>(), first.server.requests)
        // The open one is no longer the newest there is.
        assertEquals(UpdateResult.Status.READY, first.places.update(dataVersion(1)).status)
        assertEquals(listOf(MANIFEST_URL), first.server.requests)
    }

    @Test fun opensTheFirstDownloadAtOnce() = test {
        val places = opened(holds = true).places
        assertNotNull(places.lastUpdate)
        assertEquals(UpdateResult.Status.UPDATED, places.lastUpdate?.status)
        assertNull(places.waitingVersion)
    }
}
