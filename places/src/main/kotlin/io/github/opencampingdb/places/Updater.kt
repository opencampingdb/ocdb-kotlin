package io.github.opencampingdb.places

import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipException

/**
 * Keeps the folder: opens the newest copy it has and moves it to newer releases.
 *
 * Every new file is written beside the open one and checked before
 * `database.json` names it, so a run stopped at any point leaves the last good
 * copy. Runs never overlap, and what only they use needs no lock.
 */
internal class Updater(private val store: FileStore, private val settings: Settings) {
    class Settings(
        val bundled: BundledRelease?,
        val manifestUrl: String,
        val rewriteUrl: ((String) -> String)?,
        val downloader: ReleaseDownloader,
        val onUpdate: ((UpdateResult) -> Unit)?,
        /** The database layouts read. A test adds one, as an upgrade of the package would. */
        val layouts: List<Int> = Places.SUPPORTED_LAYOUT_VERSIONS,
        /** Whether a newer release waits for [swapIn] rather than being swapped in at once. */
        val holdsUpdates: Boolean = false,
        /** The app's own data, laid over a release before it opens, so the first read of it need not wait for that. */
        val own: CheckedOwn = CheckedOwn.NONE,
    )

    /** The releases that are open: the one the app reads, and a newer one while it waits for [swapIn]. */
    class Copies(val read: OpenRelease?, val waiting: OpenRelease? = null) {
        /** The one updates start from. */
        val newest get() = waiting ?: read
    }

    /** The names of the small files kept beside the database. They, and what they hold, match those of the JavaScript package. */
    private object Key {
        /** Names the open database and its release. Written last. */
        const val POINTER = "database.json"

        /** When the manifest was last fetched. */
        const val CHECKED = "last-check.json"

        /** The manifest whose changesets failed to apply: its whole database is taken without trying them again. */
        const val APPLY_FAILED = "apply-failed.txt"

        /**
         * The manifest whose whole database, downloaded in full and checked,
         * did not hold its release or was of a format or layout this package
         * does not read: not downloaded again until the manifest changes or the package reads more.
         */
        const val DATABASE_FAILED = "database-failed.txt"

        /** The database file a read found damaged, for the next launch to replace, with [TRIED] once a check could not. */
        const val DAMAGED = "damaged.txt"
        const val TRIED = " tried"
    }

    /** A file the pointer names, and the release it says the file holds. */
    private class StoredFile(val file: String, val release: ReleaseId?)

    /** A step that failed, ending the run. */
    private class Stop(val reason: UpdateFailure, message: String, val isDiskFull: Boolean = false) : Exception(message)

    /** A downloaded database of a format or layout this package does not read. */
    private class Unsupported(message: String) : Exception(message)

    /** The open releases and the last result, which [Places] reads from any thread. Written under [lock]. */
    @Volatile var copies = Copies(null)
        private set

    /** The app's own data. */
    @Volatile var own = settings.own

    @Volatile var lastUpdate: UpdateResult? = null
        private set

    /**
     * The release of a stored file that is there but did not open, for a
     * reason that may pass. The file stays, and stays named, for the next launch to try again.
     */
    private var unopened: StoredFile? = null

    /** Failures remembered in memory, for when they cannot be written. */
    private val remembered = HashMap<String, String?>()

    /** Whether the newest release is not the one the pointer names, because the pointer could not be written. */
    private var isUnstored = false

    /** Whether the pointer could not be read when opening, so a stored release may be there unseen. */
    private var hasUnreadPointer = false

    /** Whether the run under way has fetched the manifest. */
    private var hasFetchedManifest = false

    /** Whether the run under way found the disk full. */
    private var hasRunOutOfRoom = false

    /** The releases that unstored ones took over from, whose files the pointer may still name. */
    private val replaced = ArrayList<OpenRelease>()

    // Opening

    /** Opens the stored copy or the bundled one, whichever is newer, or downloads one when there is neither. */
    suspend fun open(checksForUpdates: Boolean, downloadsWhenMissing: Boolean = true) {
        try {
            // Waits for the last run of a `Places` that was closed, which may still be ending.
            withContext(Dispatchers.IO) { folderLock.withLock { openNewest(checksForUpdates, downloadsWhenMissing) } }
        } catch (error: Throwable) {
            // Also when the caller was cancelled as this ended, and so never gets a `Places` to close.
            close()
            // A caller that was cancelled hears of that, not of the download it stopped.
            currentCoroutineContext().ensureActive()
            throw error
        }
    }

