package io.github.opencampingdb.feedback

/**
 * Reads one value by the OSM opening_hours grammar, specification 0.7.4, as
 * opening_hours.js 3.15 reads it.
 *
 * This follows `hours.ts` of `@opencampingdb/ocdb-js/feedback` step for step, so both
 * take and refuse the same values. A change to one goes in the other, and the
 * comments there say why each rule is as it is.
 */
internal class OpeningHoursParser(private val text: String) {
    private var position = 0

    /** The furthest character any attempt reached, for the reason given back. */
    var furthest = 0
        private set

    /** The month of the last date read as a day or same month day range, which a following `,DD` continues. */
    private var dayListMonth: Int? = null

    /** The day of the last plain date read, where a bare end day such as the `26` of `Dec 25-26` starts. */
    private var lastDay = 1
    private var lastHadYear = false
    private var lastEasterBack = 0
    private var lastNthWeekday = false

    /** Whether the last date range read was one nth weekday date, which ends a list. */
    private var endsList = false
    private var lastYear = 0

    /** Whether the rule just read ends in times, a modifier or a comment, which a `,` can follow as a rule separator. */
    private var commaMayFollow = false
    private var endsInTimes = false

    /** True when the whole text is one opening_hours value. */
    fun readsWhole(): Boolean {
        if (!ruleSequence()) return false
        while (attempt { (literal(";") || literal("||") || commaMayFollow && literal(",")) && ruleSequence() }) Unit
        skipSpaces()
        return position == text.length
    }

    // Parts

    private fun unit(at: Int): Char? = text.getOrNull(at)

    private fun isLetter(unit: Char?) = unit != null && (unit in 'A'..'Z' || unit in 'a'..'z')

    private fun isDigit(unit: Char?) = unit != null && unit in '0'..'9'

    private fun mark() {
        furthest = maxOf(furthest, position)
    }

    /** Runs `body`, and puts the position back when it fails. */
    private inline fun attempt(body: () -> Boolean): Boolean {
        mark()
        val start = position
        val month = dayListMonth
        if (body()) {
            mark()
            return true
        }
        mark()
        position = start
        dayListMonth = month
        return false
    }

    private fun skipSpaces() {
        while (unit(position) == ' ') position += 1
    }

    /** The next part, after any spaces. A word does not match the start of a longer word. */
    private fun literal(word: String): Boolean {
        val start = position
        skipSpaces()
        if (text.startsWith(word, position)) {
            val end = position + word.length
            if (!(isLetter(word.last()) && isLetter(unit(end)))) {
                position = end
                mark()
                return true
            }
        }
        position = start
        return false
    }

    /** Which of `words` is the next part. */
    private fun index(words: List<String>): Int? = words.indices.firstOrNull { literal(words[it]) }

    /** A run of digits that is not followed by another digit, after any spaces. */
    private fun number(digits: IntRange): Int? {
        val start = position
        skipSpaces()
        var end = position
        while (isDigit(unit(end))) end += 1
        if (end - position !in digits) {
            position = start
            return null
        }
        // At most nine digits are ever asked for, so this fits.
        val value = text.substring(position, end).toInt()
        position = end
        mark()
        return value
    }

    /** A whole number from 1, not zero padded. */
    private fun positive(most: Int = Int.MAX_VALUE): Boolean = attempt {
        skipSpaces()
        unit(position) != '0' && (number(1..9) ?: return@attempt false) <= most
    }

    private fun comment(): Boolean = attempt {
        if (!literal("\"")) return@attempt false
        val end = text.indexOf('"', position)
        if (end <= position) return@attempt false
        position = end + 1
        true
    }

    /** One or more items separated by commas. */
    private inline fun list(item: () -> Boolean): Boolean {
        if (!item()) return false
        while (attempt { literal(",") && item() }) Unit
        return true
    }

    /** Runs `body` as [attempt] does, and gives what it read, or null. */
    private inline fun <T : Any> attemptValue(body: () -> T?): T? {
        var value: T? = null
        attempt {
            value = body()
            value != null
        }
        return value
    }

    // Times

