package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl

/**
 * A relay a member typed, as one the group's signed work could be sent to or named in.
 *
 * Lifted out of Curare's `GroupRelaySet` when the group's profile and posts came back
 * without its relay lists (docs/group-nostr-profile-and-posts.md, D1); the lists have
 * since followed, and `GroupRelaySet.relayUrlOrNull` is this.
 */
object RelayUrlInput {
    /**
     * [url] as a relay a stranger could reach, or null.
     *
     * `wss://` as typed, because what the group signs is read by strangers over the open
     * network and `ws://` would send it in the clear; then [DmRelayRouting.publicRelayOrNull],
     * so a relay on this device or this network -- loopback, a LAN address, `.local`, a
     * single-label name -- is refused here as it is for a DM relay list. Curare refused only
     * loopback; a group's signature on a relay only its own network can reach says nothing
     * to anybody else.
     */
    fun relayUrlOrNull(url: String): NormalizedRelayUrl? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("wss://", ignoreCase = true)) return null

        return DmRelayRouting.publicRelayOrNull(trimmed)
    }
}