    private suspend fun openNewest(checksForUpdates: Boolean, downloadsWhenMissing: Boolean) {
        val stored = openStored()
        copies = Copies(stored)
        // Replaced without waiting for a check to be due, but only once, or a full disk would mean a download at each launch.
        val noted = notedDamage()
        val isDamageNew = stored != null && noted == stored.file
        stored?.run { isDamaged = isDamageNew || noted == file + Key.TRIED }
        var bundleError: String? = null
        settings.bundled?.let { bundled ->
            try {
                openBundled(bundled, stored)?.let { copies = Copies(it) }
            } catch (error: Exception) {
                bundleError = describe(error)
            }
        }
        val open = copies.read
        if (open != null) {
            lay(open)
            tidy()
            // Nobody waits for this one, so only close() stops it.
            if (checksForUpdates && ((isDamageNew && open.isDamaged) || isCheckDue())) share()
            return
        }
        // First, as what a stopped download left behind may be what fills the disk.
        tidy()
        val extra = bundleError?.let { " (the bundled database could not be read: $it)" }.orEmpty()
        if (!downloadsWhenMissing) {
            val why = if (unopened != null || hasUnreadPointer) "the stored copy could not be read for now" else "there is no copy to open"
            throw OpenException(null, "$why, and none is to be downloaded$extra", isNoCopy = true)
        }
        val result = run()
        lastUpdate = result
        if (copies.read == null) {
            throw OpenException(result.reason, "no copy to open and the download failed: ${result.message ?: "no copy"}$extra")
        }
        tidy()
    }

    private fun openStored(): OpenRelease? {
        val pointer =
            try {
                readPointer() ?: return null
            } catch (_: IOException) {
                // Not the same as no pointer: it stays, with whatever it names, for a launch that can read it.
                hasUnreadPointer = true
                return null
            }
        try {
            return openDatabase(pointer.file, ReleaseInfo.Source.STORAGE)
        } catch (error: Exception) {
            // A format this package does not read, or a file that is no database at all, is let go.
            if (error !is ReleaseError && (error as? SQLiteException)?.isBroken != true && store.exists(pointer.file)) unopened = pointer
            return null
        }
    }

    /** Copies the bundled database into the folder and opens it, unless it is not known to be newer than the stored one. */
    private fun openBundled(bundled: BundledRelease, stored: OpenRelease?): OpenRelease? {
        val manifest = Manifest.parse(bundled.manifest().use { it.readBytes() }.decodeToString())
        // One found damaged gives way to the same release too, once that is seen to be whole.
        val isMended = stored != null && stored.isDamaged && stored.info.dataVersion == manifest.release.dataVersion
        if (stored != null && !isMended && !stored.info.id.isOlderThan(manifest.release)) return null
        val file = newDatabaseName()
        val copy: OpenRelease
        try {
            bundled.database().use { store.copyIn(it, file) }
            copy = openDatabase(file, ReleaseInfo.Source.BUNDLED)
            // Were they to differ, every launch would copy it again.
            if (copy.info.dataVersion != manifest.release.dataVersion) {
                copy.retire()
                throw ReleaseError(ReleaseError.Problem.PARSE, "the bundled database holds ${copy.info.dataVersion}, its manifest names ${manifest.release.dataVersion}")
            }
            if (isMended) {
                try {
                    store.checkPages(file)
                } catch (error: SQLiteException) {
                    copy.retire()
                    throw error
                }
            }
        } catch (error: Exception) {
            store.remove(file)
            throw error
        }
        // A stored file that did not open, or may be there unseen, stays named for the next launch.
        if (unopened != null || hasUnreadPointer) return copy.also { stored?.retire() }
        try {
            writePointer(file, copy.info.id)
            store.remove(Key.DAMAGED)
            stored?.remove()
        } catch (_: IOException) {
            // It is open all the same. A later check names it, or the next launch copies it again.
            isUnstored = true
            stored?.retire()
            stored?.let(replaced::add)
        }
        return copy
    }

