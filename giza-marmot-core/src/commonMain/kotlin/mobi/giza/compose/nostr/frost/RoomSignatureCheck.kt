package mobi.giza.compose.nostr.frost

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto

/**
 * Pure verification that a Nostr event carries a valid BIP-340 signature authored by [chatRoomId].
 * Shared by `GroupKeyStateEvent`, `GovernanceStatementEvent`, and headless Marmot bridges.
 */
object RoomSignatureCheck {
    fun isSignedByRoom(
        event: Event,
        chatRoomId: HexKey,
    ): Boolean = runCatching {
        if (!event.pubKey.equals(chatRoomId, ignoreCase = true)) return false

        val hashes = EventHasher.hashIdCheck(
            id = event.id,
            pubKey = event.pubKey,
            createdAt = event.createdAt,
            kind = event.kind,
            tags = event.tags,
            content = event.content,
        )
        if (!hashes) return false

        Nip01Crypto.verify(
            signature = event.sig.hexToByteArray(),
            hash = event.id.hexToByteArray(),
            pubKey = event.pubKey.hexToByteArray(),
        )
    }.getOrDefault(false)
}
