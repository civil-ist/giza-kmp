package mobi.giza.compose.nostr.media

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A HEIC photo's Exif and XMP, cleared before it is sent, as a JPEG's and a PNG's are. They are
 * items of the file, found through `iinf` and `iloc`, and overwritten where they lie so that no
 * offset in the file moves. docs/p2p-media-webtorrent.md, Phase 5's sanitizer.
 */
class HeifMetadataTest {

    private val image = ByteArray(300) { (it * 37 + 11).toByte() }
    private val exif = byteArrayOf(0, 0, 0, 6) + "Exif\u0000\u0000MM\u0000*\u0000\u0000\u0000\u0008 iPhone 11 2020:06:27 17:30:31 GPS 37.7749 N".encodeToByteArray()
    private val xmp = "<?xpacket begin=\"\"?><x:xmpmeta><rdf:RDF><rdf:Description xmp:CreateDate=\"2020-06-27T17:30:31\"/></rdf:RDF></x:xmpmeta>".encodeToByteArray()

    private fun box(type: String, body: ByteArray) = u32(8 + body.size) + type.encodeToByteArray() + body
    private fun fullBox(type: String, version: Int, body: ByteArray) = box(type, byteArrayOf(version.toByte(), 0, 0, 0) + body)
    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

    private fun infe(id: Int, type: String, contentType: String? = null) = fullBox(
        "infe", 2,
        u16(id) + u16(0) + type.encodeToByteArray() + byteArrayOf(0) + (contentType?.let { it.encodeToByteArray() + byteArrayOf(0) } ?: byteArrayOf()),
    )

    /** Where a test file put each part: the image, the Exif and the XMP. */
    class Built(val bytes: ByteArray, val image: IntRange, val exif: IntRange, val xmp: IntRange)

    /**
     * A HEIC file with an image, an Exif item and an XMP item. `iloc` version 0 puts every item in
     * `mdat`; version 1, with [exifInIdat], puts the Exif in `idat` by construction method 1.
     */
    private fun heic(
        ilocVersion: Int,
        exifInIdat: Boolean = false,
        exifDataReference: Int = 0,
        exifOverImage: Boolean = false,
        exifOverHeader: Boolean = false,
        imageMethod: Int = 0,
    ): Built {
        val ftyp = box("ftyp", "heic".encodeToByteArray() + u32(0) + "mif1heic".encodeToByteArray())
        val hdlr = fullBox("hdlr", 0, u32(0) + "pict".encodeToByteArray() + ByteArray(12) + byteArrayOf(0))
        val iinf = fullBox("iinf", 0, u16(3) + infe(1, "hvc1") + infe(2, "Exif") + infe(3, "mime", "application/rdf+xml"))
        val idat = if (exifInIdat) box("idat", exif) else byteArrayOf()

        fun iloc(mdatBody: Int): ByteArray {
            // offset_size 4, length_size 4, base_offset_size 0, index_size 0
            val entries = mutableListOf<ByteArray>()
            fun entry(id: Int, method: Int, offset: Int, length: Int, dataReference: Int = 0) =
                u16(id) + (if (ilocVersion == 1) u16(method) else byteArrayOf()) + u16(dataReference) + u16(1) + u32(offset) + u32(length)
            // Method 2 would take the image from another item's bytes; its offset is then into that item.
            entries += if (imageMethod == 2) entry(1, 2, 0, exif.size) else entry(1, 0, mdatBody, image.size)
            entries += when {
                exifInIdat -> entry(2, 1, 0, exif.size)
                // Offsets into another file, which here happen to land on the image.
                exifDataReference != 0 -> entry(2, 0, mdatBody, exif.size, exifDataReference)
                exifOverImage -> entry(2, 0, mdatBody + 10, exif.size)
                exifOverHeader -> entry(2, 0, 0, exif.size)
                else -> entry(2, 0, mdatBody + image.size, exif.size)
            }
            entries += entry(3, 0, mdatBody + image.size + (if (exifInIdat) 0 else exif.size), xmp.size)
            return fullBox("iloc", ilocVersion, byteArrayOf(0x44, 0x00) + u16(3) + entries.reduce { a, b -> a + b })
        }

        val placeholder = fullBox("meta", 0, hdlr + iinf + iloc(0) + idat)
        val mdatBody = ftyp.size + placeholder.size + 8
        val meta = fullBox("meta", 0, hdlr + iinf + iloc(mdatBody) + idat)
        val mdatPayload = image + (if (exifInIdat) byteArrayOf() else exif) + xmp
        val bytes = ftyp + meta + box("mdat", mdatPayload)

        val idatBody = ftyp.size + 12 + hdlr.size + iinf.size + iloc(mdatBody).size + 8
        val exifAt = if (exifInIdat) idatBody else mdatBody + image.size
        val xmpAt = mdatBody + image.size + (if (exifInIdat) 0 else exif.size)
        return Built(bytes, mdatBody until mdatBody + image.size, exifAt until exifAt + exif.size, xmpAt until xmpAt + xmp.size)
    }

