package com.example.nearby

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import io.github.opencampingdb.places.Attribution
import io.github.opencampingdb.places.DisplayName
import io.github.opencampingdb.places.FactSource
import io.github.opencampingdb.places.Place
import io.github.opencampingdb.places.label
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val model: NearbyModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MaterialTheme { NearbyApp(model) } }
    }
}

@Composable
private fun NearbyApp(model: NearbyModel) {
    var shown by remember { mutableStateOf<Place?>(null) }
    BackHandler(enabled = shown != null) { shown = null }
    Scaffold(bottomBar = { AttributionLine(model.attribution) }) { padding ->
        val place = shown
        if (place == null) PlaceList(model, Modifier.padding(padding)) { shown = it } else PlacePage(place, Modifier.padding(padding))
    }
}

@Composable
private fun PlaceList(model: NearbyModel, modifier: Modifier, show: (Place) -> Unit) {
    Column(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Text("Near Canberra", style = MaterialTheme.typography.headlineMedium)
        Row {
            FilterChip(model.overnightOnly, onClick = { model.showOvernightOnly(!model.overnightOnly) }, label = { Text("Places to stay") })
            TextButton(onClick = model::refresh) { Text("Check for updates") }
        }
        val found = model.found
        Text(model.message ?: if (found == null) "Opening..." else "${found.size} places")
        LazyColumn {
            items(found.orEmpty(), key = { it.place.id }) { near ->
                Column(Modifier.fillMaxWidth().clickable { show(near.place) }.padding(vertical = 8.dp)) {
                    PlaceTitle(near.place, MaterialTheme.typography.titleMedium)
                    Text("${near.place.kind.label}, ${String.format(Locale.getDefault(), "%.1f", near.distanceKm)} km", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** A place's name, or a description in italics for one that has no name. */
@Composable
private fun PlaceTitle(place: Place, style: TextStyle) {
    val name = place.displayName
    Text(name.text, style = style, fontStyle = if (name.source == DisplayName.Source.NAME) null else FontStyle.Italic)
}

@Composable
private fun PlacePage(place: Place, modifier: Modifier) {
    Column(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        PlaceTitle(place, MaterialTheme.typography.headlineMedium)
        Fact(place, "Toilets", place.facts.toilets, "toilets")
        Fact(place, "Showers", place.facts.showers, "showers")
        Fact(place, "Drinking water", place.facts.drinkingWater, "drinking_water")
        Fact(place, "Power", place.facts.power, "power")
    }
}

/** A fact that is missing is not known, so it is left out rather than shown as "no". */
@Composable
private fun Fact(place: Place, title: String, value: Boolean?, key: String) {
    if (value == null) return
    // A fact set by a rule is what is usual for the kind of place, not something anyone reported.
    val isUsual = place.factSources[key] == FactSource.RULE
    Text("$title: ${if (isUsual) (if (value) "usually" else "usually not") else (if (value) "yes" else "no")}")
}

/**
 * The line every screen that shows the data must show. In a phone app, a map or a list may show a shorter line where
 * space is tight, if tapping it opens a credits screen: see Attribution in the package's README.
 */
@Composable
private fun AttributionLine(text: String) {
    val browser = LocalUriHandler.current
    Column(Modifier.fillMaxWidth().padding(8.dp)) {
        Text(text, style = MaterialTheme.typography.bodySmall)
        Row {
            TextButton(onClick = { browser.openUri(Attribution.LINKS[0]) }) { Text("OpenStreetMap") }
            TextButton(onClick = { browser.openUri(Attribution.LINKS[1]) }) { Text("Open Camping DB") }
        }
    }
}
