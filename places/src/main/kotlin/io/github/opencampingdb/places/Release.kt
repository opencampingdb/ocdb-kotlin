package io.github.opencampingdb.places

import org.json.JSONObject
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/** A manifest or database that could not be read. */
internal class ReleaseError(val problem: Problem, message: String) : Exception(message) {
    enum class Problem { MANIFEST, FORMAT, PARSE }
}

/** One file in a manifest. */
internal data class ManifestFile(val file: String, val url: String, val sha256: String, val bytes: Long, val unpackedBytes: Long?)

/** A changeset from one release to another. [day] says whether it covers a whole day, rather than one release to the next. */
internal data class ChangesetEntry(val file: ManifestFile, val from: String, val to: String, val day: Boolean)

/** The parts of a release's manifest.json the package reads. Unknown fields and entries are ignored. */
internal class Manifest private constructor(
    val layoutVersion: Int?,
    val release: ReleaseId,
    val database: ManifestFile?,
    /** The release downloads the database is in, or null when its url is not https. */
    val home: Downloads?,
    /**
     * Changesets that are well formed and under [home]. Any other is left out,
     * so a bad entry cannot send the app to another host or repository.
     */
    val changesets: List<ChangesetEntry>,
) {
    companion object {
        /** Reads a manifest, refusing one of a format newer than this package reads. */
        fun parse(text: String): Manifest {
            val json =
                try {
                    jsonObject(text)
                } catch (_: JsonError) {
                    throw ReleaseError(ReleaseError.Problem.MANIFEST, "the manifest is not a JSON object")
                }
            val format = json.known("format_version") { long(it) }
            if (format == null || format < 1) throw ReleaseError(ReleaseError.Problem.MANIFEST, "the manifest has no format_version")
            if (format > Places.SUPPORTED_FORMAT_VERSION) {
                throw ReleaseError(ReleaseError.Problem.FORMAT, "format_version $format is newer than ${Places.SUPPORTED_FORMAT_VERSION}, the newest this package reads")
            }
            val dataVersion = json.known("data_version") { text(it) }
            if (dataVersion.isNullOrEmpty()) throw ReleaseError(ReleaseError.Problem.MANIFEST, "the manifest has no data_version")
            val database = json.known("database") { value -> (value as? JSONObject)?.let(::file) }
            val home = database?.let { Downloads.containing(it.url) }
            val listed = json.optJSONArray("changesets")
            val changesets = (0 until (listed?.length() ?: 0)).mapNotNull { index ->
                val entry = listed?.optJSONObject(index) ?: return@mapNotNull null
                val file = file(entry)
                val from = entry.known("from") { text(it) }
                val to = entry.known("to") { text(it) }
                if (home == null || file == null || !home.contains(file.url) || from == null || to == null) return@mapNotNull null
                ChangesetEntry(file, from, to, entry.known("day") { it as? Boolean } ?: false)
            }
            val generated = json.known("generated") { text(it) }
            return Manifest(json.known("layout_version") { int(it) }, ReleaseId(dataVersion, generated), database, home, changesets)
        }

        private fun file(json: JSONObject): ManifestFile? {
            val sha256 = json.known("sha256") { text(it) }
            if (sha256 == null || sha256.length != 64 || !sha256.all { it in '0'..'9' || it in 'a'..'f' }) return null
            return ManifestFile(
                file = json.known("file") { text(it) } ?: return null,
                url = json.known("url") { text(it) } ?: return null,
                sha256 = sha256,
                bytes = json.known("bytes", ::size) ?: return null,
                unpackedBytes = json.known("unpacked_bytes", ::size),
            )
        }

        /** No file is near 2^53 bytes, and sums of sizes under it cannot overflow. */
        private fun size(value: Any): Long? = long(value)?.takeIf { it in 0..(1L shl 53) }
    }
}

/** A release, by the two things that say when it was made. */
internal data class ReleaseId(val dataVersion: String, val generated: String?) {
    /**
     * When the release was made, in milliseconds: the commit time its
     * `data_version` starts with (`<yyyymmdd>T<hhmmss>Z-<short sha>`), else its
     * `generated` time, else null. A time more than a day ahead of the clock is
     * null too, so a release dated in the future can never hold back every later one.
     */
    val time: Long?
        get() = (leading.find(dataVersion)?.let(::timeOf) ?: generated?.let(timestamp::matchEntire)?.let(::timeOf))?.takeIf { it <= System.currentTimeMillis() + FUTURE_SLACK_MS }

    /** Whether this release was made before another. False when either's time cannot be read. */
    fun isOlderThan(other: ReleaseId): Boolean {
        val time = time ?: return false
        return time < (other.time ?: return false)
    }

