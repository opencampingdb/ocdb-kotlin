package io.github.opencampingdb.feedback

/**
 * A charge as OpenStreetMap writes it: `57 AUD/night`, `15 AUD/person/night` or `5 AUD/vehicle`.
 *
 * Values from OSM are kept as OSM has them, so a place may hold a charge this cannot read: show it as it is.
 */
public class Charge private constructor(
    /** The amount, such as 57 or 2.95. */
    public val amount: Double,
    /** The ISO 4217 currency code, such as `AUD`. */
    public val currency: String,
    /** What the charge is for, such as `person` or `vehicle`, when it says. */
    public val unit: String?,
    /** How long the charge covers, such as a night, when it says. */
    public val per: TimeUnit?,
) {
    /** The time units a charge may end with. */
    public enum class TimeUnit(public val value: String) {
        MINUTE("minute"),
        HOUR("hour"),
        DAY("day"),
        NIGHT("night"),
        WEEK("week"),
        MONTH("month"),
        YEAR("year"),
    }

    private val values get() = listOf(amount, currency, unit, per)

    override fun equals(other: Any?): Boolean = other is Charge && values == other.values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String = "Charge(amount=$amount, currency=$currency, unit=$unit, per=$per)"

    public companion object {
        /** The longest value OSM allows for a tag. */
        public const val MAX_LENGTH: Int = 255

        private val slash = Pattern(" ?/ ?")
        private val amountText = Pattern("^(?:0|[1-9]\\d{0,6})(?:\\.\\d{1,2})?$")
        private val currencyText = Pattern("^[A-Z]{3}$")

        // A unit is a word, or a quantity and a word (`1.5 litre`).
        private val unitText = Pattern("^(?:\\d+(?:\\.\\d+)? )?[A-Za-z][A-Za-z0-9_]*$")

        private fun timeUnit(text: String?) = TimeUnit.entries.find { it.value == text }

        /** Reads a charge, or gives null when the text is not in OSM's syntax. */
        @JvmStatic
        public fun read(text: String): Charge? {
            if (text.isEmpty() || text.length > MAX_LENGTH || text != text.trimmed) return null
            val parts = slash.split(text)
            if (parts.size > 3) return null
            val head = parts[0].split(' ')
            if (head.size != 2 || !amountText.matches(head[0]) || !currencyText.matches(head[1])) return null
            var rest = parts.drop(1)
            if (rest.any { it.isEmpty() }) return null
            val per = timeUnit(rest.lastOrNull())
            if (per != null) rest = rest.dropLast(1)
            if (rest.size > 1) return null
            val unit = rest.firstOrNull()
            if (unit != null && (!unitText.matches(unit) || timeUnit(unit) != null)) return null
            return Charge(head[0].toDouble(), head[1], unit, per)
        }
    }
}

/** One exception of a `charge_conditional` value, such as `75 AUD/night @ (Dec-Jan)`. */
public class ChargeCondition private constructor(
    public val charge: Charge,
    /** The condition, without the parentheses around it, such as `Dec-Jan`. */
    public val condition: String,
) {
    override fun equals(other: Any?): Boolean = other is ChargeCondition && charge == other.charge && condition == other.condition

    override fun hashCode(): Int = 31 * charge.hashCode() + condition.hashCode()

    override fun toString(): String = "ChargeCondition(charge=$charge, condition=$condition)"

    public companion object {
        /** The exceptions a `charge_conditional` value states, in order, or null when it is not in OSM's syntax. When several match, the last one wins. */
        @JvmStatic
        public fun read(text: String): List<ChargeCondition>? {
            if (text.isEmpty() || text.length > Charge.MAX_LENGTH || text != text.trimmed) return null
            return splitOutsideParentheses(text)?.map { pair ->
                val sides = pair.split('@').map { it.trimmed }
                if (sides.size != 2) return null
                val charge = Charge.read(sides[0]) ?: return null
                var condition = sides[1]
                val inside = if (condition.length >= 2 && condition.startsWith('(') && condition.endsWith(')')) condition.drop(1).dropLast(1) else null
                if (inside != null && splitOutsideParentheses(inside) != null) condition = inside.trimmed else if (condition.any { it in "();" }) return null
                if (condition.isEmpty()) return null
                ChargeCondition(charge, condition)
            }
        }

        /** Splits at the semicolons outside parentheses, or null when the parentheses do not balance. */
        private fun splitOutsideParentheses(text: String): List<String>? {
            val parts = arrayListOf(StringBuilder())
            var depth = 0
            for (c in text) {
                if (c == ';' && depth == 0) {
                    parts += StringBuilder()
                    continue
                }
                if (c == '(') depth += 1
                if (c == ')') depth -= 1
                if (depth < 0) return null
                parts.last().append(c)
            }
            return if (depth == 0) parts.map { it.toString() } else null
        }
    }
}
