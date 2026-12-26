package mobi.giza.compose.ui.view.state

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import mobi.giza.compose.nostr.LinkPreviews
import mobi.giza.compose.nostr.LinkPreviews.LinkPreview

/** What the composer shows above the field for a link in the draft. docs/link-previews.md, D9. */
sealed interface LinkPreviewDraft {
    data object None : LinkPreviewDraft
    data class Loading(val url: String) : LinkPreviewDraft
    data class Ready(val preview: LinkPreview) : LinkPreviewDraft
}

/**
 * The composer's link preview, as the draft changes. docs/link-previews.md, D9.
 *
 * The first link that may have a preview gets one, 600 ms after typing stops or at once on a
 * paste. A new first link cancels the fetch for the old one. Removing the card suppresses that
 * link until the draft is cleared. With previews turned off nothing is fetched at all. Sending
 * never waits: [previewFor] hands over only a preview that is ready and still for the text's
 * first link.
 */
class LinkPreviewComposer(
    private val scope: CoroutineScope,
    private val fetch: suspend (String) -> LinkPreview?,
    private val debounce: Duration = DEBOUNCE,
) {
    private val _draft = MutableStateFlow<LinkPreviewDraft>(LinkPreviewDraft.None)
    val draft: StateFlow<LinkPreviewDraft> = _draft.asStateFlow()

    private val dismissed = HashSet<String>()
    private var job: Job? = null
    private var lastText = ""
    private var enabled = false

    /** Whether the identity generates previews. Turning it off drops whatever is showing. */
    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        if (on) onTextChanged(lastText, immediate = true) else cancel()
    }

    fun onTextChanged(text: String, immediate: Boolean = false) {
        val pasted = immediate || text.length - lastText.length > 1
        lastText = text
        if (text.isBlank()) {
            dismissed.clear()
            cancel()
            return
        }
        if (!enabled) {
            cancel()
            return
        }
        val url = LinkPreviews.firstPreviewableUrl(text)
        if (url == null || url in dismissed) {
            cancel()
            return
        }
        when (val current = _draft.value) {
            is LinkPreviewDraft.Ready -> if (current.preview.url == url) return
            is LinkPreviewDraft.Loading -> if (current.url == url && job?.isActive == true) return
            LinkPreviewDraft.None -> Unit
        }
        job?.cancel()
        _draft.value = LinkPreviewDraft.None
        job = scope.launch {
            if (!pasted) delay(debounce)
            _draft.value = LinkPreviewDraft.Loading(url)
            val preview = fetch(url)
            _draft.value = if (preview != null && preview.url == url) {
                LinkPreviewDraft.Ready(preview)
            } else {
                LinkPreviewDraft.None
            }
        }
    }

    /** The ✕ on the card: this link gets no preview again until the draft is cleared. */
    fun dismiss() {
        when (val current = _draft.value) {
            is LinkPreviewDraft.Ready -> dismissed += current.preview.url
            is LinkPreviewDraft.Loading -> dismissed += current.url
            LinkPreviewDraft.None -> Unit
        }
        cancel()
    }

    /** The preview to send with [text], if one is ready and still for its first link. */
    fun previewFor(text: String): LinkPreview? {
        val ready = _draft.value as? LinkPreviewDraft.Ready ?: return null
        return ready.preview.takeIf { it.url == LinkPreviews.firstPreviewableUrl(text) }
    }

    /** After a send: the draft is empty, so nothing is suppressed any more. */
    fun clear() {
        dismissed.clear()
        lastText = ""
        cancel()
    }

    private fun cancel() {
        job?.cancel()
        job = null
        _draft.value = LinkPreviewDraft.None
    }

    companion object {
        val DEBOUNCE: Duration = 600.milliseconds
    }
}
