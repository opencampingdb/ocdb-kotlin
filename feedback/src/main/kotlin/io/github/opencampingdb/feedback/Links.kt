package io.github.opencampingdb.feedback

/**
 * The checks a link or contact must pass to go live without a person looking
 * at it. Run them before sending, so the traveller can put a problem right.
 */
public object FeedbackLinks {
    /** Link shorteners, refused because they hide where a link goes. */
    private val SHORTENERS = listOf("bit.ly", "tinyurl.com", "t.co", "goo.gl", "ow.ly", "is.gd", "buff.ly", "cutt.ly", "rebrand.ly", "shorturl.at", "tiny.cc", "rb.gy")
    private val SOCIAL_HOSTS =
        mapOf("facebook" to listOf("facebook.com", "fb.com"), "instagram" to listOf("instagram.com"), "tiktok" to listOf("tiktok.com"), "x" to listOf("x.com", "twitter.com"))

    private fun isOn(host: String, domain: String) = host == domain || host.endsWith(".$domain")

    /** What is wrong with a contact fact or the address, or null when it passes. One that fails can still be sent, and goes to a person. */
    public fun contactProblem(fact: FactName, value: FactValue): String? = contactProblem(fact.value, value.json)

    internal fun contactProblem(fact: String, value: Json): String? {
        if (fact == "address") return Validation.addressProblems(value, "address").firstOrNull()
        val text = value.text
        if (fact !in FactRules.CONTACTS || FactRules.reportable[fact]?.invoke(value) != true || text == null) return "not a valid value for $fact"
        if (fact == "phone" || fact == "phone_2" || fact == "email") return null
        // A final dot means the same host.
        val host = Validation.publicAddress(text)?.host?.removeSuffix(".") ?: return "must be an https address on a public website"
        if (SHORTENERS.any { isOn(host, it) }) return "must not be a link shortener"
        val hosts = SOCIAL_HOSTS[fact] ?: return null
        return if (hosts.any { isOn(host, it) }) null else "must be on ${hosts.joinToString(" or ")}"
    }

    /**
     * What is wrong with a fact report's source link, or null when it passes: a
     * public https address on a `.gov.au` host, or on the host of `website`,
     * the place's own website in the release.
     */
    @JvmStatic
    public fun sourceProblem(source: String, website: String?): String? {
        val address = Validation.publicAddress(source) ?: return "must be an https address on a public website"
        val host = Validation.comparable(address.host)
        if (host.endsWith(".gov.au")) return null
        val own = website?.let(Validation::publicAddress)?.let { Validation.comparable(it.host) }
        return if (own == host) null else "must be on a .gov.au host or the place's own website"
    }

    /** What is wrong with the link on a `closed` or `remove` report, or null when it passes: a public https address of up to 500 characters. */
    @JvmStatic
    public fun evidenceProblem(source: String): String? =
        when {
            source.length > 500 -> "must be up to 500 characters"
            Validation.isPublicAddress(source) -> null
            else -> "must be an https address on a public website"
        }
}
