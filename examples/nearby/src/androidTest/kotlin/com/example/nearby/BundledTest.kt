package com.example.nearby

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opencampingdb.places.Places
import io.github.opencampingdb.places.ReleaseInfo
import io.github.opencampingdb.places.UpdateFailure
import io.github.opencampingdb.places.UpdateResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Opens the release in the app's assets, then checks for a newer one over the network, on a device. */
@RunWith(AndroidJUnit4::class)
class BundledTest {
    @Test fun opensTheReleaseInTheAssetsAndUpdates() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(context.cacheDir, "bundled-test").apply { deleteRecursively() }
        Places.open(context, folder, bundledRelease(context), checksForUpdates = false).use { places ->
            assertEquals(ReleaseInfo.Source.BUNDLED, places.info.source)
            assertTrue(places.count() > 50_000)
            assertTrue(places.near(-35.28, 149.13).isNotEmpty())
            var read = 0
            places.forEach { read += 1 }
            assertEquals(places.count(), read)

            val result = places.update()
            // No network is no fault of the package's.
            if (result.reason != UpdateFailure.NETWORK) assertTrue("$result", result.status in setOf(UpdateResult.Status.UP_TO_DATE, UpdateResult.Status.UPDATED))
        }
        folder.deleteRecursively()
        Unit
    }
}
