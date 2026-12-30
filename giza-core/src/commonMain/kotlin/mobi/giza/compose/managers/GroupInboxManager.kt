package mobi.giza.compose.managers

import androidx.room3.withWriteTransaction
import mobi.giza.compose.nostr.DirectMessagePeerSync
import mobi.giza.compose.nostr.DisappearingMessages
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.GroupInboxMessage
import mobi.giza.compose.database.model.GroupInboxWrap
import mobi.giza.compose.database.model.InboxKey
import mobi.giza.compose.database.dao.GroupInboxWrapLimits
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationStatements
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxConversation
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.inbox.InboxWrap

/**
 * Reading a group's inbox (docs/group-inbox.md, D8 and D9): every gift wrap addressed to a group
 * this device holds an inbox key for is put in the ledger, opened if any key it holds opens it,
 * and filed as one message per rumor.
 *
 * Its own path, beside the personal inbox and never inside it. The personal path tries only the
 * active identity's key and files what it opens into the admin's own direct messages; the
 * group's correspondents are not the admin's, and nothing here writes a `GiftWrapMessage` or a
 * `NostrEvent`.
 */
object GroupInboxManager {
    private val logger = Logger.withTag("GroupInboxManager")
    internal const val REOPEN_BATCH_SIZE = 32

    /** The secrets this identity can open [chatRoomId]'s mail with, newest generation first. */
    private suspend fun openers(database: GizaDatabase, chatRoomId: String, userPublicKey: HexKey): List<InboxKey> =
        database.inboxKeyDao().getKeys(chatRoomId, userPublicKey).filter { it.secretKey != null }

    /**
     * Files [wrap], heard on a relay, for whichever of [userPublicKey]'s groups it is addressed
     * to. Returns the message it filed, or null when it filed none: not a group's, already
     * known, or not one this device can open yet -- which is kept and counted, not dropped.
     */
    suspend fun receive(
        database: GizaDatabase,
        wrap: Event,
        userPublicKey: HexKey,
        /** The identity's key, to act on a confederation's signing at once (docs/confederation-room-removal.md, D4); without it, what comes is only filed. */
        nostrPrivateKey: ByteArray? = null,
        /** Optional async actor for remote-signer identities when [nostrPrivateKey] is null. */
        actor: ConfederationActor? = null,
        limits: GroupInboxWrapLimits = GroupInboxWrapLimits(),
        now: Instant = Clock.System.now(),
    ): GroupInboxMessage? {
        if (wrap.kind != InboxWrap.KIND || !wrap.verify()) return null
        val tagged = InboxWrap.recipientOf(wrap)?.lowercase() ?: return null
        // The group's npub, as #2361 has it; or one of its inbox keys, as an app that only
        // encrypts to the announced key tags it.
        val roomId = if (openers(database, tagged, userPublicKey).isNotEmpty()) {
            tagged
        } else {
            database.inboxKeyDao().findHeldByPublicKey(userPublicKey, tagged)?.chatRoomId ?: return null
        }
        val keys = openers(database, roomId, userPublicKey)
        if (keys.isEmpty()) return null

        val row = GroupInboxWrap(
            id = wrap.id, chatRoomId = roomId, wrapJson = wrap.toJson(), wrapCreatedAt = wrap.createdAt, receivedAt = now,
        )
        // Every duplicate, including one no key opens, is a no-op. A later key uses reopen below.
        if (database.groupInboxDao().insertWrap(row, limits, now) < 0) return null
        return open(
            database, roomId, userPublicKey, wrap, keys, actor ?: nostrPrivateKey?.let(ConfederationActor::local), limits, now,
        )
    }

    /**
     * Tries every wrap in [chatRoomId] no key has opened yet, with the keys held now: what a key
     * that arrives after the mail -- a ceremony finishing, a restore -- is for. Returns how many
     * it opened.
     */
    suspend fun reopen(
        database: GizaDatabase,
        chatRoomId: String,
        userPublicKey: HexKey,
        limits: GroupInboxWrapLimits = GroupInboxWrapLimits(),
        now: Instant = Clock.System.now(),
    ): Int {
        val keys = openers(database, chatRoomId, userPublicKey)
        if (keys.isEmpty()) return 0
        database.groupInboxDao().deleteExpiredWraps(now - limits.recoveryWindow)
        var afterId = ""
        var opened = 0
        while (true) {
            val batch = database.groupInboxDao().getUnopenedWrapsAfter(chatRoomId, afterId, REOPEN_BATCH_SIZE)
            if (batch.isEmpty()) break
            afterId = batch.last().id
            batch.forEach { row ->
                val wrap = Event.fromJsonOrNull(row.wrapJson)
                if (wrap == null || wrap.id != row.id || wrap.kind != InboxWrap.KIND || !wrap.verify()) {
                    database.groupInboxDao().markWrapTerminalInvalid(row.id)
                } else if (open(database, chatRoomId, userPublicKey, wrap, keys, limits = limits, now = now) != null) {
                    opened++
                }
            }
        }
        return opened
    }