    /** `HH:MM` as minutes after midnight, up to `most`. */
    private fun hourMinutes(most: Int): Int? = attemptValue {
        val h = number(2..2)
        val m = if (h != null && literal(":")) number(2..2) else null
        if (h == null || m == null || m > 59) null else (h * 60 + m).takeIf { it <= most }
    }

    /** `sunrise`, `(sunset-01:00)` and the like, as minutes after midnight. */
    private fun variableTime(): Int? {
        index(EVENTS)?.let { return EVENT_MINUTES[it] }
        return attemptValue {
            val event = (if (literal("(")) index(EVENTS) else null) ?: return@attemptValue null
            val sign = if (literal("+")) 1 else if (literal("-")) -1 else return@attemptValue null
            val offset = hourMinutes(DAY) ?: return@attemptValue null
            if (literal(")")) EVENT_MINUTES[event] + sign * offset else null
        }
    }

    private fun time(most: Int): Int? = hourMinutes(most) ?: variableTime()

    private fun timespan(): Boolean = attempt {
        val from = time(DAY - 1) ?: return@attempt false
        if (literal("+")) return@attempt true
        if (!literal("-")) return@attempt false
        val to = time(2 * DAY) ?: return@attempt false
        !literal("+") || from in 0 until DAY && (if (to < from) to < 17 * 60 else to <= 40 * 60)
    }

    // Weekdays and holidays

    /** An nth from 1 to 5. */
    private fun nth(): Int? = index(NTHS)?.plus(1)

    /** `-1`, `2`, or a range such as `2-4` that does not run backwards. */
    private fun nthEntry(): Boolean {
        if (attempt { literal("-") && nth() != null }) return true
        return attempt {
            val from = nth() ?: return@attempt false
            var backwards = false
            attempt {
                val to = (if (literal("-")) nth() else null) ?: return@attempt false
                backwards = to < from
                true
            }
            !backwards
        }
    }

    /** `+2 days`, `-1 day` and the like, of at most `most` days. */
    private fun dayOffset(most: Int): Boolean = attempt { (literal("+") || literal("-")) && positive(most) && (literal("days") || literal("day")) }

    private fun weekdayRange(): Boolean = attempt {
        if (index(WEEKDAYS) == null) return@attempt false
        if (attempt { literal("-") && index(WEEKDAYS) != null }) return@attempt true
        if (attempt { literal("[") && list { nthEntry() } && literal("]") }) dayOffset(6)
        true
    }

    private fun holiday(): Boolean {
        val isPublic = attempt {
            if (!literal("PH")) return@attempt false
            dayOffset(1)
            true
        }
        return isPublic || literal("SH")
    }

    /** Weekdays, holidays, or both: `Mo-Fr`, `PH`, `PH,Sa,Su`, `Sa,Su,PH` or `PH Mo`. */
    private fun weekdaySelector(): Boolean = attempt {
        if (list { holiday() }) {
            if (!attempt { literal(",") && list { weekdayRange() } }) list { weekdayRange() }
            return@attempt true
        }
        if (!list { weekdayRange() }) return@attempt false
        attempt { literal(",") && list { holiday() } }
        true
    }

    // Years, dates and weeks

    private fun year(): Boolean = attempt {
        // A year is never followed by `:`, which would make it a time, or straight by a letter.
        val year = number(4..4) ?: return@attempt false
        if (year <= 1900 || isLetter(unit(position)) || literal(":")) return@attempt false
        lastYear = year
        true
    }

    /** `/2`, a step, when there is one. */
    private fun step() {
        attempt { literal("/") && positive() }
    }

    /** A year selector. A single year in front of a month or `easter` belongs to the date or month range instead. */
    private fun yearRange(): Boolean = attempt {
        if (!year()) return@attempt false
        val first = lastYear
        if (literal("+")) return@attempt true
        val isRange = attempt {
            if (!literal("-") || !year() || lastYear <= first) return@attempt false
            step()
            true
        }
        if (isRange) return@attempt true
        val at = position
        val isDate = index(MONTHS) != null || literal("easter")
        position = at
        !isDate
    }

