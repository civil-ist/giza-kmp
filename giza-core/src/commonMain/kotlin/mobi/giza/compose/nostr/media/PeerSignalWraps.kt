package mobi.giza.compose.nostr.media

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.MarmotDirectMessage

/**
 * A [PeerSignal] in a gift wrap whose outer event is ephemeral. docs/p2p-media-webtorrent.md, D4.
 *
 * The layers are NIP-59's with the outer kind changed: an unsigned kind-[PeerSignals.KIND] rumor,
 * sealed (kind 13) and signed by the sender's real key, and wrapped by a key made for that one
 * event, as kind [PeerSignals.WRAP_KIND], which relays forward and do not store. The stored
 * fallback is the same seal in an ordinary kind-1059 wrap. Both outer events carry an
 * `expiration` minutes ahead.
 *
 * `created_at` is the true time on every layer. NIP-59 fuzzes it to hide when a message was
 * written, but an offer is only ever sent while the device is online and waiting for an answer,
 * so its timing is no secret, and a fuzzed time would only make relays drop it as stale.
 */
object PeerSignalWraps {

    /** A signal and who sealed it; [createdAt] is the rumor's, for freshness, where it was read. */
    data class Opened(val senderPublicKey: HexKey, val signal: PeerSignal, val createdAt: Long? = null)

    suspend fun wrap(
        signer: NostrSigner,
        recipientPublicKey: HexKey,
        signal: PeerSignal,
        createdAt: Long,
        ephemeral: Boolean = true,
    ): Event {
        val rumor = MarmotDirectMessage.rumor(
            senderPublicKey = signer.pubKey,
            kind = PeerSignals.KIND,
            createdAt = createdAt,
            tags = PeerSignals.rumorTags(createdAt),
            content = PeerSignals.encode(signal),
        )
        val encryptedRumor = signer.nip44Encrypt(rumor.toJson(), recipientPublicKey)
        val seal: SealEvent = signer.sign(createdAt, SealEvent.KIND, emptyArray(), encryptedRumor)
        require(seal.verify() && seal.pubKey == signer.pubKey) { "the signer returned a seal it was not asked for" }

        if (!ephemeral) {
            return GiftWrapEvent.create(
                event = seal,
                recipientPubKey = recipientPublicKey,
                expirationDelta = PeerSignals.LIFETIME_SECONDS,
                createdAt = createdAt,
            )
        }
        val wrapSigner = NostrSignerSync(KeyPair())
        val template = GiftWrapEvent.build(seal, PTag(recipientPublicKey), wrapSigner, createdAt = createdAt)
        return wrapSigner.sign<Event>(
            createdAt = createdAt,
            kind = PeerSignals.WRAP_KIND,
            tags = template.tags + arrayOf(arrayOf(DisappearingMessages.TAG, (createdAt + PeerSignals.LIFETIME_SECONDS).toString())),
            content = template.content,
        )
    }

    /**
     * The signal in [wrap], and who sealed it, or null when it is not a well-formed peer signal.
     * A decryption that fails for want of the signer (offline, refused) throws rather than reading
     * as "not a signal", so a caller can tell the two apart.
     */
    suspend fun open(wrap: Event, signer: NostrSigner): Opened? {
        if (wrap.kind != PeerSignals.WRAP_KIND && wrap.kind != GiftWrapEvent.KIND) return null
        val sealJson = signer.nip44Decrypt(wrap.content, wrap.pubKey)
        val seal = mobi.giza.compose.extensions.parseEventQuietlyOrNull(sealJson) ?: return null
        if (seal.kind != SealEvent.KIND || !seal.verify()) return null

        val rumorJson = signer.nip44Decrypt(seal.content, seal.pubKey)
        val rumor = mobi.giza.compose.extensions.parseEventQuietlyOrNull(rumorJson) ?: return null
        // The seal's signer is the author; a rumor claiming anyone else is not believed.
        if (rumor.kind != PeerSignals.KIND || rumor.pubKey != seal.pubKey) return null
        val signal = PeerSignals.decode(rumor.content) ?: return null
        return Opened(seal.pubKey, signal, rumor.createdAt)
    }
}

