# Open Camping DB for Kotlin

Two packages for Android apps, of the same version:

| Package | | In JavaScript |
| --- | --- | --- |
| `places` | Reads [Open Camping DB](https://github.com/opencampingdb/data) releases | [`@opencampingdb/ocdb-js/places`](https://github.com/opencampingdb/ocdb-js/blob/main/docs/places.md) |
| `feedback` | Sends reports, reviews, checks and photos: see [Send feedback](#send-feedback) | [`@opencampingdb/ocdb-js/feedback`](https://github.com/opencampingdb/ocdb-js/blob/main/docs/feedback.md) |

Each does in Kotlin what the JavaScript package does, and what [ocdb-swift](https://github.com/opencampingdb/ocdb-swift) does in Swift. They use Android's own SQLite, JSON and networking, and their only outside dependency is `kotlinx-coroutines-core`.

`places` downloads the latest release, checks it, keeps a copy on the device, updates it only when a new release is out, and answers the common questions a Connecting app (an app that reads Open Camping DB releases) asks: what is near this point, what is this place, what do I call it, and what attribution do I show. It works offline once it has a copy.

## Install

Android 7 (API 24) and Kotlin 2.2, or later. This is a beta. The packages are not on Maven Central yet. Until they are, build them from a clone of this repository:

```sh
./gradlew publishToMavenLocal
```

Then add `mavenLocal()` to your repositories, and:

```kotlin
dependencies {
    implementation("io.github.opencampingdb:places:0.1.0-beta.5")
    implementation("io.github.opencampingdb:feedback:0.1.0-beta.5") // only to send feedback
}
```

They add the `INTERNET` permission to your app, and need no shrinker rules.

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

With a copy on the device, `open` answers at once and then checks for a newer release without making you wait, at most once an hour, or a day after a check that found the disk full or could not store its release. When there is one, it is swapped in and `onUpdate` hears of it: the same `Places` now answers from the new release, so show it again. With no copy at all, `open` downloads the whole database and waits for it.

An update usually downloads a few kilobytes of changes (a changeset), applies them to a copy of the database and checks the result. When there is no path of changesets from the open release, or one is damaged or does not apply, it downloads the whole database. The open copy is never written while the app reads it, and stays until the new one has been checked. So an update needs room for a second copy, about 165 MB, for a moment, and about 190 MB when it downloads the whole database.

When a read finds the copy on the device damaged, it throws, and the next `update()` or launch that checks downloads the whole database again, or takes the one shipped in the app when it is the same release. The first such launch does not wait for a check to be due. When it cannot replace the copy, later ones check as often as usual.

Call `places.update()` to check at any time, such as from a daily `WorkManager` job in the app's own process that uses the same `Places`. Once a day is plenty. It never throws, except when its coroutine is cancelled: it answers an `UpdateResult`.

| `status` | |
| --- | --- |
| `UP_TO_DATE` | The latest release is already open. |
| `UPDATED` | A new release is open. `stored` is false when it could not be kept, for example on a full disk, so the next launch starts from the older copy. |
| `READY` | Only with `holdsUpdates`: a new release has been stored and waits for `swapIn()`. `waitingVersion` names it. |
| `OLDER_RELEASE` | The manifest names a release older than the open one, so nothing changed. The app never moves back. |
| `FORMAT_UNSUPPORTED` | The release needs a newer version of this package. The last good copy stays open. |
| `FAILED` | See `reason`: `NETWORK`, `MANIFEST`, `CHECKSUM`, `GUNZIP`, `PARSE` or `STORAGE`. The last good copy stays open. |

`update(knownDataVersion)` takes the newest release the app has heard of, such as the one an intake's recent list names. When that is the newest one the package has, open or waiting, it makes no request, unless a read has found that copy damaged.

Calls made while a check runs share it. Cancelling the calling coroutine stops the check, unless another call, or the check `open` started, is waiting for it too. `places.close()` stops any check and closes the database.

### When a new release swaps in

By default a newer release takes the open one's place as soon as it is checked and stored. To choose the moment, for example so a list does not change under a person's finger, open with `holdsUpdates = true`:

```kotlin
// When the app goes to the background, or the person leaves the map:
if (places.swapIn()) showPlacesAgain()
```

A check that gets a newer release then answers `READY`, and every read goes on answering from the open one until `swapIn()`. That answers `false` when none waits, and no check or `onUpdate` follows it. One newer still takes the place of the one that waits. The next launch opens the newest, swapped in or not, and the first download of all opens at once. When a read has found the open copy damaged, the next check swaps in the release that waits, or the one it downloads, at once and answers `UPDATED`. It answers `READY` when it swapped one in and then found a newer one, which now waits. Whatever it answers, also when it then fails, its `dataVersion` names the release that is open now. While one waits, a second database of about 150 MB is on disk.

## Attribution

Every screen that shows Open Camping DB data, including a map, a list or a place page, must show the attribution line where people can see it without looking for it. `places.attribution` gives the open release's line and `Attribution.LINKS` the pages it should link to. The data is under the ODbL 1.0. See [Attribution](https://github.com/opencampingdb/data/blob/main/docs/connecting/attribution.md) and [Licences](https://github.com/opencampingdb/data/blob/main/docs/connecting/licence.md).

Where space is tight, such as a map corner or a bar fixed below a list, a phone app may show `© OpenStreetMap contributors, Open Camping DB` instead, if tapping it opens a credits screen in the app with the full line and what [A short line in phone apps](https://github.com/opencampingdb/data/blob/main/docs/connecting/attribution.md#a-short-line-in-phone-apps) lists. A place page, a website and anything that can't be tapped show the full line.

## API

### `Places.open(context, ...)`

| Parameter | Default | |
| --- | --- | --- |
| `folder` | `opencampingdb` in `context.noBackupFilesDir` | Where the release is kept. Pass one used for nothing else: the package removes its own leftovers there (files named `ocdb-*.db`, `download-*` and `changeset-*`). Keep one `Places` per folder at a time, in one process. A folder of your own is in the device's backups unless you leave it out of them. |
| `bundled` | none | A release shipped in the app. The newer of it and the stored copy opens: the stored one when either's time cannot be read. |
| `checksForUpdates` | `true` | Whether to check after opening. With `false`, nothing is fetched unless there is no copy at all. |
| `downloadsWhenMissing` | `true` | Whether to download the latest release when there is no copy at all. With `false`, `open` throws an `OpenException` whose `isNoCopy` is true instead. With `checksForUpdates` `false` too, `open` makes no request. |
| `holdsUpdates` | `false` | Whether a newer release waits for `swapIn()`. See [When a new release swaps in](#when-a-new-release-swaps-in). |
| `own` | none | The app's own places and edits, laid over the release from the start. See [Your own places and edits](#your-own-places-and-edits). |
| `manifestUrl` | the latest release's manifest | Must be https. |
| `downloader` | `HttpDownloader()` | Makes the requests. Pass your own `ReleaseDownloader` to use your app's networking, or to wait for Wi-Fi. |
| `rewriteUrl` | none | Changes each data file's url before it is fetched, for example to go through your own server. Must answer a valid https url. |
| `onUpdate` | none | Called on no particular thread each time a check finishes. |

It throws `OpenException` when there is no copy and none could be, or was to be, downloaded, with a `reason`, or with `isNoCopy` true, or with `isFormatUnsupported` true when the latest release needs a newer version of this package.

### `Places`

| | |
| --- | --- |
| `near(latitude, longitude, radiusKm, kinds, groups, limit, includeClosed, where)` | Places within `radiusKm` (25) of a point, nearest first, at most `limit` (50). |
| `along(route, withinKm, fromKm, kinds, groups, limit, includeClosed, where)` | Places within `withinKm` (5) of a route, in the order a traveller passes them, at most `limit` (100). Give it the detailed line your routing service answers, as `Location`s. `distanceKm` is a straight line to the route, and `alongKm` how far along it. With `fromKm`, it looks only at the route from that far along, such as from where the traveller is. To show more places, raise `limit`. |
| `search(text, near, kinds, groups, limit, includeClosed, where, bounds)` | Places by name, best match first, at most `limit` (20). See [Search by name](#search-by-name). |
| `countSearch(text, bounds, kinds, groups, where, includeClosed)` | How many places a search matches, and how many more `kinds`, `groups` and `where` hide. |
| `list(bounds, kinds, groups, where, includeClosed)` | Every place in a box, or the whole release, in brief for a map or a list. See [Maps and counts](#maps-and-counts). |
| `counts(facts, bounds, kinds, groups, where, includeClosed)` | How many places there are, by kind and by fact, and how many more only do not say. See [Maps and counts](#maps-and-counts). |
| `places[id]` | The place with this id. A merged id leads to the place it was merged into. Null when the id was removed. |
| `resolveId(id)` | The id a stored id points at now, or null when it was removed. Use it to move a saved favourite or note. |
| `count()` | How many places there are, closed ones too. |
| `forEach { }`, `all()` | Every place. `forEach` holds a few at a time. `all()` makes a list of about 100,000, more than many phones give an app the memory for. Like `near`, both leave out a place whose record cannot be read, which no release should hold. |
| `info`, `dataVersion`, `attribution` | The open release. |
| `released(id)` | The place as the release has it, without the app's own data. |
| `setOwn(data)` | Lays the app's own places and edits over the release. See [Your own places and edits](#your-own-places-and-edits). |
| `update(knownDataVersion)`, `lastUpdate`, `close()` | See [Updates](#updates). |
| `swapIn()`, `waitingVersion` | See [When a new release swaps in](#when-a-new-release-swaps-in). |

`near`, `along`, `search`, `countSearch`, `list` and `counts` leave out places whose `status` is `PlaceStatus.CLOSED`. Pass `includeClosed = true` to have them too, for example to let someone report that one has opened again. `places[id]` always answers them, so a saved favourite that has closed still opens: check its `status`. Places that are `REPORTED_CLOSED` or `TEMPORARILY_CLOSED` are never left out: show a warning with them. Before 0.1.0-beta.3 `near`, `along` and `search` answered closed places as well.

The calls that read places may be made from any thread, and block while they read. They throw `PlacesException`.

### Search by name

```kotlin
val found = places.search("lake epp", near = Location(-36.9, 144.6))
```

Every word typed must start a word of the place's name, Label, kind, suburb, nearest town or state, in any order, so "dump point broome" finds the dump points there. Capitals, accents and punctuation do not matter, "Mt" finds "Mount", and "BIG4" finds "Big 4". A match on the whole name comes first, then a name that starts with the text, a name with every word in it, a Label, and the rest. With `near`, the nearest of matches as good as each other comes first.

The first search of a release reads the words of every place, which can take a few seconds on a phone. Later ones are quick, so make one as the search screen opens: `places.search("a", limit = 1)`.

### Filters

```kotlin
val stops = places.near(
    -33.87, 151.21, radiusKm = 100.0, groups = setOf(PlaceGroup.OVERNIGHT),
    where = Where(cost = Where.Cost.FREE, has = setOf(YesNoFact.TOILETS), vehicle = Where.Vehicle.CARAVAN, roads = Where.Roads.TWO_WHEEL_DRIVE),
)
```

`where` narrows `near`, `along`, `search`, `countSearch`, `list` and `counts`. Every filter given must hold. Many places do not say everything, and a missing fact means not known, never no. So each filter has a rule for a place that does not say:

| Filter | Lets through | A place that does not say |
| --- | --- | --- |
| `cost`: `FREE` or `PAID` | `FREE` takes in payment by donation. | Left out |
| `dogs`: `ALLOWED` or `NOT_ALLOWED` | `ALLOWED` is yes, on a lead, or seasonal when `month` (1 to 12, default this month) is in the place's months. | Left out, as is a seasonal place whose months are not known |
| `has`, such as `setOf(YesNoFact.TOILETS)` | Places that say yes to every fact named. | Left out |
| `hasNot`, such as `setOf(YesNoFact.CROCODILES)` | Leaves out places that say yes to any fact named. | Kept |
| `vehicle`: `TENT`, `CAMPER_TRAILER`, `CARAVAN`, `MOTORHOME` or `BIG_RIG` | Leaves out places that say they do not take it. One that says nothing about a camper trailer, motorhome or big rig is read by what it says about caravans. | Kept |
| `roads`: `TWO_WHEEL_DRIVE` | Leaves out places that say they need an AWD or 4WD and, with `vehicle` other than a tent, those that take only off-road caravans. | Kept |
| `minNights` | Leaves out places whose stay limit is shorter than this many nights. A limit of 12 to 24 hours is one night. | Kept |
| `nearWater`, such as `Where.NearWater(Where.NearWater.Kind.BEACH, withinM = 500)` | Places measured to be that near a `BEACH` (bays too), `WATER` (a named river, creek or lake), a `BOAT_RAMP`, or `ANY` of these or swimming. | Left out |
| `states`, such as `setOf("NSW", "ACT")` | Places in these states and territories. | Left out |
| `ids`, `notIds` | Only, or all but, the places with these ids, such as a person's own list. Pass saved ids through `resolveId` first, so a place that has since been merged is found under its new id. | |
| `confirmedOnly = true` | Leaves out places a traveller added, or another source lists, that nobody has found there yet. | Kept |

- `includeUnknown` names the filters, of `cost`, `dogs` and `has`, that also let in places that do not say. Show then which of them do not.
- **A place that passes may only not say.** `hasNot`, `vehicle`, `roads` and `minNights` leave out what is known not to fit, no more. Never show a place as suitable or safe because it passed them.
- `cost`, `dogs`, `has`, `hasNot`, `vehicle`, `roads`, `minNights` and `nearWater` narrow places to stay (the `OVERNIGHT` group) only. Other places, such as dump points, pass them. Pass `groups = setOf(PlaceGroup.OVERNIGHT)` to leave those out.
- `withinM` may be up to 5,000, or 300 for `WATER`: the release measures no further. It measures bays and lakes only to 300 m and rivers to 200 m, so past that `ANY` and `BEACH` find only more beaches and boat ramps.
- A value that makes no sense throws an `IllegalArgumentException`.

### Maps and counts

```kotlin
val filters = Where(cost = Where.Cost.FREE)
val stays = setOf(PlaceGroup.OVERNIGHT)
val pins = places.list(Bounds(south = -34.2, west = 150.5, north = -33.4, east = 151.4), groups = stays, where = filters)
val counts = places.counts(setOf(YesNoFact.TOILETS, YesNoFact.SHOWERS), groups = stays, where = filters)
```

- `list` gives a `PlaceSummary` for each place, by id: what a map or list shows, and its own `displayName`. Read the rest with `places[id]` when a person opens the place. Without `bounds` it covers the whole release, and there is no limit.
- Show what a brief place says of itself: `standing` `SHOWN` is a place nobody has found there yet, `status` may be `REPORTED_CLOSED` or `TEMPORARILY_CLOSED`, and `entry` may be `PERMIT` or `PRIVATE`.
- `Bounds` is in degrees. When `west` is more than `east`, the box crosses longitude 180.
- `counts` gives `total`, as many as `list`; `unknown`, how many more there would be with every filter in `includeUnknown`; `byKind`; and `byFact`, with how many places say yes, say no and do not say for each fact asked about.
- Call them off the main thread: over the whole release, `list`, and `counts` of facts, can take several seconds on a phone.

### Your own places and edits

An app often has places and changes of its own: one a person just added, a correction sent and not in the data yet, a place somebody chose to hide. Give them to `setOwn` and every read answers with them, `counts`, `search` and `count()` included.

```kotlin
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
```

The app keeps this data, and the package holds it in memory and writes none of it to the release. `toJson()` gives it as a text to save and `OwnData.fromJson(text)` reads that, the same JSON as in the JavaScript and Swift packages. Pass it as `own` when you open, and call `setOwn` with all of it again whenever it changes: each call replaces what was laid before, and `OwnData()` takes it all off. When something in it is not right, such as a `lat` of 95, it throws an `IllegalArgumentException` and changes nothing. A new release is read with the same data over it. The first read after each `setOwn`, and after a `swapIn()` that follows one, lays it, and other reads wait for that: with thousands of edits it can take some seconds on a phone.

**`places`** are places the release does not have.

- The `id` is 1 to 200 letters, digits or signs with no spaces: `local_1` is fine.
- `facts` and `fields` go by their names in the release, such as `drinking_water`, and hold what JSON can: `null`, a `Boolean`, a number, a `String`, a `List` or a `Map`. `fields` holds anything else a place's record may have, such as `description`. Left out, `status` is `open`. Give `state`, such as `"NSW"`, for the `states` filter to find it, and `group` for a kind the package does not know.
- Once the release has a place with that id, or the place `links` leads it to, the release's place is the one read.

**`edits`** change places, the release's or your own, in the order given: of two changes to one field, the later counts.

- `changes` holds fields by their names in the release. `facts`, `fact_sources` and `fact_dates` change only the entries named, and any other field is replaced whole. `null` takes a fact or field off (`name`, `osm` and `rating` become null).
- A changed fact, `name`, `location`, `status` or `description` gets the source `feedback` and loses its old date, as the old ones were of the old value. Give `fact_sources` and `fact_dates` in the same edit to say otherwise.
- `isHidden = true` leaves the place out of every read, `places[id]` included. A later edit with `isHidden = false` brings it back.
- An edit to an id that was merged changes the place it became. Hiding a merged id hides nothing, as that says nothing about the place it became.
- An edit to a place the release does not have is kept, and counts when a later release has it.
- An edit stays over every later release until you take it off. `released(id)` gives the release's own version, so you can tell when it has caught up.

**`links`** lead one id to another: for a place the person added on this phone, from your id to the one it got in Open Camping DB. `places[id]` and `resolveId(id)` follow them, and so do edits. An id the release has always means the release's place.

An intake's recent list, what people sent since the last release, can be laid over the same way: a new place as an `OwnPlace`, a change as a `PlaceEdit` with the fact and its date, and a place taken down as one with `isHidden = true`. Leave out the changes whose `in_data_at` is before the open release was made.

### `Place`

`place.displayName` is what to show: the place's name, else its Label, else its kind's label, with `source` saying which. About half of all places have no name. Show a Label ("Campground by Black Bobs Creek") as a description, never as the place's name, and never send it back in a report as a name.

`place.facts` holds what is known. **A fact that is null is not known: never show it as no, and never as safe.** `place.factSources` says where each came from, by its name in the release: show a fact whose source is `FactSource.RULE` as what is usual for that kind of place, not as something anyone reported.

Kinds, sources and other lists may gain values in any release. Each is a class that takes any string (`OpenValue`), so a new one never stops a place from being read, and a `when` over one needs an `else`. Give one over `UpdateResult.Status` or `UpdateFailure` an `else` too, as later versions may add to them. A place of a kind you do not know still has a `group` and a `displayName`. The whole record, with anything this version does not know, is JSON in `place.record`.

## What is checked

- Every download is checked against the size and SHA-256 in the manifest before it is used.
- The database and changesets are fetched only from the release downloads the manifest's database is in: https, the same host, and under the same path. Redirects are followed only to https. No cookies are kept or sent, unless the app has set a default `CookieHandler`, which Android then uses for every such request. A changeset listed anywhere else is ignored. Trust in the manifest itself rests on its https address.
- A changeset is applied only when every change finds the exact row it was made from, in one transaction, on a copy.
- A release of a newer `format_version` than the package reads, or of another database layout, is refused, and the last good copy stays open.

A copy shipped in the app is not checked against a SHA-256, as it is inside the app's own signature. Its release row is.

`places` makes no requests but those for the manifest and the files it names, and sends nothing about the user.

## Send feedback

`feedback` sends what travellers and owners say about places to an Open Camping DB intake. The rules an app follows, what each fact and report may hold, and what the intake decides are in the [integration guide](https://github.com/opencampingdb/feedback-engine/blob/main/docs/integration.md). It is written for the JavaScript package, whose calls these match.

1. Ask for an app key with the **App key** form in [feedback-engine](https://github.com/opencampingdb/feedback-engine/issues/new/choose). Until you have one, the public test key `ocdb-test-0000000000000000` answers reports, reviews and checks, and keeps nothing. Never ship it.
2. Make one client and keep it for the life of the app. Two over the same storage would each save over the other's queue, so use it from one process of the app.
3. Show `FeedbackConsent.TITLE` and `TEXT` with an agree button, and pass `consent = true` only once the traveller agreed. Without it nothing is sent.

```kotlin
val feedback = FeedbackClient(
    FeedbackOptions(
        endpoint = "https://ocdb-feedback-intake.scrytch.workers.dev",
        appKey = "ocdb-test-0000000000000000",
        appVersion = "1.0.0",
        storage = FileFeedbackStorage(context),
        onAnswered = { answer ->
            // What became of each item, now or on a later flush. `ref` is your own record's id.
            val outcome = answer.outcome
            if (outcome is Answer.Outcome.Sent) println("${answer.ref} ${outcome.id} ${outcome.decision}")
        },
    ),
)

val report = Report.fact(FactName.SHOWERS, true, FirstHand.SAYS_SO)
when (val result = feedback.report(report, about = PlaceTarget.Id(place.id), consent = hasAgreed, ref = "draft-1")) {
    is SubmitResult.Sent -> println(if (result.decision == ItemDecision.Live) "Shown to everyone at once" else "Sent, and checked before it shows")
    SubmitResult.Queued -> println("Saved. It goes when there is a connection")
    is SubmitResult.Rejected -> println("Refused ${result.httpStatus}")
}
```

The calls may be made from any thread, the main one too. Everything but an owner's request or a photo is saved before it is sent, so nothing is lost offline. Call `flush()` when the app comes to the foreground. An item is dropped only when the intake itself refuses it, when it is over 30 days old, when the queue is over 100 items (the oldest goes, but never a request to erase something, and items being sent are not counted), or when the new place it waits for was dropped. `onAnswered` hears of each. Later versions may add to the results and lists of reasons, so give a `when` over one an `else`. A call throws `FeedbackException.Invalid`, with every reason, when the intake would refuse the input, and then nothing is queued.

On Android 7.0, the certificate of the intake or photo service must come from a root that version trusts: see [Android 7.0](#android-70), whose configuration covers GitHub's downloads alone.

### `FeedbackClient`

| | |
| --- | --- |
| `report(report, about, ...)` | A `Report`: `fact`, `doubt`, `clear`, `contact`, `closed`, `reopened`, `wrongLocation`, `name`, `description`, `kind`, `remove`, `commonsMismatch` or `other`. |
| `reportFacts(facts, about, ...)` | A traveller's edit of one place: every fact they set, checked together and sent at once. |
| `addPlace(place, ...)` | A place that is not in the data. Its id is `PlaceId.ofNewPlace` of the id it was sent under. |
| `review(review, of, ...)`, `check(check, of, ...)` | A review, and whether a place is still there. |
| `reportReview`, `eraseReviews` | Reports a published review, and asks for a contributor's reviews to be removed. |
| `withdraw(place, ...)` | Takes back a place this install added, within 24 hours. |
| `claimPlace`, `listPlace`, `updatePlace` | An owner's requests, sent at once and never queued. Show `FeedbackConsent.OWNER_TERMS_SUMMARY` first. |
| `flush(ignoringBackoff)`, `pending()`, `queueSummary()`, `queuedRefs()` | Sends what is due, and how the queue stands. |
| `newPlace(ref)`, `progress(ids)` | Where a new place, and each contribution, is. |

`report`, `reportFacts`, `addPlace`, `review` and `check` take `wait = false` to answer as soon as the input is saved, without waiting for the network.

To say more about a place the traveller has just added, give `addPlace` a `ref` and name the place `PlaceTarget.New(ref)`. Those items wait until the new place has its id.

### `FeedbackOptions`

| | Default | |
| --- | --- | --- |
| `storage` | | Where the queue and device id are kept. `FileFeedbackStorage(context)` keeps them in files in the app's own folder that is left out of backups. |
| `transport` | `HttpTransport()` | Makes the requests. It follows no redirect, which could carry the app key to another host. |
| `attest`, `onAttestationRejected` | none | Proves the app is genuine: see below. |
| `humanCheck` | none | Gives a Cloudflare Turnstile token, for an app key that needs one. |
| `onAnswered`, `onQueueUnreadable` | none | Hear what became of each item, and of a stored queue that could not be read. Each may call the client. |
| `timeout`, `maxQueueLength`, `maxQueueAge`, `maxBatchSize` | 30 seconds, 100, 30 days, 50 | |
| `storagePrefix`, `deviceId` | `ocdb.feedback`, a stored random UUID | |

### Play Integrity

An app key may need each request to carry a Play Integrity token. Make it with a [standard request](https://developer.android.com/google/play/integrity/standard) whose request hash is the body's SHA-256, as [section 7 of the guide](https://github.com/opencampingdb/feedback-engine/blob/main/docs/integration.md#7-prove-the-app-with-app-attest-or-play-integrity) says:

```kotlin
attest = { request -> mapOf("x-attest-platform" to "android", "x-attest-token" to playIntegrityToken(request.sha256)) },
```

`playIntegrityToken` is the app's own function. When it throws, the item stays queued. So does one whose token the intake refuses, and `onAttestationRejected` hears why.

### Check a form before it is sent

`FeedbackText` tidies names and text (`tidyName`, `tidyText`, `formatPhone`) and finds what would be held (`firstProblem`). `FactName.accepts` says whether a fact takes a value. `FeedbackLinks` checks contacts and links, `OpeningHours` opening hours and open months, and `Charge` a charge. They answer as the intake does.

### What changed since the last release

The intake lists new places and changes that are already live at `GET /v1/places/recent`. Read it with `RecentList.read`, and lay the changes over a place with `place.withRecentChanges(list.changes, places.dataVersion)`. [The recent list](https://github.com/opencampingdb/feedback-engine/blob/main/docs/integration.md#the-recent-list) says how to show it.

### Photos

Open Camping DB holds no photos. `PhotoClient` sends them to a photo service of your own, made with Open Camping DB's photo kit: see [photos.md](https://github.com/opencampingdb/feedback-engine/blob/main/docs/photos.md).

```kotlin
val photos = PhotoClient(
    FeedbackOptions(endpoint = "https://photos.example.org", appKey = "example-key", appVersion = "1.0.0", storage = FileFeedbackStorage(context)),
    object : NewPlacePhotos {
        override suspend fun status(ref: String) = feedback.newPlace(ref)
        override suspend fun load(key: String) = savedPhoto(key)
        override suspend fun onSettled(settled: PhotoSettled) = forgetPhoto(settled.key)
    },
)
val sent = photos.send(PhotoFiles(full, thumbnail), of = PlaceTarget.Id(place.id), contributor, consent = hasAgreed, PhotoDetails(caption = "The river sites"))
```

Both files must be upright JPEGs, `full` about 1600 px and up to 1.5 MB, `thumbnail` about 400 px and up to 200 KB. Where and when a photo was taken, and all its other metadata, is removed before it leaves the phone. That needs a file that can be read to its end: when `Jpeg.metadata(Jpeg.withoutMetadata(file))` is not empty, the file is damaged and is refused, so decode it and encode it again first. A photo is sent at once: on `PhotoResult.Offline`, keep the files and try again. `NewPlacePhotos` is needed only for photos of a place that has no id yet, which wait for a later `flush`.

The client also has `photoPass`, `vote`, `reportPhoto`, `removePhoto`, `erasePhotos`, `setHeroPhoto` and `progress`.

## Reporting problems

Open an issue on [opencampingdb/ocdb-kotlin](https://github.com/opencampingdb/ocdb-kotlin/issues) for a problem with these packages. For a problem with the data itself, open one on [opencampingdb/data](https://github.com/opencampingdb/data/issues).

## Licence

The packages are under the Apache License 2.0. The data is under the ODbL 1.0, with contents under the DbCL 1.0: see the [data repository](https://github.com/opencampingdb/data).
