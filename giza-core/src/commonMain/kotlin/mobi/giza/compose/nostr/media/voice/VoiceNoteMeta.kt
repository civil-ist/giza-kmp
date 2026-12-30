package mobi.giza.compose.nostr.media.voice

import kotlin.math.max

/**
 * What a voice message says about its recording, so a receiver can draw it before the file
 * arrives. docs/voice-messages.md, D2.
 *
 * The fields are NIP-A0's: `duration` in whole seconds, rounded up, and `waveform`, loudness in
 * equal slices as integers from 0 to 100, separated by spaces. In a Marmot room they are appended
 * to the encrypted-media-v2 `imeta` tag, after the fields marmot-kmp writes; its parser ignores
 * fields it does not know. In a NIP-17 room they are two tags of the kind-15 file message.
 *
 * Both are the sender's to choose and only change how its own message looks, so a receiver checks
 * no more than their shape: anything out of bounds is dropped, and the player computes the
 * waveform from the decoded audio instead.
 */
data class VoiceNoteMeta(val durationSeconds: Int, val waveform: List<Int>) {

    init {
        require(durationSeconds in 1..MAX_DURATION_SECONDS) { "duration out of range: $durationSeconds" }
        require(waveform.size in 1..MAX_WAVEFORM_VALUES) { "waveform has ${waveform.size} values" }
        require(waveform.all { it in 0..MAX_AMPLITUDE }) { "waveform value out of range" }
    }

    /** The two `imeta` fields, `"duration 12"` and `"waveform 0 4 …"`. */
    fun imetaFields(): List<String> = listOf(
        "$DURATION $durationSeconds",
        "$WAVEFORM ${waveform.joinToString(" ")}",
    )

    /** [imeta], a tag marmot-kmp wrote, with the two fields added at its end. */
    fun appendTo(imeta: Array<String>): Array<String> = imeta + imetaFields()

    /** The two tags of a kind-15 file message. */
    fun fileMessageTags(): List<Array<String>> = listOf(
        arrayOf(DURATION, durationSeconds.toString()),
        arrayOf(WAVEFORM, waveform.joinToString(" ")),
    )

    companion object {
        const val DURATION = "duration"
        const val WAVEFORM = "waveform"

        /** The longest recording Giza makes (D4), fifteen minutes. */
        const val MAX_RECORDING_SECONDS = 15 * 60

        /**
         * The longest duration a receiver believes: an hour. Another client may record longer
         * than Giza does; past this the field is dropped as implausible.
         */
        const val MAX_DURATION_SECONDS = 60 * 60

        /** How many slices Giza sends. */
        const val WAVEFORM_SLICES = 64

        /** The most values a receiver accepts. */
        const val MAX_WAVEFORM_VALUES = 100

        const val MAX_AMPLITUDE = 100

        /** The canonical media type and fixed filename of a recording (D3). */
        const val MEDIA_TYPE = "audio/ogg"
        const val FILENAME = "voice-message.ogg"

        /** [seconds] as `m:ss`, the way a clock reads it in every language the app has. */
        fun clock(seconds: Int): String = (seconds / 60).toString() + ":" + (seconds % 60).toString().padStart(2, '0')

        /** A recording [durationMillis] long, with its [waveform], as the sender describes it. */
        fun of(durationMillis: Long, waveform: List<Int>): VoiceNoteMeta =
            VoiceNoteMeta(max(1L, (durationMillis + 999) / 1000).toInt().coerceAtMost(MAX_DURATION_SECONDS), waveform)

        /**
         * The fields of an encrypted-media-v2 `imeta` tag, or null when either is missing or out
         * of bounds. marmot-kmp refuses a tag that repeats a field, so a repeat is not looked for.
         */
        fun fromImeta(tag: Array<String>): VoiceNoteMeta? {
            if (tag.isEmpty() || tag[0] != "imeta") return null
            var duration: String? = null
            var waveform: String? = null
            for (i in 1 until tag.size) {
                val field = tag[i]
                // The first of each, as for kind-15 tags, so both paths read a message the same way.
                when (field.substringBefore(' ')) {
                    DURATION -> if (duration == null) duration = field.substringAfter(' ', "")
                    WAVEFORM -> if (waveform == null) waveform = field.substringAfter(' ', "")
                }
            }
            return parse(duration, waveform)
        }

        /** The tags of a kind-15 file message, or null as [fromImeta]. */
        fun fromFileMessageTags(tags: Array<Array<String>>): VoiceNoteMeta? {
            fun tag(name: String) = tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)
            return parse(tag(DURATION), tag(WAVEFORM))
        }

        /** The two values as written on the wire, or as `ChatAttachment` keeps them; null as [fromImeta]. */
        fun parse(duration: String?, waveform: String?): VoiceNoteMeta? {
            if (duration == null || waveform == null) return null
            if (duration.length > 8 || waveform.length > MAX_WAVEFORM_VALUES * 4) return null
            val seconds = duration.trim().toIntOrNull()?.takeIf { it in 1..MAX_DURATION_SECONDS } ?: return null
            val values = waveform.trim().split(' ').filter { it.isNotEmpty() }
            if (values.isEmpty() || values.size > MAX_WAVEFORM_VALUES) return null
            val amplitudes = values.map { value ->
                value.toIntOrNull()
                    // NIP-A0 allows any number; a fraction from another client is rounded.
                    ?: value.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { kotlin.math.round(it).toInt() }
                    ?: return null
            }
            if (amplitudes.any { it !in 0..MAX_AMPLITUDE }) return null
            return VoiceNoteMeta(seconds, amplitudes)
        }
    }
}
