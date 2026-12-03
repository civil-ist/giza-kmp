package mobi.giza.compose.nostr

/**
 * Pure-Kotlin, strictly linear-time (`O(n)`), dependency-free Markdown parser tailored for
 * Giza chat messages and AI agent replies (PR reviews, code snippets, bullet lists, inline code,
 * and links).
 *
 * Security & fidelity invariants:
 * - Standalone JSON objects (e.g. signed Nostr events) are preserved verbatim (`content`
 *   untrimmed) as a `json` code block so signed payloads are never altered.
 * - Inline links only accept `http://` and `https://` schemes (never `javascript:`, `file:`,
 *   or `data:`).
 * - Underscore emphasis requires non-alphanumeric boundaries so `snake_case_identifiers` stay
 *   plain text.
 * - Precomputed monotonic closing-delimiter cursors, single-pass link scanning, strict nesting
 *   depth cap (`4`), and a `64 KiB` rich-parse ceiling guarantee `O(n)` time and space even on
 *   adversarial remote messages (no UI-thread ANR).
 */
object ChatMarkdown {
    private const val MAX_INLINE_DEPTH = 4
    private const val MAX_HEADING_LEVEL = 4
    internal const val MAX_RICH_PARSE_CHARS = 65_536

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
    private val TRAILING_HASHES_RE = Regex("\\s+#+\\s*$")
    private val BULLET_RE = Regex("^\\s*[-*•]\\s+(.+)$")
    private val ORDERED_RE = Regex("^\\s*(\\d{1,4})[.)]\\s+(.+)$")
    private val HR_RE = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")
    private val FENCE_OPEN_RE = Regex("^\\s*```([A-Za-z0-9_+.#-]*)\\s*$")
    private val FENCE_CLOSE_RE = Regex("^\\s*```\\s*$")
    private val QUOTE_RE = Regex("^\\s*>\\s?(.*)$")

    /**
     * Quick check for whether [content] contains block-level markdown (fenced code, headings,
     * lists, blockquotes, or horizontal rules) that benefits from wider horizontal layout.
     */
    fun hasRichBlockFormatting(content: String): Boolean {
        if (content.length > MAX_RICH_PARSE_CHARS) return false
        if (content.contains("```")) return true
        val lines = content.lineSequence().iterator()
        var previousOrdered = false
        while (lines.hasNext()) {
            val line = lines.next()
            val trimmed = line.trimStart()
            if (HEADING_RE.matches(trimmed) ||
                BULLET_RE.matches(line) ||
                QUOTE_RE.matches(line) ||
                HR_RE.matches(line)
            ) {
                return true
            }
            val ordered = ORDERED_RE.matchEntire(line)
            if (ordered != null) {
                val num = ordered.groupValues[1].toIntOrNull()
                if (num == 1 || previousOrdered) return true
                previousOrdered = true
            } else {
                previousOrdered = false
            }
        }
        return false
    }

