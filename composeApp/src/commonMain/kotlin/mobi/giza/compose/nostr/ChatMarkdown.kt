package mobi.giza.compose.nostr

/**
 * Pure-Kotlin, linear-time, dependency-free Markdown parser tailored for Giza chat messages
 * and AI agent replies (PR reviews, code snippets, bullet lists, inline code pills, links).
 *
 * Security & fidelity invariants:
 * - Standalone JSON objects (e.g. signed Nostr events) are preserved verbatim as a `json`
 *   code block so payloads are never altered.
 * - Inline links only accept `http://` and `https://` schemes (never `javascript:`, `file:`,
 *   or `data:`).
 * - Underscore emphasis requires non-alphanumeric boundaries so `snake_case_identifiers` stay
 *   plain text.
 * - Strict nesting depth cap prevents adversarial backtracking or stack overflow.
 */
object ChatMarkdown {
    private const val MAX_INLINE_DEPTH = 4
    private const val MAX_HEADING_LEVEL = 4

    sealed interface Block {
        data class Heading(val level: Int, val inlines: List<Inline>) : Block
        data class Paragraph(val inlines: List<Inline>) : Block
        data class BulletList(val items: List<List<Inline>>) : Block
        data class OrderedList(val items: List<OrderedItem>) : Block
        data class CodeBlock(val language: String?, val code: String) : Block
        data class BlockQuote(val inlines: List<Inline>) : Block
        data object HorizontalRule : Block
    }

    data class OrderedItem(val number: Int, val inlines: List<Inline>)

    sealed interface Inline {
        data class Text(val text: String) : Inline
        data class Bold(val children: List<Inline>) : Inline
        data class Italic(val children: List<Inline>) : Inline
        data class Strikethrough(val children: List<Inline>) : Inline
        data class Code(val code: String) : Inline
        data class Link(val label: String, val url: String) : Inline
    }

    private val HEADING_RE = Regex("^(#{1,6})\\s+(.+)$")
    private val BULLET_RE = Regex("^\\s*[-*•]\\s+(.+)$")
    private val ORDERED_RE = Regex("^\\s*(\\d{1,4})[.)]\\s+(.+)$")
    private val HR_RE = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")
    private val FENCE_RE = Regex("^\\s*```([A-Za-z0-9_+.#-]*)\\s*$")
    private val QUOTE_RE = Regex("^\\s*>\\s?(.*)$")

    /**
     * Quick check for whether [content] contains block-level markdown (fenced code, headings,
     * lists, or blockquotes) that benefits from wider horizontal layout.
     */
    fun hasRichBlockFormatting(content: String): Boolean {
        if (content.contains("```")) return true
        for (line in content.lineSequence()) {
            val trimmed = line.trimStart()
            if (trimmed.startsWith("# ") ||
                trimmed.startsWith("## ") ||
                trimmed.startsWith("### ") ||
                trimmed.startsWith("- ") ||
                trimmed.startsWith("* ") ||
                trimmed.startsWith("> ") ||
                ORDERED_RE.matches(line)
            ) {
                return true
            }
        }
        return false
    }