/**
 * Who an offer goes to, and where an answer goes back. docs/p2p-media-webtorrent.md, D4.
 *
 * An offer for a torrent goes to the person who sent the file first. Once [askOthersAfterSeconds]
 * have passed with the torrent still wanted, each round also goes to up to [othersPerRound] other
 * members of the chat, in turn, since any of them may have fetched it and be seeding. An answer
 * goes back to whoever made the offer it answers, which the router remembers when the offer
 * arrives. Only the people a torrent was registered with may offer or answer for it, and of
 * those, only the ones still in its chat: a caller passes the chat's members as they are now, so
 * that someone removed from a group since stops being offered to or heard from at once.
 */
class PeerSignalRouter(
    private val askOthersAfterSeconds: Long = ASK_OTHERS_AFTER_SECONDS,
    private val othersPerRound: Int = OTHERS_PER_ROUND,
) {
    private class Torrent(val chatRoomId: String, val sender: HexKey, val others: List<HexKey>, val registeredAt: Long) {
        var nextOther = 0
    }

    private data class RetryProgress(
        val chatRoomId: String,
        val sender: HexKey,
        val registeredAt: Long,
        val nextOther: Int,
        val savedAt: Long,
    )

    private val torrents = mutableMapOf<String, Torrent>()

    /** Bounded retry progress preserved across timed-out fetch restarts so offline senders do not starve peers. */
    private val retryProgress = LinkedHashMap<String, RetryProgress>()

    /** Who made each offer still waiting for its answer, and when. Bounded: by age, and by count. */
    private val offerSenders = LinkedHashMap<String, Pair<HexKey, Long>>()

    /**
     * Remembers that [infoHashHex] came from [sender] in [chatRoomId], with [members] (the sender
     * among them or not). Not thread-safe, like the rest of the router: [NostrPeerSignalRelay]
     * calls it under its lock, and nothing else holds a router.
     *
     * Re-registering the same torrent for the same `(chatRoomId, sender)` preserves its elapsed
     * `registeredAt` timer and `nextOther` cursor so retries do not restart at the sender.
     */
    fun register(infoHashHex: String, chatRoomId: String, sender: HexKey, members: Collection<HexKey>, now: Long) {
        val normalizedSender = sender.lowercase()
        val others = members.map { it.lowercase() }.filter { it != normalizedSender }.distinct()
        val active = torrents[infoHashHex]?.takeIf { it.chatRoomId == chatRoomId && it.sender == normalizedSender }
        val saved = retryProgress.remove(infoHashHex)?.takeIf { it.chatRoomId == chatRoomId && it.sender == normalizedSender }
        val registeredAt = active?.registeredAt ?: saved?.registeredAt ?: now
        val nextOther = active?.nextOther ?: saved?.nextOther ?: 0
        torrents[infoHashHex] = Torrent(chatRoomId, normalizedSender, others, registeredAt).also { it.nextOther = nextOther }
    }

    /** The chat [infoHashHex] was registered in, whose members as they are now decide who hears of it. */
    fun chatRoomOf(infoHashHex: String): String? = torrents[infoHashHex]?.chatRoomId

    fun forget(infoHashHex: String, preserveProgress: Boolean = false, now: Long? = null) {
        val removed = torrents.remove(infoHashHex)
        if (preserveProgress && removed != null) {
            retryProgress.remove(infoHashHex)
            retryProgress[infoHashHex] = RetryProgress(
                chatRoomId = removed.chatRoomId,
                sender = removed.sender,
                registeredAt = removed.registeredAt,
                nextOther = removed.nextOther,
                savedAt = now ?: removed.registeredAt,
            )
            while (retryProgress.size > MAX_RETRY_PROGRESS) retryProgress.remove(retryProgress.keys.first())
        } else {
            retryProgress.remove(infoHashHex)
        }
    }

    /**
     * Who the offer at [indexInRound] of this round for [infoHashHex] goes to, of those still in
     * [currentMembers]: the sender first, then, once the torrent has waited [askOthersAfterSeconds],
     * up to [othersPerRound] of the others, taken in turn across rounds so each is asked in time.
     * Null when this offer has nobody to go to. Each call that names one of the others moves the
     * turn on by one, so the caller asks once per offer.
     */
    fun targetFor(infoHashHex: String, indexInRound: Int, now: Long, currentMembers: Set<HexKey>? = null): HexKey? {
        val torrent = torrents[infoHashHex] ?: return null
        if (indexInRound < 0) return null
        val stillIn = { key: HexKey -> currentMembers == null || key.lowercase() in currentMembers }
        val senderIn = stillIn(torrent.sender)
        val otherIndex = if (senderIn) indexInRound - 1 else indexInRound
        if (otherIndex < 0) return torrent.sender
        if (now - torrent.registeredAt < askOthersAfterSeconds || otherIndex >= othersPerRound) return null
        val others = torrent.others.filter(stillIn)
        if (others.isEmpty()) return null
        return others[torrent.nextOther % others.size].also { torrent.nextOther++ }
    }

    /** A whole round of [offerCount] offers, as [targetFor] gives them one at a time. */
    fun targetsFor(infoHashHex: String, offerCount: Int, now: Long, currentMembers: Set<HexKey>? = null): List<HexKey> =
        (0 until offerCount).mapNotNull { targetFor(infoHashHex, it, now, currentMembers) }

    /**
     * Whether [publicKey] may offer or answer for [infoHashHex]: its sender or a member it was
     * registered with, and, when [currentMembers] is given, one still in the chat.
     */
    fun mayTalkAbout(infoHashHex: String, publicKey: HexKey, currentMembers: Set<HexKey>? = null): Boolean {
        val torrent = torrents[infoHashHex] ?: return false
        val normalized = publicKey.lowercase()
        if (currentMembers != null && normalized !in currentMembers) return false
        return normalized == torrent.sender || normalized in torrent.others
    }

    /**
     * Remembers who made [offerIdHex], to answer them. An offer lives as long as its signal does
     * ([PeerSignals.LIFETIME_SECONDS]), and at most [MAX_PENDING_OFFERS] wait at once: a member
     * offering faster than answers go cannot grow this without end.
     */
    fun rememberOffer(offerIdHex: String, from: HexKey, now: Long) {
        prune(now)
        offerSenders.remove(offerIdHex)
        offerSenders[offerIdHex] = from to now
        while (offerSenders.size > MAX_PENDING_OFFERS) offerSenders.remove(offerSenders.keys.first())
    }

    /** Forgets offers older than their signal's lifetime and stale saved retry progress. */
    fun prune(now: Long) {
        val cutoff = now - PeerSignals.LIFETIME_SECONDS
        offerSenders.entries.removeAll { it.value.second < cutoff }
        val progressCutoff = now - RETRY_PROGRESS_TTL_SECONDS
        retryProgress.entries.removeAll { it.value.savedAt < progressCutoff }
    }

    /** Who to send the answer to [offerIdHex] to; forgotten once asked, since an offer has one answer. */
    fun answerTargetFor(offerIdHex: String): HexKey? = offerSenders.remove(offerIdHex)?.first

    companion object {
        const val ASK_OTHERS_AFTER_SECONDS = 20L
        const val OTHERS_PER_ROUND = 3

        /** Offers waiting for an answer at once, from everyone: libtorrent makes a handful a round. */
        const val MAX_PENDING_OFFERS = 256

        /** Bounded retry progress kept for timed-out fetches so offline senders do not starve other seeders. */
        const val MAX_RETRY_PROGRESS = 256
        const val RETRY_PROGRESS_TTL_SECONDS = 7L * 24 * 3600
    }
}
