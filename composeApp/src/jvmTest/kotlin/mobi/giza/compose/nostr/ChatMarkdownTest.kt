package mobi.giza.compose.nostr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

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
    fun `rejects unsafe link schemes and preserves snake_case identifiers`() {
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
    }

    @Test
    fun `preserves standalone JSON payloads verbatim as json code block`() {
        val rawJson = """{"id":"${"a".repeat(64)}","kind":31980,"content":"**not markdown**"}"""
        val blocks = ChatMarkdown.parse(rawJson)
        val code = assertIs<ChatMarkdown.Block.CodeBlock>(blocks.single())
        assertEquals("json", code.language)
        assertEquals(rawJson, code.code)
    }

    @Test
    fun `handles unclosed code fence and inline formatting edge cases without crashing`() {
        val unclosed = "Here:\n```kotlin\nval x = 1"
        val blocks = ChatMarkdown.parse(unclosed)
        assertEquals(2, blocks.size)
        val code = assertIs<ChatMarkdown.Block.CodeBlock>(blocks[1])
        assertEquals("kotlin", code.language)
        assertEquals("val x = 1", code.code)

        assertTrue(ChatMarkdown.hasRichBlockFormatting("## Heading"))
        assertTrue(ChatMarkdown.hasRichBlockFormatting("- bullet"))
        assertTrue(ChatMarkdown.hasRichBlockFormatting("```\ncode\n```"))
        assertFalse(ChatMarkdown.hasRichBlockFormatting("just a plain chat reply"))
    }
}
