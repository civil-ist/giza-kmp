package mobi.giza.compose.network

/**
 * What a link preview reads from a page's `<head>`: Open Graph first, then Twitter's tags, then
 * the plain HTML ones. docs/link-previews.md, D6.
 *
 * A single forward scan with no DOM, since common code has no HTML library and a stranger's
 * page is the input. It stops at `</head>` or `<body>`, skips comments, scripts and styles
 * whole, and reads at most [MAX_META_TAGS] `<meta>` tags, so a hostile page costs one pass over
 * at most the bytes the client let through.
 */
internal object PageHead {
    const val MAX_META_TAGS = 512
    private const val MAX_FIELD_CHARS = 4_096

    data class Fields(
        val title: String? = null,
        val description: String? = null,
        val image: String? = null,
        val publishedTime: String? = null,
    )

    fun read(html: String): Fields {
        val meta = HashMap<String, String>()
        var htmlTitle: String? = null
        var metaCount = 0
        val n = html.length
        var i = 0
        while (i < n) {
            val lt = html.indexOf('<', i)
            if (lt < 0 || lt + 1 >= n) break
            val next = html[lt + 1]
            when {
                html.startsWith("<!--", lt) -> {
                    val end = html.indexOf("-->", lt + 4)
                    i = if (end < 0) n else end + 3
                    continue
                }
                next == '!' || next == '?' -> {
                    val end = html.indexOf('>', lt + 2)
                    i = if (end < 0) n else end + 1
                    continue
                }
                next == '/' -> {
                    val nameEnd = tagNameEnd(html, lt + 2)
                    if (html.substring(lt + 2, nameEnd).equals("head", ignoreCase = true)) break
                    val end = html.indexOf('>', nameEnd)
                    i = if (end < 0) n else end + 1
                    continue
                }
            }
            val nameEnd = tagNameEnd(html, lt + 1)
            if (nameEnd == lt + 1) {
                i = lt + 1
                continue
            }
            val name = html.substring(lt + 1, nameEnd).lowercase()
            val tagEnd = findTagEnd(html, nameEnd)
            if (tagEnd < 0) break
            when (name) {
                "body" -> break
                "script", "style", "noscript", "template" -> {
                    val close = html.indexOf("</$name", tagEnd + 1, ignoreCase = true)
                    i = if (close < 0) n else close
                    continue
                }
                "title" -> {
                    val close = html.indexOf("</title", tagEnd + 1, ignoreCase = true)
                    val end = if (close < 0) n else close
                    if (htmlTitle == null) htmlTitle = html.substring(tagEnd + 1, minOf(end, tagEnd + 1 + MAX_FIELD_CHARS))
                    i = end
                    continue
                }
                "meta" -> {
                    if (metaCount < MAX_META_TAGS) {
                        metaCount += 1
                        val attributes = attributesOf(html, nameEnd, tagEnd)
                        val key = (attributes["property"] ?: attributes["name"])?.trim()?.lowercase()
                        val content = attributes["content"]
                        if (key != null && content != null && key !in meta) meta[key] = content
                    }
                }
            }
            i = tagEnd + 1
        }

        fun pick(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
            meta[key]?.let(::decodeEntities)?.trim()?.takeIf { it.isNotEmpty() }
        }

        return Fields(
            title = pick("og:title", "twitter:title")
                ?: htmlTitle?.let(::decodeEntities)?.trim()?.takeIf { it.isNotEmpty() },
            description = pick("og:description", "twitter:description", "description"),
            image = pick("og:image:secure_url", "og:image", "og:image:url", "twitter:image", "twitter:image:src"),
            publishedTime = pick("article:published_time", "og:article:published_time"),
        )
    }

    private fun tagNameEnd(html: String, start: Int): Int {
        var k = start
        while (k < html.length && (html[k].isLetterOrDigit() || html[k] == '-' || html[k] == ':')) k += 1
        return k
    }

    /** The `>` that ends a tag whose attributes start at [from], skipping quoted values. */
    private fun findTagEnd(html: String, from: Int): Int {
        var k = from
        var quote: Char? = null
        while (k < html.length) {
            val c = html[k]
            if (quote != null) {
                if (c == quote) quote = null
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == '>') {
                return k
            }
            k += 1
        }
        return -1
    }

    private fun attributesOf(html: String, from: Int, to: Int): Map<String, String> {
        val out = HashMap<String, String>()
        var k = from
        while (k < to) {
            while (k < to && (html[k].isWhitespace() || html[k] == '/')) k += 1
            val nameStart = k
            while (k < to && !html[k].isWhitespace() && html[k] != '=' && html[k] != '/') k += 1
            if (k == nameStart) {
                k += 1
                continue
            }
            val name = html.substring(nameStart, k).lowercase()
            while (k < to && html[k].isWhitespace()) k += 1
            if (k < to && html[k] == '=') {
                k += 1
                while (k < to && html[k].isWhitespace()) k += 1
                val value: String
                if (k < to && (html[k] == '"' || html[k] == '\'')) {
                    val quote = html[k]
                    val end = html.indexOf(quote, k + 1).let { if (it < 0 || it > to) to else it }
                    value = html.substring(k + 1, end)
                    k = end + 1
                } else {
                    val start = k
                    while (k < to && !html[k].isWhitespace()) k += 1
                    value = html.substring(start, k)
                }
                if (name !in out) out[name] = value.take(MAX_FIELD_CHARS)
            } else if (name !in out) {
                out[name] = ""
            }
        }
        return out
    }

    private val NAMED_ENTITIES = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "#39" to "'",
        "nbsp" to " ", "ndash" to "–", "mdash" to "—", "hellip" to "…", "lsquo" to "‘",
        "rsquo" to "’", "ldquo" to "“", "rdquo" to "”", "middot" to "·", "copy" to "©",
        "reg" to "®", "trade" to "™",
    )

    /** HTML character references, named (a common few) and numeric. Unknown ones stay as text. */
    fun decodeEntities(raw: String): String {
        if ('&' !in raw) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c != '&') {
                out.append(c)
                i += 1
                continue
            }
            val semi = raw.indexOf(';', i + 1)
            if (semi < 0 || semi - i > 10) {
                out.append(c)
                i += 1
                continue
            }
            val body = raw.substring(i + 1, semi)
            val decoded = when {
                body.startsWith("#x", ignoreCase = true) -> body.substring(2).toIntOrNull(16)?.let(::codePointString)
                body.startsWith("#") -> body.substring(1).toIntOrNull()?.let(::codePointString)
                else -> NAMED_ENTITIES[body]
            }
            if (decoded == null) {
                out.append(c)
                i += 1
            } else {
                out.append(decoded)
                i = semi + 1
            }
        }
        return out.toString()
    }

    private fun codePointString(codePoint: Int): String? = when {
        codePoint in 0xD800..0xDFFF || codePoint <= 0 || codePoint > 0x10FFFF -> null
        codePoint < 0x10000 -> codePoint.toChar().toString()
        else -> {
            val v = codePoint - 0x10000
            charArrayOf((0xD800 + (v shr 10)).toChar(), (0xDC00 + (v and 0x3FF)).toChar()).concatToString()
        }
    }
}