    /** Whether a `:` and minutes follow, which make a number the hour of a time. A `:` and a time end a date. */
    private fun isHour(): Boolean {
        fun afterSpaces(from: Int): Int {
            var at = from
            while (unit(at) == ' ') at += 1
            return at
        }
        var at = afterSpaces(position)
        if (unit(at) != ':') return false
        at = afterSpaces(at + 1)
        return isDigit(unit(at)) && isDigit(unit(at + 1)) && unit(afterSpaces(at + 2)) != ':'
    }

    /** A day of `month` (0 for January), one or two digits, from `from` on. */
    private fun dayNumber(month: Int, from: Int = 1): Int? = attemptValue { number(1..2)?.takeIf { it >= from && it <= MONTH_DAYS[month] && !isHour() } }

    /**
     * A date: `Dec 25`, `Apr Su[1]` (which may take a day offset) or `easter`
     * (which may take one too). Gives the month of a plain day, [NOT_A_DAY] for the others, or null.
     */
    private fun date(): Int? = attemptValue {
        lastHadYear = year()
        lastNthWeekday = false
        lastEasterBack = 0
        if (literal("easter")) {
            val at = position
            if (attempt { literal("-") && positive(199) && (literal("days") || literal("day")) }) {
                lastEasterBack = text.substring(at).dropWhile { !isDigit(it) }.takeWhile { isDigit(it) }.toInt()
            } else {
                dayOffset(199)
            }
            return@attemptValue NOT_A_DAY
        }
        val month = index(MONTHS) ?: return@attemptValue null
        dayNumber(month)?.let {
            lastDay = it
            return@attemptValue month
        }
        val isNth = attempt {
            if (index(WEEKDAYS) == null || !literal("[")) return@attempt false
            literal("-")
            nth() != null && literal("]")
        }
        if (!isNth) return@attemptValue null
        dayOffset(6)
        lastNthWeekday = true
        NOT_A_DAY
    }

    /** A date range, or a month range such as `Apr-Oct` or `Jan`. */
    private fun monthdayRange(): Boolean {
        val isDates = attempt {
            val month = (date() ?: return@attempt false).takeIf { it != NOT_A_DAY }
            val hadYear = lastHadYear
            val startBack = lastEasterBack
            endsList = lastNthWeekday
            dayListMonth = month
            attempt {
                if (!literal("-")) return@attempt false
                if (attempt { date() != null && lastHadYear == hadYear && startBack <= MAX_EASTER_BACK && lastEasterBack <= MAX_EASTER_BACK }) {
                    dayListMonth = null
                    endsList = false
                    return@attempt true
                }
                month != null && dayNumber(month, lastDay) != null
            }
            true
        }
        if (isDates) return true
        return attempt {
            val hasYear = year()
            if (index(MONTHS) == null) return@attempt false
            val isRange = attempt { literal("-") && index(MONTHS) != null }
            // Digits after a year and one month are read as the month's day, so times are refused there: `2027 Feb 08:00-17:00`.
            if (hasYear && !isRange && isDigit(rest.firstOrNull { it != ' ' })) return@attempt false
            dayListMonth = null
            endsList = false
            true
        }
    }

    /** Days that carry on a date's month in a list, such as the `26` and `28-30` of `Dec 25,26,28-30`. */
    private fun dayListItem(): Boolean = attempt {
        val month = dayListMonth ?: return@attempt false
        val from = dayNumber(month) ?: return@attempt false
        attempt { literal("-") && dayNumber(month, from) != null }
        true
    }

    private val rest get() = text.substring(position)

