package mobi.giza.compose.nostr

import androidx.compose.ui.graphics.Color
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.measureTime
import mobi.giza.compose.ui.composable.widgets.chat.buildMarkdownAnnotatedString

class ChatMarkdownTest {

    @Test
    fun `parses headings, lists, blockquotes, horizontal rules, and fenced code blocks`() {
        val sample = """
            ## PR #19 Review — `c5355c19`

            **Verdict: APPROVE** — zero P0/P1 blockers.

            - **Compact**: shrinks `data.mdb` cleanly.
            - Check [PR #19](https://github.com/civil-ist/giza-kmp/pull/19) for details.

            1. First step
            2. Second step

            > Note: `snake_case_identifier` stays plain.

            ---

            ```diff
            -old line
            +new line
            ```
        """.trimIndent()

        val blocks = ChatMarkdown.parse(sample)
        assertEquals(7, blocks.size)

        val heading = assertIs<ChatMarkdown.Block.Heading>(blocks[0])
        assertEquals(2, heading.level)
        assertTrue(heading.inlines.any { it is ChatMarkdown.Inline.Code && it.code == "c5355c19" })

        val para = assertIs<ChatMarkdown.Block.Paragraph>(blocks[1])
        assertTrue(para.inlines.any { it is ChatMarkdown.Inline.Bold })

        val bullets = assertIs<ChatMarkdown.Block.BulletList>(blocks[2])
        assertEquals(2, bullets.items.size)
        assertTrue(bullets.items[0].any { it is ChatMarkdown.Inline.Code && it.code == "data.mdb" })
        assertTrue(
            bullets.items[1].any {
                it is ChatMarkdown.Inline.Link &&
                    it.label == "PR #19" &&
                    it.url == "https://github.com/civil-ist/giza-kmp/pull/19"
            }
        )

        val ordered = assertIs<ChatMarkdown.Block.OrderedList>(blocks[3])
        assertEquals(listOf(1, 2), ordered.items.map { it.number })

        val quote = assertIs<ChatMarkdown.Block.BlockQuote>(blocks[4])
        assertTrue(quote.inlines.any { it is ChatMarkdown.Inline.Code && it.code == "snake_case_identifier" })

        assertIs<ChatMarkdown.Block.HorizontalRule>(blocks[5])

        val code = assertIs<ChatMarkdown.Block.CodeBlock>(blocks[6])
        assertEquals("diff", code.language)
        assertEquals("-old line\n+new line", code.code)
    }

    @Test
    fun `rejects unsafe link schemes, preserves snake_case, and surfaces disguised link hosts`() {
        val blocks = ChatMarkdown.parse(
            "Avoid [xss](javascript:alert(1)) and [local](file:///etc/passwd) while keeping my_var_name_here intact."
        )
        val para = assertIs<ChatMarkdown.Block.Paragraph>(blocks.single())
        assertTrue(para.inlines.none { it is ChatMarkdown.Inline.Link })
        assertTrue(para.inlines.none { it is ChatMarkdown.Inline.Italic })
        assertTrue(para.inlines.none { it is ChatMarkdown.Inline.Bold })
        val fullText = para.inlines.filterIsInstance<ChatMarkdown.Inline.Text>().joinToString("") { it.text }
        assertTrue(fullText.contains("my_var_name_here"))
        assertTrue(fullText.contains("[xss](javascript:alert(1))"))

        // Disguised link host is surfaced in rendered AnnotatedString; inline code has no NBSP leaks.
        val linkPara = assertIs<ChatMarkdown.Block.Paragraph>(
            ChatMarkdown.parse("Click [verify here](https://evil.example/phish) or `exact_token`.").single()
        )
        val rendered = buildMarkdownAnnotatedString(
            inlines = linkPara.inlines,
            resolveName = { it },
            mentionColor = { Color.Unspecified },
            inlineCodeBg = Color.LightGray,
            inlineCodeFg = Color.Black,
            linkColor = Color.Blue,
        )
        assertTrue(rendered.text.contains("verify here (evil.example)"))
        assertTrue(rendered.text.contains("exact_token"))
        assertFalse(rendered.text.contains('\u00A0'))
    }