    /** Opens a database, trying a second time when SQLite fails, as a file that is locked for a moment can make it. */
    private fun openDatabase(file: String, source: ReleaseInfo.Source): OpenRelease =
        try {
            OpenRelease.open(file, store, source, settings.layouts)
        } catch (error: SQLiteException) {
            if (error.isBroken) throw error
            OpenRelease.open(file, store, source, settings.layouts)
        }

    /** Whether the last check was an hour ago or more, or a day when it found the disk full or could not store its release. One noted in the future, by a clock since put right, counts as due. */
    private fun isCheckDue(): Boolean {
        val noted =
            try {
                store.read(Key.CHECKED)?.let { jsonObject(it.decodeToString()) }
            } catch (_: IOException) {
                null
            } catch (_: JsonError) {
                null
            } ?: return true
        val elapsed = System.currentTimeMillis() - (noted.known("checked_at", ::double) ?: return true)
        return elapsed < 0 || elapsed >= if (noted.opt("full") == true) Places.CHECK_INTERVAL_WHEN_FULL_MS else Places.CHECK_INTERVAL_MS
    }

    // Sharing a run

    private class Run {
        val result = CompletableDeferred<UpdateResult>()
        lateinit var job: Job
        var waiting = 0
        var isStopped = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Held while the folder's files are changed. */
    private val folderLock = synchronized(folderLocks) { folderLocks.getOrPut(store.canonicalPath) { Mutex() } }

    /** Guards [running] and what a [Run] holds, and [isClosed]. */
    private val lock = Any()
    private var running: Run? = null
    private var isClosed = false

    /** Checks for a newer release. Calls made while one runs share it, and it stops when all of them are cancelled. */
    suspend fun update(knownDataVersion: String? = null): UpdateResult {
        val run = share(knownDataVersion) ?: return stopped("the places were closed")
        try {
            return run.result.await()
        } catch (error: CancellationException) {
            val isLast =
                synchronized(lock) {
                    run.waiting -= 1
                    if (run.waiting == 0) run.isStopped = true
                    run.isStopped
                }
            if (isLast) run.job.cancel()
            throw error
        }
    }

    /** Joins the run under way, or starts one. Null once closed. */
    private fun share(knownDataVersion: String? = null): Run? {
        val run =
            synchronized(lock) {
                if (isClosed) return null
                running?.takeIf { !it.isStopped }?.let {
                    it.waiting += 1
                    return it
                }
                Run().also { run ->
                    run.waiting = 1
                    // One that was stopped may take a moment to end, and this one waits for it.
                    run.job = scope.launch(start = CoroutineStart.LAZY) { finish(run, folderLock.withLock { run(knownDataVersion) }) }
                    running = run
                }
            }
        // One stopped before it began never gets to the end of its body.
        run.job.invokeOnCompletion { finish(run, stopped("the update was stopped")) }
        run.job.start()
        return run
    }

    /** Ends a run, once. [running] is cleared first, so a handler that calls `update()` starts a new check. */
    private fun finish(run: Run, result: UpdateResult) {
        val isHeard =
            synchronized(lock) {
                if (run.result.isCompleted) return
                if (running === run) running = null
                lastUpdate = result
                !isClosed
            }
        try {
            if (isHeard) settings.onUpdate?.invoke(result)
        } catch (_: Exception) {
            // The app's own handler failing must not change what update() answers.
        } finally {
            run.result.complete(result)
        }
    }

    private fun stopped(message: String) = answer(UpdateResult.Status.FAILED, reason = UpdateFailure.NETWORK, message = message)

    /** Stops the run under way, and closes the open release once nothing reads it. */
    fun close() {
        synchronized(lock) {
            isClosed = true
            running?.isStopped = true
        }
        // Not under the lock, as a run stopped before it began ends here.
        scope.cancel()
        val open = synchronized(lock) { copies.also { copies = Copies(null) } }
        open.read?.retire()
        open.waiting?.retire()
    }

    /** Swaps in the release that waits, and answers whether one did. */
    fun swapIn(): Boolean {
        val previous =
            synchronized(lock) {
                val now = copies
                copies = Copies(now.waiting ?: return false)
                now.read
            }
        // Its file goes too, when a later release has been stored in its place.
        previous?.retire()
        return true
    }

