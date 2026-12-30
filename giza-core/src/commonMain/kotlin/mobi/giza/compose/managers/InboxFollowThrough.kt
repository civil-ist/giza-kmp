package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.InboxKeyCeremony
import mobi.giza.compose.database.model.InboxKeyState
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.inbox.InboxAnnouncement

/**
 * What follows an inbox key ceremony on the device that coordinated it (docs/group-inbox.md,
 * D5 and D6): asking the group to announce the key it made.
 *
 * The first time, that is a batch of two -- the 10044 naming the key and the 10050 naming where
 * mail should arrive -- and the group's members are asked, since signing it is the group
 * deciding to have an inbox at all. After that, a rotation's 10044 alone, which every admin's
 * device can vouch for and signs unasked ([InboxRefusal.vouchesFor]).
 */
object InboxFollowThrough {
    private val logger = Logger.withTag("InboxFollowThrough")
    private val announcementLocksGuard = Mutex()
    private val announcementLocks = mutableMapOf<Pair<String, HexKey>, Mutex>()
    internal var beforeAnnouncementProposalForTest: (suspend () -> Unit)? = null

    private suspend fun announcementLock(roomId: String, inboxKey: HexKey): Mutex =
        announcementLocksGuard.withLock { announcementLocks.getOrPut(roomId to inboxKey) { Mutex() } }

    /** Replays completed work whose process died after the key/complete commit but before its effects. */
    suspend fun resumeCompleted(database: GizaDatabase, userPublicKey: HexKey) {
        database.inboxKeyDao().getHeldKeys(userPublicKey)
            .filter { it.state == InboxKeyState.HELD || it.state == InboxKeyState.ANNOUNCED }
            .forEach { key ->
                runCatching {
                    val ceremony = database.inboxKeyDao().getCeremony(key.ceremonyId, key.userPublicKey)
                        ?.takeIf { it.stage == mobi.giza.compose.database.model.InboxKeyCeremonyStage.COMPLETE } ?: return@runCatching
                    val room = database.chatRoomDao().findChatRoomById(key.chatRoomId) ?: return@runCatching
                    if (ceremony.isCoordinator()) {
                        onKeyMade(database, room, ceremony)
                    } else {
                        FrostSigningManager.resumeInboxAnnouncements(database, room, userPublicKey)
                    }
                    if (key.state == InboxKeyState.HELD) {
                        FrostSigningManager.resumeAnswered(database, room, userPublicKey)
                    }
                    GroupInboxManager.reopen(database, key.chatRoomId, userPublicKey)
                }.onFailure {
                    if (it is CancellationException) throw it
                    logger.w(throwable = it) { "Could not resume inbox key ceremony ${key.ceremonyId.take(8)}" }
                }
            }
    }

    /** Called on every participant's device when [ceremony] has made its key; safe to repeat. */
    suspend fun onKeyMade(database: GizaDatabase, localChatRoom: LocalChatRoom, ceremony: InboxKeyCeremony) {
        if (!ceremony.isCoordinator()) return
        val key = database.inboxKeyDao().getKey(ceremony.chatRoomId, ceremony.userPublicKey, ceremony.generation)
            ?.takeIf { it.secretKey != null && it.state != InboxKeyState.WIPED } ?: return

        announcementLock(ceremony.chatRoomId, key.publicKey).withLock {
            val currentKey = database.inboxKeyDao().getKey(ceremony.chatRoomId, ceremony.userPublicKey, ceremony.generation)
                ?.takeIf { it.secretKey != null && it.state != InboxKeyState.WIPED } ?: return@withLock
            val existing = announcementSession(database, localChatRoom, ceremony.userPublicKey, currentKey.publicKey)
            if (existing != null) {
                val items = database.frostSigningSessionDao().getItems(existing.id, existing.userPublicKey)
                val signed = if (existing.stage == FrostSigningStage.COMPLETE) signedEvents(items) else null
                if (signed != null) {
                    database.groupSignedEventDao().recordAll(
                        signed.map {
                            GroupSignedEvent.fromEvent(
                                it, localChatRoom.chatRoom.id, derivationPath = existing.derivationPath, frostSigningSessionId = existing.id,
                            )
                        },
                    )
                    InboxAnnouncements.onSigned(database, existing, signed)
                } else {
                    FrostSigningManager.resumeInboxAnnouncements(database, localChatRoom, ceremony.userPublicKey)
                    FrostSigningManager.resumeAnswered(database, localChatRoom, ceremony.userPublicKey)
                }
                return@withLock
            }
            if (currentKey.state == InboxKeyState.ANNOUNCED) return@withLock

            val previous = database.groupSignedEventDao().getByChatRoomIdAndKind(ceremony.chatRoomId, InboxAnnouncement.KEY_KIND).map { it.toEvent() }
            val previousTime = InboxAnnouncement.newest(previous, createdAt = { it.createdAt }, id = { it.id })?.createdAt
            val wallTime = Clock.System.now().epochSeconds
            val now = maxOf(wallTime, (previousTime ?: 0L) + 1)
            if (InboxAnnouncement.overFutureSkew(now, wallTime)) return@withLock
            val events = buildList<EventTemplate<Event>> {
                add(InboxAnnouncement.keyTemplate(currentKey.publicKey, now))
                if (InboxAnnouncements.announcedKey(database, ceremony.chatRoomId) == null) {
                    val chosen = ceremony.announceRelays.orEmpty().split(",")
                        .mapNotNull { RelayUrlNormalizer.normalizeOrNull(it.trim()) }
                    add(InboxAnnouncement.relaysTemplate(chosen.ifEmpty { Relays.DefaultDMRelayList }, now))
                }
            }

            try {
                beforeAnnouncementProposalForTest?.invoke()
                val session = FrostSigningManager.proposeSigningBatch(database, localChatRoom, ceremony.userPublicKey, events = events)
                logger.i("Asked the group to announce inbox key generation ${ceremony.generation} in session ${session.id.take(8)}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // The committed key is recovered by resumeCompleted on the next startup/rotation pass.
                logger.e("Made inbox key generation ${ceremony.generation} but could not ask the group to announce it", e)
            }
        }
    }

    private suspend fun announcementSession(
        database: GizaDatabase,
        room: LocalChatRoom,
        userPublicKey: HexKey,
        inboxKey: HexKey,
    ): FrostSigningSession? = database.frostSigningSessionDao().getSessionsForChatRoom(room.chatRoom.id, userPublicKey).firstOrNull { session ->
        database.frostSigningSessionDao().getItems(session.id, session.userPublicKey).any { item ->
            Event.fromJsonOrNull(item.unsignedEventJson)?.let {
                it.kind == InboxAnnouncement.KEY_KIND && InboxAnnouncement.groupKeyOf(it) == inboxKey
            } == true
        }
    }

    /** Uses the original signed bytes: recovery never re-signs or re-encrypts an announcement. */
    private fun signedEvents(items: List<FrostSigningItem>): List<Event>? {
        if (items.isEmpty()) return null
        val events = items.map { item ->
            val unsigned = Event.fromJsonOrNull(item.unsignedEventJson) ?: return null
            val signature = item.signature ?: return null
            if (unsigned.id != item.eventId) return null
            Event(unsigned.id, unsigned.pubKey, unsigned.createdAt, unsigned.kind, unsigned.tags, unsigned.content, signature)
        }
        return events.takeIf { it.all(Event::verify) }
    }
}
