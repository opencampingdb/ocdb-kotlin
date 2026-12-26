package io.github.opencampingdb.feedback

import java.text.Normalizer

/** The contact details free text must not hold. */
public enum class ContactDetail(public val value: String) {
    EMAIL("email"),
    LINK("link"),
    PHONE("phone"),
    ;

    public companion object {
        private val emailText = Pattern("[a-z0-9._%+\\-]+@[a-z0-9\\-]+(?:\\.[a-z0-9\\-]+)*\\.[a-z]{2,}", ignoresCase = true)
        private val address = Pattern("\\b(?:https?://|ftp://|www\\.)[^\\s<>\"]+", ignoresCase = true)

        // Limited to common top-level domains, so that ordinary text like "Mt.Buller" is left alone.
        private val bareDomain = Pattern(
            "\\b[a-z0-9](?:[a-z0-9\\-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9\\-]*[a-z0-9])?)*\\.(?:com|net|org|info|biz|io|app|au|nz|uk|co|me|ly|site|online|xyz)\\b(?:/[^\\s<>\"]*)?",
            ignoresCase = true,
        )

        // Dates are matched before phone numbers, so that a date, or two side by side, never reads as one.
        private val dateOrPhone = Pattern(
            "(\\b(?:\\d{4}-(?:0[1-9]|1[0-2])(?:-(?:0[1-9]|[12]\\d|3[01]))?|\\d{1,2}[/.]\\d{1,2}[/.]\\d{2,4})\\b)|\\+?\\(?\\d[\\d\\s().\\-]{6,}\\d",
        )

        // Times written HH:MM or HH.MM, and HHMM-HHMM ranges, as opening hours often are.
        private val times = Pattern("\\b(?:[01]?\\d|2[0-4])[:.][0-5]\\d\\b|\\b(?:[01]\\d|2[0-4])[0-5]\\d\\s*-\\s*(?:[01]\\d|2[0-4])[0-5]\\d\\b")

        /** The contact details found in a text. Check its length first: no field takes more than 2,000 characters, and a far longer text takes long to check. */
        @JvmStatic
        public fun find(text: String): Set<ContactDetail> {
            val found = LinkedHashSet<ContactDetail>()
            if (emailText.matches(text)) found += EMAIL
            val withoutEmails = emailText.replace(text, " ")
            if (address.matches(withoutEmails) || bareDomain.matches(withoutEmails)) found += LINK
            val withoutLinks = bareDomain.replace(address.replace(withoutEmails, " "), " ")
            if (dateOrPhone.all(withoutLinks).any { match -> match.groups[1] == null && match.text.count { it.isDigitAscii } in 8..15 }) found += PHONE
            return found
        }

        /** The contact details found in opening hours, where times such as `0800-1700` are not a phone number. */
        @JvmStatic
        public fun findInHours(text: String): Set<ContactDetail> {
            val found = find(text) - PHONE
            return if (PHONE in find(times.replace(text, " "))) found + PHONE else found
        }
    }
}

/** What stops a text being sent. */
public enum class TextProblem(public val value: String) {
    /** A rude word or slur. */
    RUDE("rude"),

    /** An email address, link or phone number. */
    CONTACT("contact"),

    /** An ad's wording, a word said over and over, or letters that are not words. */
    SPAM("spam"),
}

/**
 * Tidies what a traveller types and checks it, as the intake does. Run these
 * before sending, so the traveller can put a problem right.
 */
public object FeedbackText {
    /** Words kept in capitals: states, rig and road terms, and names spelt that way. */
    private val CAPITALS = setOf(
        "NSW", "VIC", "QLD", "SA", "WA", "NT", "ACT", "TAS", "AU", "NZ",
        "RV", "RVS", "BBQ", "BBQS", "2WD", "4WD", "AWD", "4X4", "LPG", "UHF", "CB", "EV", "GPS", "USB", "TV", "WC", "ATM",
        "NP", "NPWS", "SF", "BIG4", "IGA", "RSL", "CWA", "NRMA", "RACV", "RACQ", "RAA", "RAC", "NBN", "CBD", "OK", "BYO", "ID",
    )

    /** Words a place's name keeps lower case after its first word. */
    private val SMALL_WORDS = setOf("a", "an", "and", "at", "by", "for", "in", "of", "on", "the", "to")

