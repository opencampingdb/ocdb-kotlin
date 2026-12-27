package io.github.opencampingdb.places

import android.database.sqlite.SQLiteFullException
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class UpdateTests {
    // Moving to a newer release

    @Test fun downloadsNothingButTheManifestWhenUpToDate() = test {
        val first = opened()
        assertEquals(UpdateResult(UpdateResult.Status.UP_TO_DATE, dataVersion(1)), first.places.update())
        assertEquals(listOf(MANIFEST_URL), first.server.requests)
    }

    @Test fun appliesAChangesetAndDownloadsNothingElse() = test {
        val first = opened()
        val next = first.server.publish(release(2, release2Places(), from = listOf(first.release)))
        assertEquals(updated(2), first.places.update())
        assertEquals(listOf(MANIFEST_URL, next.changesetUrls[0]), first.server.requests)
        assertEquals(listOf(1), first.store.applied)
        assertEquals(9, first.places.count())
        assertEquals("Wattle Flat Camping Area", first.places[Id.NAMED_CAMP]?.name)
        assertEquals(2, first.places.near(-35.0, 149.0, radiusKm = 1.0).size)
        assertEquals(ReleaseInfo.Source.DOWNLOAD, first.places.info.source)
        assertEquals(first.folder.expected(), first.folder.files)

        first.server.isOffline = true
        val reopened = launch(first.folder, first.server).places
        assertEquals(dataVersion(2), reopened.dataVersion)
        assertEquals("New Camp", reopened[Id.ADDED]?.name)
    }

    @Test fun followsAPathOfSeveralChangesetsPreferringADailyOne() = test {
        val first = opened()
        val two = release(2, release2Places(), from = listOf(first.release))
        val three = first.server.publish(release(3, release2Places().drop(1), from = listOf(two), daily = listOf(first.release), carry = two))
        assertEquals(updated(3), first.places.update())
        assertEquals(listOf(MANIFEST_URL, three.changesetUrls[1]), first.server.requests)
        assertNull(first.places[Id.NAMED_CAMP])

        // From a fresh copy of release 1, release 4 is two files away.
        val four = release(4, release2Places(), from = listOf(three), carry = three)
        val fresh = opened(first.release)
        for (release in listOf(three, four)) fresh.server.publish(release)
        assertEquals(updated(4), fresh.places.update())
        assertEquals(listOf(MANIFEST_URL, three.changesetUrls[1], four.changesetUrls[0]), fresh.server.requests)
        assertEquals(listOf(2), fresh.store.applied)
        assertEquals(9, fresh.places.count())
    }

    @Test fun downloadsTheWholeDatabaseWhenThereIsNoPath() = test {
        val first = opened()
        val next = first.server.publish(release(2, release2Places()))
        assertEquals(updated(2), first.places.update())
        assertEquals(listOf(MANIFEST_URL, next.databaseUrl), first.server.requests)
        assertEquals(9, first.places.count())
        assertEquals(1, first.folder.databases.size)
    }

    @Test fun downloadsTheWholeDatabaseWhenTheChangesetsDoNotApplyAndDoesNotTryThemAgain() = test {
        val first = opened { it.failsApply = true }
        val next = first.server.publish(release(2, release2Places(), from = listOf(first.release)))
        first.server.damage(next.databaseUrl)
        val failed = first.places.update()
        assertEquals(UpdateFailure.CHECKSUM, failed.reason)
        assertTrue("the changesets did not apply: the apply failed" in failed.message.orEmpty())
        assertEquals(dataVersion(1), first.places.dataVersion)
        assertEquals(listOf(MANIFEST_URL, next.changesetUrls[0], next.databaseUrl), first.server.requests)
        assertEquals(1, first.folder.databases.size)

        first.server.repair(next.databaseUrl)
        first.server.forgetRequests()
        // After a restart too.
        assertEquals(updated(2), launch(first.folder, first.server).places.update())
        assertEquals(listOf(MANIFEST_URL, next.databaseUrl), first.server.requests)
        assertFalse("apply-failed.txt" in first.folder.files)
    }

    @Test fun downloadsTheWholeDatabaseWhenAChangesetWasMadeFromOtherData() = test {
        val first = opened()
        // Made from a release 1 that is not the one the device has.
        val next = first.server.publish(release(2, from = listOf(release(places = release2Places()))))
        val result = first.places.update()
        assertEquals(UpdateResult.Status.UPDATED, result.status)
        assertTrue("met a conflict" in result.message.orEmpty())
        assertEquals(listOf(MANIFEST_URL, next.changesetUrls[0], next.databaseUrl), first.server.requests)
        assertEquals(8, first.places.count())
    }

    @Test fun downloadsTheWholeDatabaseWhenChangesetsLeadElsewhere() = test {
        val first = opened()
        val two = release(2, from = listOf(first.release))
        val three = first.server.publish(release(3, release2Places(), edit = { manifest ->
            manifest.put("changesets", JSONArray().put(JSONObject(two.manifest.getJSONArray("changesets").getJSONObject(0).toString()).put("to", dataVersion(3))))
        }))
        first.server.serve(two.changesetUrls[0], two.files.getValue(two.changesetUrls[0]))
        assertEquals(updated(3), first.places.update())
        assertEquals(listOf(MANIFEST_URL, two.changesetUrls[0], three.databaseUrl), first.server.requests)
        assertEquals(1, first.folder.databases.size)
    }

    // Keeping the last good copy

    @Test fun refusesALayoutOrFormatItDoesNotRead() = test {
        val first = opened()
        for (release in listOf(release(2, layout = 5), release(3, layout = 4), release(4, formatVersion = 14), release(5, edit = { it.remove("layout_version") }))) {
            first.server.publish(release)
            assertEquals(UpdateResult.Status.FORMAT_UNSUPPORTED, first.places.update().status)
        }
        assertEquals(List(4) { MANIFEST_URL }, first.server.requests)
        assertEquals(dataVersion(1), launch(first.folder, first.server).places.dataVersion)
    }

    @Test fun refusesADatabaseWhoseOwnFormatOrLayoutItDoesNotReadAndDoesNotDownloadItAgain() = test {
        for (release in listOf(release(2, formatVersion = 14, manifestFormat = 13), release(2, layout = 4, manifestLayout = 3))) {
            val first = opened()
            first.server.publish(release)
            assertEquals(UpdateResult.Status.FORMAT_UNSUPPORTED, first.places.update().status)
            assertEquals(listOf(MANIFEST_URL, release.databaseUrl), first.server.requests)
            first.server.forgetRequests()
            val again = first.places.update()
            assertEquals(UpdateResult.Status.FORMAT_UNSUPPORTED, again.status)
            assertEquals(dataVersion(1), again.dataVersion)
            assertEquals(listOf(MANIFEST_URL), first.server.requests)
            assertEquals(8, first.places.count())
            assertEquals(1, first.folder.databases.size)
        }
    }

    @Test fun downloadsADatabaseAgainAfterAnUpgradeThatReadsItsLayout() = test {
        val first = opened()
        val next = first.server.publish(release(2, layout = 5, manifestLayout = 3))
        assertEquals(UpdateResult.Status.FORMAT_UNSUPPORTED, first.places.update().status)
        first.server.forgetRequests()
        assertEquals(updated(2), launch(first.folder, first.server, layouts = listOf(3, 5)).places.update())
        assertEquals(listOf(MANIFEST_URL, next.databaseUrl), first.server.requests)
    }

    @Test fun doesNotDownloadADatabaseAgainThatDidNotHoldTheManifestsRelease() = test {
        val first = opened()
        val wrong = first.server.publish(release(2, manifestVersion = dataVersion(3)))
        assertEquals(UpdateFailure.PARSE, first.places.update().reason)
        assertEquals(listOf(MANIFEST_URL, wrong.databaseUrl), first.server.requests)
        first.server.forgetRequests()
        val second = first.places.update()
        assertEquals(UpdateFailure.PARSE, second.reason)
        assertTrue("not downloaded again until the manifest changes" in second.message.orEmpty())

        // After a restart too.
        val restarted = launch(first.folder, first.server).places
        assertEquals(UpdateFailure.PARSE, restarted.update().reason)
        assertEquals(listOf(MANIFEST_URL, MANIFEST_URL), first.server.requests)

        // A new manifest is tried.
        val fixed = first.server.publish(release(4))
        first.server.forgetRequests()
        assertEquals(updated(4), restarted.update())
        assertEquals(listOf(MANIFEST_URL, fixed.databaseUrl), first.server.requests)
    }

    @Test fun keepsTheOpenCopyWhenADownloadIsDamagedOrStopsShort() = test {
        val first = opened()
        val next = first.server.publish(release(2, release2Places(), from = listOf(first.release)))
        first.server.damage(next.changesetUrls[0])
        first.server.damage(next.databaseUrl)
        assertEquals(UpdateFailure.CHECKSUM, first.places.update().reason)
        assertEquals("Wattle Flat Camp", first.places[Id.NAMED_CAMP]?.name)

        val whole = first.server.publish(release(3, release2Places()))
        val full = whole.files.getValue(whole.databaseUrl)
        first.server.serve(whole.databaseUrl, full.copyOf(100))
        assertEquals(UpdateFailure.CHECKSUM, first.places.update().reason)
        assertEquals(first.folder.expected(), first.folder.files)
        // A download that stopped short is tried again.
        first.server.serve(whole.databaseUrl, full)
        assertEquals(updated(3), first.places.update())
    }

    @Test fun downloadsTheWholeDatabaseWhenAChangesetIsDamaged() = test {
        val plain = "plain".encodeToByteArray()
        for (isGzip in listOf(true, false)) {
            val first = opened()
            val next = first.server.publish(release(2, release2Places(), from = listOf(first.release), edit = {
                if (!isGzip) it.getJSONArray("changesets").getJSONObject(0).put("bytes", plain.size).put("sha256", sha256(plain))
            }))
            if (isGzip) first.server.damage(next.changesetUrls[0]) else first.server.serve(next.changesetUrls[0], plain)
            val result = first.places.update()
            assertEquals(UpdateResult.Status.UPDATED, result.status)
            assertTrue("so the whole database was downloaded" in result.message.orEmpty())
            assertEquals(listOf(MANIFEST_URL, next.changesetUrls[0], next.databaseUrl), first.server.requests)
            assertEquals(9, first.places.count())
            assertEquals(first.folder.expected(), first.folder.files)
        }
    }

    // A damaged copy

    private class Damaged(val folder: TestFolder, val server: Server, val release: TestRelease, val places: List<JSONObject>)

    /** Release 1 with places enough to fill many pages, its stored copy damaged in the middle, where opening does not look. */
    private suspend fun TestScope.damaged(): Damaged {
        val places = List(400) { JSONObject(fixturePlaces()[0].toString()).put("id", "ocdb_01J0000000000000000000${padded(it, 4)}") }
        val folder = folder()
        val server = Server()
        val release = server.publish(release(places = places))
        launch(folder, server).places.close()
        RandomAccessFile(File(folder.file, folder.named()), "rw").use {
            it.seek(it.length() / 2 / 4096 * 4096)
            it.write(ByteArray(80 * 1024))
        }
        server.forgetRequests()
        return Damaged(folder, server, release, places)
    }

    @Test fun downloadsAgainACopyAReadFoundDamaged() = test {
        val copy = damaged()
        val places = launch(copy.folder, copy.server).places
        assertThrows(PlacesException::class.java) { places.all() }
        assertEquals(updated(1), places.update())
        assertEquals(listOf(MANIFEST_URL, copy.release.databaseUrl), copy.server.requests)
        assertEquals(400, places.all().size)
        assertEquals(UpdateResult.Status.UP_TO_DATE, places.update().status)
        assertEquals(copy.folder.expected(), copy.folder.files)
    }

    @Test fun swapsInTheReleaseThatWaitsOnceTheOpenOneIsFoundDamaged() = test {
        val copy = damaged()
        val places = launch(copy.folder, copy.server, holds = true).places
        copy.server.publish(release(2, copy.places))
        assertEquals(UpdateResult.Status.READY, places.update().status)
        assertThrows(PlacesException::class.java) { places.all() }
        assertEquals(updated(2), places.update())
        assertEquals(400, places.all().size)
        assertEquals(UpdateResult.Status.UP_TO_DATE, places.update().status)
        assertEquals(1, copy.folder.databases.size)
    }

    @Test fun swapsInTheReplacementOfADamagedCopyAtOnceThoughUpdatesAreHeld() = test {
        val copy = damaged()
        val places = launch(copy.folder, copy.server, holds = true).places
        assertThrows(PlacesException::class.java) { places.all() }
        copy.server.publish(release(3, copy.places))
        assertEquals(updated(3), places.update())
        assertEquals(null, places.waitingVersion)
        assertEquals(400, places.all().size)
        assertEquals(copy.folder.expected(), copy.folder.files)
    }

    @Test fun notesDamageToTheCopyTheNextLaunchOpensThoughANewerOneWaits() = test {
        val copy = damaged()
        val places = launch(copy.folder, copy.server, holds = true) { it.failsPointer = true }.places
        copy.server.publish(release(2, copy.places))
        val result = places.update()
        assertEquals(UpdateResult.Status.READY to false, result.status to result.stored)
        assertThrows(PlacesException::class.java) { places.all() }
        assertTrue("damaged.txt" in copy.folder.files)
    }

    @Test fun aLaunchAfterACopyWasFoundDamagedReplacesIt() = test {
        // With no signal, from the same release in the app.
        val offline = damaged()
        launch(offline.folder, offline.server).places.use { places -> assertThrows(PlacesException::class.java) { places.search("camp") } }
        assertTrue("damaged.txt" in offline.folder.files)
        offline.server.isOffline = true
        val bundled = launch(offline.folder, offline.server, bundled = offline.release.bundled()).places
        assertEquals(ReleaseInfo.Source.BUNDLED, bundled.info.source)
        assertEquals(400, bundled.all().size)
        assertEquals(offline.folder.expected(), offline.folder.files)

        // Else by a check, though the last was under an hour ago.
        val online = damaged()
        launch(online.folder, online.server).places.use { places -> assertThrows(PlacesException::class.java) { places.all() } }
        val places = launch(online.folder, online.server, checks = true).places
        eventually { places.lastUpdate != null }
        assertEquals(updated(1), places.lastUpdate)
        assertEquals(400, places.all().size)
        assertEquals(online.folder.expected(), online.folder.files)
    }

    @Test fun triesOnceAtLaunchToReplaceADamagedCopy() = test {
        val copy = damaged()
        launch(copy.folder, copy.server).places.use { places -> assertThrows(PlacesException::class.java) { places.all() } }
        val first = launch(copy.folder, copy.server, checks = true) { it.failsUnpack = true }.places
        eventually { first.lastUpdate != null }
        assertEquals(UpdateFailure.STORAGE, first.lastUpdate?.reason)
        first.close()
        copy.server.forgetRequests()
        val second = launch(copy.folder, copy.server, checks = true).places
        delay(50)
        assertEquals(emptyList<String>(), copy.server.requests)
        assertThrows(PlacesException::class.java) { second.all() }
        assertEquals(updated(1), second.update())
        assertEquals(400, second.all().size)
        assertEquals(copy.folder.expected(), copy.folder.files)
    }

    @Test fun refusesAWholeDatabaseOrABundledOneThatIsDamaged() = test {
        val copy = damaged()
        launch(copy.folder, copy.server).places.use { places -> assertThrows(PlacesException::class.java) { places.all() } }
        val bytes = File(copy.folder.file, copy.folder.named()).readBytes()
        val manifest = copy.release.manifest.toString()
        val bundled = launch(copy.folder, copy.server, bundled = BundledRelease({ manifest.byteInputStream() }, { bytes.inputStream() })).places
        assertEquals(ReleaseInfo.Source.STORAGE, bundled.info.source)

        assertEquals(1, copy.folder.databases.size)

        // As published, release 2 is damaged, and is what its manifest describes.
        val next = release(2, copy.places)
        val whole = next.database.readBytes()
        val packed = gzip(whole.copyOf().also { it.fill(0, whole.size / 2 / 4096 * 4096, whole.size / 2 / 4096 * 4096 + 80 * 1024) })
        next.manifest.getJSONObject("database").put("bytes", packed.size).put("sha256", sha256(packed))
        val first = opened()
        first.server.publish(next)
        first.server.serve(next.databaseUrl, packed)
        for (expected in listOf(listOf(MANIFEST_URL, next.databaseUrl), listOf(MANIFEST_URL))) {
            first.server.forgetRequests()
            assertEquals(UpdateFailure.PARSE, first.places.update().reason)
            assertEquals(expected, first.server.requests)
        }
        assertEquals(8, first.places.count())
        assertEquals(1, first.folder.databases.size)

        // With no sound copy it is tried again, as the file may have been damaged on this device.
        val empty = folder()
        repeat(2) {
            first.server.forgetRequests()
            openFailure(empty, first.server)
            assertEquals(listOf(MANIFEST_URL, next.databaseUrl), first.server.requests)
        }
    }

    @Test fun downloadsOnceNotAtEachLaunchWhenTheReplacementCannotBeNamed() = test {
        val copy = damaged()
        launch(copy.folder, copy.server).places.use { places -> assertThrows(PlacesException::class.java) { places.all() } }
        copy.server.forgetRequests()
        repeat(3) {
            val places = launch(copy.folder, copy.server, checks = true) { it.failsPointer = true }.places
            if (it == 0) eventually { places.lastUpdate?.stored == false }
            delay(30)
            places.close()
        }
        assertEquals(listOf(MANIFEST_URL, copy.release.databaseUrl), copy.server.requests)
    }

    @Test fun neverCarriesDamageNoReadHasFoundIntoTheNextRelease() = test {
        val copy = damaged()
        val next = copy.server.publish(release(2, copy.places, from = listOf(copy.release)))
        val places = launch(copy.folder, copy.server).places
        assertEquals(UpdateResult.Status.UPDATED, places.update().status)
        assertEquals(listOf(MANIFEST_URL, next.changesetUrls[0], next.databaseUrl), copy.server.requests)
        assertEquals(400, places.all().size)
    }

    @Test fun answersAFileThatChecksOutButDoesNotUnpackAsItShould() = test {
        val first = opened()
        val plain = "plain".encodeToByteArray()
        val next = first.server.publish(release(2, edit = { it.getJSONObject("database").put("bytes", plain.size).put("sha256", sha256(plain)) }))
        first.server.serve(next.databaseUrl, plain)
        assertEquals(UpdateFailure.GUNZIP, first.places.update().reason)
        // Larger unpacked than the manifest says.
        first.server.publish(release(3, edit = { it.getJSONObject("database").put("unpacked_bytes", 4096) }))
        assertEquals(UpdateFailure.GUNZIP, first.places.update().reason)
        assertEquals(1, first.folder.databases.size)
    }

    @Test fun keepsTheOpenCopyWhenTheManifestCannotBeRead() = test {
        val first = opened()
        for (bad in listOf(
            "", "[]", "{", "null", """{"format_version": 13}""", """{"format_version": true, "data_version": "x"}""",
            """{"format_version": 13, "data_version": "x", "layout_version": 3}""", "[".repeat(200_000), """{"a":""".repeat(200_000),
        )) {
            first.server.serve(MANIFEST_URL, bad.encodeToByteArray())
            assertEquals(bad.take(80), UpdateFailure.MANIFEST, first.places.update().reason)
        }
        assertEquals(dataVersion(1), first.places.dataVersion)
    }

    @Test fun answersA404AsNetworkNamingTheStatus() = test {
        val first = opened()
        val result = launch(first.folder, Server()).places.update()
        assertEquals(UpdateFailure.NETWORK, result.reason)
        assertTrue("HTTP 404" in result.message.orEmpty())
    }

    @Test fun answersADownloadersOwnTimeLimitAsNetwork() = test {
        val first = opened()
        val slow = object : ReleaseDownloader {
            override suspend fun fetch(url: String): ByteArray = withTimeout(20) { delay(60_000); ByteArray(0) }

            override suspend fun download(url: String, file: File) = Unit
        }
        val updater = Updater(FileStore(first.folder.file), Updater.Settings(null, MANIFEST_URL, null, slow, null))
        updater.open(checksForUpdates = false)
        val result = updater.update()
        updater.close()
        assertEquals(UpdateFailure.NETWORK, result.reason)
        assertNotEquals("the update was stopped", result.message)
    }

    @Test fun neverMovesBackToAnOlderRelease() = test {
        val first = opened(release(2, release2Places()))
        // A stale, replayed or re-pointed manifest names release 1, with a changeset back to it.
        first.server.publish(release(1, from = listOf(first.release)))
        assertEquals(UpdateResult(UpdateResult.Status.OLDER_RELEASE, dataVersion(2)), first.places.update())
        assertEquals(listOf(MANIFEST_URL), first.server.requests)
        assertEquals(9, first.places.count())

        // Nor from a bundled copy newer than the latest release.
        val folder = folder()
        val bundled = launch(folder, first.server, release(3).bundled()).places
        assertEquals(UpdateResult(UpdateResult.Status.OLDER_RELEASE, dataVersion(3)), bundled.update())
        assertEquals(dataVersion(3), launch(folder, first.server).places.dataVersion)
    }

    @Test fun answersAFullDiskAsStorageAndDownloadsNothingAgain() = test {
        val first = opened()
        val next = first.server.publish(release(2, release2Places(), from = listOf(first.release)))
        first.store.failsUnpack = true
        assertEquals(UpdateFailure.STORAGE, first.places.update().reason)
        first.store.failsUnpack = false

        // It says nothing about the changesets, so they are tried again.
        first.store.failsApply = true
        first.store.applyError = SQLiteFullException("database or disk is full")
        assertEquals(UpdateFailure.STORAGE, first.places.update().reason)
        first.store.failsApply = false
        first.server.forgetRequests()
        assertEquals(updated(2), first.places.update())
        assertEquals(listOf(MANIFEST_URL, next.changesetUrls[0]), first.server.requests)

        // The whole database is not downloaded when there is no room for it.
        first.server.publish(release(3))
        first.store.space = 1000
        first.server.forgetRequests()
        assertEquals(UpdateFailure.STORAGE, first.places.update().reason)
        assertEquals(listOf(MANIFEST_URL), first.server.requests)
        assertEquals(first.folder.expected(), first.folder.files)
    }

    @Test fun answersADownloadWithNoRoomAsStorage() = test {
        val first = opened()
        first.server.publish(release(2))
        for ((error, reason) in listOf(IOException("write failed: ENOSPC (No space left on device)") to UpdateFailure.STORAGE, IOException("timeout") to UpdateFailure.NETWORK)) {
            val full = object : ReleaseDownloader {
                override suspend fun fetch(url: String): ByteArray = first.server.fetch(url)

                override suspend fun download(url: String, file: File) = throw IOException("the download failed", error)
            }
            Places.open({ FaultyStore(first.folder.file) }, Updater.Settings(null, MANIFEST_URL, null, full, null), checksForUpdates = false).use {
                assertEquals(reason, it.update().reason)
            }
        }
    }

    @Test fun waitsADayAfterAReleaseCouldNotBeStored() = test {
        val first = opened()
        val checked = File(first.folder.file, "last-check.json")
        first.server.publish(release(2))
        first.store.failsPointer = true
        assertEquals(false, first.places.update().stored)
        assertTrue(JSONObject(checked.readText()).getBoolean("full"))
        first.store.failsPointer = false
        first.server.publish(release(3))
        first.store.failsUnpack = true
        assertEquals(UpdateFailure.STORAGE, first.places.update().reason)
        assertTrue(JSONObject(checked.readText()).getBoolean("full"))
        first.places.close()
        for ((hours, checks) in listOf(23 to false, 25 to true)) {
            checked.writeText("""{"checked_at":${System.currentTimeMillis() - hours * 3_600_000L},"full":true}""")
            first.server.forgetRequests()
            val places = launch(first.folder, first.server, checks = true).places
            if (checks) {
                eventually { places.lastUpdate != null }
                assertEquals(updated(3), places.lastUpdate)
            } else {
                delay(50)
                assertEquals(emptyList<String>(), first.server.requests)
                places.close()
            }
        }
        assertFalse(JSONObject(checked.readText()).has("full"))
    }

    @Test fun answersRunningOutOfMemory() = test {
        val first = opened()
        val greedy = object : ReleaseDownloader {
            override suspend fun fetch(url: String): ByteArray = throw OutOfMemoryError("too large")

            override suspend fun download(url: String, file: File) = Unit
        }
        val places = Places.open({ FileStore(first.folder.file) }, Updater.Settings(null, MANIFEST_URL, null, greedy, null), false)
        val result = places.update()
        places.close()
        assertEquals(UpdateResult(UpdateResult.Status.FAILED, dataVersion(1), UpdateFailure.PARSE, message = "too large"), result)
    }

    @Test fun ignoresAReleaseTimeMoreThanADayAhead() = test {
        val first = opened(release(9, dataVersion = "20991201T000000Z-0000009", generated = "2099-12-01T00:00:00Z"))
        first.server.publish(release(2, release2Places()))
        assertEquals(updated(2), first.places.update())
    }

    // A stored file that does not open

    @Test fun keepsANewerStoredFileNamedWhenAnUpdateOffersNothingNewer() = test {
        for ((bundledN, manifestN, status) in listOf(
            Triple(1, 1, UpdateResult.Status.UP_TO_DATE), Triple(3, 1, UpdateResult.Status.OLDER_RELEASE), Triple(1, 2, UpdateResult.Status.OLDER_RELEASE),
        )) {
            val first = opened(release(4, release2Places()))
            val stored = first.folder.named()
            first.server.publish(release(manifestN))
            val bundled = release(bundledN).bundled()
            val locked = launch(first.folder, first.server, bundled) { store -> store.failsOpen = { it == stored } }.places
            assertEquals(ReleaseInfo.Source.BUNDLED, locked.info.source)
            assertEquals(status, locked.update().status)
            assertEquals(stored, first.folder.named())

            first.server.isOffline = true
            val later = launch(first.folder, first.server, bundled).places
            assertEquals(ReleaseInfo.Source.STORAGE, later.info.source)
            assertEquals(dataVersion(4), later.dataVersion)
        }
    }

    @Test fun letsAStoredFileThatDoesNotOpenGoOnceAnUpdateMovesOn() = test {
        val first = opened(release(2, release2Places()))
        val stored = first.folder.named()
        first.server.publish(release(3))
        val bundled = release().bundled()
        val locked = launch(first.folder, first.server, bundled) { store -> store.failsOpen = { it == stored } }.places
        assertEquals(updated(3), locked.update())
        assertNotEquals(stored, first.folder.named())
        assertEquals(listOf(first.folder.named()), first.folder.databases)
        first.server.isOffline = true
        assertEquals(dataVersion(3), launch(first.folder, first.server, bundled).places.dataVersion)
    }

    @Test fun letsItGoOnlyOnceTheNewerReleaseIsStored() = test {
        val first = opened(release(2))
        val stored = first.folder.named()
        first.server.publish(release(3))
        val locked = launch(first.folder, first.server, release().bundled()) { store ->
            store.failsOpen = { it == stored }
            store.failsPointer = true
        }
        assertEquals(false, locked.places.update().stored)
        assertEquals(stored, first.folder.named())
        assertTrue(stored in first.folder.files)
        locked.store.failsPointer = false
        assertEquals(UpdateResult.Status.UP_TO_DATE, locked.places.update().status)
        assertEquals(listOf(first.folder.named()), first.folder.databases)
        assertNotEquals(stored, first.folder.named())
    }

    // Storing

    @Test fun opensANewReleaseThatCannotBeStoredAndSaysSo() = test {
        val first = opened()
        first.server.publish(release(2, release2Places()))
        val places = launch(first.folder, first.server) { it.failsPointer = true }.places
        assertEquals(UpdateResult(UpdateResult.Status.UPDATED, dataVersion(2), stored = false, message = "disk full"), places.update())
        assertEquals(9, places.count())
        assertEquals(dataVersion(1), launch(first.folder, first.server).places.dataVersion)
    }

    @Test fun storesAReleaseOnTheNextCheckOnceItCan() = test {
        val first = opened()
        val next = first.server.publish(release(2, release2Places()))
        val launched = launch(first.folder, first.server) { it.failsPointer = true }
        assertEquals(false, launched.places.update().stored)
        launched.store.failsPointer = false
        val stored = first.folder.named()
        assertEquals(UpdateResult.Status.UP_TO_DATE, launched.places.update().status)
        assertNotEquals(stored, first.folder.named())
        assertEquals(listOf(first.folder.named()), first.folder.databases)
        assertEquals(9, launched.places.count())
        // The second check downloaded nothing but the manifest.
        assertEquals(1, first.server.requests.count { it == next.databaseUrl })
        assertEquals(dataVersion(2), launch(first.folder, first.server).places.dataVersion)
    }

    @Test fun removesUnstoredReleasesOnceALaterOneIsStored() = test {
        val first = opened()
        val launched = launch(first.folder, first.server) { it.failsPointer = true }
        for (n in 2..3) {
            first.server.publish(release(n))
            assertEquals(false, launched.places.update().stored)
        }
        // Release 2 was never named, so only the stored release 1 and the open release 3 are kept.
        assertEquals(2, first.folder.databases.size)
        launched.store.failsPointer = false
        first.server.publish(release(4))
        assertEquals(updated(4), launched.places.update())
        assertEquals(listOf(first.folder.named()), first.folder.databases)
    }

    @Test fun neverRemovesAFileUnderAReader() = test {
        val store = FileStore(folder().file)
        release().database.copyTo(store.path("ocdb-a.db"))
        val open = OpenRelease.open("ocdb-a.db", store, ReleaseInfo.Source.STORAGE, listOf(3))
        assertTrue(open.acquire())
        assertTrue(open.acquire())
        open.remove()
        assertFalse(open.acquire())
        open.release()
        assertTrue(store.exists("ocdb-a.db"))
        assertTrue(open.database.isOpen)
        open.release()
        assertFalse(store.exists("ocdb-a.db"))
        assertFalse(open.database.isOpen)
    }

    // Changesets that are not taken

    @Test fun neverFetchesAChangesetFromOutsideTheReleaseDownloads() = test {
        for (url in listOf(
            "https://elsewhere.example.net/releases/data-20261202T000000Z/changeset.bin.gz",
            "https://example.org/other/data-20261202T000000Z/changeset.bin.gz",
            "https://example.org/releases/data-20261202T000000Z/../../other/changeset.bin.gz",
            "https://example.org/releases/%2E%2E/other/changeset.bin.gz",
            "https://example.org/releases/./x/changeset.bin.gz",
            "https://example.org/releases/a\\b/changeset.bin.gz",
            "https://user@example.org/releases/data-20261202T000000Z/changeset.bin.gz",
            "http://example.org/releases/data-20261202T000000Z/changeset.bin.gz",
        )) {
            val first = opened()
            val next = first.server.publish(release(2, release2Places(), from = listOf(first.release), edit = { manifest ->
                manifest.put("changesets", JSONArray().put(manifest.getJSONArray("changesets").getJSONObject(0).put("url", url)).put("not an entry").put(7))
            }))
            assertEquals(url, updated(2), first.places.update())
            assertEquals(url, listOf(MANIFEST_URL, next.databaseUrl), first.server.requests)
        }
    }

    @Test fun takesAChangesetPastEntriesItCannotRead() = test {
        val first = opened()
        val next = first.server.publish(release(2, release2Places(), from = listOf(first.release), edit = { manifest ->
            manifest.put("changesets", JSONArray().put(7).put("text").put(JSONObject()).put(JSONObject.NULL).put(manifest.getJSONArray("changesets").get(0)))
        }))
        assertEquals(updated(2), first.places.update())
        assertEquals(listOf(MANIFEST_URL, next.changesetUrls[0]), first.server.requests)
    }

    // A pointer that fails

    @Test fun keepsTheFileThePointerNamesWhenItsWriteFailedAfterTakingEffect() = test {
        val first = opened()
        val launched = launch(first.folder, first.server) { it.failsPointerAfter = true }
        first.server.publish(release(2))
        assertEquals(false, launched.places.update().stored)
        launched.store.failsPointer = true
        for (n in 3..4) {
            first.server.publish(release(n))
            assertEquals(false, launched.places.update().stored)
        }
        first.server.isOffline = true
        assertEquals(dataVersion(2), launch(first.folder, first.server).places.dataVersion)
    }

    @Test fun keepsOnlyTheOpenDatabaseWhileNoneCanBeNamed() = test {
        val folder = folder()
        val server = Server()
        server.publish(release())
        val places = launch(folder, server) { it.failsPointer = true }.places
        for (n in 2..4) {
            server.publish(release(n))
            assertEquals(false, places.update().stored)
        }
        assertEquals(1, folder.databases.size)
    }

    @Test fun keepsAStoredReleaseWhosePointerCannotBeReadForNow() = test {
        for (writes in listOf(true, false)) {
            val first = opened(release(3))
            val bundled = release().bundled()
            val launched = launch(first.folder, first.server, bundled) {
                it.failsPointerRead = true
                it.failsPointer = !writes
            }
            assertEquals(dataVersion(1), launched.places.dataVersion)
            // Readable again: a stale manifest does not take the stored release's place either.
            launched.store.failsPointerRead = false
            first.server.publish(release(2))
            assertEquals(UpdateResult.Status.OLDER_RELEASE, launched.places.update().status)
            first.server.isOffline = true
            assertEquals(dataVersion(3), launch(first.folder, first.server, bundled).places.dataVersion)
        }
    }

    @Test fun neverTakesItsOwnNewPointerForAStoredReleaseItPassedOver() = test {
        val first = opened()
        val store = FaultyStore(first.folder.file).apply { failsPointerRead = true }
        val updater = Updater(store, Updater.Settings(release().bundled(), MANIFEST_URL, null, first.server, null))
        updater.open(checksForUpdates = false)
        first.server.publish(release(2))
        assertEquals(true, updater.update().stored)
        store.failsPointerRead = false
        // What a query under way holds: its file goes only after it.
        val reader = checkNotNull(updater.copies.read)
        assertTrue(reader.acquire())
        first.server.publish(release(3))
        assertEquals(true, updater.update().stored)
        assertTrue(store.exists(reader.file))
        reader.release()
        assertFalse(store.exists(reader.file))
        updater.close()
    }

    // When it checks

    @Test fun checksOnOpeningAtMostOnceAnHour() = test {
        val first = opened()
        // The first launch has just checked.
        launch(first.folder, first.server, checks = true)
        delay(50)
        assertEquals(emptyList<String>(), first.server.requests)

        first.server.publish(release(2, release2Places()))
        val now = System.currentTimeMillis()
        // Over an hour ago, and in a future a clock since put right was in.
        for (at in listOf(now - 3_600_001, now + 86_400_000)) {
            first.folder.write("last-check.json", """{"checked_at":$at}""")
            val places = launch(first.folder, first.server, checks = true).places
            eventually { places.lastUpdate != null }
            assertEquals(dataVersion(2), places.dataVersion)
        }
        assertEquals(2, first.server.requests.count { it == MANIFEST_URL })
    }

    @Test fun doesNotNoteACheckThatCouldNotFetchTheManifest() = test {
        val first = opened()
        val checked = File(first.folder.file, "last-check.json")
        assertTrue(checked.delete())
        first.server.isOffline = true
        assertEquals(UpdateFailure.NETWORK, first.places.update().reason)
        assertFalse(checked.exists())
        first.server.isOffline = false
        assertEquals(UpdateResult.Status.UP_TO_DATE, first.places.update().status)
        assertTrue(checked.exists())
    }

    @Test fun opensAtOnceAndUpdatesAfterwards() = test {
        val first = opened()
        File(first.folder.file, "last-check.json").delete()
        first.server.publish(release(2, release2Places(), from = listOf(first.release)))
        first.server.isHeld = true
        val results = CopyOnWriteArrayList<UpdateResult>()
        val places = launch(first.folder, first.server, checks = true, onUpdate = { results += it }).places
        assertEquals(dataVersion(1), places.dataVersion)
        assertEquals(8, places.count())
        assertNull(places.lastUpdate)
        first.server.isHeld = false
        eventually { results.isNotEmpty() }
        assertEquals(listOf(updated(2)), results)
        assertEquals(updated(2), places.lastUpdate)
        assertEquals(9, places.count())
    }

    @Test fun sharesOneRunBetweenCallsMadeAtOnce() = test {
        val first = opened()
        first.server.publish(release(2, release2Places()))
        first.server.isHeld = true
        coroutineScope {
            val calls = List(3) { async { first.places.update() } }
            // Long enough for every call to have joined.
            delay(100)
            first.server.isHeld = false
            assertEquals(List(3) { updated(2) }, calls.awaitAll())
        }
        assertEquals(1, first.server.requests.count { it == MANIFEST_URL })
    }

    @Test fun stopsWhenEveryCallIsCancelledButNotBefore() = test {
        val first = opened()
        first.server.publish(release(2, release2Places()))
        first.server.isHeld = true
        coroutineScope {
            val one = async { first.places.update() }
            eventually { first.server.requests.size == 1 }
            val two = async { first.places.update() }
            delay(50)
            one.cancel()
            delay(50)
            first.server.isHeld = false
            assertEquals(updated(2), two.await())
        }

        first.server.publish(release(3))
        first.server.isHeld = true
        first.server.forgetRequests()
        coroutineScope {
            val alone = async { first.places.update() }
            eventually { first.server.requests.isNotEmpty() }
            alone.cancel()
        }
        eventually { first.places.lastUpdate?.message == "the update was stopped" }
        assertEquals(UpdateFailure.NETWORK, first.places.lastUpdate?.reason)
        assertEquals(dataVersion(2), first.places.dataVersion)
        first.server.isHeld = false
        assertEquals(updated(3), first.places.update())
    }

    @Test fun startsANewRunForACallMadeWhileAStoppedOneEnds() = test {
        val first = opened { it.unpackDelay = 400 }
        val next = first.server.publish(release(2, release2Places()))
        coroutineScope {
            val one = async { first.places.update() }
            eventually { next.databaseUrl in first.server.requests }
            delay(100)
            one.cancel()
            delay(50)
            assertEquals(updated(2), first.places.update())
        }
        assertEquals(1, first.folder.databases.size)
    }

    @Test fun stopsACheckWhenItIsClosed() = test {
        val first = opened()
        File(first.folder.file, "last-check.json").delete()
        first.server.publish(release(2))
        first.server.isHeld = true
        val results = CopyOnWriteArrayList<UpdateResult>()
        val places = launch(first.folder, first.server, checks = true, onUpdate = { results += it }).places
        eventually { first.server.requests.isNotEmpty() }
        coroutineScope {
            val waiting = async { places.update() }
            delay(50)
            places.close()
            assertEquals("the update was stopped", waiting.await().message)
        }
        first.server.isHeld = false
        delay(50)
        assertEquals(emptyList<UpdateResult>(), results)
        // A check that was stopped does not count, so the next opening makes one.
        val again = launch(first.folder, first.server, checks = true).places
        eventually { again.lastUpdate != null }
        assertEquals(dataVersion(2), again.dataVersion)
    }

    @Test fun closesWhatItOpenedWhenItIsClosedAtTheEndOfAnUpdate() = test {
        // Closed as the new database is being unpacked, a step that cannot be stopped half way.
        val first = opened { it.unpackDelay = 200 }
        val next = first.server.publish(release(2))
        coroutineScope {
            val waiting = async { first.places.update() }
            eventually { next.databaseUrl in first.server.requests }
            delay(50)
            first.places.close()
            waiting.await()
        }
        assertThrows(IllegalStateException::class.java) { first.places.count() }
        assertEquals(first.folder.expected(), first.folder.files)
    }

    @Test fun waitsForARunThatIsEndingBeforeItOpensAgain() = test {
        val first = opened { it.unpackDelay = 300 }
        val next = first.server.publish(release(2))
        coroutineScope {
            launch { first.places.update() }
            eventually { next.databaseUrl in first.server.requests }
            delay(50)
            first.places.close()
            // Its files are gone by the time this opens, and this takes none away from it.
            val again = launch(first.folder, first.server).places
            assertEquals(first.folder.expected(), first.folder.files)
            assertEquals(dataVersion(1), again.dataVersion)
            assertEquals(updated(2), again.update())
        }
    }

    @Test fun opensAtOnceAfterOneThatIsStuckWasClosed() = test {
        val first = opened()
        val isAsked = AtomicBoolean()
        val stuck = object : ReleaseDownloader {
            // As a look-up of a host's name does, this takes no notice of being cancelled.
            override suspend fun fetch(url: String): ByteArray {
                isAsked.set(true)
                Thread.sleep(3000)
                return ByteArray(0)
            }

            override suspend fun download(url: String, file: File) = Unit
        }
        val places = Places.open({ FileStore(first.folder.file) }, Updater.Settings(null, MANIFEST_URL, null, stuck, null), false)
        coroutineScope {
            launch { places.update() }
            eventually { isAsked.get() }
            places.close()
            withTimeout(1500) { launch(first.folder, first.server) }
        }
    }

    @Test fun neverRunsTwoAtOnceWhenAQueuedRunIsCancelled() = test {
        val first = opened { it.unpackDelay = 400 }
        val next = first.server.publish(release(2))
        coroutineScope {
            val one = async { first.places.update() }
            eventually { next.databaseUrl in first.server.requests }
            delay(50)
            one.cancel()
            val two = async { first.places.update() }
            delay(50)
            two.cancel()
            delay(50)
            val three = async { first.places.update() }
            delay(50)
            // The first is still unpacking, so the third has asked for nothing.
            assertEquals(1, first.server.requests.count { it == MANIFEST_URL })
            assertEquals(updated(2), three.await())
        }
        assertEquals(first.folder.expected(), first.folder.files)
    }

    @Test fun stopsOpeningWhenItsCallerIsCancelled() = test {
        val server = Server()
        val folder = folder()
        server.publish(release())
        server.isHeld = true
        coroutineScope {
            val opening = async { launch(folder, server) }
            eventually { server.requests.isNotEmpty() }
            opening.cancel()
        }
        server.isHeld = false
        delay(50)
        assertEquals(listOf(MANIFEST_URL), server.requests)
        assertEquals(emptyList<String>(), folder.files)
    }

    @Test fun letsOnUpdateStartANewCheckOrThrow() = test {
        val first = opened()
        val holder = AtomicReference<Places>()
        val results = CopyOnWriteArrayList<UpdateResult.Status>()
        coroutineScope {
            val places = launch(first.folder, first.server, onUpdate = {
                results += it.status
                if (results.size == 1) launch(Dispatchers.Default) { holder.get().update() }
                error("the app's own handler failed")
            }).places
            holder.set(places)
            assertEquals(UpdateResult.Status.UP_TO_DATE, places.update().status)
            eventually { results.size == 2 }
        }
        assertEquals(listOf(MANIFEST_URL, MANIFEST_URL), first.server.requests)
    }

    @Test fun readersKeepTheReleaseTheyStartedWithWhileItIsReplaced() = test {
        val first = opened()
        val places = first.places
        first.server.publish(release(2, release2Places(), from = listOf(first.release)))
        coroutineScope {
            repeat(8) {
                launch(Dispatchers.IO) {
                    repeat(100) {
                        assertTrue(places.near(-35.0, 149.0, radiusKm = 5000.0).size in 8..9)
                        assertEquals(Id.KEPT, places[Id.MERGED]?.id)
                    }
                }
            }
            launch(Dispatchers.IO) { assertEquals(updated(2), places.update()) }
        }
        assertEquals(1, first.folder.databases.size)
    }

    @Test fun goesThroughEveryPlaceOfOneReleaseWhileItIsReplaced() = test {
        val first = opened()
        first.server.publish(release(2, release2Places(), from = listOf(first.release)))
        val names = ArrayList<String?>()
        coroutineScope {
            launch(Dispatchers.IO) {
                first.places.forEach { place ->
                    if (names.isEmpty()) kotlinx.coroutines.runBlocking { assertEquals(updated(2), first.places.update()) }
                    names += place.name
                }
            }
        }
        assertEquals(8, names.size)
        assertFalse("New Camp" in names)
        assertEquals(1, first.folder.databases.size)
        assertNotNull(first.places[Id.ADDED])
    }
}
