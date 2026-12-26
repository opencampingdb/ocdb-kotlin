package io.github.opencampingdb.places

import android.content.Context
import java.io.InputStream

/**
 * A release shipped inside the app, so the first launch works with no network.
 *
 * Each of the two opens its file from the start every time it is called.
 */
public class BundledRelease(
    /** Opens the release's `manifest.json`. */
    internal val manifest: () -> InputStream,
    /** Opens the same release's SQLite database, as published (`ocdb.sqlite.gz`) or already unpacked. */
    internal val database: () -> InputStream,
) {
    public companion object {
        /**
         * A release in the app's assets, as `scripts/BundleRelease.java` writes it to `src/main/assets/ocdb`.
         *
         * The build unpacks an asset whose name ends in `.gz` and drops that
         * ending, so the database has another name there.
         */
        @JvmStatic
        @JvmOverloads
        public fun fromAssets(context: Context, manifest: String = "ocdb/manifest.json", database: String = "ocdb/ocdb.sqlite.packed"): BundledRelease {
            val assets = context.applicationContext.assets
            return BundledRelease({ assets.open(manifest) }, { assets.open(database) })
        }
    }
}
