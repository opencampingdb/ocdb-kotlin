package io.github.opencampingdb.feedback

/** Reads and writes `opening_hours` in OpenStreetMap's syntax, which the fact holds. */
public object OpeningHours {
    /** Month names as OSM writes them. */
    @JvmField
    public val MONTH_NAMES: List<String> = OpeningHoursParser.MONTHS

    /**
     * Why this value is not OSM opening_hours syntax, or null when it is.
     *
     * The reason names the first character that did not fit and, for common
     * mistakes, how to write it, so it can be shown to the traveller.
     */
    @JvmStatic
    public fun problem(value: String): String? {
        if (value.isEmpty()) return "empty"
        val parser = OpeningHoursParser(value)
        if (parser.readsWhole()) return null
        var at = minOf(parser.furthest, value.length)
        while (at < value.length && value[at] == ' ') at += 1
        val place = if (at >= value.length) "at the end" else "at character ${at + 1} (\"${value.substring(at, minOf(at + 12, value.length))}\")"
        return "not OSM opening_hours syntax $place" + (hint(value)?.let { ": $it" } ?: "")
    }

    private val longWeekday = Pattern("\\b(mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)(day)?\\b", ignoresCase = true)
    private val twelveHour = Pattern("\\d\\s*(am|pm)\\b", ignoresCase = true)
    private val otherTimes = Pattern("\\b\\d{1,2}\\.\\d{2}\\b|\\b\\d{4}\\s*-\\s*\\d{4}\\b|\\b\\d:\\d{2}\\b")

    /** A hint for a mistake travellers often make. */
    private fun hint(text: String): String? =
        when {
            longWeekday.matches(text) -> "write weekdays as two letters: Mo Tu We Th Fr Sa Su"
            twelveHour.matches(text) -> "write times in 24 hour form, such as 08:00-17:00"
            otherTimes.matches(text) -> "write times as HH:MM, such as 08:00-17:00"
            else -> null
        }

    // Open months

    private val month = "(${MONTH_NAMES.joinToString("|")})"
    private const val WEEKDAY = "(?:Mo|Tu|We|Th|Fr|Sa|Su)"
    private const val WEEKDAYS = "$WEEKDAY(?:-$WEEKDAY)?(?:,$WEEKDAY(?:-$WEEKDAY)?)*"
    private const val TIMESPAN = "\\d{2}:\\d{2}-\\d{2}:\\d{2}"
    private const val TIMES = "$TIMESPAN(?:,$TIMESPAN)*"

    /** A month range (`Apr-Oct`) or a date range (`Apr 01-Oct 31`), with its months and days. */
    private val monthsPart = "(?:$month-$month|$month (\\d{1,2})-$month (\\d{1,2}))"
    private val openMonthsText = Pattern("^$monthsPart(?::? (?:$WEEKDAYS(?: $TIMES)?|$TIMES))?$")
    private val closedMonthsText = Pattern("^$monthsPart (?:closed|off)$")
    private val leadingMonths = Pattern("^$monthsPart:? ?")
    private val weekly = Pattern("^(?:$WEEKDAYS(?: $TIMES)?|$TIMES)$")
    private val monthRange = Pattern("^$month-$month$")

    /** The first and last month (0 for January) of a month range or a date range of whole months. */
    private fun wholeMonths(match: Pattern.Match): Pair<Int, Int>? {
        val groups = match.groups
        var range = MONTH_NAMES.indexOf(groups[1]) to MONTH_NAMES.indexOf(groups[2])
        if (groups[1] == null) {
            range = MONTH_NAMES.indexOf(groups[3]) to MONTH_NAMES.indexOf(groups[5])
            val last = groups[6]?.toInt()
            // Feb 28 and Feb 29 are both the last of February.
            if (groups[4]?.toInt() != 1 || last != OpeningHoursParser.MONTH_DAYS[range.second] && !(range.second == 1 && last == 28)) return null
        }
        return range.takeIf { it.first != it.second }
    }

    /**
     * The months a value says the place is open, as one month range such as
     * `Apr-Oct` or `Dec-Feb`, or null when it does not say so with certainty.
     *
     * It reads one rule: a range of two different months, alone or followed by
     * weekdays and clock times that apply in it. A date range of whole months
     * counts, and a month range on its own that is `closed` or `off` gives the
     * months around it: `Feb-Apr closed` is `May-Jan`. Anything else is null.
     * [monthsIn] reads the range.
     */
    @JvmStatic
    public fun openMonths(openingHours: String): String? {
        if (problem(openingHours) != null) return null
        openMonthsText.first(openingHours)?.let { open -> return wholeMonths(open)?.let { "${MONTH_NAMES[it.first]}-${MONTH_NAMES[it.second]}" } }
        val closed = closedMonthsText.first(openingHours)?.let(::wholeMonths) ?: return null
        val first = (closed.second + 1) % 12
        val last = (closed.first + 11) % 12
        // Closed all year but one month, or all year.
        if (first == last || (closed.first - closed.second + 12) % 12 == 1) return null
        return "${MONTH_NAMES[first]}-${MONTH_NAMES[last]}"
    }

    /**
     * The value with one month range, such as `Apr-Oct`, in front of its weekly
     * hours, replacing any month range already there, so [openMonths] reads it
     * back. Write a place's open months from a From and a To month with it.
     *
     * Null when `range` is not a range of two different months, or the value is
     * more than weekdays, clock times and one month range, such as one with
     * holidays, sunset or a comment: ask the traveller to edit that by hand.
     */
    @JvmStatic
    public fun withOpenMonths(openingHours: String, range: String): String? {
        if (!isMonthRange(range)) return null
        val hours = withoutOpenMonths(openingHours)
        if (hours.isEmpty()) return range
        return if (weekly.matches(hours) && problem(hours) == null) "$range $hours" else null
    }

    /**
     * The value without the month range [openMonths] reads at its start: the
     * weekly hours, or an empty string when it was the range alone. A value
     * [openMonths] answers null for comes back unchanged.
     */
    @JvmStatic
    public fun withoutOpenMonths(openingHours: String): String =
        when {
            openMonths(openingHours) == null -> openingHours
            closedMonthsText.matches(openingHours) -> ""
            else -> leadingMonths.replace(openingHours, "")
        }

    // Month ranges

    /** Whether a value is one range of two different months, such as `May-Sep` or `Dec-Feb`, as `pets_months` holds it. */
    @JvmStatic
    public fun isMonthRange(value: String): Boolean = monthRange.first(value)?.let { it.groups[1] != it.groups[2] } ?: false

    /** The months (1 to 12) a month range covers, from its first, wrapping the year end. Empty when it is not one. */
    @JvmStatic
    public fun monthsIn(range: String): List<Int> {
        if (!isMonthRange(range)) return emptyList()
        val (first, last) = range.split('-').map(MONTH_NAMES::indexOf)
        return (0..(last - first + 12) % 12).map { (first + it) % 12 + 1 }
    }
}
