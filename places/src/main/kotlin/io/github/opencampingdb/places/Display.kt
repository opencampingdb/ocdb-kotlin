package io.github.opencampingdb.places

/**
 * The attribution every screen that shows Open Camping DB data must show. A phone app may show a shorter line where
 * space is tight: https://github.com/opencampingdb/data/blob/main/docs/connecting/attribution.md#a-short-line-in-phone-apps
 */
public object Attribution {
    /** The line to show. Prefer [Places.attribution], which is the open release's own. */
    public const val TEXT: String = "© OpenStreetMap contributors, Open Camping DB. Addresses: G-NAF and suburb boundaries © Geoscape Australia"

    /** The pages the line should link to. */
    @JvmField
    public val LINKS: List<String> = listOf("https://www.openstreetmap.org/copyright", "https://github.com/opencampingdb/data")
}

/** What to show for a place, and where the text came from. */
public class DisplayName internal constructor(public val text: String, public val source: Source) {
    public enum class Source {
        /** The place's own name. */
        NAME,

        /**
         * A description of a place to stay with no name, such as "Campground
         * by Black Bobs Creek". Show it as a description, never as the place's
         * name, and never send it in a report as a name.
         */
        LABEL,

        /** The kind's label, for a place with neither. */
        KIND,
    }

    override fun equals(other: Any?): Boolean = other is DisplayName && text == other.text && source == other.source

    override fun hashCode(): Int = 31 * text.hashCode() + source.hashCode()

    override fun toString(): String = "DisplayName(text=$text, source=$source)"
}

/** What to show for a place: its name, else its Label, else its kind's label. */
internal fun displayName(name: String?, label: PlaceLabel?, kind: Kind): DisplayName {
    if (!name.isNullOrBlank()) return DisplayName(name, DisplayName.Source.NAME)
    if (label != null && label.text.isNotBlank()) return DisplayName(label.text, DisplayName.Source.LABEL)
    return DisplayName(kind.label, DisplayName.Source.KIND)
}

/** Every kind this version of the package knows. */
public val Kind.Companion.all: List<Kind> get() = knownKinds.keys.sorted().map(::Kind)

/** The kind's label, such as "Free camp". A kind this package does not know is spelt out from its code. */
public val Kind.label: String
    get() = knownKinds[value]?.first ?: value.replace('_', ' ').trim().let { it.take(1).uppercase() + it.drop(1) }

/** The group a kind is in, or null for a kind this package does not know. A place's own [Place.group] is always set. */
public val Kind.group: PlaceGroup? get() = knownKinds[value]?.second