    private val letter = Pattern("\\p{L}")
    private val capital = Pattern("\\p{Lu}")
    private val digit = Pattern("\\d")
    private val edges = Pattern("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$")
    private val allCapitals = Pattern("^\\p{Lu}+$")
    private val word = Pattern("\\S+")
    private val anySpaces = Pattern("\\s+")

    private fun bare(word: String) = edges.replace(word, "")

    private fun isKept(word: String) = bare(word).upper in CAPITALS

    /** Whether most of the letters are capitals. A short text of initials is not shouting. */
    private fun isShouting(text: String): Boolean {
        val letters = letter.all(text).size
        return letters >= 6 && capital.all(text).size.toDouble() / letters >= 0.7
    }

    /** A shouted word in otherwise ordinary text: four or more capitals and nothing else. */
    private fun isShouted(word: String): Boolean = bare(word).let { it.length >= 4 && allCapitals.matches(it) } && !isKept(word)

    /** With the first letter in capitals. */
    private fun capitalised(word: String): String = letter.first(word)?.let { word.replaceRange(it.range, it.text.upper) } ?: word

    private val returns = Pattern("\\r\\n?")
    private val invisible = Pattern("[\\u0000-\\u0009\\u000B-\\u001F\\u007F\\u200B-\\u200D\\u2060\\uFEFF]")
    private val blanks = Pattern("[ \\u00A0]+")
    private val aroundBreaks = Pattern(" *\\n *")
    private val manyBreaks = Pattern("\\n{3,}")
    private val manyMarks = Pattern("[!?]{2,}")
    private val manyDots = Pattern("\\.{4,}")
    private val repeated = Pattern("([,;:*~_=#+\\-])\\1{2,}")

