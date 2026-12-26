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

    fun search(places: Places): List<FoundPlace> {
        val found = places.search("lake epp", near = Location(-36.9, 144.6))
        return found + places.search("a", limit = 1)
    }
}