    fun parse(content: String): List<Block> {
        if (content.isEmpty()) return emptyList()
        if (ChatMentions.isStandaloneJsonObject(content)) {
            // Preserve exact verbatim bytes (including any outer whitespace) so Copy code is lossless.
            return listOf(Block.CodeBlock(language = "json", code = content))
        }
        if (content.length > MAX_RICH_PARSE_CHARS) {
            return listOf(Block.Paragraph(listOf(Inline.Text(content))))
        }

        val lines = splitLinesPreservingEndings(content)
        val blocks = ArrayList<Block>()
        var i = 0

        while (i < lines.size) {
            val line = lines[i].body

            if (line.isBlank()) {
                i += 1
                continue
            }

            // 1. Fenced code block (closing fence must be ``` with only trailing whitespace)
            val fenceMatch = FENCE_OPEN_RE.matchEntire(line)
            if (fenceMatch != null) {
                val lang = fenceMatch.groupValues[1].trim().ifEmpty { null }
                val codeBuilder = StringBuilder()
                i += 1
                var firstCodeLine = true
                while (i < lines.size && !FENCE_CLOSE_RE.matches(lines[i].body)) {
                    if (!firstCodeLine) {
                        codeBuilder.append(lines[i - 1].lineEnding)
                    }
                    codeBuilder.append(lines[i].body)
                    firstCodeLine = false
                    i += 1
                }
                if (i < lines.size && FENCE_CLOSE_RE.matches(lines[i].body)) {
                    i += 1
                }
                blocks += Block.CodeBlock(language = lang, code = codeBuilder.toString())
                continue
            }

            // 2. Horizontal rule
            if (HR_RE.matches(line)) {
                blocks += Block.HorizontalRule
                i += 1
                continue
            }

            // 3. Heading (CommonMark: only strip trailing # sequence preceded by whitespace, so "## C#" -> "C#")
            val headingMatch = HEADING_RE.matchEntire(line.trimStart())
            if (headingMatch != null) {
                val level = headingMatch.groupValues[1].length.coerceIn(1, MAX_HEADING_LEVEL)
                val rawHeading = headingMatch.groupValues[2].trim()
                val text = TRAILING_HASHES_RE.replace(rawHeading, "").trimEnd()
                blocks += Block.Heading(level = level, inlines = parseInlines(text))
                i += 1
                continue
            }

            // 4. Blockquote (contiguous `>` lines)
            if (QUOTE_RE.matches(line)) {
                val quoteLines = ArrayList<String>()
                while (i < lines.size) {
                    val qm = QUOTE_RE.matchEntire(lines[i].body) ?: break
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
                    val bm = BULLET_RE.matchEntire(lines[i].body) ?: break
                    val itemText = StringBuilder(bm.groupValues[1])
                    i += 1
                    while (
                        i < lines.size &&
                        lines[i].body.isNotBlank() &&
                        (lines[i].body.startsWith("  ") || lines[i].body.startsWith("\t")) &&
                        !BULLET_RE.matches(lines[i].body) &&
                        !ORDERED_RE.matches(lines[i].body) &&
                        !FENCE_OPEN_RE.matches(lines[i].body)
                    ) {
                        itemText.append(' ').append(lines[i].body.trim())
                        i += 1
                    }
                    items += parseInlines(itemText.toString())
                }
                blocks += Block.BulletList(items)
                continue
            }

            // 6. Ordered list: require starting at 1 or >= 2 consecutive ordered items so prose like
            // "2024. was a rough year" is not hijacked into a numbered list.
            if (startsOrderedList(lines, i)) {
                val items = ArrayList<OrderedItem>()
                while (i < lines.size) {
                    val om = ORDERED_RE.matchEntire(lines[i].body) ?: break
                    val num = om.groupValues[1].toIntOrNull() ?: (items.size + 1)
                    val itemText = StringBuilder(om.groupValues[2])
                    i += 1
                    while (
                        i < lines.size &&
                        lines[i].body.isNotBlank() &&
                        (lines[i].body.startsWith("  ") || lines[i].body.startsWith("\t")) &&
                        !ORDERED_RE.matches(lines[i].body) &&
                        !BULLET_RE.matches(lines[i].body) &&
                        !FENCE_OPEN_RE.matches(lines[i].body)
                    ) {
                        itemText.append(' ').append(lines[i].body.trim())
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
                val cur = lines[i].body
                if (cur.isBlank()) break
                if (paraLines.isNotEmpty() && isBlockOpener(lines, i)) break
                paraLines += cur
                i += 1
            }
            blocks += Block.Paragraph(inlines = parseInlines(paraLines.joinToString("\n")))
        }

        return blocks
    }

    private data class SplitLine(val body: String, val lineEnding: String)

    private fun splitLinesPreservingEndings(content: String): List<SplitLine> {
        val result = ArrayList<SplitLine>()
        var start = 0
        var i = 0
        val n = content.length
        while (i < n) {
            when (content[i]) {
                '\r' -> {
                    val ending = if (i + 1 < n && content[i + 1] == '\n') "\r\n" else "\r"
                    result += SplitLine(content.substring(start, i), ending)
                    i += ending.length
                    start = i
                }
                '\n' -> {
                    result += SplitLine(content.substring(start, i), "\n")
                    i += 1
                    start = i
                }
                else -> i += 1
            }
        }
        if (start <= n) {
            result += SplitLine(content.substring(start, n), "")
        }
        return result
    }

    private fun startsOrderedList(lines: List<SplitLine>, index: Int): Boolean {
        val first = ORDERED_RE.matchEntire(lines[index].body) ?: return false
        val num = first.groupValues[1].toIntOrNull() ?: return false
        if (num == 1) return true
        return index + 1 < lines.size && ORDERED_RE.matches(lines[index + 1].body)
    }

    private fun isBlockOpener(lines: List<SplitLine>, index: Int): Boolean {
        val line = lines[index].body
        return FENCE_OPEN_RE.matches(line) ||
            HR_RE.matches(line) ||
            HEADING_RE.matches(line.trimStart()) ||
            QUOTE_RE.matches(line) ||
            BULLET_RE.matches(line) ||
            startsOrderedList(lines, index)
    }

    /**
     * Monotonic O(n) pre-indexed closing delimiter tables for [parseInlines].
     * Each valid closing delimiter position is visited at most once as the outer cursor advances.
     */
    private class ClosingIndex(text: String) {
        val backtick = IntArrayList()
        val doubleStar = IntArrayList()
        val doubleUnder = IntArrayList()
        val doubleTilde = IntArrayList()
        val singleStar = IntArrayList()
        val singleUnder = IntArrayList()
        val lineOf = IntArray(text.length)
        val lastCloseBracket: Int
        val lastCloseParen: Int

        private var backtickPtr = 0
        private var doubleStarPtr = 0
        private var doubleUnderPtr = 0
        private var doubleTildePtr = 0
        private var singleStarPtr = 0
        private var singleUnderPtr = 0

        init {
            val n = text.length
            var curLine = 0
            var lastRb = -1
            var lastRp = -1
            for (k in 0 until n) {
                val ch = text[k]
                lineOf[k] = curLine
                if (ch == ']') lastRb = k
                if (ch == ')') lastRp = k
                if (ch == '\n' || ch == '\r') curLine += 1
            }
            lastCloseBracket = lastRb
            lastCloseParen = lastRp

            var idx = 0
            while (idx < n) {
                val c = text[idx]
                when {
                    c == '`' -> {
                        backtick.add(idx)
                        idx += 1
                    }
                    c == '*' && idx + 1 < n && text[idx + 1] == '*' -> {
                        if (idx > 0 && text[idx - 1] != ' ') {
                            doubleStar.add(idx)
                        }
                        idx += 2
                    }
                    c == '*' -> {
                        if (idx > 0 && text[idx - 1] != ' ') {
                            singleStar.add(idx)
                        }
                        idx += 1
                    }
                    c == '_' && idx + 1 < n && text[idx + 1] == '_' -> {
                        if (idx > 0 && text[idx - 1] != ' ' && isWordBoundaryAfter(text, idx + 2)) {
                            doubleUnder.add(idx)
                        }
                        idx += 2
                    }
                    c == '_' -> {
                        if (idx > 0 && text[idx - 1] != ' ' && isWordBoundaryAfter(text, idx + 1)) {
                            singleUnder.add(idx)
                        }
                        idx += 1
                    }
                    c == '~' && idx + 1 < n && text[idx + 1] == '~' -> {
                        if (idx > 0 && text[idx - 1] != ' ') {
                            doubleTilde.add(idx)
                        }
                        idx += 2
                    }
                    else -> idx += 1
                }
            }
        }

        fun sameLine(a: Int, b: Int): Boolean = lineOf[a] == lineOf[b]

        fun nextBacktick(minPos: Int): Int {
            while (backtickPtr < backtick.size && backtick[backtickPtr] < minPos) backtickPtr += 1
            return if (backtickPtr < backtick.size) backtick[backtickPtr] else -1
        }

        fun nextDoubleStar(minPos: Int): Int {
            while (doubleStarPtr < doubleStar.size && doubleStar[doubleStarPtr] < minPos) doubleStarPtr += 1
            return if (doubleStarPtr < doubleStar.size) doubleStar[doubleStarPtr] else -1
        }

        fun nextDoubleUnder(minPos: Int): Int {
            while (doubleUnderPtr < doubleUnder.size && doubleUnder[doubleUnderPtr] < minPos) doubleUnderPtr += 1
            return if (doubleUnderPtr < doubleUnder.size) doubleUnder[doubleUnderPtr] else -1
        }

        fun nextDoubleTilde(minPos: Int): Int {
            while (doubleTildePtr < doubleTilde.size && doubleTilde[doubleTildePtr] < minPos) doubleTildePtr += 1
            return if (doubleTildePtr < doubleTilde.size) doubleTilde[doubleTildePtr] else -1
        }

        fun nextSingleStar(minPos: Int): Int {
            while (singleStarPtr < singleStar.size && singleStar[singleStarPtr] < minPos) singleStarPtr += 1
            return if (singleStarPtr < singleStar.size) singleStar[singleStarPtr] else -1
        }

        fun nextSingleUnder(minPos: Int): Int {
            while (singleUnderPtr < singleUnder.size && singleUnder[singleUnderPtr] < minPos) singleUnderPtr += 1
            return if (singleUnderPtr < singleUnder.size) singleUnder[singleUnderPtr] else -1
        }
    }

    private class IntArrayList(initialCapacity: Int = 8) {
        private var data = IntArray(initialCapacity)
        var size: Int = 0
            private set

        fun add(value: Int) {
            if (size == data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = value
        }

        operator fun get(index: Int): Int = data[index]
    }

    internal fun parseInlines(text: String, depth: Int = 0): List<Inline> {
        if (text.isEmpty()) return emptyList()
        if (depth >= MAX_INLINE_DEPTH) return listOf(Inline.Text(text))

        val closers = ClosingIndex(text)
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

            // 1. Inline code: `...` (no nested markdown, single-line, O(1) amortized closer lookup)
            if (ch == '`') {
                val close = closers.nextBacktick(i + 2)
                if (close > i + 1 && closers.sameLine(i + 1, close)) {
                    flushBuf()
                    out += Inline.Code(text.substring(i + 1, close))
                    i = close + 1
                    continue
                }
            }

            // 2. Markdown link: [label](https://...)
            // Single-pass bounded scan: stops immediately at nested '[' or newline and short-circuits
            // when no closing ']' or ')' remains in the text.
            if (ch == '[' && i < closers.lastCloseBracket && i < closers.lastCloseParen) {
                val parsedLink = tryParseLinkAt(text, i, closers.lastCloseParen)
                if (parsedLink != null) {
                    flushBuf()
                    out += Inline.Link(label = parsedLink.label, url = parsedLink.url)
                    i = parsedLink.nextIndex
                    continue
                }
            }

            // 3. Bold: **...** or __...__
            if (ch == '*' && i + 1 < n && text[i + 1] == '*' && i + 2 < n && text[i + 2] != ' ') {
                val close = closers.nextDoubleStar(i + 3)
                if (close > i + 2) {
                    flushBuf()
                    out += Inline.Bold(parseInlines(text.substring(i + 2, close), depth + 1))
                    i = close + 2
                    continue
                }
            }
            if (ch == '_' && i + 1 < n && text[i + 1] == '_' &&
                isWordBoundaryBefore(text, i) && i + 2 < n && text[i + 2] != ' '
            ) {
                val close = closers.nextDoubleUnder(i + 3)
                if (close > i + 2) {
                    flushBuf()
                    out += Inline.Bold(parseInlines(text.substring(i + 2, close), depth + 1))
                    i = close + 2
                    continue
                }
            }

            // 4. Strikethrough: ~~...~~
            if (ch == '~' && i + 1 < n && text[i + 1] == '~' && i + 2 < n && text[i + 2] != ' ') {
                val close = closers.nextDoubleTilde(i + 3)
                if (close > i + 2) {
                    flushBuf()
                    out += Inline.Strikethrough(parseInlines(text.substring(i + 2, close), depth + 1))
                    i = close + 2
                    continue
                }
            }

            // 5. Italic: *...* or _..._ (single-line; underscore requires word boundaries)
            if (ch == '*' && i + 1 < n && text[i + 1] != '*' && text[i + 1] != ' ') {
                val close = closers.nextSingleStar(i + 2)
                if (close > i + 1 && closers.sameLine(i + 1, close)) {
                    flushBuf()
                    out += Inline.Italic(parseInlines(text.substring(i + 1, close), depth + 1))
                    i = close + 1
                    continue
                }
            }
            if (ch == '_' && i + 1 < n && text[i + 1] != '_' && text[i + 1] != ' ' &&
                isWordBoundaryBefore(text, i)
            ) {
                val close = closers.nextSingleUnder(i + 2)
                if (close > i + 1 && closers.sameLine(i + 1, close)) {
                    flushBuf()
                    out += Inline.Italic(parseInlines(text.substring(i + 1, close), depth + 1))
                    i = close + 1
                    continue
                }
            }

            buf.append(ch)
            i += 1
        }

        flushBuf()
        return out
    }

    private data class ParsedLink(val label: String, val url: String, val nextIndex: Int)

    private const val MAX_LINK_LABEL_CHARS = 512
    private const val MAX_LINK_URL_CHARS = 2048

    private fun tryParseLinkAt(text: String, openBracket: Int, lastCloseParen: Int): ParsedLink? {
        val n = text.length
        val labelLimit = minOf(n, openBracket + 1 + MAX_LINK_LABEL_CHARS)
        var j = openBracket + 1
        while (j < labelLimit) {
            val c = text[j]
            if (c == '[' || c == '\n' || c == '\r') return null
            if (c == ']') break
            j += 1
        }
        if (j >= labelLimit || j == openBracket + 1 || j + 1 >= n || text[j + 1] != '(') return null
        val urlStart = j + 2
        if (urlStart > lastCloseParen) return null

        // Fast scheme prefix check before scanning URL bytes.
        val hasHttpPrefix =
            text.regionMatches(urlStart, "https://", 0, 8, ignoreCase = true) ||
                text.regionMatches(urlStart, "http://", 0, 7, ignoreCase = true)
        if (!hasHttpPrefix) return null

        val urlLimit = minOf(lastCloseParen + 1, urlStart + MAX_LINK_URL_CHARS)
        var k = urlStart
        var parenDepth = 0
        while (k < urlLimit) {
            val c = text[k]
            if (c.isWhitespace()) return null
            if (c == '(') {
                parenDepth += 1
                if (parenDepth > 1) return null
            } else if (c == ')') {
                if (parenDepth == 0) break
                parenDepth -= 1
            }
            k += 1
        }
        if (k >= urlLimit || k == urlStart || text[k] != ')') return null

        val url = text.substring(urlStart, k)
        if (!isSafeHttpUrl(url)) return null
        val label = text.substring(openBracket + 1, j)
        return ParsedLink(label = label, url = url, nextIndex = k + 1)
    }

    internal fun isSafeHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return false
        val lower = trimmed.lowercase()
        return (lower.startsWith("https://") && trimmed.length > 8) ||
            (lower.startsWith("http://") && trimmed.length > 7)
    }

    /**
     * Extracts the lowercase host from a validated `http://` or `https://` URL, or null.
     * Used to surface link destinations when a Markdown link label hides a different domain.
     */
    internal fun extractUrlHostOrNull(url: String): String? {
        if (!isSafeHttpUrl(url)) return null
        val afterScheme = url.substringAfter("://")
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.isEmpty()) return null
        val host = if (hostPort.startsWith('[')) {
            hostPort.substringBefore(']') + "]"
        } else {
            hostPort.substringBefore(':')
        }
        return host.lowercase().ifEmpty { null }
    }

    private fun isWordBoundaryBefore(text: String, idx: Int): Boolean =
        idx == 0 || !text[idx - 1].isLetterOrDigit()

    private fun isWordBoundaryAfter(text: String, idxAfter: Int): Boolean =
        idxAfter >= text.length || !text[idxAfter].isLetterOrDigit()
}
