package mobi.giza.compose.nostr.media

import okio.Buffer

/**
 * Removes the metadata a photo carries about where, when and on what it was taken, before it is
 * encrypted and sent. docs/p2p-media-webtorrent.md, Phase 5.
 *
 * Only containers whose metadata sits in self-describing segments a parser can skip without
 * decoding the image: JPEG's APP1 (Exif, XMP) and APP13 (IPTC) segments and its comments, and
 * PNG's eXIf and text chunks, the Exif and XMP items of a HEIF file (HEIC, AVIF), WebP's EXIF and
 * XMP chunks, and GIF's comments and XMP. The pixels are never touched, so the file still decodes
 * exactly as before.
 *
 * One Exif field is kept: a JPEG's orientation. A phone stores a portrait photo sideways and says
 * which way up it goes, and a photo without that is shown on its side. It says nothing about where
 * or when, so a JPEG whose Exif names a turn or a mirror gets, in its place, a minimal Exif that
 * holds that and nothing else. Anything else, or a file that does not parse as what its media type says, is returned
 * unchanged: a sender would rather send a file than lose it to a parser's doubt, and the
 * encryption does not depend on it.
 */
object MediaSanitizer {

    /**
     * [bytes] without their metadata. The container is read off the bytes themselves, not taken
     * from [mediaType], which is what a picker or a file's name said: a JPEG called a PNG, or a
     * photo with no type at all, is still cleaned as what it is. [mediaType] is only the last resort.
     */
    fun stripMetadata(bytes: ByteArray, mediaType: String): ByteArray = when (containerOf(bytes) ?: containerOf(mediaType)) {
        Container.JPEG -> runCatching { stripJpeg(bytes) }.getOrNull() ?: bytes
        Container.PNG -> runCatching { stripPng(bytes) }.getOrNull() ?: bytes
        Container.HEIF -> runCatching { stripHeif(bytes) }.getOrNull() ?: bytes
        Container.WEBP -> runCatching { stripWebp(bytes) }.getOrNull() ?: bytes
        Container.GIF -> runCatching { stripGif(bytes) }.getOrNull() ?: bytes
        null -> bytes
    }

    private enum class Container { JPEG, PNG, HEIF, WEBP, GIF }