    // One run

    /**
     * Fetches the manifest and, when it names a newer release, moves to it: by
     * changesets when there is a path, else by the whole database.
     */
    private suspend fun run(knownDataVersion: String? = null): UpdateResult {
        hasFetchedManifest = false
        hasRunOutOfRoom = false
        // A sound copy is here already, so the app need not wait for another to have one it can read.
        val isMended = copies.read?.isDamaged == true && swapIn()
        val newest = copies.newest
        var result =
            try {
                if (newest != null && newest.info.dataVersion == knownDataVersion && !newest.isDamaged) {
                    storeAgain(newest)
                    answer(UpdateResult.Status.UP_TO_DATE)
                } else {
                    check()
                }
            } catch (error: Stop) {
                hasRunOutOfRoom = error.isDiskFull
                answer(UpdateResult.Status.FAILED, reason = error.reason, message = error.message)
            } catch (error: Unsupported) {
                answer(UpdateResult.Status.FORMAT_UNSUPPORTED, message = error.message)
            } catch (error: CancellationException) {
                stopped("the update was stopped")
            } catch (error: Exception) {
                answer(UpdateResult.Status.FAILED, reason = UpdateFailure.PARSE, message = describe(error))
            } catch (error: OutOfMemoryError) {
                // Nobody else would catch it, and it would end the app.
                answer(UpdateResult.Status.FAILED, reason = UpdateFailure.PARSE, message = describe(error))
            }
        if (isMended && result.status == UpdateResult.Status.UP_TO_DATE) result = answer(UpdateResult.Status.UPDATED, stored = !isUnstored)
        // Until an update moves to a newer release, a stored file that did not
        // open stays named: a manifest that offers nothing newer than the open
        // copy says nothing about that file, which may be newer than both.
        if (result.stored == true) unopened = null
        // One that was stopped or could not fetch the manifest is not noted, or an app closed early, or opened
        // with no signal, would not check again for an hour.
        if (hasFetchedManifest && currentCoroutineContext().isActive) {
            // One that is open but not stored would be downloaded again by the next launch.
            val full = if (hasRunOutOfRoom || isUnstored) ""","full":true""" else ""
            try {
                store.write(Key.CHECKED, """{"checked_at":${System.currentTimeMillis()}$full}""".encodeToByteArray())
            } catch (_: IOException) {
                // Without it the next opening checks again, which is harmless.
            }
        }
        return result
    }

    private fun answer(status: UpdateResult.Status, reason: UpdateFailure? = null, stored: Boolean? = null, message: String? = null): UpdateResult {
        val now = copies
        val isReady = now.waiting != null && (status == UpdateResult.Status.UPDATED || status == UpdateResult.Status.UP_TO_DATE)
        return UpdateResult(if (isReady) UpdateResult.Status.READY else status, now.read?.info?.dataVersion.orEmpty(), reason, stored, message, now.waiting?.info?.dataVersion)
    }

    /** Lays the app's own data over a release nobody reads yet. One that cannot be read says so to the first who reads it. */
    private fun lay(release: OpenRelease?) {
        val own = own
        if (release == null || own.isEmpty) return
        try {
            release.laid(own)
        } catch (_: PlacesException) {
        }
    }