    private companion object {
        const val FUTURE_SLACK_MS = 24 * 60 * 60 * 1000L
        val leading = Regex("^([0-9]{4})([0-9]{2})([0-9]{2})T([0-9]{2})([0-9]{2})([0-9]{2})Z-")
        val timestamp = Regex("([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})(?:\\.[0-9]+)?(?:Z|([+-])([0-9]{2}):?([0-9]{2}))")

        fun timeOf(match: MatchResult): Long? {
            val parts = match.groupValues
            // Strict, or it would roll over parts out of range (month 13, 25 o'clock).
            val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.ROOT).apply { clear(); isLenient = false }
            val number = { index: Int -> parts[index].toInt() }
            return try {
                calendar.set(number(1), number(2) - 1, number(3), number(4), number(5), number(6))
                calendar.get(Calendar.YEAR)
                val sign = parts.getOrNull(7).orEmpty()
                val offset = if (sign.isEmpty()) 0L else (number(8) * 60L + number(9)) * 60_000L
                calendar.timeInMillis - if (sign == "-") -offset else offset
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

/** Where a release's files are downloaded from: a host and a path ending in "/". */
internal data class Downloads(val host: String, val path: String) {
    /** Whether a file url is https and in these downloads, with no part that could take a request outside them. */
    fun contains(url: String): Boolean {
        val (host, path) = split(url) ?: return false
        return host == this.host && path.startsWith(this.path)
    }

    companion object {
        /**
         * The release downloads a file url sits in: its host and its path
         * without the last two parts (the release tag and the file). For GitHub
         * that is `https://github.com/<owner>/<repo>/releases/download/`. A
         * shorter path, as a mirror serving every file from one folder has,
         * gives "/". Null when the url is not https, names a user, or has a
         * path a request could resolve to another folder.
         */
        fun containing(url: String): Downloads? {
            val (host, path) = split(url) ?: return null
            return Downloads(host, "/" + path.split('/').drop(1).dropLast(2).joinToString("") { "$it/" })
        }

        /** The host and path of a url that is safe to fetch, checked as text so no parser's own reading of it matters. */
        private fun split(url: String): Pair<String, String>? {
            // Printable ASCII only, with no space or backslash.
            if (!url.all { it in '!'..'~' && it != '\\' } || !isHttps(url)) return null
            val rest = url.drop("https://".length).substringBefore('#').substringBefore('?')
            val host = rest.substringBefore('/').lowercase()
            if (host.isEmpty() || '@' in host) return null
            val path = rest.substring(host.length).ifEmpty { "/" }
            // Parts of a path that a request could resolve or decode to somewhere else.
            val lower = path.lowercase()
            if (listOf("..", "%2e", "%2f", "%5c").any { it in lower } || "." in path.split('/')) return null
            return host to path
        }
    }
}

internal fun isHttps(url: String): Boolean = url.startsWith("https://", ignoreCase = true)

/** The changesets that lead from one release to another. */
internal object ChangesetPath {
    /** The most changesets one update applies. A longer path downloads the whole database instead. */
    const val LONGEST = 50

    /** The most bytes the changesets of one update may unpack to. They usually come to a few MB. */
    const val LARGEST = 64L shl 20

    private class Step(val via: ChangesetEntry?, val notDaily: Int)

    /**
     * The fewest changesets that lead from `from` to `to`, or null when none
     * do. Of two paths with as few files, the one with more daily changesets wins.
     */
    fun shortest(changesets: List<ChangesetEntry>, from: String, to: String): List<ChangesetEntry>? {
        if (from == to) return emptyList()
        val leaving = changesets.groupBy { it.from }
        val best = hashMapOf(from to Step(null, 0))
        var frontier: Collection<String> = listOf(from)
        while (frontier.isNotEmpty() && to !in best) {
            val level = LinkedHashMap<String, Step>()
            for (at in frontier) {
                val here = best.getValue(at).notDaily
                for (edge in leaving[at].orEmpty()) {
                    if (edge.to in best) continue
                    val notDaily = here + if (edge.day) 0 else 1
                    val known = level[edge.to]
                    if (known == null || notDaily < known.notDaily) level[edge.to] = Step(edge, notDaily)
                }
            }
            best.putAll(level)
            frontier = level.keys
        }
        if (to !in best) return null
        return generateSequence(best[to]?.via) { best[it.from]?.via }.toList().asReversed()
    }

    /**
     * Whether a path is worth applying rather than downloading the whole
     * database: 1 to [LONGEST] files, fewer bytes to download than the
     * database, and, by the sizes the manifest must give, fewer bytes unpacked and at most [LARGEST].
     */
    fun isWorthTaking(path: List<ChangesetEntry>, insteadOf: ManifestFile): Boolean {
        if (path.size !in 1..LONGEST) return false
        if (path.sumOf { it.file.bytes } >= insteadOf.bytes) return false
        var unpacked = 0L
        for (entry in path) {
            // One whose size is not given could be of any.
            val size = entry.file.unpackedBytes ?: return false
            // Before it is added, so no sum of sizes overflows.
            if (size > LARGEST - unpacked) return false
            unpacked += size
        }
        return insteadOf.unpackedBytes == null || unpacked < insteadOf.unpackedBytes
    }
}
