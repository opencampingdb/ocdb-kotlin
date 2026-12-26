package io.github.opencampingdb.feedback

/**
 * Times as JavaScript and the intake write them, in milliseconds since 1970,
 * read and written without a formatter, whose answer depends on the phone's
 * settings. `java.time` needs Android 8.
 */
internal object Timestamp {
    const val HOUR = 3_600_000L
    const val DAY = 24 * HOUR

    /** Days from 1970-01-01 to a date. */
    private fun days(year: Int, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1 else year
        val era = Math.floorDiv(y, 400)
        val yearOfEra = y - era * 400
        val dayOfYear = (153 * (month + (if (month > 2) -3 else 9)) + 2) / 5 + day - 1
        return era * 146_097L + yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear - 719_468
    }

    /** The time as `2026-11-01T00:00:00.000Z`. */
    fun text(time: Long): String {
        // Outside the years 1 to 9999 the text has another form, and no phone's clock is there.
        val milliseconds = time.coerceIn(-62_135_596_800_000, 253_402_300_799_999)
        val day = Math.floorDiv(milliseconds, DAY)
        val rest = milliseconds - day * DAY
        val shifted = day + 719_468
        val era = Math.floorDiv(shifted, 146_097L)
        val dayOfEra = shifted - era * 146_097
        val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val m = (5 * dayOfYear + 2) / 153
        val month = if (m < 10) m + 3 else m - 9
        val year = yearOfEra + era * 400 + (if (month <= 2) 1 else 0)
        fun pad(n: Long, width: Int = 2) = n.toString().padStart(width, '0')
        return "${pad(year, 4)}-${pad(month)}-${pad(dayOfYear - (153 * m + 2) / 5 + 1)}T${pad(rest / HOUR)}:${pad(rest / 60_000 % 60)}:${pad(rest / 1000 % 60)}.${pad(rest % 1000, 3)}Z"
    }

    private val iso = Pattern("^(\\d{4})-(\\d{2})-(\\d{2})(?:T(\\d{2}):(\\d{2})(?::(\\d{2})(?:\\.(\\d{1,9}))?)?(Z|[+\\-]\\d{2}:\\d{2}))?$")

    /** Reads an ISO 8601 date, or date and time with its zone. A date alone is its start in UTC. */
    fun read(text: String): Long? {
        val found = iso.first(text)?.groups ?: return null
        val seconds = whole((1..6).map { found[it]?.toInt() ?: 0 }) ?: return null
        var time = seconds * 1000 + (found[7]?.take(3)?.padEnd(3, '0')?.toLong() ?: 0)
        val zone = found[8]
        if (zone != null && zone != "Z") {
            val hours = zone.substring(1, 3).toInt()
            val minutes = zone.substring(4).toInt()
            if (hours >= 24 || minutes >= 60) return null
            time -= (if (zone[0] == '-') -1 else 1) * (hours * HOUR + minutes * 60_000L)
        }
        return time
    }

    private val version = Pattern("^(\\d{4})(\\d{2})(\\d{2})T(\\d{2})(\\d{2})(\\d{2})Z(?:-|$)")

    /** The commit time a release's `data_version` starts with, such as `20261030T160000Z-abc1234`. */
    fun dataVersion(text: String): Long? = version.first(text)?.let { found -> whole(found.groups.drop(1).map { it!!.toInt() }) }?.times(1000)

    /** Seconds since 1970 of a year, month, day, hour, minute and second, or null when it is no real date and time. */
    private fun whole(parts: List<Int>): Long? {
        val year = parts[0]
        val month = parts[1]
        val day = parts[2]
        if (month !in 1..12 || day < 1 || parts[3] >= 24 || parts[4] >= 60 || parts[5] >= 60) return null
        val next = if (month == 12) days(year + 1, 1, 1) else days(year, month + 1, 1)
        if (day > next - days(year, month, 1)) return null
        return days(year, month, day) * 86_400 + parts[3] * 3600 + parts[4] * 60 + parts[5]
    }
}
