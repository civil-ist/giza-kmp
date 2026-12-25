package mobi.giza.compose.bunker

/**
 * Strips or escapes control characters, Unicode bidirectional formatting overrides, and
 * default-ignorable invisibles (across both BMP and supplementary UTF-16 planes) from
 * attacker-controlled text supplied by external NIP-46 clients before it reaches
 * approval summaries, logs, or UI status strings.
 *
 * Adapted from Regent's `sanitize.rs` hardening rules (Unlicense):
 * - C0/C1 control chars (`\n`, `\r`, `\t`, ANSI escapes, etc.) can forge extra lines
 *   in approval prompts or escape terminal output.
 * - Unicode bidi overrides and default-ignorable characters (`U+202E`, `U+2060`, `U+E0061`)
 *   can visually reorder or spoof a Git repo name, NIP-98 URL, or badge label.
 */
object BunkerSanitizer {
    /** Removes unsafe control, bidi, and default-ignorable codepoints, then trims. */
    fun clean(value: String): String = buildString(value.length) {
        forEachCodePoint(value) { ch, low, cp ->
            if (!isUnsafeCodePoint(cp)) {
                append(ch)
                if (low != null) append(low)
            }
        }
    }.trim()

    /** Applies [clean], then caps the result to at most [maxChars] without splitting a surrogate pair. */
    fun cleanBound(value: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        val cleaned = clean(value)
        return truncatePreservingSurrogates(cleaned, maxChars)
    }

    /** Applies [cleanBound] to a nullable string, returning `null` if blank after cleaning. */
    fun cleanOpt(value: String?, maxChars: Int): String? =
        value?.let { cleanBound(it, maxChars) }?.takeIf { it.isNotEmpty() }

    /** True if [value] contains any unsafe control, bidi, default-ignorable codepoint, or lone surrogate. */
    fun hasControlOrBidi(value: String): Boolean {
        var found = false
        forEachCodePoint(value) { _, _, cp ->
            if (isUnsafeCodePoint(cp)) {
                found = true
            }
        }
        return found
    }

    /**
     * Injectively escapes backslashes and all unsafe control, bidi, and default-ignorable
     * codepoints across both BMP (`\uXXXX`) and supplementary planes (`\u{XXXXX}`) instead of
     * silently dropping them, so visually distinct strings can never collide.
     */
    fun escapeControlOrBidi(
        value: String,
        maxChars: Int = Int.MAX_VALUE,
        appendEllipsisOnTruncate: Boolean = false,
    ): String {
        if (maxChars <= 0) return ""
        val escaped = buildString(value.length) {
            forEachCodePoint(value) { ch, low, cp ->
                when {
                    cp == '\\'.code -> append("\\\\")
                    isUnsafeCodePoint(cp) -> appendCodePointEscape(cp)
                    else -> {
                        append(ch)
                        if (low != null) append(low)
                    }
                }
            }
        }
        return truncateEscaped(escaped, maxChars, appendEllipsisOnTruncate)
    }

    /** True if [ch] is whitespace or a Unicode space separator (`Zs`) that can visually spoof edges. */
    fun isEdgeSpace(ch: Char): Boolean =
        ch.isWhitespace() || ch.category == CharCategory.SPACE_SEPARATOR

    /**
     * Injectively escapes backslashes, unsafe control/bidi/default-ignorable codepoints (BMP and
     * supplementary planes), AND any leading or trailing whitespace/space-separator characters
     * into visible markers (`\\`, `\uXXXX`, `\u{XXXXX}`) so visually indistinguishable identifiers
     * remain visibly distinct.
     */
    fun escapeIdentifier(value: String, maxChars: Int = Int.MAX_VALUE): String {
        if (maxChars <= 0) return ""
        var firstNonWs = 0
        while (firstNonWs < value.length && isEdgeSpace(value[firstNonWs])) firstNonWs++
        var lastNonWs = value.length - 1
        while (lastNonWs >= firstNonWs && isEdgeSpace(value[lastNonWs])) lastNonWs--

        val escaped = buildString(value.length) {
            var i = 0
            while (i < value.length) {
                val ch = value[i]
                val hasPair = ch.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate()
                val low = if (hasPair) value[i + 1] else null
                val cp = if (low != null) {
                    0x10000 + ((ch.code - 0xD800) shl 10) + (low.code - 0xDC00)
                } else {
                    ch.code
                }
                val isEdgeWhitespace = (i < firstNonWs || i > lastNonWs) && low == null && isEdgeSpace(ch)
                when {
                    cp == '\\'.code -> append("\\\\")
                    isUnsafeCodePoint(cp) || isEdgeWhitespace -> appendCodePointEscape(cp)
                    else -> {
                        append(ch)
                        if (low != null) append(low)
                    }
                }
                i += if (low != null) 2 else 1
            }
        }
        return truncateEscaped(escaped, maxChars, appendEllipsisOnTruncate = maxChars < Int.MAX_VALUE)
    }