    /** Dates and month ranges in a list. `easter` does not follow a month range in it, and nothing follows a lone nth weekday date. */
    private fun monthdaySelector(): Boolean {
        dayListMonth = null
        var isFirst = true
        var monthOnly = false
        var sawMonthOnly = false
        var singleDay = false
        fun item(): Boolean = attempt {
            val from = position
            if (!monthdayRange()) return@attempt false
            val read = text.substring(from, position)
            val isMonthOnly = monthOnlyText.matches(read)
            // A month with a year in front of it does not follow another item, and a list does not start with one month that nth weekdays follow.
            if (!isFirst && isMonthOnly && startsWithYear.matches(read)) return@attempt false
            if (isFirst && oneMonthText.matches(read) && nthWeekdayNext.matches(rest)) return@attempt false
            monthOnly = isMonthOnly
            sawMonthOnly = sawMonthOnly || isMonthOnly
            singleDay = singleDayText.matches(read)
            isFirst = false
            true
        }
        val start = position
        if (!item()) return false
        while (attempt {
                if (endsList || !literal(",")) return@attempt false
                if (dayListItem()) {
                    singleDay = true
                    return@attempt true
                }
                !(monthOnly && easterNext.matches(rest)) && item()
            }
        ) Unit
        // A single day after a month in a list is refused when a `:` and a time follow: `Dec,Feb 28: 10:00-12:00`.
        if (sawMonthOnly && singleDay && timeNext.matches(rest)) {
            position = start
            dayListMonth = null
            return false
        }
        return true
    }

    private fun weekNumber(): Int? = attemptValue { number(2..2)?.takeIf { it in 1..53 } }

    private fun weekSelector(): Boolean = attempt {
        literal("week") && list {
            attempt {
                val from = weekNumber() ?: return@attempt false
                // A range of weeks does not run over the end of the year.
                attempt {
                    val to = (if (literal("-")) weekNumber() else null) ?: return@attempt false
                    if (to < from) return@attempt false
                    step()
                    true
                }
                true
            }
        }
    }

    // Rules

    /**
     * Selectors in the grammar's order, at least one of them. After a wide
     * selector's `:`, a weekday or time selector or a rule modifier must follow.
     */
    private fun selectorSequence(): Boolean {
        if (literal("24/7")) return true
        return attempt {
            var isWide = false
            var hasColon = false
            if (attempt { comment() && literal(":") }) {
                isWide = true
                hasColon = true
            } else {
                if (list { yearRange() }) isWide = true
                if (monthdaySelector()) isWide = true
                if (weekSelector()) isWide = true
                if (isWide && literal(":")) hasColon = true
            }
            var isSmall = weekdaySelector()
            endsInTimes = list { timespan() }
            if (endsInTimes) isSmall = true
            if (hasColon && !isSmall) {
                val at = position
                val isModifier = ruleModifier()
                position = at
                return@attempt isModifier
            }
            isWide || isSmall
        }
    }

    private fun ruleModifier(): Boolean {
        val isState = attempt {
            if (index(STATES) == null) return@attempt false
            comment()
            true
        }
        return isState || comment()
    }

    private fun ruleSequence(): Boolean = attempt {
        endsInTimes = false
        if (selectorSequence()) {
            val times = endsInTimes
            commaMayFollow = ruleModifier() || times
            return@attempt true
        }
        commaMayFollow = true
        ruleModifier()
    }

    companion object {
        val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

        /** The last day of each month, with Feb 29 allowed. */
        val MONTH_DAYS = listOf(31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
        private val WEEKDAYS = listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su")
        private val NTHS = listOf("1", "2", "3", "4", "5")
        private val STATES = listOf("open", "closed", "off", "unknown")
        private val EVENTS = listOf("sunrise", "sunset", "dawn", "dusk")

        /** The minutes after midnight opening_hours.js takes for each event when it checks an open end. */
        private val EVENT_MINUTES = listOf(6 * 60, 18 * 60, 5 * 60 + 30, 18 * 60 + 30)

        /** The most days before easter a date in a date range may be. */
        private const val MAX_EASTER_BACK = 80
        private const val DAY = 24 * 60
        private const val NOT_A_DAY = -1

        private val monthOnlyText = Pattern("^ *(\\d{4} +)?[A-Z][a-z]{2}( *- *[A-Z][a-z]{2})?$")
        private val oneMonthText = Pattern("^ *(\\d{4} +)?[A-Z][a-z]{2}$")
        private val singleDayText = Pattern("^ *(\\d{4} +)?[A-Z][a-z]{2} *\\d{1,2}$")
        private val startsWithYear = Pattern("^ *\\d{4}")
        private val nthWeekdayNext = Pattern("^ *(Mo|Tu|We|Th|Fr|Sa|Su) *\\[")
        private val easterNext = Pattern("^ *(\\d{4} *)?easter")
        private val timeNext = Pattern("^ *: *\\d")
    }
}