    private suspend fun open(
        database: GizaDatabase,
        roomId: String,
        userPublicKey: HexKey,
        wrap: Event,
        keys: List<InboxKey>,
        actor: ConfederationActor? = null,
        limits: GroupInboxWrapLimits = GroupInboxWrapLimits(),
        now: Instant = Clock.System.now(),
    ): GroupInboxMessage? {
        val secrets = keys.map { it.secretKey!!.hexToByteArray() }
        val unwrapped = when (val result = InboxWrap.openWithResult(wrap, secrets)) {
            InboxWrap.OpenResult.Invalid -> {
                database.groupInboxDao().markWrapTerminalInvalid(wrap.id)
                return null
            }
            InboxWrap.OpenResult.Unreadable -> return null
            is InboxWrap.OpenResult.Ok -> result
        }
        val index = unwrapped.index
        val seal = unwrapped.seal
        val key = keys[index]

        // The sender's own 10044, if this device has heard it, for a seal from a decoupled
        // sender whose app wrote no `n` tag.
        val senderAnnounced = InboxReplies.recipientOf(database, seal.pubKey).announcement
            ?.let { InboxAnnouncement.announcedKeyOf(it) }
        val opened = when (val result = InboxSeal.openWithResult(seal, secrets[index], senderAnnounced)) {
            InboxSeal.OpenResult.Invalid -> {
                database.groupInboxDao().markWrapTerminalInvalid(wrap.id)
                return null
            }
            InboxSeal.OpenResult.Unreadable -> {
                logger.w("Wrap ${wrap.id.take(8)} to ${roomId.take(8)} opened, but its seal did not; leaving it pending")
                return null
            }
            is InboxSeal.OpenResult.Ok -> result.opened
        }
        val rumor = opened.rumor
        val expired = DisappearingMessages.expirationOf(rumor.tags, rumor.createdAt)
            ?.let { DisappearingMessages.isExpired(it, Clock.System.now().epochSeconds) } == true
        if (expired && (rumor.kind == ConfederationSigningEvents.CARRIED || rumor.kind == ConfederationRitualEvents.CARRIED)) {
            database.groupInboxDao().markOpened(wrap.id, key.generation)
            database.disappearingDao().blankInboxWrap(wrap.id)
            return null
        }
        // A confederation's signing, carried here by another group's admin: the confederation's to
        // act on, not a conversation in the inbox (docs/confederation-room-removal.md, D4).
        if (rumor.kind == ConfederationSigningEvents.CARRIED) {
            ConfederationSigningManager.receiveFromInbox(database, roomId, rumor, userPublicKey, actor)
            database.groupInboxDao().markOpened(wrap.id, key.generation)
            return null
        }
        // A confederation's key ceremony, carried here by another group's admin: the ceremony's to
        // act on, not a conversation in the inbox (docs/confederation-dkg-inboxes.md, Phase 4).
        if (rumor.kind == ConfederationRitualEvents.CARRIED) {
            ConfederationRitualManager.receiveFromInbox(database, roomId, rumor, userPublicKey, actor)
            database.groupInboxDao().markOpened(wrap.id, key.generation)
            return null
        }
        // A confederation's statement, from one group to the others it names: the confederation's
        // to file, not a conversation in the inbox (docs/confederation-without-coordinator.md, D7).
        if (ConfederationStatements.isStatementKind(rumor.kind)) {
            if (ConfederationManager.recordStatement(database, rumor, opened.seal, roomId)) {
                if (rumor.kind == ConfederationKinds.PROPOSAL) {
                    runCatching { ConfederationManager.askAboutGroups(database, rumor.id, userPublicKey) }
                        .onFailure { logger.w(throwable = it) { "Could not ask about the groups of ${rumor.id.take(8)}" } }
                } else {
                    refreshSenderInboxIfRotated(database, opened, userPublicKey)
                }
            }
            database.groupInboxDao().markOpened(wrap.id, key.generation)
            return null
        }
        // A formed confederation's groups deciding its profile: the confederation's to file, as
        // the formation's statements are (docs/confederation-profile.md, D2 and D3).
        if (rumor.kind in ConfederationKinds.CHANGE_KINDS) {
            if (ConfederationProfileManager.recordStatement(database, rumor, opened.seal, roomId)) {
                refreshSenderInboxIfRotated(database, opened, userPublicKey)
            }
            database.groupInboxDao().markOpened(wrap.id, key.generation)
            return null
        }
        // NIP-40: a message already past its expiry is not filed; the ledger keeps the wrap's id
        // but not its words (docs/disappearing-messages.md, D6). Statements above are the record
        // of a proposal, whose own expiry decides what counts rather than whether it may arrive.
        if (expired) {
            database.groupInboxDao().markOpened(wrap.id, key.generation)
            database.disappearingDao().blankInboxWrap(wrap.id)
            return null
        }
        val participants = InboxConversation.participantsOf(rumor, roomId)
        val message = GroupInboxMessage(
            chatRoomId = roomId,
            rumorId = rumor.id,
            wrapId = wrap.id,
            conversationId = InboxConversation.idOf(participants),
            participants = participants.joinToString(","),
            senderPublicKey = rumor.pubKey,
            kind = rumor.kind,
            rumorJson = InboxSeal.rumorJson(rumor),
            createdAt = rumor.createdAt,
            generation = key.generation,
            outgoing = rumor.pubKey.equals(roomId, ignoreCase = true),
            receivedAt = now,
        )
        database.groupInboxDao().insertMessage(message, limits)
        database.groupInboxDao().markOpened(wrap.id, key.generation)
        val stored = database.groupInboxDao().getMessage(roomId, rumor.id)
        if (stored?.wrapId != wrap.id) {
            // A duplicate, or a wrap whose message could not be kept, has no row that the expiry
            // sweep can use to find it. Erase it now while retaining its opened id for replay.
            database.disappearingDao().blankInboxWrap(wrap.id)
        }
        return stored
    }