    /** The container [bytes] begin as, by their signature, or null when none this knows. */
    private fun containerOf(bytes: ByteArray): Container? {
        fun at(index: Int, vararg expected: Int) = bytes.size >= index + expected.size && expected.indices.all { u(bytes, index + it) == expected[it] }
        fun ascii(index: Int, text: String) = bytes.size >= index + text.length && text.indices.all { u(bytes, index + it) == text[it].code }
        return when {
            at(0, 0xFF, 0xD8, 0xFF) -> Container.JPEG
            at(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> Container.PNG
            ascii(0, "RIFF") && ascii(8, "WEBP") -> Container.WEBP
            ascii(0, "GIF87a") || ascii(0, "GIF89a") -> Container.GIF
            ascii(4, "ftyp") && HEIF_BRANDS.any { ascii(8, it) } -> Container.HEIF
            else -> null
        }
    }

    private fun containerOf(mediaType: String): Container? = when (mediaType.lowercase()) {
        "image/jpeg", "image/jpg" -> Container.JPEG
        "image/png" -> Container.PNG
        "image/heic", "image/heif", "image/avif" -> Container.HEIF
        "image/webp" -> Container.WEBP
        "image/gif" -> Container.GIF
        else -> null
    }

    private val HEIF_BRANDS = listOf("heic", "heix", "heim", "heis", "hevc", "hevx", "mif1", "msf1", "avif", "avis")

    // --- WebP -----------------------------------------------------------------------------

    /** WebP's `EXIF` and `XMP ` chunks, and VP8X's flags for them; RIFF's size follows. */
    private fun stripWebp(bytes: ByteArray): ByteArray? {
        if (bytes.size < 12) return null
        val out = Buffer()
        var at = 12
        val kept = mutableListOf<ByteArray>()
        while (at + 8 <= bytes.size) {
            val type = bytes.copyOfRange(at, at + 4).decodeToString()
            val size = u(bytes, at + 4) or (u(bytes, at + 5) shl 8) or (u(bytes, at + 6) shl 16) or (u(bytes, at + 7) shl 24)
            if (size < 0) return null
            val padded = size + (size and 1)
            if (at + 8 + padded > bytes.size) return null
            if (type != "EXIF" && type != "XMP ") {
                val chunk = bytes.copyOfRange(at, at + 8 + padded)
                // VP8X's first byte holds which optional chunks follow: EXIF 0x08, XMP 0x04.
                if (type == "VP8X" && size >= 1) chunk[8] = (u(chunk, 8) and 0x08.inv() and 0x04.inv()).toByte()
                kept += chunk
            }
            at += 8 + padded
        }
        val body = kept.fold(0) { total, chunk -> total + chunk.size }
        out.write(bytes, 0, 4)
        val riffSize = body + 4
        out.write(byteArrayOf(riffSize.toByte(), (riffSize shr 8).toByte(), (riffSize shr 16).toByte(), (riffSize shr 24).toByte()))
        out.write(bytes, 8, 4)
        kept.forEach { out.write(it) }
        return out.readByteArray()
    }

    // --- GIF ------------------------------------------------------------------------------

    /** GIF's comment extensions and its XMP application extension; every image block as it is. */
    private fun stripGif(bytes: ByteArray): ByteArray? {
        if (bytes.size < 13) return null
        val out = Buffer()
        var at = 13
        val screenFlags = u(bytes, 10)
        if (screenFlags and 0x80 != 0) at += 3 * (1 shl ((screenFlags and 0x07) + 1))
        if (at > bytes.size) return null
        out.write(bytes, 0, at)
        /** Where the sub-blocks starting at [from] end, past their zero-length terminator. */
        fun afterSubBlocks(from: Int): Int {
            var p = from
            while (true) {
                require(p < bytes.size)
                val length = u(bytes, p)
                p += 1
                if (length == 0) return p
                p += length
            }
        }
        while (at < bytes.size) {
            when (u(bytes, at)) {
                0x3B -> {
                    out.write(bytes, at, 1)
                    return out.readByteArray()
                }
                0x21 -> {
                    val label = u(bytes, at + 1)
                    val end = afterSubBlocks(at + 2)
                    val isComment = label == 0xFE
                    val isXmp = label == 0xFF && bytes.size >= at + 14 && u(bytes, at + 2) == 11 &&
                        bytes.copyOfRange(at + 3, at + 14).decodeToString() == "XMP DataXMP"
                    if (!isComment && !isXmp) out.write(bytes, at, end - at)
                    at = end
                }
                0x2C -> {
                    var p = at + 10
                    val flags = u(bytes, at + 9)
                    if (flags and 0x80 != 0) p += 3 * (1 shl ((flags and 0x07) + 1))
                    val end = afterSubBlocks(p + 1) // after the LZW minimum code size
                    out.write(bytes, at, end - at)
                    at = end
                }
                else -> return null
            }
        }
        return null
    }

    // --- JPEG -----------------------------------------------------------------------------

    private const val MARKER = 0xFF
    private const val SOI = 0xD8
    private const val SOS = 0xDA
    private const val EOI = 0xD9
    private const val APP1 = 0xE1
    private const val APP13 = 0xED
    private const val COM = 0xFE

    /** Copies every segment up to the scan but the ones that carry metadata, then the rest as is. */
    private fun stripJpeg(bytes: ByteArray): ByteArray? {
        if (bytes.size < 4 || u(bytes, 0) != MARKER || u(bytes, 1) != SOI) return null
        val out = Buffer().write(bytes, 0, 2)
        var at = 2
        while (at + 4 <= bytes.size) {
            if (u(bytes, at) != MARKER) return null
            val marker = u(bytes, at + 1)
            if (marker == SOS || marker == EOI) {
                // The scan and everything after it is entropy-coded image data: copy as is.
                out.write(bytes, at, bytes.size - at)
                return out.readByteArray()
            }
            val length = (u(bytes, at + 2) shl 8) or u(bytes, at + 3)
            if (length < 2 || at + 2 + length > bytes.size) return null
            if (marker != APP1 && marker != APP13 && marker != COM) {
                out.write(bytes, at, 2 + length)
            } else if (marker == APP1) {
                exifOrientation(bytes, at + 4, length - 2)?.takeIf { it != 1 }?.let { out.write(orientationOnlyExif(it)) }
            }
            at += 2 + length
        }
        return null
    }

    /** Exif's orientation tag, and the values it can take: 1 upright, 2 to 8 a turn, a mirror, or both. */
    private const val ORIENTATION_TAG = 0x0112
    private val EXIF_HEADER = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0) // "Exif\0\0"

