package mobi.giza.compose.database.repository

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.GroupInboxMessage
import mobi.giza.compose.database.model.GroupInboxPublication
import mobi.giza.compose.database.model.InboxKeyCeremony
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.managers.ConfederationActor
import mobi.giza.compose.managers.GroupInboxManager
import mobi.giza.compose.managers.InboxAnnouncements
import mobi.giza.compose.managers.InboxKeyRitualManager
import mobi.giza.compose.managers.InboxReplies
import mobi.giza.compose.managers.InboxRotation
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxKeyRitualEvents
import mobi.giza.compose.repository.GroupInboxRepository

class DatabaseGroupInboxRepository(
    private val database: GizaDatabase,
    @Suppress("unused") private val scope: CoroutineScope,
    /** The identity the app runs as: its key takes part in the ceremonies it starts. */
    private val activeIdentity: StateFlow<Identity?> = MutableStateFlow(null),
) : GroupInboxRepository {
    private val logger = Logger.withTag("DatabaseGroupInboxRepository")

    override fun observeUnpublished(): Flow<List<GroupInboxPublication>> =
        database.groupInboxDao().observeUnpublished()

    override suspend fun markPublished(eventId: HexKey, at: Instant) =
        database.groupInboxDao().markPublished(eventId, at)

    override fun observeRoutes(userPublicKey: HexKey): Flow<List<GroupInboxRepository.Route>> =
        combine(
            database.inboxKeyDao().observeHeldKeys(userPublicKey),
            database.groupSignedEventDao().observeByKind(InboxAnnouncement.RELAYS_KIND),
            database.groupSignedEventDao().observeByKind(InboxAnnouncement.KEY_KIND),
            database.nostrEventDao().observeNostrEvents(arrayOf(InboxAnnouncement.KEY_KIND)),
        ) { keys, _, _, _ -> keys }
            .map { keys -> keys.groupBy({ it.chatRoomId }, { it.publicKey }).entries.sortedBy { it.key }.associate { it.key to it.value } }
            // A sender's newly stored 10044 is what can open mail previously pending on that key.
            .map { byRoom ->
                byRoom.keys.forEach { roomId ->
                    runCatching {
                        GroupInboxManager.reopen(database, roomId, userPublicKey)
                    }.onFailure {
                        if (it is CancellationException) throw it
                        logger.w(throwable = it) { "Could not reopen pending inbox mail for ${roomId.take(8)}" }
                    }
                }
                byRoom
            }
            .map { byRoom -> byRoom.map { (room, keys) -> GroupInboxRepository.Route(room, keys, InboxAnnouncements.relaysOf(database, room)) } }
            .distinctUntilChanged()

    override suspend fun receive(wrap: Event, userPublicKey: HexKey, nostrPrivateKey: ByteArray?): GroupInboxMessage? {
        val matchingIdentity = activeIdentity.value
            ?.takeIf { it.nostrPublicKey.equals(userPublicKey, ignoreCase = true) }
        val hostSeed = matchingIdentity?.hostKeySeed ?: nostrPrivateKey
        val signer = matchingIdentity?.signer ?: nostrPrivateKey?.let { NostrSignerInternal(KeyPair(privKey = it)) }
        val actor = if (hostSeed != null && signer != null) ConfederationActor(hostSeed, signer) else null
        return GroupInboxManager.receive(database, wrap, userPublicKey, nostrPrivateKey, actor)
    }

    override fun observeConversations(chatRoomId: String): Flow<List<GroupInboxRepository.ConversationSummary>> =
        database.groupInboxDao().observeMessages(chatRoomId).map { messages ->
            val names = namesOf(messages.flatMap { it.participantList() }.distinct())
            messages.groupBy { it.conversationId }.map { (id, inConversation) ->
                val newest = inConversation.maxBy { it.createdAt }
                val participants = newest.participantList()
                GroupInboxRepository.ConversationSummary(
                    conversationId = id,
                    participants = participants,
                    names = participants.map { names[it] ?: it.take(8) },
                    lastText = Event.fromJsonOrNull(newest.rumorJson)?.content.orEmpty(),
                    lastAt = newest.createdAt,
                    lastOutgoing = newest.outgoing,
                    unread = inConversation.count { !it.outgoing && it.readAt == null },
                )
            }.sortedByDescending { it.lastAt }
        }

    override fun observeConversation(chatRoomId: String, conversationId: String): Flow<List<GroupInboxMessage>> =
        database.groupInboxDao().observeConversation(chatRoomId, conversationId)

    override fun observeUnopenedCount(chatRoomId: String): Flow<Int> =
        database.groupInboxDao().observeUnopenedCount(chatRoomId)

    override fun observeStatus(localChatRoom: LocalChatRoom, userPublicKey: HexKey): Flow<GroupInboxRepository.Status> {
        val roomId = localChatRoom.chatRoom.id
        return combine(
            database.inboxKeyDao().observeKeys(roomId, userPublicKey),
            database.inboxKeyDao().observeLatestCeremony(roomId, userPublicKey),
        ) { keys, ceremony ->
            GroupInboxRepository.Status(
                keys = keys,
                ceremony = ceremony,
                announcedKey = InboxAnnouncements.announcedKey(database, roomId),
                relays = InboxAnnouncements.relaysOf(database, roomId),
                setUpRefusal = InboxKeyRitualManager.refusal(database, localChatRoom, userPublicKey),
                waitingOn = ceremony?.takeIf { it.isRunning }?.let { waitingOn(it) }.orEmpty(),
                rotationOwed = InboxRotation.isOwed(database, localChatRoom, userPublicKey),
            )
        }
    }

    /** The admins a running ceremony has not heard a host key from: who to knock on the door of. */
    private suspend fun waitingOn(ceremony: InboxKeyCeremony): List<String> {
        val heard = database.inboxKeyDao().getMessages(ceremony.id, ceremony.userPublicKey)
            .filter { it.kind == InboxKeyRitualEvents.HOST_KEY }.map { it.senderPublicKey }.toSet()
        val silent = ceremony.participants().filter { it !in heard }
        val names = namesOf(silent)
        return silent.map { names[it] ?: it.take(8) }
    }

    override suspend fun markRead(chatRoomId: String, conversationId: String) =
        database.groupInboxDao().markConversationRead(chatRoomId, conversationId, Clock.System.now())

    override suspend fun namesOf(publicKeys: List<HexKey>): Map<HexKey, String> =
        database.profileDao().getProfileByPublicKeys(publicKeys).associate { it.publicKey to it.humanReadableNameOrPubkey() }

    private fun secret(): ByteArray =
        activeIdentity.value?.hostKeySeed ?: throw IllegalStateException("This identity cannot sign")

    override suspend fun setUp(localChatRoom: LocalChatRoom, relays: List<NormalizedRelayUrl>): InboxKeyCeremony =
        InboxKeyRitualManager.propose(database, localChatRoom, localChatRoom.chatRoom.userPublicKey, secret(), relays)

    override suspend fun rotate(localChatRoom: LocalChatRoom): InboxKeyCeremony =
        InboxKeyRitualManager.propose(database, localChatRoom, localChatRoom.chatRoom.userPublicKey, secret())

    override suspend fun abandon(localChatRoom: LocalChatRoom, ceremonyId: String): Boolean =
        InboxKeyRitualManager.abandon(database, localChatRoom, ceremonyId, localChatRoom.chatRoom.userPublicKey)

    override suspend fun proposeReply(localChatRoom: LocalChatRoom, conversationId: String, text: String): String =
        InboxReplies.propose(database, localChatRoom, localChatRoom.chatRoom.userPublicKey, conversationId, text).id

    override suspend fun withoutAnnouncedKey(publicKeys: List<HexKey>): List<HexKey> =
        publicKeys.filterNot { InboxReplies.hasAnnouncedKey(database, it) }

    override suspend fun unsentReplies(chatRoomId: String): Set<String> =
        database.groupInboxDao().getMessages(chatRoomId)
            .mapNotNull { it.signingSessionId }
            .filter { session -> database.groupInboxDao().getPublicationsFor(session).any { it.publishedAt == null } }
            .toSet()

    override suspend fun sendAgain(sessionId: String): Boolean =
        InboxReplies.sendAgain(database, sessionId, activeIdentity.value?.nostrPublicKey ?: return false)
}