    private inline fun forEachCodePoint(
        value: String,
        action: (first: Char, lowSurrogate: Char?, codePoint: Int) -> Unit,
    ) {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate()) {
                val low = value[i + 1]
                val cp = 0x10000 + ((ch.code - 0xD800) shl 10) + (low.code - 0xDC00)
                action(ch, low, cp)
                i += 2
            } else {
                action(ch, null, ch.code)
                i += 1
            }
        }
    }

    private fun StringBuilder.appendCodePointEscape(cp: Int) {
        val hex = cp.toString(16).uppercase()
        if (cp <= 0xFFFF) {
            append("\\u").append(hex.padStart(4, '0'))
        } else {
            append("\\u{").append(hex).append('}')
        }
    }

    private fun truncateEscaped(escaped: String, maxChars: Int, appendEllipsisOnTruncate: Boolean): String {
        if (maxChars == Int.MAX_VALUE || escaped.length <= maxChars) return escaped
        return if (appendEllipsisOnTruncate && maxChars > 1) {
            truncatePreservingSurrogates(escaped, maxChars - 1) + "…"
        } else {
            truncatePreservingSurrogates(escaped, maxChars)
        }
    }

    internal fun truncatePreservingSurrogates(value: String, maxChars: Int): String {
        if (value.length <= maxChars) return value
        var end = maxChars
        if (end > 0 && value[end - 1].isHighSurrogate()) {
            end--
        }
        return value.substring(0, end)
    }

    private fun isUnsafeCodePoint(cp: Int): Boolean {
        if (cp <= 0xFFFF) {
            val ch = cp.toChar()
            if (ch.isSurrogate()) return true
            return isControlOrBidiBmp(ch)
        }
        return cp == 0x110BD ||
            cp == 0x110CD ||
            cp in 0x13430..0x1343F ||
            cp in 0x1BCA0..0x1BCA3 ||
            cp in 0x1D173..0x1D17A ||
            cp in 0xE0000..0xE0FFF
    }

    private fun isControlOrBidiBmp(ch: Char): Boolean {
        val code = ch.code
        val cat = ch.category
        return cat == CharCategory.CONTROL ||
            cat == CharCategory.FORMAT ||
            cat == CharCategory.LINE_SEPARATOR ||
            cat == CharCategory.PARAGRAPH_SEPARATOR ||
            code in 0x0000..0x001F ||
            code in 0x007F..0x009F ||
            code == 0x034F || // Combining grapheme joiner
            code == 0x061C || // Arabic letter mark
            code == 0x115F || // Hangul choseong filler
            code == 0x1160 || // Hangul jungseong filler
            code == 0x17B4 || // Khmer vowel inherent aq
            code == 0x17B5 || // Khmer vowel inherent aa
            code in 0x180B..0x180F || // Mongolian free variation selectors & vowel separator
            code in 0x200B..0x200F || // Zero-width space/joiners & directional marks
            code in 0x2028..0x202E || // Line/paragraph separators & bidi overrides
            code in 0x2060..0x206F || // Word joiner, invisible operators, bidi isolates, deprecated format chars
            code == 0x3164 || // Hangul filler
            code in 0xFE00..0xFE0F || // Variation selectors
            code == 0xFEFF || // Zero-width no-break space / BOM
            code == 0xFFA0 || // Halfwidth Hangul filler
            code in 0xFFF0..0xFFFB // Specials / annotation characters
    }
}