    /** What Unicode 17 calls `Extended_Pictographic`, which not every Android's regular expressions know. */
    private const val PICTURES =
        "\\x{a9}\\x{ae}\\x{203c}\\x{2049}\\x{2122}\\x{2139}\\x{2194}-\\x{2199}\\x{21a9}-\\x{21aa}\\x{231a}-\\x{231b}\\x{2328}\\x{23cf}" +
            "\\x{23e9}-\\x{23f3}\\x{23f8}-\\x{23fa}\\x{24c2}\\x{25aa}-\\x{25ab}\\x{25b6}\\x{25c0}\\x{25fb}-\\x{25fe}\\x{2600}-\\x{2604}" +
            "\\x{260e}\\x{2611}\\x{2614}-\\x{2615}\\x{2618}\\x{261d}\\x{2620}\\x{2622}-\\x{2623}\\x{2626}\\x{262a}\\x{262e}-\\x{262f}" +
            "\\x{2638}-\\x{263a}\\x{2640}\\x{2642}\\x{2648}-\\x{2653}\\x{265f}-\\x{2660}\\x{2663}\\x{2665}-\\x{2666}\\x{2668}\\x{267b}" +
            "\\x{267e}-\\x{267f}\\x{2692}-\\x{2697}\\x{2699}\\x{269b}-\\x{269c}\\x{26a0}-\\x{26a1}\\x{26a7}\\x{26aa}-\\x{26ab}" +
            "\\x{26b0}-\\x{26b1}\\x{26bd}-\\x{26be}\\x{26c4}-\\x{26c5}\\x{26c8}\\x{26ce}-\\x{26cf}\\x{26d1}\\x{26d3}-\\x{26d4}" +
            "\\x{26e9}-\\x{26ea}\\x{26f0}-\\x{26f5}\\x{26f7}-\\x{26fa}\\x{26fd}\\x{2702}\\x{2705}\\x{2708}-\\x{270d}\\x{270f}\\x{2712}\\x{2714}" +
            "\\x{2716}\\x{271d}\\x{2721}\\x{2728}\\x{2733}-\\x{2734}\\x{2744}\\x{2747}\\x{274c}\\x{274e}\\x{2753}-\\x{2755}\\x{2757}" +
            "\\x{2763}-\\x{2764}\\x{2795}-\\x{2797}\\x{27a1}\\x{27b0}\\x{27bf}\\x{2934}-\\x{2935}\\x{2b05}-\\x{2b07}\\x{2b1b}-\\x{2b1c}" +
            "\\x{2b50}\\x{2b55}\\x{3030}\\x{303d}\\x{3297}\\x{3299}\\x{1f004}\\x{1f02c}-\\x{1f02f}\\x{1f094}-\\x{1f09f}\\x{1f0af}-\\x{1f0b0}" +
            "\\x{1f0c0}\\x{1f0cf}-\\x{1f0d0}\\x{1f0f6}-\\x{1f0ff}\\x{1f170}-\\x{1f171}\\x{1f17e}-\\x{1f17f}\\x{1f18e}\\x{1f191}-\\x{1f19a}" +
            "\\x{1f1ae}-\\x{1f1e5}\\x{1f201}-\\x{1f20f}\\x{1f21a}\\x{1f22f}\\x{1f232}-\\x{1f23a}\\x{1f23c}-\\x{1f23f}\\x{1f249}-\\x{1f25f}" +
            "\\x{1f266}-\\x{1f321}\\x{1f324}-\\x{1f393}\\x{1f396}-\\x{1f397}\\x{1f399}-\\x{1f39b}\\x{1f39e}-\\x{1f3f0}\\x{1f3f3}-\\x{1f3f5}" +
            "\\x{1f3f7}-\\x{1f3fa}\\x{1f400}-\\x{1f4fd}\\x{1f4ff}-\\x{1f53d}\\x{1f549}-\\x{1f54e}\\x{1f550}-\\x{1f567}\\x{1f56f}-\\x{1f570}" +
            "\\x{1f573}-\\x{1f57a}\\x{1f587}\\x{1f58a}-\\x{1f58d}\\x{1f590}\\x{1f595}-\\x{1f596}\\x{1f5a4}-\\x{1f5a5}\\x{1f5a8}" +
            "\\x{1f5b1}-\\x{1f5b2}\\x{1f5bc}\\x{1f5c2}-\\x{1f5c4}\\x{1f5d1}-\\x{1f5d3}\\x{1f5dc}-\\x{1f5de}\\x{1f5e1}\\x{1f5e3}\\x{1f5e8}" +
            "\\x{1f5ef}\\x{1f5f3}\\x{1f5fa}-\\x{1f64f}\\x{1f680}-\\x{1f6c5}\\x{1f6cb}-\\x{1f6d2}\\x{1f6d5}-\\x{1f6e5}\\x{1f6e9}" +
            "\\x{1f6eb}-\\x{1f6f0}\\x{1f6f3}-\\x{1f6ff}\\x{1f7da}-\\x{1f7ff}\\x{1f80c}-\\x{1f80f}\\x{1f848}-\\x{1f84f}\\x{1f85a}-\\x{1f85f}" +
            "\\x{1f888}-\\x{1f88f}\\x{1f8ae}-\\x{1f8af}\\x{1f8bc}-\\x{1f8bf}\\x{1f8c2}-\\x{1f8cf}\\x{1f8d9}-\\x{1f8ff}\\x{1f90c}-\\x{1f93a}" +
            "\\x{1f93c}-\\x{1f945}\\x{1f947}-\\x{1f9ff}\\x{1fa58}-\\x{1fa5f}\\x{1fa6e}-\\x{1faff}\\x{1fc00}-\\x{1fffd}"
    private val repeatedPicture = Pattern("([$PICTURES])\\1{2,}")
    private val spaceBeforeMark = Pattern(" +([,.!?;:])")
    private val heldLetter = Pattern("(\\p{Ll})\\1{2,}")

    /** Spacing, invisible characters and repeated punctuation. */
    private fun tidySpacing(text: String, oneLine: Boolean): String {
        var out = returns.replace(Normalizer.normalize(text, Normalizer.Form.NFC), "\n")
        out = invisible.replace(out.replace('\t', ' '), "")
        out = if (oneLine) anySpaces.replace(out, " ") else manyBreaks.replace(aroundBreaks.replace(blanks.replace(out, " "), "\n"), "\n\n")
        out = manyMarks.replace(out) { it.text.take(1) }
        out = manyDots.replace(out, "...")
        for (pattern in listOf(repeated, repeatedPicture, spaceBeforeMark)) out = pattern.replace(out) { it.groups[1]!! }
        return out.trimmed
    }

