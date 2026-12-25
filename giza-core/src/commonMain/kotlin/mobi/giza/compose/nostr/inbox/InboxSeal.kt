package mobi.giza.compose.nostr.inbox

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.Rumor
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent

/**
 * A NIP-17 seal with a decoupled encryption key, as nostr-protocol/nips#2361 has it
 * (docs/group-inbox.md):
 *
 * ```
 * seal (13)  pubkey  = the sender's identity                 signed by the identity
 *            tags    = [["n", the sender's encryption key]]  when it is not the identity
 *            content = nip44(rumor, conv(sender's encryption secret, receiver's encryption key))
 * ```
 *
 * The split is what lets a group answer at all: the admins hold the encryption secret and can
 * write the content; only the quorum can sign the seal. A group's seal is therefore built here
 * as an unsigned template, and signed by the FROST session.
 */
object InboxSeal {
    const val KIND = SealEvent.KIND
    const val ENCRYPTION_KEY_TAG = "n"

    /**
     * The unsigned seal of [rumor] from the inbox key [inboxSecret] to [recipientEncryptionKey]:
     * the recipient's announced 10044 key, their identity if they announce none, or the inbox
     * key itself for the group's own copy.
     */
    fun template(
        rumor: Event,
        inboxSecret: ByteArray,
        recipientEncryptionKey: HexKey,
        createdAt: Long,
    ): EventTemplate<Event> = EventTemplate(
        createdAt = createdAt,
        kind = KIND,
        tags = arrayOf(arrayOf(ENCRYPTION_KEY_TAG, InboxWire.publicKeyOf(inboxSecret))),
        content = InboxWire.encrypt(rumorJson(rumor), InboxWire.conversationKey(inboxSecret, recipientEncryptionKey)),
    )

    /** The rumor as NIP-59 puts it inside a seal: its id, no signature. */
    fun rumorJson(rumor: Event): String = Rumor.toJson(Rumor.create(rumor))

    /** The `n` a seal names, or null when it names none or a malformed one. */
    fun encryptionKeyOf(tags: Array<Array<String>>): HexKey? {
        val named = tags.filter { it.isNotEmpty() && it[0] == ENCRYPTION_KEY_TAG }
        if (named.size != 1) return null
        return named.single().getOrNull(1)?.lowercase()?.takeIf(InboxWire::isHex32)
    }

    /**
     * Which key the sender encrypted with, by #2361's rule and quartz's: the seal's `n` if it
     * has one, else the key the sender's own 10044 announces if this device has seen it, else
     * the sender's identity.
     */
    fun senderEncryptionKey(seal: Event, senderAnnouncedKey: HexKey?): HexKey =
        encryptionKeyOf(seal.tags) ?: senderAnnouncedKey ?: seal.pubKey

    data class Opened(val seal: Event, val rumor: Event, val senderEncryptionKey: HexKey)

    /** An authenticated failure is terminal; content no candidate key opens may be waiting for an announcement. */
    sealed interface OpenResult {
        data class Ok(val opened: Opened) : OpenResult
        data object Invalid : OpenResult
        data object Unreadable : OpenResult
    }

    fun open(seal: Event, receiverSecret: ByteArray, senderAnnouncedKey: HexKey? = null): Opened? =
        (openWithResult(seal, receiverSecret, senderAnnouncedKey) as? OpenResult.Ok)?.opened

    /**
     * [seal], received, opened with [receiverSecret]. A bad signature, malformed rumor, or rumor/seal
     * author mismatch is [OpenResult.Invalid]. Failure under every candidate encryption key is only
     * [OpenResult.Unreadable], since a sender's decoupled 10044 may legitimately arrive later.
     */
    fun openWithResult(seal: Event, receiverSecret: ByteArray, senderAnnouncedKey: HexKey? = null): OpenResult {
        if (seal.kind != KIND || !seal.verify()) return OpenResult.Invalid
        val candidates = buildList {
            encryptionKeyOf(seal.tags)?.let(::add)
            senderAnnouncedKey?.let(::add)
            add(seal.pubKey)
        }.distinct()
        for (key in candidates) {
            val json = InboxWire.decrypt(seal.content, InboxWire.conversationKey(receiverSecret, key)) ?: continue
            val rumor = parseRumor(json, seal.pubKey) ?: return OpenResult.Invalid
            return OpenResult.Ok(Opened(seal, rumor, key))
        }
        return OpenResult.Unreadable
    }

    /**
     * The rumor inside a seal's [content] under [conversationKey], with its id computed rather
     * than trusted, or null. [author] is the seal's pubkey: a rumor claiming anyone else is
     * refused here, so no caller can forget to.
     */
    fun rumorInside(content: String, conversationKey: ByteArray, author: HexKey): Event? =
        InboxWire.decrypt(content, conversationKey)?.let { parseRumor(it, author) }

    private fun parseRumor(json: String, author: HexKey): Event? {
        val rumor = runCatching { Rumor.fromJson(json) }.getOrNull() ?: return null
        if (rumor.pubKey != author) return null
        val kind = rumor.kind ?: return null
        val createdAt = rumor.createdAt ?: return null
        val tags = rumor.tags ?: emptyArray()
        val content = rumor.content ?: ""
        val id = EventHasher.hashId(author, createdAt, kind, tags, content)
        return Event(id, author, createdAt, kind, tags, content, "")
    }
}
