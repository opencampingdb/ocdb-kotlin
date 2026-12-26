package io.github.opencampingdb.feedback

import java.io.ByteArrayOutputStream

/** Reads and cleans JPEG files before they are sent. */
public object Jpeg {
    /** What a JPEG can carry about where, when and with what it was taken, or who took it. */
    public enum class Metadata(public val value: String) {
        EXIF("exif"),
        XMP("xmp"),
        IPTC("iptc"),
        COMMENT("comment"),
        MULTI_PICTURE("multi_picture"),

        /** Bytes after the picture ends, often a second picture with its own Exif. */
        AFTER_END("after_end"),

        /** Any other segment a decoder does not need, such as a maker's notes, C2PA content credentials or a thumbnail. */
        OTHER("other"),

        /** The file stops being JPEG segments that can be read. Decode and encode it again before sending it. */
        UNREADABLE("unreadable"),
    }

    /** A picture's size in pixels. */
    public class Size internal constructor(public val width: Int, public val height: Int) {
        override fun equals(other: Any?): Boolean = other is Size && width == other.width && height == other.height

        override fun hashCode(): Int = 31 * width + height

        override fun toString(): String = "$width x $height"
    }

    private fun ByteArray.at(i: Int) = this[i].toInt() and 0xff

    private fun ByteArray.lengthAt(i: Int) = at(i) shl 8 or at(i + 1)

    internal fun isJpeg(data: ByteArray) = data.size > 3 && data.at(0) == 0xff && data.at(1) == 0xd8 && data.at(2) == 0xff

    /** Markers without a length: TEM and the restart markers. */
    private fun hasNoLength(marker: Int) = marker == 0x01 || marker in 0xd0..0xd7

    /** The pixel size from the file's first frame header, or null when there is none before the image data. */
    @JvmStatic
    public fun size(data: ByteArray): Size? {
        if (!isJpeg(data)) return null
        var at = 2
        while (at + 4 <= data.size) {
            if (data.at(at) != 0xff) return null
            val marker = data.at(at + 1)
            if (marker == 0xff) {
                at += 1
                continue
            }
            if (hasNoLength(marker)) {
                at += 2
                continue
            }
            // The end, or the start of image data, before any frame header.
            if (marker == 0xd9 || marker == 0xda) return null
            val length = data.lengthAt(at + 2)
            if (length < 2) return null
            // SOF0 to SOF15, without DHT, JPG and DAC.
            if (marker in 0xc0..0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc) {
                if (at + 9 > data.size) return null
                return Size(data.lengthAt(at + 7), data.lengthAt(at + 5)).takeIf { it.width > 0 && it.height > 0 }
            }
            at += 2 + length
        }
        return null
    }

    private fun isStart(data: ByteArray) = data.size >= 4 && data.at(0) == 0xff && data.at(1) == 0xd8

    /** The metadata a JPEG still carries, each kind once, in file order. Empty for a clean file. */
    @JvmStatic
    public fun metadata(data: ByteArray): List<Metadata> {
        if (!isStart(data)) return listOf(Metadata.UNREADABLE)
        val walk = Walk(data)
        val kinds = walk.metadata.mapTo(ArrayList()) { it.first }
        if (walk.isUnreadable) kinds += Metadata.UNREADABLE else if ((walk.end until data.size).any { data.at(it) != 0 }) kinds += Metadata.AFTER_END
        return kinds.distinct()
    }

    /**
     * The JPEG without its metadata: Exif and XMP (camera, time and often GPS
     * position), IPTC, comments, the multi-picture index, every other
     * segment a decoder does not need and everything after the
     * picture's end. A damaged file, whose metadata stays [Metadata.UNREADABLE],
     * is cleaned only up to the damage. The colour profile and the picture stay as they are.
     *
     * [PhotoClient] does this to every photo it sends. Exif also holds which
     * way up the photo is, so turn the pixels upright before.
     */
    @JvmStatic
    public fun withoutMetadata(data: ByteArray): ByteArray {
        if (!isStart(data)) return data
        val walk = Walk(data)
        if (walk.metadata.isEmpty() && walk.end == data.size) return data
        val out = ByteArrayOutputStream(walk.end)
        var from = 0
        for ((_, range) in walk.metadata) {
            out.write(data, from, range.first - from)
            from = range.last + 1
        }
        out.write(data, from, walk.end - from)
        return out.toByteArray()
    }

    /** Every segment of a JPEG, through each scan's image data, to the end of the picture. */
    private class Walk(private val data: ByteArray) {
        val metadata = ArrayList<Pair<Metadata, IntRange>>()

        /** Just after the end of image marker, or the file's length when there is none. */
        var end = data.size
        var isUnreadable = false

        init {
            walk()
        }

        private fun walk() {
            var at = 2
            while (at < data.size) {
                if (data.at(at) != 0xff || at + 1 >= data.size) {
                    isUnreadable = true
                    return
                }
                val marker = data.at(at + 1)
                if (marker == 0xff) {
                    at += 1
                    continue
                }
                if (hasNoLength(marker)) {
                    at += 2
                    continue
                }
                if (marker == 0xd9) {
                    end = at + 2
                    return
                }
                // A second picture before the first one's end.
                if (marker == 0xd8) {
                    isUnreadable = true
                    return
                }
                val length = if (at + 4 <= data.size) data.lengthAt(at + 2) else 0
                if (length < 2 || at + 2 + length > data.size) {
                    isUnreadable = true
                    return
                }
                kind(marker, at + 4, length - 2)?.let { metadata += it to (at until at + 2 + length) }
                at += 2 + length
                if (marker != 0xda) continue
                // Image data runs to the next marker that is not part of it.
                while (at + 1 < data.size) {
                    val next = data.at(at + 1)
                    at += if (data.at(at) != 0xff || next == 0xff) 1 else if (next == 0 || next in 0xd0..0xd7) 2 else break
                }
                // Some encoders write no end of image marker. Nothing can hide after image data that runs to the end.
                if (at + 1 >= data.size) return
            }
        }

        /**
         * Null for what a decoder needs: the frame, its tables and scans, a plain
         * JFIF header, the colour profile and Adobe's colour transform.
         */
        private fun kind(marker: Int, payload: Int, length: Int): Metadata? {
            fun holds(text: String) = length >= text.length && text.indices.all { data.at(payload + it) == text[it].code }
            return when {
                marker == 0xfe -> Metadata.COMMENT
                marker == 0xe1 -> if (holds("Exif\u0000")) Metadata.EXIF else Metadata.XMP
                marker == 0xed -> Metadata.IPTC
                marker == 0xe2 && holds("MPF\u0000") -> Metadata.MULTI_PICTURE
                // 14 bytes is a JFIF header without a thumbnail, which may show what a crop took away.
                marker == 0xe0 && holds("JFIF\u0000") && length == 14 -> null
                marker == 0xe2 && holds("ICC_PROFILE\u0000") -> null
                marker == 0xee && holds("Adobe") && length <= 12 -> null
                // The number of lines and the restart interval have one length. Decoders read no JPG, DHP or EXP segment.
                marker == 0xdc || marker == 0xdd -> if (length == 2) null else Metadata.OTHER
                marker in 0xc0..0xcf && marker != 0xc8 || marker == 0xda || marker == 0xdb -> null
                else -> Metadata.OTHER
            }
        }
    }
}