    /**
     * A JPEG's Exif orientation, 1 to 8, or 1 when it names none: what a decoder that honours it
     * turns the stored pixels by to show them upright.
     */
    fun jpegOrientation(bytes: ByteArray): Int = runCatching {
        if (bytes.size < 4 || u(bytes, 0) != MARKER || u(bytes, 1) != SOI) return 1
        var at = 2
        while (at + 4 <= bytes.size) {
            if (u(bytes, at) != MARKER) return 1
            val marker = u(bytes, at + 1)
            if (marker == SOS || marker == EOI) return 1
            val length = (u(bytes, at + 2) shl 8) or u(bytes, at + 3)
            if (marker == APP1) exifOrientation(bytes, at + 4, length - 2)?.let { return it }
            at += 2 + length
        }
        1
    }.getOrDefault(1)

    /** The orientation in the Exif segment at [start], [length] bytes long, or null when it is not Exif or names none. */
    private fun exifOrientation(bytes: ByteArray, start: Int, length: Int): Int? = runCatching {
        if (length < 14 || !bytes.copyOfRange(start, start + 6).contentEquals(EXIF_HEADER)) return null
        val tiff = start + 6
        val end = start + length
        val littleEndian = when {
            u(bytes, tiff) == 0x49 && u(bytes, tiff + 1) == 0x49 -> true
            u(bytes, tiff) == 0x4D && u(bytes, tiff + 1) == 0x4D -> false
            else -> return null
        }
        fun u16(at: Int): Int {
            require(at + 2 <= end)
            return if (littleEndian) u(bytes, at) or (u(bytes, at + 1) shl 8) else (u(bytes, at) shl 8) or u(bytes, at + 1)
        }
        fun u32(at: Int): Long {
            require(at + 4 <= end)
            val a = u(bytes, at).toLong(); val b = u(bytes, at + 1).toLong(); val c = u(bytes, at + 2).toLong(); val d = u(bytes, at + 3).toLong()
            return if (littleEndian) a or (b shl 8) or (c shl 16) or (d shl 24) else (a shl 24) or (b shl 16) or (c shl 8) or d
        }
        if (u16(tiff + 2) != 42) return null
        val ifd = tiff + u32(tiff + 4).toInt()
        val entries = u16(ifd)
        for (i in 0 until entries) {
            val entry = ifd + 2 + i * 12
            if (u16(entry) == ORIENTATION_TAG) {
                return u16(entry + 8).takeIf { it in 1..8 && u16(entry + 2) == 3 }
            }
        }
        null
    }.getOrNull()

    /** An APP1 segment whose Exif holds one field, the orientation: big-endian TIFF, one IFD, one entry. */
    private fun orientationOnlyExif(orientation: Int): ByteArray {
        val tiff = byteArrayOf(
            0x4D, 0x4D, 0x00, 0x2A, // "MM", 42
            0x00, 0x00, 0x00, 0x08, // IFD0 at 8
            0x00, 0x01, // one entry
            0x01, 0x12, 0x00, 0x03, 0x00, 0x00, 0x00, 0x01, // Orientation, SHORT, count 1
            0x00, orientation.toByte(), 0x00, 0x00, // its value, padded to four bytes
            0x00, 0x00, 0x00, 0x00, // no next IFD
        )
        val payload = EXIF_HEADER + tiff
        val length = payload.size + 2
        return byteArrayOf(MARKER.toByte(), APP1.toByte(), (length shr 8).toByte(), length.toByte()) + payload
    }

