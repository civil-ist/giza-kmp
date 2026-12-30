package mobi.giza.compose.managers

import mobi.giza.compose.database.repository.DisappearingSettingsStore
import androidx.room3.withWriteTransaction
import mobi.giza.compose.nostr.DisappearingMessages
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.time.Clock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GroupInboxMessage
import mobi.giza.compose.database.model.GroupInboxPublication
import mobi.giza.compose.database.model.InboxKeyState
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationStatements
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxConversation
import mobi.giza.compose.nostr.inbox.InboxReplyManifest
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.inbox.InboxWire
import mobi.giza.compose.nostr.inbox.InboxWrap

/**
 * The group answering from its inbox (docs/group-inbox.md, D10 to D13).
 *
 * A reply is one rumor, authored by the group, sealed once per recipient and once to the group
 * itself, from the inbox key the group announced. The seals are what the quorum signs; nothing
 * leaves until it has. Then the device that proposed it wraps each signed seal and owes the
 * wraps to the recipients' relays, and the group's copy to the group's, which is how every
 * admin sees the reply.
 */
object InboxReplies {
    private val logger = Logger.withTag("InboxReplies")

    internal var nowSecondsForTest: (() -> Long)? = null

    private fun nowSeconds(): Long = nowSecondsForTest?.invoke() ?: Clock.System.now().epochSeconds

    /** Who a seal is to and the key it is sealed with, and the 10044 that says so. */
    data class Recipient(val publicKey: HexKey, val encryptionKey: HexKey, val announcement: Event?)

    /** A reply ready to propose: the seals to sign, in order, and the manifest that explains them. */
    data class Built(val rumor: Event, val seals: List<EventTemplate<Event>>, val manifest: InboxReplyManifest)

    /**
     * Builds a reply from the group of [roomId] to [recipients], answering [replyTo], from the
     * inbox key [inboxSecret] of [generation].
     */
    fun build(
        roomId: HexKey,
        recipients: List<Recipient>,
        text: String,
        replyTo: HexKey?,
        inboxSecret: ByteArray,
        generation: Int,
        now: Long = TimeUtils.now(),
        sealTime: () -> Long = { TimeUtils.randomWithTwoDays() },
        /** How long the reply lasts: the proposer's policy, signed with the words (docs/disappearing-messages.md, D10). */
        disappearAfter: Long = DisappearingMessages.OFF,
    ): Built {
        require(text.isNotBlank()) { "A reply needs something to say" }
        require(recipients.isNotEmpty()) { "A reply needs someone to go to" }
        val ordered = recipients.distinctBy { it.publicKey }.sortedBy { it.publicKey }
        val tags = buildList {
            ordered.forEach { add(arrayOf("p", it.publicKey)) }
            replyTo?.let { add(arrayOf("e", it, "", "reply")) }
        }.toTypedArray()
        val stamped = DisappearingMessages.stamp(14, now, disappearAfter, tags)
        val rumor = RumorAssembler.assembleRumor<Event>(pubKey = roomId, ev = EventTemplate(now, 14, stamped, text))
        return sealRumor(roomId, rumor, ordered, inboxSecret, generation, sealTime)
    }

    /**
     * [rumor], from the group of [roomId], sealed once to each of [recipients] and once to the
     * group itself, from the inbox key [inboxSecret] of [generation]: a reply's seals, or a
     * confederation statement's (docs/confederation-without-coordinator.md, D1). The group's
     * copy is last, and the recipients are in the order given.
     */
    fun sealRumor(
        roomId: HexKey,
        rumor: Event,
        recipients: List<Recipient>,
        inboxSecret: ByteArray,
        generation: Int,
        sealTime: () -> Long = { TimeUtils.randomWithTwoDays() },
    ): Built {
        val inboxKey = InboxWire.publicKeyOf(inboxSecret)
        val entries = recipients.map { InboxReplyManifest.Entry(it.publicKey, it.encryptionKey, it.announcement?.toJson()) } +
            InboxReplyManifest.Entry(roomId, inboxKey, null)
        val seals = entries.map { InboxSeal.template(rumor, inboxSecret, it.key, sealTime()) }
        return Built(rumor, seals, InboxReplyManifest(generation, entries, groupCopy = entries.lastIndex))
    }

