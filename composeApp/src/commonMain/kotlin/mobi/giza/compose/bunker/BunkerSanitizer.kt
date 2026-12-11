package mobi.giza.compose.bunker

/**
 * Strips control characters and Unicode bidirectional formatting overrides from
 * attacker-controlled text supplied by external NIP-46 clients before it reaches
 * approval summaries, logs, or UI status strings.
 *
 * Adapted from Regent's `sanitize.rs` hardening rules (Unlicense):
 * - C0/C1 control chars (`\n`, `\r`, `\t`, ANSI escapes, etc.) can forge extra lines
 *   in approval prompts or escape terminal output.
 * - Unicode bidi overrides (`U+202E`, isolates, marks) can visually reorder a Git repo
 *   name, NIP-98 URL, or badge label to impersonate something else.
 */
object BunkerSanitizer {
    /** Removes C0/C1 control characters and Unicode bidi/directional markers, then trims. */
    fun clean(value: String): String = buildString(value.length) {
        for (ch in value) {
            if (!isControlOrBidi(ch)) {
                append(ch)
            }
        }
    }.trim()

    /** Applies [clean], then caps the result to at most [maxChars] characters. */
    fun cleanBound(value: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        val cleaned = clean(value)
        return if (cleaned.length <= maxChars) cleaned else cleaned.take(maxChars)
    }

    /** Applies [cleanBound] to a nullable string, returning `null` if blank after cleaning. */
    fun cleanOpt(value: String?, maxChars: Int): String? =
        value?.let { cleanBound(it, maxChars) }?.takeIf { it.isNotEmpty() }

    private fun isControlOrBidi(ch: Char): Boolean {
        val code = ch.code
        return code in 0x0000..0x001F ||
            code in 0x007F..0x009F ||
            code == 0x061C || // Arabic letter mark
            code == 0x200E || // Left-to-right mark
            code == 0x200F || // Right-to-left mark
            code in 0x202A..0x202E || // Bidi embeddings / overrides / pop
            code in 0x2066..0x2069 // Bidi isolates
    }
}