    /** Letters held too long, as in "sooooo", come back to two. Capitals are left, for numerals like III. */
    private fun shortened(text: String) = heldLetter.replace(text) { it.groups[1]!!.repeat(2) }

    /**
     * A place's name as it should read. A shouted or all lower case name
     * becomes title case, so "lake eppalock rest area" reads "Lake Eppalock
     * Rest Area". A name in mixed case keeps it, but for a single shouted word.
     */
    @JvmStatic
    public fun tidyName(name: String): String {
        val text = tidySpacing(name, oneLine = true)
        val words = text.split(' ')
        if (!isShouting(text) && capital.matches(text)) return shortened(words.joinToString(" ") { if (isShouted(it)) capitalised(it.lower) else it })
        val titled = words.mapIndexed { i, word ->
            val low = word.lower
            when {
                isKept(word) || digit.matches(word) -> word.upper
                i > 0 && bare(low) in SMALL_WORDS -> low
                else -> low.split('-').joinToString("-", transform = ::capitalised)
            }
        }
        return shortened(titled.joinToString(" "))
    }

    private val sentenceStart = Pattern("(^|[.!?]\\s+|\\n)(\\P{L}*)(\\p{Ll})")
    private val loneI = Pattern("\\bi\\b(?=$|[\\s'\\u2019.,!?;:])")

    /** A note, description or review as it should read. Shouted text becomes sentences, and a shouted word in ordinary text comes down to lower case. */
    @JvmStatic
    public fun tidyText(text: String): String {
        val tidy = tidySpacing(text, oneLine = false)
        if (!isShouting(tidy)) return shortened(word.replace(tidy) { if (isShouted(it.text)) it.text.lower else it.text })
        val quiet = word.replace(tidy) { if (isKept(it.text) || digit.matches(it.text)) it.text.upper else it.text.lower }
        val sentences = sentenceStart.replace(quiet) { it.groups[1]!! + it.groups[2]!! + it.groups[3]!!.upper }
        return shortened(loneI.replace(sentences, "I"))
    }

    /** A photo caption as it should read: [tidyText] on one line. Empty when nothing is left. */
    @JvmStatic
    public fun tidyCaption(caption: String): String = tidyText(anySpaces.replace(caption, " "))

    // Checks

    // Matched as whole words in folded text. Each letter may repeat, so "fuuuck" matches. An entry ending in * also matches longer words that start with it.
    private val rudeWords = listOf(
        "fuck*", "fuk*", "fck*", "fcuk*", "motherfuck*", "cunt", "cunts", "cunty",
        "shit", "shits", "shitty", "shitting", "shite", "shithead", "shitheads", "shithole", "shitholes", "shitbox",
        "bullshit", "horseshit", "dipshit", "bitch", "bitches", "bitchy", "bitching", "bastard", "bastards",
        "arsehole", "arseholes", "asshole", "assholes", "dickhead", "dickheads", "prick", "pricks", "cocksucker",
        "wank", "wanker", "wankers", "wanking", "twat", "twats", "tosser", "tossers", "bollocks",
        "piss", "pissing", "slut", "sluts", "whore", "whores", "dildo",
        "nigger*", "nigga*", "faggot*", "fag", "fags", "retard", "retards", "retarded", "spastic", "spaz",
        "tranny", "trannies", "chink", "chinks", "gook", "gooks", "abo", "abos", "boong*", "coon", "coons", "kike", "paki",
        "poofter", "poofters", "gyppo", "kys", "kill yourself",
    ).joinToString("|") { entry -> entry.map { if (it == '*') "[a-z]*" else "$it+" }.joinToString("") }.let { Pattern("\\b(?:$it)\\b") }

    private val LOOKALIKES = mapOf('0' to 'o', '1' to 'i', '3' to 'e', '4' to 'a', '5' to 's', '7' to 't', '@' to 'a', '$' to 's', '!' to 'i')
    private val accent = Pattern("\\p{M}")
    private val foldedEdges = Pattern("^[^a-z0-9@$!]+|[^a-z0-9@$!]+$")
    private val latin = Pattern("[a-z]")
    private val spacedLetters = Pattern("\\b(?:[a-z][ .\\-_*]){2,}[a-z]\\b")
    private val betweenLetters = Pattern("[ .\\-_*]")