    private suspend fun check(): UpdateResult {
        val text = step(UpdateFailure.NETWORK) { detached { settings.downloader.fetch(settings.manifestUrl) } }.decodeToString()
        hasFetchedManifest = true
        // Before the try, as the next launch may open this copy again even when its replacement worked but could not be named.
        copies.newest?.takeIf { it.isDamaged }?.let { writeDamage(it.file + Key.TRIED) }
        val manifest =
            try {
                Manifest.parse(text)
            } catch (error: ReleaseError) {
                if (error.problem == ReleaseError.Problem.FORMAT) throw Unsupported(describe(error))
                throw Stop(UpdateFailure.MANIFEST, describe(error))
            }
        val layout = manifest.layoutVersion
        if (layout == null || layout !in settings.layouts) {
            val found = if (layout == null) "the manifest has no layout_version" else "layout_version $layout is not one"
            throw Unsupported("$found this package reads (${settings.layouts.joinToString(",")})")
        }
        val database = manifest.database ?: throw Stop(UpdateFailure.MANIFEST, "the manifest has no database")
        val home = manifest.home ?: throw Stop(UpdateFailure.MANIFEST, "the manifest's database url is not https, or not one that is safe to fetch")

        if (hasUnreadPointer) {
            try {
                // It can be read by now, and what it names was passed over: treated as a stored file that did not open.
                unopened = readPointer()
                hasUnreadPointer = false
            } catch (_: IOException) {
                // Not yet.
            }
        }
        val open = copies.newest
        if (open != null) {
            if (manifest.release.dataVersion == open.info.dataVersion && layout == open.info.layoutVersion && !open.isDamaged) {
                storeAgain(open)
                return answer(UpdateResult.Status.UP_TO_DATE)
            }
            // An older release marked latest is never taken: it would bring back what later releases changed or took out.
            if (manifest.release.isOlderThan(open.info.id)) return answer(UpdateResult.Status.OLDER_RELEASE)
            // Nor one no newer than a stored file that did not open: taking it
            // would name it in place of that file. With nothing open, any release beats none.
            val held = unopened?.release
            if (held != null && (manifest.release.dataVersion == held.dataVersion || manifest.release.isOlderThan(held))) return answer(UpdateResult.Status.OLDER_RELEASE)
        }

        val attempt = "${manifest.release.dataVersion} ${database.sha256}"
        var next: OpenRelease? = null
        var applyError: String? = null
        if (open != null && !open.isDamaged && open.info.layoutVersion == layout && recall(Key.APPLY_FAILED) != attempt) {
            val path = ChangesetPath.shortest(manifest.changesets, open.info.dataVersion, manifest.release.dataVersion)
            if (path != null && ChangesetPath.isWorthTaking(path, database)) {
                try {
                    next = apply(path, home, open, manifest.release)
                } catch (error: ApplyFailed) {
                    applyError = error.message
                    // Changesets that fail to apply once fail the same way again. One damaged on its way may not be next time.
                    if (!error.isDownload) remember(Key.APPLY_FAILED, attempt)
                }
            }
        }
        val extra = applyError?.let { " (after the changesets did not apply: $it)" }.orEmpty()
        val release =
            try {
                next ?: downloadWhole(manifest, database, home, attempt)
            } catch (error: Stop) {
                throw Stop(error.reason, error.message + extra, error.isDiskFull)
            } catch (error: Unsupported) {
                throw Unsupported(error.message + extra)
            }
        lay(release)
        return take(release, applyError)
    }

    /** Makes a release that has been checked the open one, or the one that waits, and the one the next launch opens. */
    private suspend fun take(release: OpenRelease, applyError: String?): UpdateResult {
        val isActive = currentCoroutineContext().isActive
        val before: Copies
        synchronized(lock) {
            if (isClosed || !isActive) {
                release.remove()
                throw Stop(UpdateFailure.NETWORK, "the update was stopped")
            }
            before = copies
            // One found damaged gives way at once, as the app can read nothing from the damaged part of it.
            copies = if (settings.holdsUpdates && before.read?.isDamaged == false) Copies(before.read, release) else Copies(release)
        }
        val previous = before.newest
        // The one still read closes when swapIn() takes it away.
        before.waiting?.retire()
        if (copies.read !== before.read) before.read?.retire()
        var storageError: String? = null
        try {
            writePointer(release.file, release.info.id)
            hasUnreadPointer = false
            // Unless a read has found the new one damaged already.
            if (notedDamage() != release.file) store.remove(Key.DAMAGED)
            previous?.removeWhenClosed()
            if (isUnstored) letGoOfReplaced()
            unopened?.let { store.remove(it.file) }
        } catch (error: IOException) {
            storageError = describe(error)
            // Kept when the pointer may still name it, for the next launch: only the last stored release, unless
            // a write that failed took effect all the same.
            if (isUnstored && previous != null && isUnnamed(previous.file)) previous.removeWhenClosed() else previous?.let(replaced::add)
        }
        isUnstored = storageError != null
        remember(Key.APPLY_FAILED, null)
        remember(Key.DATABASE_FAILED, null)
        val messages = listOfNotNull(applyError?.let { "the changesets did not apply ($it), so the whole database was downloaded" }, storageError)
        return answer(UpdateResult.Status.UPDATED, stored = storageError == null, message = messages.joinToString("; ").ifEmpty { null })
    }

