package mobi.giza.compose.bunker

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * A `nostrconnect://` deep link received from the OS while Giza was launching or foregrounded.
 *
 * Uses a monotonic [id] so scanning or tapping the same URI twice in succession still surfaces
 * a distinct event to [pending].
 */
data class PendingNostrConnectLink(
    val id: Long,
    val rawUri: String,
)

/**
 * Process-wide holder for incoming `nostrconnect://` OS deep links (mirroring `NotificationTaps`).
 */
object NostrConnectDeepLinks {
    private val state = MutableStateFlow<Pair<Long, PendingNostrConnectLink?>>(0L to null)

    val pending: Flow<PendingNostrConnectLink?> =
        state.map { it.second }.distinctUntilChanged()

    internal val currentPending: PendingNostrConnectLink?
        get() = state.value.second

    fun received(rawUri: String?) {
        val trimmed = rawUri?.trim() ?: return
        if (trimmed.isEmpty() || trimmed.length > GroupBunkerNostrConnectUri.MAX_URI_LENGTH) return
        if (!trimmed.startsWith(GroupBunkerNostrConnectUri.SCHEME, ignoreCase = true)) return
        state.update { (seq, _) ->
            val next = seq + 1L
            next to PendingNostrConnectLink(id = next, rawUri = trimmed)
        }
    }

    fun consumed(link: PendingNostrConnectLink) {
        state.update { (seq, current) ->
            if (current == link) seq to null else seq to current
        }
    }
}