    /** Folded for matching: lower case without accents, look-alike digits and symbols inside a word read as letters ("sh1t"), and spaced-out letters joined. */
    private fun folded(text: String): String {
        val plain = accent.replace(Normalizer.normalize(text, Normalizer.Form.NFKD), "").lower
        val words = anySpaces.split(plain).map { token ->
            val core = foldedEdges.replace(token, "")
            if (latin.matches(core)) core.map { LOOKALIKES[it] ?: it }.joinToString("") else token
        }
        return spacedLetters.replace(words.joinToString(" ")) { betweenLetters.replace(it.text, "") }
    }

    private val spamPhrases = Pattern(
        "\\b(?:buy now|click here|order now|limited offer|free money|make money|earn \\\$|work from home|crypto|bitcoin|forex|casino|viagra|cialis|payday loans?|promo code|discount code|coupon code|follow me|subscribe|dm me|whatsapp|telegram|onlyfans)\\b",
        ignoresCase = true,
    )
    private val repeatedWord = Pattern("\\b(\\p{L}{2,})\\b(?:\\P{L}+\\1\\b){3,}", unicodeCase = true)
    private val noVowels = Pattern("[bcdfghjklmnpqrstvwxz]{7,}", ignoresCase = true)

    private fun isSpam(text: String): Boolean {
        if (spamPhrases.matches(text) || repeatedWord.matches(text) || noVowels.matches(text)) return true
        val letters = letter.all(text.lower).map { it.text }
        return letters.size >= 20 && letters.toSet().size <= 4 || text.trimmed.isNotEmpty() && letters.isEmpty()
    }

    /** What stops a text being sent, or null. Check it after tidying. */
    @JvmStatic
    public fun problem(text: String): TextProblem? =
        when {
            text.trimmed.isEmpty() -> null
            rudeWords.matches(folded(text)) -> TextProblem.RUDE
            // Opening hours such as 0800-1700 are not phone numbers.
            ContactDetail.findInHours(text).isNotEmpty() -> TextProblem.CONTACT
            isSpam(text) -> TextProblem.SPAM
            else -> null
        }

    /** The first problem in any of these texts, or null. A text that is null is passed over. */
    @JvmStatic
    public fun firstProblem(vararg texts: String?): TextProblem? = texts.firstNotNullOfOrNull { text -> text?.let(::problem) }

    // Phone numbers

    private val phoneCharacters = Pattern("^\\+?[\\d\\s\\-.()]+$")

    /** The nine digits after the trunk 0 or +61 of a landline or mobile, in groups. */
    private fun national(digits: String): String? =
        when {
            digits.length != 9 -> null
            digits[0] in "2378" -> grouped(digits, 1, 4, 4)
            digits[0] in "45" -> grouped(digits, 3, 3, 3)
            else -> null
        }

    private fun grouped(digits: String, vararg sizes: Int): String {
        var at = 0
        return sizes.joinToString(" ") { size -> digits.substring(at, at + size).also { at += size } }
    }

    /**
     * A phone number written the standard Australian way: "02 6123 4567",
     * "+61 412 345 678", "1300 123 456" or "13 12 34". Run it on a phone field
     * when it loses focus and before sending.
     *
     * No country code is added or taken away. Anything else, such as an
     * overseas number, comes back with its spacing tidied and nothing more.
     */
    @JvmStatic
    public fun formatPhone(text: String): String {
        val tidied = anySpaces.replace(text, " ").trimmed
        if (!phoneCharacters.matches(tidied)) return tidied
        val digits = tidied.filter { it.isDigitAscii }
        val formatted = when {
            tidied.startsWith('+') -> if (digits.startsWith("61")) national(digits.drop(2).removePrefix("0"))?.let { "+61 $it" } else null
            digits.length == 10 && digits.startsWith('0') -> national(digits.drop(1))?.let { "0$it" }
            digits.length == 10 && (digits.startsWith("1300") || digits.startsWith("1800")) -> grouped(digits, 4, 3, 3)
            digits.length == 6 && digits.startsWith("13") -> grouped(digits, 2, 2, 2)
            else -> null
        }
        return formatted ?: tidied
    }
}