    /** Names the newest release for the next launch when that failed before, on a full disk say. */
    private fun storeAgain(open: OpenRelease) {
        if (!isUnstored) return
        try {
            writePointer(open.file, open.info.id)
        } catch (_: IOException) {
            return
        }
        isUnstored = false
        hasUnreadPointer = false
        letGoOfReplaced()
        unopened?.let { store.remove(it.file) }
        unopened = null
    }

    /** Whether the pointer certainly does not name a file. */
    private fun isUnnamed(file: String): Boolean =
        try {
            readPointer()?.file != file
        } catch (_: IOException) {
            false
        }

    /** Removes the files kept for the next launch once a newer one has been named in their place. */
    private fun letGoOfReplaced() {
        replaced.forEach { it.removeWhenClosed() }
        replaced.clear()
    }

    private class ApplyFailed(message: String, val isDownload: Boolean = false) : Exception(message)

    /**
     * Downloads a path of changesets and applies them to a copy of the open
     * database, which is never written itself. Null when they did not lead to
     * the manifest's release, and [ApplyFailed] when one was damaged or they did not apply.
     */
    private suspend fun apply(path: List<ChangesetEntry>, home: Downloads, open: OpenRelease, release: ReleaseId): OpenRelease? {
        val file = newDatabaseName()
        val unpacked = path.indices.map { "changeset-$file-$it.bin" }
        var applied: OpenRelease? = null
        try {
            try {
                path.zip(unpacked).forEach { (entry, name) -> fetch(entry.file, home, name) }
            } catch (error: Stop) {
                // It would otherwise hold the app on its release until the manifest changes.
                if (error.reason == UpdateFailure.CHECKSUM || error.reason == UpdateFailure.GUNZIP) throw ApplyFailed(describe(error), isDownload = true)
                throw error
            }
            step(UpdateFailure.STORAGE) { store.copy(open.file, file) }
            try {
                store.apply(unpacked, file)
            } catch (error: Exception) {
                // A disk that is full or fails says nothing about the changesets, and the whole database would need more room.
                if (error is IOException || error is SQLiteFullException || error is SQLiteDiskIOException) throw Stop(UpdateFailure.STORAGE, describe(error), isDiskFull(error))
                throw ApplyFailed(describe(error))
            }
            val opened =
                try {
                    openDatabase(file, ReleaseInfo.Source.DOWNLOAD)
                } catch (_: Exception) {
                    return null
                }
            // Changesets that led anywhere else: start again from the whole database.
            if (opened.info.dataVersion == release.dataVersion) applied = opened else opened.retire()
            return applied
        } finally {
            unpacked.forEach(store::remove)
            if (applied == null) store.remove(file)
        }
    }

    /** Downloads, checks, unpacks and opens a manifest's whole database. */
    private suspend fun downloadWhole(manifest: Manifest, database: ManifestFile, home: Downloads, attempt: String): OpenRelease {
        // What this package reads goes in the remembered failure too, so an upgrade that reads more tries again.
        val key = "$attempt ${Places.SUPPORTED_FORMAT_VERSION} ${settings.layouts.joinToString(",")}"
        when (recall(Key.DATABASE_FAILED)) {
            "parse $key" -> throw Stop(UpdateFailure.PARSE, "an earlier update found this manifest's database is damaged or does not hold ${manifest.release.dataVersion}, so it is not downloaded again until the manifest changes")
            "format $key" -> throw Unsupported("an earlier update found this manifest's database is of a format or layout this package does not read, so it is not downloaded again until the manifest changes")
        }
        // Otherwise every check on a full disk would download it all to find that out.
        val needed = database.bytes + (database.unpackedBytes ?: 0)
        val space = store.space()
        if (space < needed) throw Stop(UpdateFailure.STORAGE, "the database needs $needed bytes and $space are free", isDiskFull = true)
        val file = newDatabaseName()
        var opened: OpenRelease? = null
        try {
            fetch(database, home, file)
            try {
                val next = openDatabase(file, ReleaseInfo.Source.DOWNLOAD)
                if (next.info.dataVersion == manifest.release.dataVersion) {
                    try {
                        step(UpdateFailure.PARSE) { checkDownload(file) }
                    } catch (error: Exception) {
                        next.retire()
                        throw error
                    }
                    return next.also { opened = it }
                }
                next.retire()
                throw ReleaseError(ReleaseError.Problem.PARSE, "the downloaded database holds ${next.info.dataVersion}, the manifest names ${manifest.release.dataVersion}")
            } catch (error: ReleaseError) {
                // The file is what the manifest describes, so downloading it again would end the same way.
                val isFormat = error.problem == ReleaseError.Problem.FORMAT
                remember(Key.DATABASE_FAILED, "${if (isFormat) "format" else "parse"} $key")
                if (isFormat) throw Unsupported(describe(error))
                throw Stop(UpdateFailure.PARSE, describe(error))
            } catch (error: SQLiteException) {
                throw Stop(UpdateFailure.PARSE, "the downloaded database could not be read: ${describe(error)}")
            }
        } finally {
            if (opened == null) store.remove(file)
        }
    }