    @Test
    fun `preserves standalone JSON verbatim with outer whitespace and enforces strict closing fences`() {
        val rawJson = "  {\"id\":\"${"a".repeat(64)}\",\"kind\":31980,\"content\":\"**not markdown**\"}  \n"
        val blocks = ChatMarkdown.parse(rawJson)
        val code = assertIs<ChatMarkdown.Block.CodeBlock>(blocks.single())
        assertEquals("json", code.language)
        assertEquals(rawJson, code.code)

        // ```suffix inside a code block must NOT close the fence early, and CRLF line endings inside code are preserved.
        val fenced = "```bash\r\necho ```suffix\r\necho still-inside\r\n```"
        val fencedBlocks = ChatMarkdown.parse(fenced)
        val bash = assertIs<ChatMarkdown.Block.CodeBlock>(fencedBlocks.single())
        assertEquals("bash", bash.language)
        assertEquals("echo ```suffix\r\necho still-inside", bash.code)
    }

    @Test
    fun `preserves C sharp headings, year-prefixed prose, balanced URL parens, and unclosed fences`() {
        val csharp = assertIs<ChatMarkdown.Block.Heading>(ChatMarkdown.parse("## C#").single())
        assertEquals("C#", csharp.inlines.filterIsInstance<ChatMarkdown.Inline.Text>().single().text)

        val closedHash = assertIs<ChatMarkdown.Block.Heading>(ChatMarkdown.parse("## Title ##").single())
        assertEquals("Title", closedHash.inlines.filterIsInstance<ChatMarkdown.Inline.Text>().single().text)

        val yearProse = ChatMarkdown.parse("2024. was a rough year")
        assertIs<ChatMarkdown.Block.Paragraph>(yearProse.single())

        val wikiPara = assertIs<ChatMarkdown.Block.Paragraph>(
            ChatMarkdown.parse("See [MLS](https://en.wikipedia.org/wiki/MLS_(protocol)).").single()
        )
        val link = wikiPara.inlines.filterIsInstance<ChatMarkdown.Inline.Link>().single()
        assertEquals("https://en.wikipedia.org/wiki/MLS_(protocol)", link.url)

        val unclosed = "Here:\n```kotlin\nval x = 1"
        val blocks = ChatMarkdown.parse(unclosed)
        assertEquals(2, blocks.size)
        val code = assertIs<ChatMarkdown.Block.CodeBlock>(blocks[1])
        assertEquals("kotlin", code.language)
        assertEquals("val x = 1", code.code)

        assertTrue(ChatMarkdown.hasRichBlockFormatting("#### Heading 4"))
        assertTrue(ChatMarkdown.hasRichBlockFormatting("• bullet"))
        assertTrue(ChatMarkdown.hasRichBlockFormatting("---"))
        assertTrue(ChatMarkdown.hasRichBlockFormatting(">quote"))
        assertFalse(ChatMarkdown.hasRichBlockFormatting("2024. was a rough year"))
        assertFalse(ChatMarkdown.hasRichBlockFormatting("just a plain chat reply"))
    }

    @Test
    fun `adversarial 64KiB delimiter and link payloads parse in linear time without UI freeze`() {
        val payloads = listOf(
            " _a".repeat(20_000),
            " __a".repeat(16_000),
            "[".repeat(32_768) + "](https://example.com)",
            "[a](".repeat(12_000),
            "[a](https://example.com/".repeat(2_000) + ")",
            " _a\n".repeat(15_000) + "_ ",
            "*a ".repeat(20_000),
        )
        val elapsed = measureTime {
            for (payload in payloads) {
                val parsed = ChatMarkdown.parse(payload)
                assertTrue(parsed.isNotEmpty())
            }
        }
        assertTrue(
            elapsed.inWholeMilliseconds < 1_000L,
            "Adversarial 64 KiB payloads took ${elapsed.inWholeMilliseconds}ms (expected < 1000ms linear time)",
        )

        // Messages exceeding MAX_RICH_PARSE_CHARS fall back immediately to plain paragraph text.
        val huge = " _a".repeat(30_000) // 90 KB > 64 KiB
        val hugeBlocks = ChatMarkdown.parse(huge)
        val hugePara = assertIs<ChatMarkdown.Block.Paragraph>(hugeBlocks.single())
        assertEquals(huge, assertIs<ChatMarkdown.Inline.Text>(hugePara.inlines.single()).text)
    }