    /**
     * Forgets [chatRoomId]'s inbox on this device when [userPublicKey] is no longer one of its
     * admins (docs/group-inbox.md, D14): the keys' secrets and every message they opened. Said
     * in the room, once. Cooperation, not enforcement: a device that does not run this keeps
     * what it had, and the rotation that follows is what the group can do about it.
     */
    suspend fun forgetIfNotAdmin(database: GizaDatabase, chatRoomId: String, userPublicKey: HexKey, stillAdmin: Boolean) {
        if (stillAdmin) return
        val hasState = database.inboxKeyDao().getKeys(chatRoomId, userPublicKey).isNotEmpty() ||
            database.inboxKeyDao().getLatestCeremony(chatRoomId, userPublicKey) != null ||
            database.groupInboxDao().getMessages(chatRoomId).isNotEmpty() ||
            database.groupInboxDao().newestWrapCreatedAt(chatRoomId) != null
        if (!hasState) return
        val alreadySaid = database.chatMessageDao().getChatMessagesByChatRoomId(chatRoomId)
            .any { it.chatMessage.messageType == ChatMessage.TYPE_INBOX_FORGOTTEN }
        database.withWriteTransaction {
            database.inboxKeyDao().wipeKeys(chatRoomId, userPublicKey, Clock.System.now())
            database.groupInboxDao().deleteMessages(chatRoomId)
            database.groupInboxDao().deleteWraps(chatRoomId)
            if (!alreadySaid) {
                database.chatMessageDao().upsert(
                    ChatMessage(
                        senderPublicKey = userPublicKey,
                        isUserMessage = true,
                        giftWrapPayloadId = null,
                        marmotGroupEventId = null,
                        marmotInnerEventId = null,
                        chatRoomId = chatRoomId,
                        content = "This device forgot the group's inbox key and its mail, since you are no longer an admin.",
                        messageType = ChatMessage.TYPE_INBOX_FORGOTTEN,
                        createdAt = Clock.System.now(),
                    )
                )
            }
        }
        database.scrubFreedPages()
        logger.i("Forgot the inbox of ${chatRoomId.take(8)}: no longer an admin")
    }

    /**
     * When a group sends a sealed statement with a newer `n` inbox key than this device cached,
     * queues a `kind:0/10044/10050` refresh so replies and endorsements seal to its rotated key.
     */
    private suspend fun refreshSenderInboxIfRotated(
        database: GizaDatabase,
        opened: InboxSeal.Opened,
        ownerPublicKey: HexKey?,
    ) {
        val sender = opened.seal.pubKey
        val cached = InboxReplies.recipientOf(database, sender)
        if (cached.announcement != null && cached.encryptionKey.equals(opened.senderEncryptionKey, ignoreCase = true)) return
        runCatching {
            database.synchronizeNostrEventRequestDao().insert(
                DirectMessagePeerSync.profileRequests(sender, DirectMessagePeerSync.GROUP_KINDS)
                    .map { it.copy(ownerPublicKey = it.ownerPublicKey ?: ownerPublicKey) }
            )
        }.onFailure { logger.w(throwable = it) { "Could not refresh inbox announcement for ${sender.take(8)}" } }
    }
}
