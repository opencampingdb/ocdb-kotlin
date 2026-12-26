# Open Camping DB for Kotlin

Read [Open Camping DB](https://github.com/opencampingdb/data) releases on Android. The package downloads the latest release, checks it, keeps a copy on the device, updates it only when a new release is out, and answers the common questions a Connecting app (an app that reads Open Camping DB releases) asks: what is near this point, what is this place, what do I call it, and what attribution do I show. It works offline once it has a copy.

It does in Kotlin what [`@opencampingdb/places`](https://github.com/opencampingdb/places-js) does in JavaScript and [ocdb-swift](https://github.com/opencampingdb/ocdb-swift) does in Swift, on the release's SQLite database. It uses Android's own SQLite and JSON, and its only dependency is `kotlinx-coroutines-core`.

## Install

Android 7 (API 24) and Kotlin 2.2, or later. The package is not on Maven Central yet. Until it is, build it from a clone of this repository:

```sh
./gradlew :places:publishToMavenLocal
```

Then add `mavenLocal()` to your repositories, and:

```kotlin
dependencies {
    implementation("io.github.opencampingdb:places:0.1.0")
}
```

The package adds the `INTERNET` permission to your app, and needs no shrinker rules.

### Android 7.0

GitHub's downloads use certificates from Let's Encrypt, whose root Android trusts only from 7.1.1. On Android 7.0 (API 24) an app can open the release it ships, but downloads fail until it trusts that root for GitHub's downloads. The package holds a configuration that does, for those downloads alone. If your app takes API 24, name it in your manifest:

```xml
<application android:networkSecurityConfig="@xml/ocdb_network_security_config">
```

Once an app names a configuration, Android ignores `android:usesCleartextTraffic`. An app that sets that to allow plain http, or has a configuration of its own, should keep its own and copy the `domain-config` from [that file](places/src/main/res/xml/ocdb_network_security_config.xml) into it, with `cleartextTrafficPermitted="true"` in its `base-config` if it needs plain http.

## Quickstart

```kotlin
import io.github.opencampingdb.places.PlaceGroup
import io.github.opencampingdb.places.Places

// In a coroutine, off the main thread: the calls that read places block.
withContext(Dispatchers.IO) {
    val places = Places.open(context)
    for (near in places.near(-33.87, 151.21, radiusKm = 30.0, groups = setOf(PlaceGroup.OVERNIGHT), limit = 5)) {
        println("${near.place.displayName.text} ${near.distanceKm}")
    }
    println(places.attribution)
}
```

Keep one `Places` for the life of the app. [`examples/nearby`](examples/nearby) is a small Jetpack Compose app: places near a point, a place page, the attribution, and offline use.

## Ship a copy in your app

Releases are published on GitHub only. An app that relies on downloading at its first launch shows nothing when GitHub is down or the phone is offline, so ship a release inside the app. Before you build a version, run this in a clone of this repository, with Java 17 or later:

```sh
java scripts/BundleRelease.java path/to/your/app/src/main/assets/ocdb
```

It writes `manifest.json` and `ocdb.sqlite.packed` (about 23 MB), checked against the manifest. The second is the release's `ocdb.sqlite.gz`: the Android build unpacks assets named `.gz`, so it has another name. Pass them when you open:

```kotlin
val places = Places.open(context, bundled = BundledRelease.fromAssets(context)) { result ->
    if (result.status == UpdateResult.Status.UPDATED) scope.launch { showPlacesAgain() }
}
```

An app that ships a release passes the data on, so its licences screen must carry the data's licence: see [Licences](https://github.com/opencampingdb/data/blob/main/docs/connecting/licence.md).

The first launch unpacks it to the app's own folder, which takes a few seconds. Later launches open that copy at once.

## Updates

With a copy on the device, `open` answers at once and then checks for a newer release without making you wait, at most once an hour. When there is one, it is swapped in and `onUpdate` hears of it: the same `Places` now answers from the new release, so show it again. With no copy at all, `open` downloads the whole database and waits for it.

An update usually downloads a few kilobytes of changes (a changeset), applies them to a copy of the database and checks the result. When there is no path of changesets from the open release, or they do not apply, it downloads the whole database. The open copy is never written while the app reads it, and stays until the new one has been checked. So an update needs room for a second copy, about 165 MB, for a moment, and about 190 MB when it downloads the whole database.

Call `places.update()` to check at any time, such as from a daily `WorkManager` job in the app's own process that uses the same `Places`. Once a day is plenty. It never throws, except when its coroutine is cancelled: it answers an `UpdateResult`.

| `status` | |
| --- | --- |
| `UP_TO_DATE` | The latest release is already open. |
| `UPDATED` | A new release is open. `stored` is false when it could not be kept, for example on a full disk, so the next launch starts from the older copy. |
| `OLDER_RELEASE` | The manifest names a release older than the open one, so nothing changed. The app never moves back. |
| `FORMAT_UNSUPPORTED` | The release needs a newer version of this package. The last good copy stays open. |
| `FAILED` | See `reason`: `NETWORK`, `MANIFEST`, `CHECKSUM`, `GUNZIP`, `PARSE` or `STORAGE`. The last good copy stays open. |

Calls made while a check runs share it. Cancelling the calling coroutine stops the check, unless another call, or the check `open` started, is waiting for it too. `places.close()` stops any check and closes the database.

## Attribution

Every screen that shows Open Camping DB data, including a map, a list or a place page, must show the attribution line where people can see it without looking for it. `places.attribution` gives the open release's line and `Attribution.LINKS` the pages it should link to. The data is under the ODbL 1.0. See [Attribution](https://github.com/opencampingdb/data/blob/main/docs/connecting/attribution.md) and [Licences](https://github.com/opencampingdb/data/blob/main/docs/connecting/licence.md).

## API

### `Places.open(context, ...)`

| Parameter | Default | |
| --- | --- | --- |
| `folder` | `opencampingdb` in `context.noBackupFilesDir` | Where the release is kept. Pass one used for nothing else: the package removes its own leftovers there (files named `ocdb-*.db`, `download-*` and `changeset-*`). Keep one `Places` per folder at a time, in one process. A folder of your own is in the device's backups unless you leave it out of them. |
| `bundled` | none | A release shipped in the app. The newer of it and the stored copy opens: the stored one when either's time cannot be read. |
| `checksForUpdates` | `true` | Whether to check after opening. With `false`, nothing is fetched unless there is no copy at all. |
| `manifestUrl` | the latest release's manifest | Must be https. |
| `downloader` | `HttpDownloader()` | Makes the requests. Pass your own `ReleaseDownloader` to use your app's networking, or to wait for Wi-Fi. |
| `rewriteUrl` | none | Changes each data file's url before it is fetched, for example to go through your own server. Must answer a valid https url. |
| `onUpdate` | none | Called on no particular thread each time a check finishes. |

It throws `OpenException` when there is no copy and none could be downloaded, with a `reason`, or with `isFormatUnsupported` true when the latest release needs a newer version of this package.

### `Places`

| | |
| --- | --- |
| `near(latitude, longitude, radiusKm, kinds, groups, limit)` | Places within `radiusKm` (25) of a point, nearest first, at most `limit` (50). |
| `along(route, withinKm, fromKm, kinds, groups, limit)` | Places within `withinKm` (5) of a route, in the order a traveller passes them, at most `limit` (100). Give it the detailed line your routing service answers, as `Location`s. `distanceKm` is a straight line to the route, and `alongKm` how far along it. With `fromKm`, it looks only at the route from that far along, such as from where the traveller is. To show more places, raise `limit`. |
| `search(text, near, kinds, groups, limit)` | Places by name, best match first, at most `limit` (20). See [Search by name](#search-by-name). |
| `places[id]` | The place with this id. A merged id leads to the place it was merged into. Null when the id was removed. |
| `resolveId(id)` | The id a stored id points at now, or null when it was removed. Use it to move a saved favourite or note. |
| `count()` | How many places there are. |
| `forEach { }`, `all()` | Every place. `forEach` holds a few at a time. `all()` makes a list of about 100,000, more than many phones give an app the memory for. Like `near`, both leave out a place whose record cannot be read, which no release should hold. |
| `info`, `dataVersion`, `attribution` | The open release. |
| `update()`, `lastUpdate`, `close()` | See [Updates](#updates). |

The calls that read places may be made from any thread, and block while they read. They throw `PlacesException`.

### Search by name

```kotlin
val found = places.search("lake epp", near = Location(-36.9, 144.6))
```

Every word typed must start a word of the place's name, Label, kind, suburb, nearest town or state, in any order, so "dump point broome" finds the dump points there. Capitals, accents and punctuation do not matter, and "Mt" finds "Mount". A match on the whole name comes first, then a name that starts with the text, a name with every word in it, a Label, and the rest. With `near`, the nearest of matches as good as each other comes first.

The first search of a release reads the words of every place, which can take a few seconds on a phone. Later ones are quick, so make one as the search screen opens: `places.search("a", limit = 1)`.

### `Place`

`place.displayName` is what to show: the place's name, else its Label, else its kind's label, with `source` saying which. About half of all places have no name. Show a Label ("Campground by Black Bobs Creek") as a description, never as the place's name, and never send it back in a report as a name.

`place.facts` holds what is known. **A fact that is null is not known: never show it as no, and never as safe.** `place.factSources` says where each came from, by its name in the release: show a fact whose source is `FactSource.RULE` as what is usual for that kind of place, not as something anyone reported.

Kinds, sources and other lists may gain values in any release. Each is a class that takes any string (`OpenValue`), so a new one never stops a place from being read, and a `when` over one needs an `else`. Give one over `UpdateResult.Status` or `UpdateFailure` an `else` too, as later versions may add to them. A place of a kind you do not know still has a `group` and a `displayName`. The whole record, with anything this version does not know, is JSON in `place.record`.

## What is checked

- Every download is checked against the size and SHA-256 in the manifest before it is used.
- The database and changesets are fetched only from the release downloads the manifest's database is in: https, the same host, and under the same path. Redirects are followed only to https. A changeset listed anywhere else is ignored. Trust in the manifest itself rests on its https address.
- A changeset is applied only when every change finds the exact row it was made from, in one transaction, on a copy.
- A release of a newer `format_version` than the package reads, or of another database layout, is refused, and the last good copy stays open.

A copy shipped in the app is not checked against a SHA-256, as it is inside the app's own signature. Its release row is.

The package makes no requests but those for the manifest and the files it names, and sends nothing about the user.

## Reporting problems

Open an issue on [opencampingdb/ocdb-kotlin](https://github.com/opencampingdb/ocdb-kotlin/issues) for a problem with this package. For a problem with the data itself, open one on [opencampingdb/data](https://github.com/opencampingdb/data/issues).

## Licence

The package is under the Apache License 2.0. The data it reads is under the ODbL 1.0, with contents under the DbCL 1.0: see the [data repository](https://github.com/opencampingdb/data).