    private fun checkDownload(file: String) {
        try {
            store.checkPages(file)
        } catch (error: SQLiteDatabaseCorruptException) {
            val message = "the downloaded database is damaged: ${describe(error)}"
            // It may have been damaged on this disk, so with no sound copy to read meanwhile the next check tries again.
            if (copies.newest?.isDamaged != false) throw Stop(UpdateFailure.PARSE, message)
            throw ReleaseError(ReleaseError.Problem.PARSE, message)
        }
    }

    /** Downloads a file, checks its size and SHA-256 against the manifest, and unpacks it. */
    private suspend fun fetch(entry: ManifestFile, home: Downloads, name: String) {
        // Checked before `rewriteUrl` sees it, so a bad entry cannot send the app to another host or repository.
        if (!home.contains(entry.url)) throw Stop(UpdateFailure.MANIFEST, "${entry.file} url is not https under the release downloads the manifest's files are in")
        val url = settings.rewriteUrl?.invoke(entry.url) ?: entry.url
        if (!isHttps(url)) throw Stop(UpdateFailure.MANIFEST, "${entry.file} url is not https")
        val packed = "download-$name.gz"
        try {
            step(UpdateFailure.NETWORK) { detached { settings.downloader.download(url, store.path(packed)) } }
            val (bytes, sha256) = step(UpdateFailure.STORAGE) { store.check(packed) }
            if (bytes != entry.bytes) throw Stop(UpdateFailure.CHECKSUM, "${entry.file} is $bytes bytes, the manifest says ${entry.bytes}")
            if (sha256 != entry.sha256) throw Stop(UpdateFailure.CHECKSUM, "${entry.file} has SHA-256 $sha256, the manifest says ${entry.sha256}")
            step(UpdateFailure.STORAGE) {
                try {
                    store.gunzip(packed, name, entry.unpackedBytes)
                } catch (error: ZipException) {
                    throw Stop(UpdateFailure.GUNZIP, describe(error))
                } catch (error: EOFException) {
                    throw Stop(UpdateFailure.GUNZIP, describe(error))
                }
            }
        } finally {
            store.remove(packed)
        }
    }

    /**
     * Runs a request so that cancelling ends the wait at once, even when its
     * thread is blocked, in a look-up of a host's name say. Otherwise a
     * `Places` opened after one was closed would wait for that thread.
     */
    private suspend fun <T> detached(request: suspend () -> T): T {
        val running = CoroutineScope(Dispatchers.IO).async { request() }
        try {
            return running.await()
        } finally {
            running.cancel()
        }
    }

    /** Runs a step, answering a failure as `reason`, and stops after it when the run was cancelled. */
    private suspend fun <T> step(reason: UpdateFailure, body: suspend () -> T): T {
        val value =
            try {
                body()
            } catch (error: Exception) {
                // A downloader's own time limit is a cancellation too, but not of this run.
                if (currentCoroutineContext().isActive) throw toStop(error, reason)
                throw Stop(UpdateFailure.NETWORK, "the update was stopped")
            }
        if (!currentCoroutineContext().isActive) throw Stop(UpdateFailure.NETWORK, "the update was stopped")
        return value
    }