    fun parse(content: String): List<Block> {
        if (content.isEmpty()) return emptyList()
        if (ChatMentions.isStandaloneJsonObject(content)) {
            return listOf(Block.CodeBlock(language = "json", code = content.trim()))
        }

        val lines = content.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blocks = ArrayList<Block>()
        var i = 0

        while (i < lines.size) {
            val line = lines[i]

            if (line.isBlank()) {
                i += 1
                continue
            }

            // 1. Fenced code block
            val fenceMatch = FENCE_RE.matchEntire(line)
            if (fenceMatch != null) {
                val lang = fenceMatch.groupValues[1].trim().ifEmpty { null }
                val codeLines = ArrayList<String>()
                i += 1
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    codeLines += lines[i]
                    i += 1
                }
                if (i < lines.size && lines[i].trim().startsWith("```")) {
                    i += 1
                }
                blocks += Block.CodeBlock(language = lang, code = codeLines.joinToString("\n"))
                continue
            }

            // 2. Horizontal rule
            if (HR_RE.matches(line)) {
                blocks += Block.HorizontalRule
                i += 1
                continue
            }

            // 3. Heading
            val headingMatch = HEADING_RE.matchEntire(line.trimStart())
            if (headingMatch != null) {
                val level = headingMatch.groupValues[1].length.coerceIn(1, MAX_HEADING_LEVEL)
                val text = headingMatch.groupValues[2].trim().trimEnd('#').trimEnd()
                blocks += Block.Heading(level = level, inlines = parseInlines(text))
                i += 1
                continue
            }

            // 4. Blockquote (contiguous `>` lines)
            if (QUOTE_RE.matches(line)) {
                val quoteLines = ArrayList<String>()
                while (i < lines.size) {
                    val qm = QUOTE_RE.matchEntire(lines[i]) ?: break
                    quoteLines += qm.groupValues[1]
                    i += 1
                }
                blocks += Block.BlockQuote(inlines = parseInlines(quoteLines.joinToString("\n")))
                continue
            }

            // 5. Bullet list (contiguous bullet items with optional indented continuation lines)
            if (BULLET_RE.matches(line)) {
                val items = ArrayList<List<Inline>>()
                while (i < lines.size) {
                    val bm = BULLET_RE.matchEntire(lines[i]) ?: break
                    val itemText = StringBuilder(bm.groupValues[1])
                    i += 1
                    while (
                        i < lines.size &&
                        lines[i].isNotBlank() &&
                        (lines[i].startsWith("  ") || lines[i].startsWith("\t")) &&
                        !BULLET_RE.matches(lines[i]) &&
                        !ORDERED_RE.matches(lines[i]) &&
                        !FENCE_RE.matches(lines[i])
                    ) {
                        itemText.append(' ').append(lines[i].trim())
                        i += 1
                    }
                    items += parseInlines(itemText.toString())
                }
                blocks += Block.BulletList(items)
                continue
            }

            // 6. Ordered list
            if (ORDERED_RE.matches(line)) {
                val items = ArrayList<OrderedItem>()
                while (i < lines.size) {
                    val om = ORDERED_RE.matchEntire(lines[i]) ?: break
                    val num = om.groupValues[1].toIntOrNull() ?: (items.size + 1)
                    val itemText = StringBuilder(om.groupValues[2])
                    i += 1
                    while (
                        i < lines.size &&
                        lines[i].isNotBlank() &&
                        (lines[i].startsWith("  ") || lines[i].startsWith("\t")) &&
                        !ORDERED_RE.matches(lines[i]) &&
                        !BULLET_RE.matches(lines[i]) &&
                        !FENCE_RE.matches(lines[i])
                    ) {
                        itemText.append(' ').append(lines[i].trim())
                        i += 1
                    }
                    items += OrderedItem(number = num, inlines = parseInlines(itemText.toString()))
                }
                blocks += Block.OrderedList(items)
                continue
            }

            // 7. Paragraph (consume lines until blank line or next block opener)
            val paraLines = ArrayList<String>()
            while (i < lines.size) {
                val cur = lines[i]
                if (cur.isBlank()) break
                if (paraLines.isNotEmpty() && isBlockOpener(cur)) break
                paraLines += cur
                i += 1
            }
            blocks += Block.Paragraph(inlines = parseInlines(paraLines.joinToString("\n")))
        }

