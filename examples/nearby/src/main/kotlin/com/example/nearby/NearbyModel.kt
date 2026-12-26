package com.example.nearby

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.opencampingdb.places.Attribution
import io.github.opencampingdb.places.BundledRelease
import io.github.opencampingdb.places.NearbyPlace
import io.github.opencampingdb.places.OpenException
import io.github.opencampingdb.places.PlaceGroup
import io.github.opencampingdb.places.Places
import io.github.opencampingdb.places.PlacesException
import io.github.opencampingdb.places.UpdateResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Holds the one [Places] the app keeps open. */
class NearbyModel(application: Application) : AndroidViewModel(application) {
    var found by mutableStateOf<List<NearbyPlace>?>(null)
        private set
    var attribution by mutableStateOf(Attribution.TEXT)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var overnightOnly by mutableStateOf(true)
        private set

    private var places: Places? = null
    private var searching: Job? = null

    init {
        viewModelScope.launch {
            try {
                places = Places.open(application, bundled = bundledRelease(application)) { result ->
                    // Called on no particular thread each time a check finishes.
                    if (result.status == UpdateResult.Status.UPDATED) viewModelScope.launch { search() }
                }
                search()
            } catch (error: OpenException) {
                message = error.message
            }
        }
    }

    fun showOvernightOnly(only: Boolean) {
        overnightOnly = only
        search()
    }

    fun refresh() {
        viewModelScope.launch { places?.update() }
    }

    private fun search() {
        // Or a slow search could end after a newer one and show the wrong places.
        searching?.cancel()
        searching = viewModelScope.launch {
            val places = places ?: return@launch
            val groups = if (overnightOnly) setOf(PlaceGroup.OVERNIGHT) else null
            try {
                // Reading places blocks, so not on the main thread.
                found = withContext(Dispatchers.IO) { places.near(LATITUDE, LONGITUDE, radiusKm = 50.0, groups = groups) }
                attribution = places.attribution
            } catch (error: PlacesException) {
                message = error.message
            }
        }
    }

    override fun onCleared() {
        places?.close()
    }

    private companion object {
        /** Canberra. A real app would ask where the device is. */
        const val LATITUDE = -35.28
        const val LONGITUDE = 149.13
    }
}

/** The release `java scripts/BundleRelease.java examples/nearby/src/main/assets/ocdb` downloaded, when it was run before the build. */
fun bundledRelease(context: Context): BundledRelease? = if (context.assets.list("ocdb").isNullOrEmpty()) null else BundledRelease.fromAssets(context)