    private fun toStop(error: Exception, reason: UpdateFailure): Exception {
        if (error is Stop || error is ReleaseError) return error
        val isFull = isDiskFull(error)
        return Stop(if (isFull) UpdateFailure.STORAGE else reason, describe(error), isFull)
    }

    /** Whether an error, or one it came from, says the disk is full, whatever the step was. */
    private fun isDiskFull(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(5).any { cause -> cause is SQLiteFullException || FULL.any { it in cause.message.orEmpty() } }

    /** Remembers that a read found a release's file damaged, so that this launch's next check, and the next launch, replace it. */
    fun noteDamage(release: OpenRelease) {
        synchronized(release) {
            if (release.isDamaged) return
            release.isDamaged = true
        }
        // At once, as an app may not outlive the error it is about to get.
        // One a newer copy waits to take over from matters only while the next launch would open it.
        if (copies.newest === release || !isUnnamed(release.file)) writeDamage(release.file)
    }

    private fun writeDamage(note: String) {
        try {
            store.write(Key.DAMAGED, note.encodeToByteArray())
        } catch (_: IOException) {
            // The next read that meets the damage tries again after a restart.
        }
    }

    private fun notedDamage(): String? =
        try {
            store.read(Key.DAMAGED)?.decodeToString()
        } catch (_: IOException) {
            null
        }

    // The folder

    private fun newDatabaseName() = "ocdb-${UUID.randomUUID()}.db"

    private fun isDatabase(name: String) = DATABASE.matches(name)

    /** What the pointer names, or null when it names nothing. Throws when it is there but cannot be read, tried twice. */
    private fun readPointer(): StoredFile? {
        val bytes =
            try {
                store.read(Key.POINTER)
            } catch (_: IOException) {
                store.read(Key.POINTER)
            } ?: return null
        return try {
            val json = jsonObject(bytes.decodeToString())
            val file = json.known("file", ::text)?.takeIf(::isDatabase) ?: return null
            StoredFile(file, json.known("data_version", ::text)?.let { ReleaseId(it, json.known("generated", ::text)) })
        } catch (_: JsonError) {
            null
        }
    }

    private fun writePointer(file: String, release: ReleaseId) {
        val json = JSONObject().put("file", file).put("data_version", release.dataVersion).putOpt("generated", release.generated)
        store.write(Key.POINTER, json.toString().encodeToByteArray())
    }

    /**
     * Removes the package's own files that a stopped run left behind, but never
     * the open database or the one the pointer names, and nothing while that
     * cannot be read. Called before a run started by opening can have made files of its own.
     */
    private fun tidy() {
        val named =
            try {
                readPointer()?.file
            } catch (_: IOException) {
                return
            }
        val kept = listOfNotNull(copies.read?.file, named)
        for (name in store.list()) if (OWN.matches(name) && kept.none { name == it || name.startsWith("$it-") }) store.remove(name)
    }

    private fun recall(key: String): String? =
        if (key in remembered) {
            remembered[key]
        } else {
            try {
                store.read(key)?.decodeToString()
            } catch (_: IOException) {
                null
            }.also { remembered[key] = it }
        }

    private fun remember(key: String, value: String?) {
        if (recall(key) == value) return
        remembered[key] = value
        try {
            if (value == null) store.remove(key) else store.write(key, value.encodeToByteArray())
        } catch (_: IOException) {
            // Kept in memory: at worst the work is tried once more after a restart.
        }
    }

    private fun describe(error: Throwable): String = error.message ?: error.toString()

    private companion object {
        /** One lock for each folder, so what a closed `Places` is still ending never overlaps with one opened since. */
        val folderLocks = HashMap<String, Mutex>()

        /** What Android's errors say when there is no room left, or none left for this app. */
        val FULL = listOf("ENOSPC", "EDQUOT", "No space left")

        val DATABASE = Regex("ocdb-[A-Za-z0-9_-]+\\.db")

        /** Files the package makes: a database, its journals or a temporary download. */
        val OWN = Regex("ocdb-[A-Za-z0-9_-]+\\.db(-journal|-wal|-shm)?|download-.*|changeset-.*")
    }
}