    /**
     * The key a person or group reads encrypted mail with, as this device last heard: the newest
     * verified 10044 across relays (`NostrEvent`) and any group announcement this device itself
     * participated in signing (`GroupSignedEvent`), falling back to their identity.
     */
    suspend fun recipientOf(database: GizaDatabase, publicKey: HexKey): Recipient {
        val announcement = newestVerifiedEvent(database, publicKey, InboxAnnouncement.KEY_KIND) {
            InboxAnnouncement.announcedKeyOf(it) != null
        }
        val key = announcement?.let { InboxAnnouncement.announcedKeyOf(it) }
        return Recipient(publicKey, key ?: publicKey, announcement.takeIf { key != null })
    }

    private suspend fun newestVerifiedEvent(
        database: GizaDatabase,
        publicKey: HexKey,
        kind: Int,
        valid: (Event) -> Boolean,
    ): Event? {
        val fromRelays = database.nostrEventDao().getNostrEventsByPublicKeyAndKind(publicKey, kind)
            .mapNotNull { runCatching { it.toEvent() }.getOrNull() }
        val fromOwnGroup = database.groupSignedEventDao().getByChatRoomIdAndKind(publicKey, kind)
            .filter { it.publicKey.equals(publicKey, ignoreCase = true) }
            .mapNotNull { runCatching { it.toEvent() }.getOrNull() }
        return InboxAnnouncement.newest(
            (fromRelays + fromOwnGroup).filter { it.verify() && valid(it) },
            createdAt = { it.createdAt }, id = { it.id },
        )
    }

    /** Whether [publicKey] has said, with a 10044, which key reads their mail (D13's warning when not). */
    suspend fun hasAnnouncedKey(database: GizaDatabase, publicKey: HexKey): Boolean =
        recipientOf(database, publicKey).announcement != null

    /**
     * Proposes a reply in [localChatRoom]'s conversation [conversationId], answering its newest
     * message, from the key the group has announced. Throws with a reason a person can read when
     * there is nothing to answer, or no announced key this device holds.
     */
    suspend fun propose(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        conversationId: String,
        text: String,
    ): FrostSigningSession {
        val roomId = localChatRoom.chatRoom.id
        val conversation = database.groupInboxDao().getConversation(roomId, conversationId)
        val newest = conversation.lastOrNull() ?: throw IllegalStateException("There is nothing here to reply to")
        // D14: sealed from the key the group announced, never a newer one it has not.
        val key = database.inboxKeyDao().getKeys(roomId, userPublicKey)
            .firstOrNull { it.state == InboxKeyState.ANNOUNCED && it.secretKey != null }
            ?: throw IllegalStateException("The group has announced no inbox key this device holds")
        val recipients = newest.participantList().map { recipientOf(database, it) }
        val built = build(
            roomId = roomId,
            recipients = recipients,
            text = text,
            replyTo = conversation.lastOrNull { !it.outgoing }?.rumorId,
            inboxSecret = key.secretKey!!.hexToByteArray(),
            generation = key.generation,
            disappearAfter = DisappearingSettingsStore(database).policyFor(roomId, userPublicKey),
        )
        val sealed = built.manifest.seal(key.secretKey.hexToByteArray())
        val session = FrostSigningManager.proposeSigningBatch(
            database, localChatRoom, userPublicKey,
            events = built.seals,
            proposalTags = arrayOf(InboxReplyManifest.tag(sealed)),
        )
        InboxRefusal.remember(database, session.id, roomId, refusal = null, manifest = sealed)
        logger.i("Proposed a reply to ${recipients.size} in ${roomId.take(8)} as session ${session.id.take(8)}")
        return session
    }

