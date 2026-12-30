package mobi.giza.compose.nostr.media.voice

import com.vitorpamplona.marmot.appComponents.EncryptedMediaReferenceV2
import com.vitorpamplona.marmot.appComponents.EncryptedMediaV2
import com.vitorpamplona.marmot.appComponents.MediaLocatorV2
import mobi.giza.compose.database.model.voiceNote
import mobi.giza.compose.media.audio.Waveform
import mobi.giza.compose.nostr.media.AttachmentRecords
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** docs/voice-messages.md, D2: the two fields a voice message carries, and the waveform. */
class VoiceNoteMetaJvmTest {

    private val meta = VoiceNoteMeta(12, List(64) { it % 101 })

    private fun reference(mediaType: String = VoiceNoteMeta.MEDIA_TYPE, filename: String = VoiceNoteMeta.FILENAME) = EncryptedMediaReferenceV2(
        locators = listOf(MediaLocatorV2("webtorrent-v1", "magnet:?xt=urn:btih:" + "ab".repeat(20))),
        ciphertextSha256 = ByteArray(32) { 1 },
        plaintextSha256 = ByteArray(32) { 2 },
        nonce = ByteArray(EncryptedMediaV2.NONCE_LENGTH) { 3 },
        mediaType = mediaType,
        filename = filename,
    )

    @Test
    fun `marmot-kmp still accepts an imeta with the two extra fields - and the fields read back`() {
        // If a marmot-kmp upgrade starts refusing fields it does not know, every voice message
        // would be dropped as unreadable: this fails first.
        val tag = meta.appendTo(reference().toImetaTag())
        val parsed = assertNotNull(EncryptedMediaV2.parseImetaTagOrNull(tag))
        assertEquals(VoiceNoteMeta.MEDIA_TYPE, parsed.mediaType)
        assertEquals(VoiceNoteMeta.FILENAME, parsed.filename)
        assertEquals(meta, VoiceNoteMeta.fromImeta(tag))
        assertEquals("duration 12", tag[tag.size - 2])
        assertTrue(tag.last().startsWith("waveform 0 1 2 3"))
    }

    @Test
    fun `an imeta without them - as White Noise sends - is an audio file`() {
        assertNull(VoiceNoteMeta.fromImeta(reference().toImetaTag()))
    }

    @Test
    fun `kind-15 tags round trip`() {
        val tags = (listOf(arrayOf("file-type", "audio/ogg")) + meta.fileMessageTags()).toTypedArray()
        assertEquals(meta, VoiceNoteMeta.fromFileMessageTags(tags))
    }

    @Test
    fun `a repeated field reads the same in both forms - the first wins`() {
        val imeta = arrayOf("imeta", "duration 5", "waveform 1 2 3", "duration 9", "waveform 7 7 7")
        val kind15 = arrayOf(arrayOf("duration", "5"), arrayOf("waveform", "1 2 3"), arrayOf("duration", "9"), arrayOf("waveform", "7 7 7"))
        assertEquals(VoiceNoteMeta(5, listOf(1, 2, 3)), VoiceNoteMeta.fromImeta(imeta))
        assertEquals(VoiceNoteMeta.fromImeta(imeta), VoiceNoteMeta.fromFileMessageTags(kind15))
    }

    @Test
    fun `the fields on a file that is not audio are not kept - it is not a voice message`() {
        val sentAt = kotlin.time.Instant.fromEpochSeconds(1_800_000_000)
        val photo = meta.appendTo(reference(mediaType = "image/jpeg", filename = "photo.jpg").toImetaTag())
        val fromGroup = AttachmentRecords.fromGroupMessage("e".repeat(64), "c".repeat(64), arrayOf(photo), epoch = 7, sentAt = sentAt).single()
        assertNull(fromGroup.durationSeconds)
        assertNull(fromGroup.waveform)
        val voice = AttachmentRecords.fromGroupMessage("e".repeat(64), "c".repeat(64), arrayOf(meta.appendTo(reference().toImetaTag())), epoch = 7, sentAt = sentAt).single()
        assertEquals(meta, voice.voiceNote)

        fun fileMessage(type: String) = AttachmentRecords.fromFileMessage(
            "f".repeat(64), "c".repeat(64), "https://blossom.example/" + "a".repeat(64),
            (listOf(
                arrayOf("file-type", type), arrayOf("x", "a".repeat(64)), arrayOf("ox", "b".repeat(64)),
                arrayOf("decryption-nonce", "00"), arrayOf("decryption-key", "00"), arrayOf("encryption-algorithm", "aes-gcm"),
            ) + meta.fileMessageTags()).toTypedArray(),
            sentAt,
        )
        assertNull(assertNotNull(fileMessage("image/png")).voiceNote)
        assertEquals(meta, assertNotNull(fileMessage("audio/ogg")).voiceNote)
    }

    @Test
    fun `out-of-bounds values are dropped - not trusted`() {
        assertNull(VoiceNoteMeta.parse("0", "1 2 3"))
        assertNull(VoiceNoteMeta.parse("3601", "1 2 3"))
        assertNull(VoiceNoteMeta.parse("-4", "1 2 3"))
        assertNull(VoiceNoteMeta.parse("12", "1 2 101"))
        assertNull(VoiceNoteMeta.parse("12", "1 -2 3"))
        assertNull(VoiceNoteMeta.parse("12", ""))
        assertNull(VoiceNoteMeta.parse("12", List(101) { "1" }.joinToString(" ")))
        assertNull(VoiceNoteMeta.parse("12", "1 two 3"))
        assertNull(VoiceNoteMeta.parse("12", "NaN 1"))
        assertNull(VoiceNoteMeta.parse("12", null))
        assertNull(VoiceNoteMeta.parse("99999999999", "1"))
        assertEquals(VoiceNoteMeta(3600, List(100) { 100 }), VoiceNoteMeta.parse("3600", List(100) { "100" }.joinToString(" ")))
        assertEquals(VoiceNoteMeta(2, listOf(13, 50)), VoiceNoteMeta.parse("2", "12.6 50.0"))
    }

    @Test
    fun `duration is whole seconds rounded up - and never zero`() {
        assertEquals(1, VoiceNoteMeta.of(1, listOf(0)).durationSeconds)
        assertEquals(1, VoiceNoteMeta.of(1000, listOf(0)).durationSeconds)
        assertEquals(2, VoiceNoteMeta.of(1001, listOf(0)).durationSeconds)
    }

    @Test
    fun `silence is flat - and the loudest slice of speech is 100`() {
        assertEquals(List(64) { 0 }, Waveform.fromPcm(ShortArray(48_000), 64))
        assertEquals(List(64) { 0 }, Waveform.fromPeaks(emptyList(), 64))

        // A tone that grows louder across the recording.
        val pcm = ShortArray(48_000 * 3) { i -> (sin(2 * PI * 440 * i / 48_000) * 20_000 * i / (48_000 * 3)).toInt().toShort() }
        val wave = Waveform.fromPcm(pcm, 64)
        assertEquals(64, wave.size)
        assertEquals(100, wave.max())
        assertTrue(wave.first() < wave.last())
        assertTrue(wave.zipWithNext().all { (a, b) -> b >= a - 1 }, "a growing tone draws a rising waveform: $wave")
    }

    @Test
    fun `fewer frames than slices still fills every slice`() {
        assertContentEquals(listOf(100, 100, 100, 71, 71, 71).toIntArray(), Waveform.fromPeaks(listOf(1f, 0.5f), 6).toIntArray())
    }
}
