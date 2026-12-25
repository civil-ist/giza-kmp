package mobi.giza.compose.ui.view.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.nostr.LinkPreviews.LinkPreview

/** docs/link-previews.md, D9: the composer's link preview as the draft changes. */
class LinkPreviewComposerTest {
    private val a = "https://a.example/page"
    private val b = "https://b.example/other"

    private class FakeFetch(private val latencyMs: Long = 100) {
        val calls = mutableListOf<String>()
        suspend fun fetch(url: String): LinkPreview? {
            calls += url
            delay(latencyMs)
            return LinkPreview(url = url, title = "Title of $url")
        }
    }

    private fun TestScope.composer(fake: FakeFetch, enabled: Boolean = true) =
        LinkPreviewComposer(scope = this, fetch = fake::fetch).also { it.setEnabled(enabled) }

    /** Types [text] one character at a time, the way a keyboard delivers it. */
    private fun LinkPreviewComposer.type(text: String, from: String = "") {
        for (end in from.length + 1..text.length) onTextChanged(text.substring(0, end))
    }

    @Test
    fun `typing waits for a pause and pasting does not`() = runTest {
        val fake = FakeFetch()
        val typed = composer(fake)
        typed.type("see $a")
        advanceTimeBy(LinkPreviewComposer.DEBOUNCE.inWholeMilliseconds - 1)
        runCurrent()
        assertEquals(emptyList(), fake.calls, "still typing")
        advanceTimeBy(2)
        runCurrent()
        assertEquals(listOf(a), fake.calls)
        assertIs<LinkPreviewDraft.Loading>(typed.draft.value)
        advanceUntilIdle()
        assertEquals(a, assertIs<LinkPreviewDraft.Ready>(typed.draft.value).preview.url)

        val pastedFake = FakeFetch()
        val pasted = composer(pastedFake)
        pasted.onTextChanged("see $b")
        runCurrent()
        assertEquals(listOf(b), pastedFake.calls, "a paste fetches at once")
        typed.clear()
        pasted.clear()
    }

    @Test
    fun `when turned off nothing is fetched at all`() = runTest {
        val fake = FakeFetch()
        val composer = composer(fake, enabled = false)
        composer.onTextChanged("see $a")
        composer.type("see $a and more", from = "see $a")
        advanceUntilIdle()
        assertEquals(emptyList(), fake.calls)
        assertEquals(LinkPreviewDraft.None, composer.draft.value)
        assertNull(composer.previewFor("see $a"))
    }

    @Test
    fun `a new first link replaces the old one and its fetch`() = runTest {
        val fake = FakeFetch(latencyMs = 1_000)
        val composer = composer(fake)
        composer.onTextChanged("see $a")
        runCurrent()
        composer.onTextChanged("see $b")
        advanceUntilIdle()
        assertEquals(listOf(a, b), fake.calls)
        assertEquals(b, assertIs<LinkPreviewDraft.Ready>(composer.draft.value).preview.url)

        // Editing text after the link keeps the preview without fetching again.
        composer.type("see $b ok", from = "see $b")
        advanceUntilIdle()
        assertEquals(listOf(a, b), fake.calls)
        assertIs<LinkPreviewDraft.Ready>(composer.draft.value)
    }

    @Test
    fun `a removed link stays removed until the draft is cleared`() = runTest {
        val fake = FakeFetch()
        val composer = composer(fake)
        composer.onTextChanged("see $a")
        advanceUntilIdle()
        composer.dismiss()
        assertEquals(LinkPreviewDraft.None, composer.draft.value)

        composer.type("see $a again", from = "see $a")
        composer.onTextChanged("see $a")
        advanceUntilIdle()
        assertEquals(listOf(a), fake.calls, "the removed link is not fetched again")

        composer.onTextChanged("")
        composer.onTextChanged("see $a")
        advanceUntilIdle()
        assertEquals(listOf(a, a), fake.calls, "an empty draft forgets what was removed")
    }

    @Test
    fun `sending never waits and never sends a stale preview`() = runTest {
        val fake = FakeFetch(latencyMs = 1_000)
        val composer = composer(fake)
        composer.onTextChanged("see $a")
        runCurrent()
        assertIs<LinkPreviewDraft.Loading>(composer.draft.value)
        assertNull(composer.previewFor("see $a"), "still loading: the message goes without")

        advanceUntilIdle()
        assertEquals(a, composer.previewFor("see $a")?.url)
        assertNull(composer.previewFor("see $b first, then $a"), "no longer the first link")
        assertNull(composer.previewFor("no link any more"))
    }

    @Test
    fun `turning previews off drops what is showing and on again picks the draft up`() = runTest {
        val fake = FakeFetch()
        val composer = composer(fake)
        composer.onTextChanged("see $a")
        advanceUntilIdle()
        composer.setEnabled(false)
        assertEquals(LinkPreviewDraft.None, composer.draft.value)
        composer.setEnabled(true)
        advanceUntilIdle()
        assertIs<LinkPreviewDraft.Ready>(composer.draft.value)
    }
}