    // --- PNG ------------------------------------------------------------------------------

    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)
    private val PNG_METADATA = setOf("eXIf", "tEXt", "iTXt", "zTXt", "tIME")

    /** Copies every chunk but the metadata ones; a chunk's CRC covers only itself, so none changes. */
    private fun stripPng(bytes: ByteArray): ByteArray? {
        if (bytes.size < 8 || !bytes.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)) return null
        val out = Buffer().write(bytes, 0, 8)
        var at = 8
        while (at + 12 <= bytes.size) {
            val length = (u(bytes, at) shl 24) or (u(bytes, at + 1) shl 16) or (u(bytes, at + 2) shl 8) or u(bytes, at + 3)
            if (length < 0 || at + 12 + length > bytes.size) return null
            val type = bytes.copyOfRange(at + 4, at + 8).decodeToString()
            if (type !in PNG_METADATA) out.write(bytes, at, 12 + length)
            at += 12 + length
            if (type == "IEND") return out.readByteArray()
        }
        return null
    }

    // --- HEIF (HEIC, AVIF) ------------------------------------------------------------------

    /**
     * A HEIF file's Exif and XMP, cleared where they lie. They are items: `iinf` says which item is
     * which, and `iloc` where each item's bytes are, as offsets into the file or into `idat`. An
     * item cannot be cut out without moving every offset after it, so its bytes are overwritten
     * instead, to the same length: an Exif with no fields, and XMP that is only whitespace. Every
     * offset stays good and the image's own bytes are not touched. Its turn is `irot` and its
     * mirror `imir`, properties of the image rather than Exif, so the photo still stands as it did.
     *
     * Null, and so the file goes as it is, when the boxes do not parse or an item's bytes are
     * somewhere this does not follow: in another item, in another file (a nonzero
     * `data_reference_index`, whose offsets mean nothing in this one), or to the end of an unnamed
     * length. Null too when a metadata item's bytes are not wholly inside `mdat` or `idat`, or
     * overlap another item's: overwriting them then would overwrite a header or the image. And
     * null when any item is built from other items' bytes (construction method 2), which could be
     * the metadata's.
     */
    private fun stripHeif(bytes: ByteArray): ByteArray? {
        val top = boxesIn(bytes, 0, bytes.size)
        if (top.firstOrNull()?.type != "ftyp") return null
        val meta = top.singleOrNull { it.type == "meta" } ?: return null
        val inMeta = boxesIn(bytes, meta.body + 4, meta.end) // meta is a full box
        val iinf = inMeta.singleOrNull { it.type == "iinf" } ?: return null
        val iloc = inMeta.singleOrNull { it.type == "iloc" } ?: return null
        val idat = inMeta.singleOrNull { it.type == "idat" }

        val metadataItems = itemsIn(bytes, iinf).filterValues { it.isMetadata }
        if (metadataItems.isEmpty()) return bytes
        val locations = locationsIn(bytes, iloc)
        // Construction method 2 builds an item from bytes of other items, perhaps of a metadata
        // item, and which bytes is the business of `iref`. Rather than follow it, such a file is
        // left as it is: overwriting the metadata could rewrite an item built from it.
        if (locations.values.flatten().any { it.method !in 0..1 }) return null
        val mdats = top.filter { it.type == "mdat" }

        /** Where [extent] lies in this file, or null where this does not follow it. */
        fun rangeOf(extent: Extent): IntRange? {
            if (extent.dataReference != 0) return null
            val container = when (extent.method) {
                0 -> null
                1 -> idat ?: return null
                else -> return null
            }
            val start = (container?.body?.toLong() ?: 0L) + extent.offset
            if (extent.length <= 0 || start < 0 || start + extent.length > bytes.size) return null
            val range = start.toInt() until (start + extent.length).toInt()
            val inside = container?.let { listOf(it) } ?: mdats
            return range.takeIf { inside.any { box -> range.first >= box.body && range.last < box.end } }
        }

        // Every other item's bytes in this file, which a metadata item's must not touch. A length of
        // zero is "to the end", and taken as running to the end of the file.
        val others = locations.filterKeys { it !in metadataItems }.values.flatten().mapNotNull { extent ->
            if (extent.dataReference != 0) return@mapNotNull null
            val origin = when (extent.method) {
                0 -> 0L
                else -> idat?.body?.toLong() ?: return null // in an idat that is not there: not followed
            }
            val start = origin + extent.offset
            val end = if (extent.length == 0L) bytes.size.toLong() else minOf(start + extent.length, bytes.size.toLong())
            if (start < 0 || start >= end) null else start.toInt() until end.toInt()
        }
        val out = bytes.copyOf()
        for ((id, item) in metadataItems) {
            val extents = locations[id] ?: return null
            val ranges = extents.map { extent -> rangeOf(extent) ?: return null }
            if (ranges.any { range -> others.any { other -> range.first <= other.last && other.first <= range.last } }) return null
            val total = ranges.sumOf { it.last - it.first + 1 }
            val replacement = if (item.type == "Exif") emptyExifItem(total) else ByteArray(total) { 0x20 }
            var at = 0
            for (range in ranges) {
                replacement.copyInto(out, range.first, at, at + (range.last - range.first + 1))
                at += range.last - range.first + 1
            }
        }
        return out
    }

    private class Box(val type: String, val body: Int, val end: Int)

    /** The boxes between [start] and [end], each with where its contents begin and where it ends. */
    private fun boxesIn(bytes: ByteArray, start: Int, end: Int): List<Box> {
        val boxes = mutableListOf<Box>()
        var at = start
        while (at + 8 <= end) {
            var size = u32(bytes, at)
            val type = bytes.copyOfRange(at + 4, at + 8).decodeToString()
            var header = 8
            if (size == 1L) {
                size = (u32(bytes, at + 8) shl 32) or u32(bytes, at + 12)
                header = 16
            } else if (size == 0L) {
                size = (end - at).toLong()
            }
            require(size >= header && at + size <= end) { "a box runs past its parent" }
            boxes += Box(type, at + header, (at + size).toInt())
            at += size.toInt()
        }
        return boxes
    }

    private class Item(val type: String, val contentType: String?) {
        /** Exif, or XMP: a `mime` item whose content type is RDF/XML. */
        val isMetadata: Boolean
            get() = type == "Exif" || (type == "mime" && contentType?.lowercase()?.let { "rdf+xml" in it || "xmp" in it } == true)
    }

    /** `iinf`'s items, by id: version 2 and 3 `infe` entries, which are what HEIF writes. */
    private fun itemsIn(bytes: ByteArray, iinf: Box): Map<Long, Item> {
        val version = u(bytes, iinf.body)
        val countSize = if (version == 0) 2 else 4
        val entriesStart = iinf.body + 4 + countSize
        return boxesIn(bytes, entriesStart, iinf.end).filter { it.type == "infe" }.mapNotNull { infe ->
            val infeVersion = u(bytes, infe.body)
            if (infeVersion < 2) return@mapNotNull null
            var at = infe.body + 4
            val id = if (infeVersion == 2) u16(bytes, at).toLong().also { at += 2 } else u32(bytes, at).also { at += 4 }
            at += 2 // item_protection_index
            val type = bytes.copyOfRange(at, at + 4).decodeToString()
            at += 4
            val contentType = if (type == "mime") {
                at = skipString(bytes, at, infe.end) // item_name
                val end = indexOfZero(bytes, at, infe.end)
                bytes.copyOfRange(at, end).decodeToString()
            } else {
                null
            }
            id to Item(type, contentType)
        }.toMap()
    }

    private class Extent(val method: Int, val dataReference: Int, val offset: Long, val length: Long)

    /** `iloc`'s extents, by item id, with the base offset folded into each. */
    private fun locationsIn(bytes: ByteArray, iloc: Box): Map<Long, List<Extent>> {
        val version = u(bytes, iloc.body)
        var at = iloc.body + 4
        val offsetSize = u(bytes, at) shr 4
        val lengthSize = u(bytes, at) and 15
        val baseOffsetSize = u(bytes, at + 1) shr 4
        val indexSize = if (version == 1 || version == 2) u(bytes, at + 1) and 15 else 0
        at += 2
        fun read(size: Int): Long {
            var value = 0L
            repeat(size) { value = (value shl 8) or u(bytes, at + it).toLong() }
            at += size
            return value
        }
        val count = if (version < 2) read(2) else read(4)
        val locations = mutableMapOf<Long, List<Extent>>()
        repeat(count.toInt()) {
            val id = if (version < 2) read(2) else read(4)
            val method = if (version == 1 || version == 2) (read(2) and 15).toInt() else 0
            // Zero is this file; anything else is an entry in `dref`, another file entirely.
            val dataReference = read(2).toInt()
            val base = read(baseOffsetSize)
            val extents = read(2)
            locations[id] = List(extents.toInt()) {
                if (indexSize > 0) read(indexSize)
                Extent(method, dataReference, base + read(offsetSize), read(lengthSize))
            }
            require(at <= iloc.end) { "iloc runs past its box" }
        }
        return locations
    }

    /**
     * An Exif item, [length] bytes, that says nothing: the four-byte offset to its TIFF header,
     * then a header and an IFD with no entries, then zeros to the length.
     */
    private fun emptyExifItem(length: Int): ByteArray {
        val empty = byteArrayOf(
            0, 0, 0, 0, // the TIFF header follows at once
            0x4D, 0x4D, 0x00, 0x2A, 0x00, 0x00, 0x00, 0x08, // "MM", 42, IFD0 at 8
            0x00, 0x00, // no entries
            0x00, 0x00, 0x00, 0x00, // no next IFD
        )
        return if (length >= empty.size) empty + ByteArray(length - empty.size) else ByteArray(length)
    }

    private fun indexOfZero(bytes: ByteArray, from: Int, end: Int): Int {
        var at = from
        while (at < end && bytes[at] != 0.toByte()) at++
        return at
    }

    private fun skipString(bytes: ByteArray, from: Int, end: Int): Int = (indexOfZero(bytes, from, end) + 1).coerceAtMost(end)

    private fun u16(bytes: ByteArray, at: Int) = (u(bytes, at) shl 8) or u(bytes, at + 1)

    private fun u32(bytes: ByteArray, at: Int): Long =
        (u(bytes, at).toLong() shl 24) or (u(bytes, at + 1).toLong() shl 16) or (u(bytes, at + 2).toLong() shl 8) or u(bytes, at + 3).toLong()

    private fun u(bytes: ByteArray, index: Int) = bytes[index].toInt() and 0xff
}
