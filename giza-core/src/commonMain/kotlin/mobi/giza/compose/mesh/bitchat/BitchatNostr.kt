package mobi.giza.compose.mesh.bitchat

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.MarmotDirectMessage
import kotlin.random.Random

/**
 * The nearby key's NIP-17 (docs/bluetooth-mesh.md, D14): how a bitchat line travels over the internet
 * between mutual favourites. The key is the device's nearby key, never a profile's, so nothing here
 * goes through Giza's rooms or its `GiftWrapPayload` table; a `bitchat1:` rumor is filed into a
 * bitchat conversation or dropped.
 */
object BitchatNostr {
    /** bitchat's own relays, which stock clients read; the default DM relays are added to these. */
    val BITCHAT_RELAYS: List<String> = listOf(
        "wss://relay.primal.net",
        "wss://relay.ditto.pub",
        "wss://nostr.bitcoiner.social",
        "wss://nostr.data.haus",
    )

    /** NIP-17's chat message kind, which bitchat's embedding rides in. */
    const val RUMOR_KIND: Int = 14

    /** NIP-59 tweaks the outer layers' times by up to two days into the past. */
    private const val TWEAK_SECONDS = 2 * 24 * 60 * 60

    /** A rumor and who sealed it, the seal's verified signer. */
    class Opened(val senderPublicKey: HexKey, val content: String, val createdAt: Long)

    /**
     * [content] from [nearby] to [recipient], as a kind 1059. The rumor carries one `p` and, when the
     * person's policy has one, `expiration` (bitchat ignores it); always standard NIP-44, which
     * moves a stock client off its legacy envelope (check 11).
     */
    fun wrap(nearby: KeyPair, recipient: HexKey, content: String, createdAt: Long, expiresAt: Long?, random: Random = Random.Default): Event {
        val signer = NostrSignerSync(nearby)
        val tags = buildList {
            add(arrayOf("p", recipient))
            if (expiresAt != null) add(arrayOf(DisappearingMessages.TAG, expiresAt.toString()))
        }.toTypedArray()
        val rumor = MarmotDirectMessage.rumor(signer.pubKey, RUMOR_KIND, createdAt, tags, content)
        val encrypted = signer.nip44Encrypt(rumor.toJson(), recipient)
        val seal: SealEvent = signer.sign(createdAt - random.nextInt(TWEAK_SECONDS), SealEvent.KIND, emptyArray(), encrypted)
        return GiftWrapEvent.create(event = seal, recipientPubKey = recipient, createdAt = createdAt - random.nextInt(TWEAK_SECONDS))
    }

    /**
     * The rumor in [wrap], for the nearby key [nearby]: NIP-44 or bitchat's legacy `v2:` on either
     * layer. Null for anything else, a seal that does not verify, or a rumor claiming an author other
     * than its seal's signer. A legacy rumor's tags must be empty or exactly one `p` (D14).
     */
    fun open(wrap: Event, nearby: KeyPair): Opened? {
        if (wrap.kind != GiftWrapEvent.KIND || !wrap.verify()) return null
        val secret = nearby.privKey ?: return null
        val signer = NostrSignerSync(nearby)
        val sealJson = decrypt(signer, secret, wrap.content, wrap.pubKey) ?: return null
        val seal = mobi.giza.compose.extensions.parseEventQuietlyOrNull(sealJson) ?: return null
        if (seal.kind != SealEvent.KIND || !seal.verify()) return null
        val legacy = BitchatLegacyEnvelope.isLegacy(seal.content)
        val rumorJson = decrypt(signer, secret, seal.content, seal.pubKey) ?: return null
        val rumor = mobi.giza.compose.extensions.parseEventQuietlyOrNull(rumorJson) ?: return null
        if (rumor.pubKey != seal.pubKey) return null
        if (legacy && !(rumor.tags.isEmpty() || (rumor.tags.size == 1 && rumor.tags[0].firstOrNull() == "p"))) return null
        return Opened(seal.pubKey, rumor.content, rumor.createdAt)
    }

    private fun decrypt(signer: NostrSignerSync, secret: ByteArray, content: String, from: HexKey): String? =
        if (BitchatLegacyEnvelope.isLegacy(content)) {
            BitchatLegacyEnvelope.open(content, secret, from)?.decodeToString()
        } else {
            runCatching { signer.nip44Decrypt(content, from) }.getOrNull()
        }

    /** The nearby key's kind 10050, so a stock client knows where to send (D14). */
    fun relayList(nearby: KeyPair, relays: List<String>, createdAt: Long): Event =
        NostrSignerSync(nearby).sign(createdAt, 10050, relays.map { arrayOf("relay", it) }.toTypedArray(), "")

    fun publicKeyOf(secret: ByteArray): HexKey = KeyPair(privKey = secret).pubKey.toHexKey()

    fun keyPairOf(secretHex: String): KeyPair = KeyPair(privKey = secretHex.hexToByteArray())
}