    @Test
    fun `links bare URLs, leaves trailing punctuation out, and never links inside code`() {
        fun links(text: String) = ChatMarkdown.linkedUrls(text)

        assertEquals(listOf("https://example.com/page"), links("see https://example.com/page."))
        assertEquals(listOf("https://example.com/a?b=c"), links("(https://example.com/a?b=c)"))
        assertEquals(
            listOf("https://en.wikipedia.org/wiki/Foo_(bar)"),
            links("(see https://en.wikipedia.org/wiki/Foo_(bar))"),
        )
        assertEquals(listOf("http://example.org"), links("old: http://example.org!"))
        assertEquals(listOf("https://a.example", "https://b.example"), links("https://a.example, then https://b.example;"))
        assertEquals(emptyList(), links("in `https://example.com` code"))
        assertEquals(emptyList(), links("```\nhttps://example.com\n```"))
        assertEquals(emptyList(), links("xhttps://example.com is not a link"))
        assertEquals(emptyList(), links("https:// alone"))
        assertEquals(listOf("https://example.com/x"), links("**https://example.com/x**"))

        // The bubble gets a Link labelled with its own URL, so no host hint is appended.
        val para = assertIs<ChatMarkdown.Block.Paragraph>(ChatMarkdown.parse("go to https://example.com/x now").single())
        val link = para.inlines.filterIsInstance<ChatMarkdown.Inline.Link>().single()
        assertEquals("https://example.com/x", link.label)
        val rendered = buildMarkdownAnnotatedString(
            inlines = para.inlines,
            resolveName = { it },
            mentionColor = { Color.Unspecified },
            inlineCodeBg = Color.LightGray,
            inlineCodeFg = Color.Black,
            linkColor = Color.Blue,
        )
        assertEquals("go to https://example.com/x now", rendered.text)

        // Markdown links keep coming first, and their URL is what is listed.
        assertEquals(listOf("https://evil.example/phish"), links("[verify](https://evil.example/phish)"))
    }

    @Test
    fun `adversarial bare URL runs stay linear`() {
        val payloads = listOf(
            "http://".repeat(9_000),
            "http:///".repeat(8_000),
            "http:///".repeat(250),
            "https://?".repeat(200),
            "http://:".repeat(250),
            "https://#".repeat(200),
            "https://@".repeat(200),
            "https://a.b" + ")".repeat(60_000),
            " https://x.y/(".repeat(4_000),
        )
        val elapsed = measureTime {
            for (payload in payloads) assertTrue(ChatMarkdown.parse(payload).isNotEmpty())
        }
        assertTrue(elapsed.inWholeMilliseconds < 1_000L, "took ${elapsed.inWholeMilliseconds}ms")
        assertEquals(listOf("https://example.com"), ChatMarkdown.linkedUrls("http:///https://example.com"))
    }

    @Test
    fun `rejects embedded credentials, backslashes, and ambiguous authorities`() {
        val ambiguous = listOf(
            "https://user:pass@bank.com/login",
            "https://@bank.com/login",
            "https://evil.com\\@bank.com/login",
            "https://evil.com\\\\@bank.com/login",
            "https://bank.com\\evil.com/",
            "https://bank.com:0/login",
            "https://bank.com:-0/login",
            "https://bank.com:/login",
            "https://bank.com:+443/login",
            "https://bank.com:65536/login",
            "https://bank.com:abc/login",
        )
        ambiguous.forEach { url ->
            assertFalse(ChatMarkdown.isSafeHttpUrl(url), "expected unsafe: $url")
            assertNull(ChatMarkdown.extractUrlHostOrNull(url), "expected null host: $url")
        }
        assertEquals("bank.com", ChatMarkdown.extractUrlHostOrNull("https://bank.com/login"))
        assertEquals("bank.com", ChatMarkdown.extractUrlHostOrNull("https://bank.com:8443/login"))
        assertEquals("[2001:db8::1]", ChatMarkdown.extractUrlHostOrNull("https://[2001:db8::1]:443/login"))
    }
}