        return blocks
    }

    private fun isBlockOpener(line: String): Boolean =
        FENCE_RE.matches(line) ||
            HR_RE.matches(line) ||
            HEADING_RE.matches(line.trimStart()) ||
            QUOTE_RE.matches(line) ||
            BULLET_RE.matches(line) ||
            ORDERED_RE.matches(line)

    internal fun parseInlines(text: String, depth: Int = 0): List<Inline> {
        if (text.isEmpty()) return emptyList()
        if (depth >= MAX_INLINE_DEPTH) return listOf(Inline.Text(text))

        val out = ArrayList<Inline>()
        val buf = StringBuilder()

        fun flushBuf() {
            if (buf.isNotEmpty()) {
                out += Inline.Text(buf.toString())
                buf.clear()
            }
        }

        var i = 0
        val n = text.length
        while (i < n) {
            val ch = text[i]

            // 1. Inline code: `...` (no nested markdown inside)
            if (ch == '`') {
                val close = text.indexOf('`', i + 1)
                if (close > i + 1) {
                    val code = text.substring(i + 1, close)
                    if (!code.contains('\n')) {
                        flushBuf()
                        out += Inline.Code(code)
                        i = close + 1
                        continue
                    }
                }
            }

            // 2. Markdown link: [label](https://...)
            if (ch == '[') {
                val closeBracket = text.indexOf(']', i + 1)
                if (closeBracket > i + 1 && closeBracket + 1 < n && text[closeBracket + 1] == '(') {
                    val closeParen = text.indexOf(')', closeBracket + 2)
                    if (closeParen > closeBracket + 2) {
                        val label = text.substring(i + 1, closeBracket)
                        val url = text.substring(closeBracket + 2, closeParen).trim()
                        if (isSafeHttpUrl(url)) {
                            flushBuf()
                            out += Inline.Link(label = label, url = url)
                            i = closeParen + 1
                            continue
                        }
                    }
                }
            }

            // 3. Bold: **...** or __...__
            if ((ch == '*' && i + 1 < n && text[i + 1] == '*') ||
                (ch == '_' && i + 1 < n && text[i + 1] == '_' && isWordBoundaryBefore(text, i))
            ) {
                val delim = text.substring(i, i + 2)
                val close = findClosingDelimiter(text, i + 2, delim, requireBoundary = ch == '_')
                if (close > i + 2) {
                    val inner = text.substring(i + 2, close)
                    if (!inner.startsWith(' ') && !inner.endsWith(' ')) {
                        flushBuf()
                        out += Inline.Bold(parseInlines(inner, depth + 1))
                        i = close + 2
                        continue
                    }
                }
            }

            // 4. Strikethrough: ~~...~~
            if (ch == '~' && i + 1 < n && text[i + 1] == '~') {
                val close = text.indexOf("~~", i + 2)
                if (close > i + 2) {
                    val inner = text.substring(i + 2, close)
                    if (!inner.startsWith(' ') && !inner.endsWith(' ')) {
                        flushBuf()
                        out += Inline.Strikethrough(parseInlines(inner, depth + 1))
                        i = close + 2
                        continue
                    }
                }
            }

            // 5. Italic: *...* or _..._ (underscore requires word boundaries so snake_case is untouched)
            if ((ch == '*' && (i + 1 < n && text[i + 1] != '*')) ||
                (ch == '_' && (i + 1 < n && text[i + 1] != '_') && isWordBoundaryBefore(text, i))
            ) {
                val delim = ch.toString()
                val close = findClosingDelimiter(text, i + 1, delim, requireBoundary = ch == '_')
                if (close > i + 1) {
                    val inner = text.substring(i + 1, close)
                    if (!inner.startsWith(' ') && !inner.endsWith(' ') && !inner.contains('\n')) {
                        flushBuf()
                        out += Inline.Italic(parseInlines(inner, depth + 1))
                        i = close + 1
                        continue
                    }
                }
            }

            buf.append(ch)
            i += 1
        }

        flushBuf()
        return out
    }

    internal fun isSafeHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return false
        val lower = trimmed.lowercase()
        return (lower.startsWith("https://") && trimmed.length > 8) ||
            (lower.startsWith("http://") && trimmed.length > 7)
    }

    private fun isWordBoundaryBefore(text: String, idx: Int): Boolean =
        idx == 0 || !text[idx - 1].isLetterOrDigit()

    private fun isWordBoundaryAfter(text: String, idxAfter: Int): Boolean =
        idxAfter >= text.length || !text[idxAfter].isLetterOrDigit()

    private fun findClosingDelimiter(
        text: String,
        startIdx: Int,
        delim: String,
        requireBoundary: Boolean,
    ): Int {
        var pos = startIdx
        while (pos < text.length) {
            val found = text.indexOf(delim, pos)
            if (found < 0) return -1
            // Skip double-star when searching for single-star.
            if (delim.length == 1 && found + 1 < text.length && text[found + 1] == delim[0]) {
                pos = found + 2
                continue
            }
            if (!requireBoundary || isWordBoundaryAfter(text, found + delim.length)) {
                return found
            }
            pos = found + delim.length
        }
        return -1
    }
}