    /**
     * What a signed reply leaves (D10), on every device that took part: on the device that
     * proposed it, a wrap per seal owed to its recipient's relays and the group's copy filed as
     * an outgoing message at once. Every other admin's device files the copy when it arrives.
     */
    suspend fun onSigned(database: GizaDatabase, session: FrostSigningSession, signedEvents: List<Event>) {
        // A reply's seals name the inbox key in an `n` tag; a seal without one is the group
        // writing by threshold ECDH, which `GroupDmSender` wraps (docs/group-threshold-ecdh.md).
        val seals = signedEvents.filter {
            it.kind == InboxSeal.KIND && it.pubKey.equals(session.chatRoomId, ignoreCase = true) && InboxSeal.encryptionKeyOf(it.tags) != null
        }
        if (seals.isEmpty() || !session.isCoordinator()) return
        wrapAndOwe(database, session, seals, reuseExisting = true)
    }

    /**
     * Wraps [seals] again and owes them to relays: what a person does from the conversation when
     * the device that proposed a reply never got it out. New wraps of the same seals; the group's
     * side files them as the one message they are.
     */
    suspend fun sendAgain(database: GizaDatabase, sessionId: String, userPublicKey: HexKey): Boolean {
        val session = database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey) ?: return false
        val seals = database.groupSignedEventDao().getByChatRoomIdAndKind(session.chatRoomId, InboxSeal.KIND)
            .filter { it.frostSigningSessionId == sessionId }
            .map { it.toEvent() }
        if (seals.isEmpty()) return false
        return wrapAndOwe(database, session, seals, reuseExisting = false)
    }

    private suspend fun wrapAndOwe(database: GizaDatabase, session: FrostSigningSession, seals: List<Event>, reuseExisting: Boolean): Boolean =
        database.withWriteTransaction { wrapAndOweLocked(database, session, seals, reuseExisting) }

    private suspend fun wrapAndOweLocked(database: GizaDatabase, session: FrostSigningSession, seals: List<Event>, reuseExisting: Boolean): Boolean {
        val roomId = session.chatRoomId
        val signing = database.groupInboxDao().getSigning(session.id) ?: run {
            logger.w("Signed reply ${session.id.take(8)} has no manifest here; not sending it")
            return false
        }
        val keys = database.inboxKeyDao().getKeys(roomId, session.userPublicKey).filter { it.secretKey != null }
        val opened = keys.firstNotNullOfOrNull { key ->
            signing.manifest?.let { InboxReplyManifest.open(it, key.secretKey!!.hexToByteArray()) }?.let { key to it }
        } ?: run {
            logger.w("Signed reply ${session.id.take(8)}: no key here opens its manifest; not sending it")
            return false
        }
        val (key, manifest) = opened
        // In the order the proposal fixed, which is the manifest's. Only the seals: a confederation's
        // profile change signs a voucher in the same batch, after them, which goes nowhere from here
        // (docs/confederation-profile.md, D5).
        val signedById = seals.associateBy { it.id }
        val ordered = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey).sortedBy { it.itemIndex }
            .filter { Event.fromJsonOrNull(it.unsignedEventJson)?.kind == InboxSeal.KIND }
            .map { signedById[it.eventId] }
        if (ordered.size != manifest.seals.size) return false

        // The rumor's lifetime, read from the group's own copy: each wrap asks relays to drop it a
        // random up-to-two-days after the rumor goes, by quartz's formula (docs/disappearing-messages.md, D5).
        val selfKey = InboxReplyManifest.selfConversationKey(key.secretKey!!.hexToByteArray())
        val written = ordered[manifest.groupCopy]?.let { InboxSeal.rumorInside(it.content, selfKey, roomId) }
        val rumorExpiry = written?.let { DisappearingMessages.expirationOf(it.tags, it.createdAt) }
        if (rumorExpiry != null && DisappearingMessages.isExpired(rumorExpiry, nowSeconds())) {
            logger.i("Signed reply ${session.id.take(8)} has already expired; skipping wrap and filing")
            return false
        }
        val unmatched: Map<HexKey?, MutableList<GroupInboxPublication>> = if (reuseExisting) {
            database.groupInboxDao().getPublicationsFor(session.id)
                .filter { it.kind == GiftWrapEvent.KIND }
                .groupBy { it.recipientPublicKey }
                .mapValues { (_, rows) -> rows.toMutableList() }
        } else {
            emptyMap()
        }
        manifest.seals.forEachIndexed { index, entry ->
            if (unmatched[entry.recipient]?.isNotEmpty() == true) {
                unmatched.getValue(entry.recipient).removeAt(0)
                return@forEachIndexed
            }
            val seal = ordered[index] ?: return@forEachIndexed
            val wrapCreatedAt = TimeUtils.randomWithTwoDays()
            val wrapExpiry = written?.let { DisappearingMessages.wrapExpiration(rumorExpiry, it.createdAt, wrapCreatedAt) }
            val relays = if (index == manifest.groupCopy) {
                InboxAnnouncements.relaysOf(database, roomId)
            } else {
                relaysOf(database, entry.recipient)
            }
            val wrap = InboxWrap.wrap(seal, entry.recipient, entry.key, relays.firstOrNull(), createdAt = wrapCreatedAt, expiration = wrapExpiry)
            database.groupInboxDao().insertPublication(
                GroupInboxPublication(
                    eventId = wrap.id,
                    chatRoomId = roomId,
                    kind = wrap.kind,
                    eventJson = wrap.toJson(),
                    relays = relays.joinToString(",") { it.url },
                    signingSessionId = session.id,
                    recipientPublicKey = entry.recipient,
                )
            )
        }

        // The group's copy, filed now so the reply is in the conversation before it comes back.
        val copy = ordered[manifest.groupCopy] ?: return true
        val rumor = InboxSeal.rumorInside(copy.content, InboxReplyManifest.selfConversationKey(key.secretKey!!.hexToByteArray()), roomId) ?: return true
        // A confederation's statement is the confederation's to file, not a conversation in the
        // inbox (docs/confederation-without-coordinator.md, D7).
        if (ConfederationStatements.isStatementKind(rumor.kind) || rumor.kind in ConfederationKinds.CHANGE_KINDS) return true
        val participants = InboxConversation.participantsOf(rumor, roomId)
        database.groupInboxDao().insertMessage(
            GroupInboxMessage(
                chatRoomId = roomId,
                rumorId = rumor.id,
                wrapId = null,
                conversationId = InboxConversation.idOf(participants),
                participants = participants.joinToString(","),
                senderPublicKey = roomId,
                kind = rumor.kind,
                rumorJson = InboxSeal.rumorJson(rumor),
                createdAt = rumor.createdAt,
                generation = manifest.generation,
                outgoing = true,
                signingSessionId = session.id,
                readAt = Clock.System.now(),
            )
        )
        return true
    }

    /** Where [publicKey] reads private mail: their 10050, as this device last heard it. */
    /** The inbox relays [publicKey] has announced, as this device has heard them; nothing if none. */
    internal suspend fun announcedRelaysOf(database: GizaDatabase, publicKey: HexKey): List<NormalizedRelayUrl> =
        newestVerifiedEvent(database, publicKey, InboxAnnouncement.RELAYS_KIND) {
            InboxAnnouncement.groupRelaysOf(it.kind, it.tags, it.content) != null
        }?.let { InboxAnnouncement.groupRelaysOf(it.kind, it.tags, it.content) }.orEmpty()

    private suspend fun relaysOf(database: GizaDatabase, publicKey: HexKey): List<NormalizedRelayUrl> =
        announcedRelaysOf(database, publicKey).ifEmpty { null } ?: Relays.DefaultDMRelayList
}
