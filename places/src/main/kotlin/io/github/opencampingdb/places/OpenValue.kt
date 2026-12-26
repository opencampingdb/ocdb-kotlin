package io.github.opencampingdb.places

/**
 * A word from a list of known ones that later releases may add to, such as a
 * kind or a fact's source.
 *
 * A word this version of the package does not know is kept as it came, in
 * [value], and never stops a place from being read. So a `when` over one needs an `else`.
 */
public sealed interface OpenValue {
    /** The word as the release has it. */
    public val value: String
}
