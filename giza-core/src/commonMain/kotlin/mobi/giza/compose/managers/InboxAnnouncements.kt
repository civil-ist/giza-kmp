package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import kotlin.time.Clock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GroupInboxPublication
import mobi.giza.compose.database.model.InboxKeyState
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.inbox.InboxAnnouncement

/**
 * What a signed announcement of the group's inbox changes on a device (docs/group-inbox.md, D7
 * and D14): the key it names becomes the one replies are sealed from, the ones before it are
 * kept to open with, and the device that proposed it owes it to relays.
 */
object InboxAnnouncements {
    /** Called by [FrostSigningManager.complete] on every device, with what the session signed. */
    suspend fun onSigned(database: GizaDatabase, session: FrostSigningSession, signedEvents: List<Event>) {
        val roomId = session.chatRoomId
        val ours = signedEvents.filter {
            it.pubKey.equals(roomId, ignoreCase = true) &&
                (it.kind == InboxAnnouncement.KEY_KIND || it.kind == InboxAnnouncement.RELAYS_KIND)
        }
        if (ours.isEmpty()) return
        val now = Clock.System.now().epochSeconds
        if (ours.any { InboxAnnouncement.overFutureSkew(it.createdAt, now) }) return

        val announcements = ours.filter { it.kind == InboxAnnouncement.KEY_KIND }
        val stored = database.groupSignedEventDao().getByChatRoomIdAndKind(roomId, InboxAnnouncement.KEY_KIND).map { it.toEvent() }
        InboxAnnouncement.newest(announcements + stored, now, createdAt = { it.createdAt }, id = { it.id })?.let { announcement ->
            InboxAnnouncement.groupKeyOf(announcement)?.let { key ->
                // Recovery may replay an older session after a newer rotation; only the canonical newest settles.
                if (announcements.any { it.id == announcement.id }) {
                    settle(database, roomId, session.userPublicKey, key, announcement.id)
                }
            }
        }

        // Only the device that asked for the signature sends it, as for a confederation
        // event: one sender, retrying until a relay takes it, rather than every signer racing.
        if (!session.isCoordinator()) return
        val relays = (relaysOf(database, roomId, signedEvents) + Relays.DefaultDMRelayList).distinct()
        ours.forEach { event ->
            database.groupInboxDao().insertPublication(
                GroupInboxPublication(
                    eventId = event.id,
                    chatRoomId = roomId,
                    kind = event.kind,
                    eventJson = event.toJson(),
                    relays = relays.joinToString(",") { it.url },
                    signingSessionId = session.id,
                    recipientPublicKey = null,
                )
            )
        }
    }

    /**
     * [key] is the group's announced inbox key now: its generation is [InboxKeyState.ANNOUNCED]
     * and every earlier one this device still holds is [InboxKeyState.RETIRED]. A later
     * generation made but not yet announced stays as it is.
     */
    private suspend fun settle(database: GizaDatabase, roomId: String, userPublicKey: String, key: String, eventId: String) {
        val keys = database.inboxKeyDao().getKeys(roomId, userPublicKey)
        val named = keys.firstOrNull { it.publicKey == key } ?: return
        val now = Clock.System.now()
        keys.forEach { held ->
            val next = when {
                held.generation == named.generation -> held.copy(state = InboxKeyState.ANNOUNCED, announcementEventId = eventId, announcedAt = held.announcedAt ?: now)
                held.generation < named.generation && held.state != InboxKeyState.WIPED -> held.copy(state = InboxKeyState.RETIRED)
                else -> held
            }
            if (next != held) database.inboxKeyDao().upsertKey(next)
        }
    }

    /** The relays the group's mail should go to: this batch's 10050, else the newest one it signed. */
    suspend fun relaysOf(database: GizaDatabase, roomId: String, batch: List<Event> = emptyList()): List<NormalizedRelayUrl> {
        InboxAnnouncement.newest(
            batch.filter { it.kind == InboxAnnouncement.RELAYS_KIND && it.pubKey.equals(roomId, ignoreCase = true) },
            createdAt = { it.createdAt }, id = { it.id },
        )?.let { InboxAnnouncement.groupRelaysOf(it) }?.let { return it }
        return database.groupSignedEventDao().getByChatRoomIdAndKind(roomId, InboxAnnouncement.RELAYS_KIND)
            .filter { it.publicKey.equals(roomId, ignoreCase = true) }
            .let { rows -> InboxAnnouncement.newest(rows, createdAt = { it.createdAt.epochSeconds }, id = { it.id }) }
            ?.let { InboxAnnouncement.groupRelaysOf(it.kind, it.tags, it.content) }
            .orEmpty()
    }

    /** The key the group's newest signed 10044 names, or null if it has announced none. */
    suspend fun announcedKey(database: GizaDatabase, roomId: String): String? =
        database.groupSignedEventDao().getByChatRoomIdAndKind(roomId, InboxAnnouncement.KEY_KIND)
            .filter { it.publicKey.equals(roomId, ignoreCase = true) }
            .let { rows -> InboxAnnouncement.newest(rows, createdAt = { it.createdAt.epochSeconds }, id = { it.id }) }
            ?.let { InboxAnnouncement.groupKeyOf(it.kind, it.tags, it.content) }
}
