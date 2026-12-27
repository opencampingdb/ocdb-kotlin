package io.github.opencampingdb.places

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The README's code. Compiling is the test, so nothing here runs. */
@Suppress("unused")
private object Readme {
    suspend fun quickstart(context: Context) {
        withContext(Dispatchers.IO) {
            val places = Places.open(context)
            for (near in places.near(-33.87, 151.21, radiusKm = 30.0, groups = setOf(PlaceGroup.OVERNIGHT), limit = 5)) {
                println("${near.place.displayName.text} ${near.distanceKm}")
            }
            println(places.attribution)
        }
    }

    suspend fun bundled(context: Context, scope: CoroutineScope, showPlacesAgain: () -> Unit): Places {
        val places = Places.open(context, bundled = BundledRelease.fromAssets(context)) { result ->
            if (result.status == UpdateResult.Status.UPDATED) scope.launch { showPlacesAgain() }
        }
        return places
    }

    fun swapIn(places: Places, showPlacesAgain: () -> Unit) {
        // When the app goes to the background, or the person leaves the map:
        if (places.swapIn()) showPlacesAgain()
    }

    fun own(places: Places) {
        places.setOwn(
            OwnData(
                places = listOf(OwnPlace("local_1", Kind.FREE_CAMP, Location(-35.1, 149.2), name = "Creek Flat", facts = mapOf("toilets" to true))),
                edits = listOf(
                    PlaceEdit("ocdb_01J00000000000000000000001", mapOf("name" to "New name", "facts" to mapOf("showers" to true, "fee" to null))),
                    PlaceEdit("ocdb_01J00000000000000000000003", isHidden = true),
                ),
                links = mapOf("local_2" to "ocdb_01J00000000000000000000008"),
            ),
        )
    }

    fun search(places: Places): List<FoundPlace> {
        val found = places.search("lake epp", near = Location(-36.9, 144.6))
        return found + places.search("a", limit = 1)
    }
}