    private fun assertCleared(built: Built) {
        val clean = MediaSanitizer.stripMetadata(built.bytes, "image/heic")

        assertEquals(built.bytes.size, clean.size, "the file changed length, and every offset in it with it")
        assertContentEquals(built.bytes.sliceArray(built.image), clean.sliceArray(built.image), "the image was touched")
        built.bytes.indices.filter { it !in built.exif && it !in built.xmp }.forEach { at ->
            assertEquals(built.bytes[at], clean[at], "byte $at outside the metadata changed")
        }
        val exifAfter = clean.sliceArray(built.exif)
        assertContentEquals(byteArrayOf(0, 0, 0, 0, 0x4D, 0x4D, 0, 0x2A, 0, 0, 0, 8, 0, 0, 0, 0, 0, 0), exifAfter.copyOf(18), "not an Exif with no fields")
        assertTrue(exifAfter.drop(18).all { it == 0.toByte() })
        assertTrue(clean.sliceArray(built.xmp).all { it == ' '.code.toByte() }, "the XMP is still there")
        val text = clean.decodeToString(throwOnInvalidSequence = false)
        listOf("iPhone", "2020", "GPS", "CreateDate").forEach { assertFalse(it in text, "$it survived") }
    }

    @Test
    fun `items in mdat are cleared where they lie`() = assertCleared(heic(ilocVersion = 0))

    @Test
    fun `an Exif in idat - found by construction method - is cleared too`() = assertCleared(heic(ilocVersion = 1, exifInIdat = true))

    @Test
    fun `AVIF is the same container - and is cleared the same way`() {
        val built = heic(ilocVersion = 0)
        assertFalse("iPhone" in MediaSanitizer.stripMetadata(built.bytes, "image/avif").decodeToString(throwOnInvalidSequence = false))
    }

    @Test
    fun `a file with no metadata items - or that does not parse - goes as it is`() {
        val ftyp = box("ftyp", "heic".encodeToByteArray() + u32(0))
        val meta = fullBox("meta", 0, fullBox("iinf", 0, u16(1) + infe(1, "hvc1")) + fullBox("iloc", 0, byteArrayOf(0x44, 0x00) + u16(0)))
        val plain = ftyp + meta + box("mdat", image)
        assertContentEquals(plain, MediaSanitizer.stripMetadata(plain, "image/heic"))

        val broken = heic(ilocVersion = 0).bytes.copyOf(60)
        assertContentEquals(broken, MediaSanitizer.stripMetadata(broken, "image/heic"))
        assertContentEquals(image, MediaSanitizer.stripMetadata(image, "image/heic"))
    }

    @Test
    fun `an Exif item in another file is not followed into this one - the image is left whole`() {
        val built = heic(ilocVersion = 0, exifDataReference = 1)
        val clean = MediaSanitizer.stripMetadata(built.bytes, "image/heic")
        assertContentEquals(built.bytes.sliceArray(built.image), clean.sliceArray(built.image), "an external item's offsets were taken as this file's")
    }

    @Test
    fun `an Exif item whose bytes overlap the image is not overwritten`() {
        val built = heic(ilocVersion = 0, exifOverImage = true)
        val clean = MediaSanitizer.stripMetadata(built.bytes, "image/heic")
        assertContentEquals(built.bytes.sliceArray(built.image), clean.sliceArray(built.image), "the image was overwritten")
    }

    @Test
    fun `an Exif item that points outside mdat - into the file's own boxes - is not overwritten`() {
        val built = heic(ilocVersion = 0, exifOverHeader = true)
        assertContentEquals(built.bytes, MediaSanitizer.stripMetadata(built.bytes, "image/heic"))
    }

    @Test
    fun `a file with an item built from other items' bytes is left as it is`() {
        val built = heic(ilocVersion = 1, imageMethod = 2)
        assertContentEquals(built.bytes, MediaSanitizer.stripMetadata(built.bytes, "image/heic"))
    }
}
