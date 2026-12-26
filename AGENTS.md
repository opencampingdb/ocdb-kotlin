# Agents working in this repository

Open Camping DB is neutral. Nothing specific to any app, company or person that uses it goes in this repository: not in code, tests, examples, docs, configuration, commit messages, issues or pull requests. Examples use `example-app` and `com.example.app`. The Neutral workflow fails when a file or commit message matches the organisation's list of terms.

This repository holds the Kotlin package a Connecting app (an app that reads Open Camping DB releases) uses to read them on Android. Keep it generic: a capability one app needs belongs here only when any Connecting app could use it.

## Running the checks

```sh
./gradlew :places:testDebugUnitTest :places:lintRelease
./gradlew :places:connectedDebugAndroidTest   # with a device or emulator
```

The tests in `places/src/sharedTest` run both ways: on the JVM with Robolectric, and on a device with the SQLite of its Android. CI runs them on API 24, the oldest the package takes, and a recent one, and builds and tests the example app in `examples/nearby`, whose screens are checked by hand.

Tests build releases from the fixture in `places/src/sharedTest/resources/fixtures` and serve them from a fake downloader (`Helpers.kt`). Test what a Connecting app sees where you can. `changeset.bin` was made by SQLite's own session extension: `node scripts/make-changeset-fixture.mjs` writes it again.

## Rules for the code

- No dependencies but `kotlinx-coroutines-core`. SQLite and `org.json` come with Android.
- It runs on API 24 with no desugaring: no `java.time`, no SQLite feature newer than 3.9, and no pragma functions.
- The package answers as `@opencampingdb/places` ([places-js](https://github.com/opencampingdb/places-js)) and [ocdb-swift](https://github.com/opencampingdb/ocdb-swift) do. A change to what one does with a release goes in the others: which copy opens, when changesets are taken, when it falls back to the whole database, `OLDER_RELEASE`, remembered failures, and files only from the release downloads the manifest's database is in. `Route.kt` and `SearchIndex.kt` answer as theirs do, and `along.json` and `search.json` are the same files in all three.
- The database's tables, layouts and changeset rules are the data repository's (`pipeline/database.py`, `docs/connecting/sqlite-and-changesets.md`). Add a layout to `SUPPORTED_LAYOUT_VERSIONS` only once the queries read it. `scripts/BundleRelease.java` has the format and layout too.
- Check every file against the manifest's `bytes` and `sha256` before using it. Never open a release whose `format_version` is newer than `SUPPORTED_FORMAT_VERSION`, and never let a failed update or an older release replace the last good copy.
- Nothing in a manifest, database or changeset may crash the app: check every length and size, and use no arithmetic that can overflow on a value that was downloaded.
- One fact this version cannot read must not lose the place. Lists of strings are open (`OpenValue`), and the whole record stays on `Place.record`.
- `Generated.kt` comes from the data repository's schema. Do not edit it: run `node scripts/generate-types.mjs <commit of opencampingdb/data>`.

## Versions and publishing

The version is in `places/build.gradle.kts`: patch for a fix, minor for a new call, option, field or type, and, before 1.0.0, minor for a breaking change too, saying in the pull request what apps must change. A maintainer publishes. Agents do not.
