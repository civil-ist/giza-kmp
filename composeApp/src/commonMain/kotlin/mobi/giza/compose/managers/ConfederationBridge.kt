package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ConfederationCarry
import mobi.giza.compose.database.model.GroupInboxPublication
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.inbox.InboxWire
import mobi.giza.compose.nostr.inbox.InboxWrap

/**
 * Each group's admins carrying a confederation's signing messages between the group's own room and
 * the other groups' inboxes (docs/confederation-room-removal.md, D4).
 *
 * **Out.** A role holder writes only into their own group's room (D2). An admin of that group who
 * holds its inbox key carries what appears there to every member group's inbox, the group's own
 * included, as one envelope (30398) sealed as themselves. A's own copy coming back through A's
 * inbox is how A's other admins know it got out.
 *
 * **In.** An admin reads the other groups' envelopes in the group's inbox. Where the group has a
 * seated member who is not an admin -- a founder since demoted, who holds no inbox key -- the
 * admin also carries what arrived into the group's room.
 *
 * **One at a time.** A group's current admins, in bytewise order: admin `k` carries a message only
 * if `k × [WAIT_PER_PLACE]` has passed since it reached their device and nobody else's copy has been
 * seen. Twenty seconds, not minutes: a nonce lives only in memory, so a round has to cross while
 * the signers' devices are awake.
 *
 * Nothing here decides anything. Every event carried is signed by its author and checked by whoever
 * receives it (D3), so a carrier can delay or withhold, which an admin could always do, and nothing
 * more.
 */
object ConfederationBridge {
    private val logger = Logger.withTag("ConfederationBridge")
    private val mutex = Mutex()

    val WAIT_PER_PLACE: Duration = 20.seconds
    private val LOOK_AGAIN: Duration = 5.seconds

    /** Sweeps every [LOOK_AGAIN] for as long as it runs. */
    suspend fun observe(database: GizaDatabase, keyPair: KeyPair) {
        val secret = keyPair.privKey ?: return
        val me = keyPair.pubKey.toHexKey()
        while (true) {
            runCatching { sweep(database, me, secret) }.onFailure {
                if (it is CancellationException) throw it
                logger.e("Could not carry confederation messages", it)
            }
            delay(LOOK_AGAIN)
        }
    }

    /**
     * [events] about [confederationId] appeared in the room of [groupRoomId] on this device -- heard
     * from another member, or written by this device's owner. Owed out, by this device's turn, when its
     * owner is one of the group's admins holding its inbox key.
     */
    suspend fun heardInRoom(database: GizaDatabase, groupRoomId: String, confederationId: HexKey, events: List<Event>, userPublicKey: HexKey, now: Instant = Clock.System.now()) {
        val dao = database.confederationCeremonyDao()
        events.forEach { markCarried(database, it.id, groupRoomId, ConfederationCarry.IN, now) }
        val place = placeOf(database, groupRoomId, userPublicKey) ?: return
        if (ConfederationManager.announcedInboxKey(database, groupRoomId, userPublicKey) == null) return
        // Only the group's own word goes out from its room: its seated people's messages and its
        // voucher. What an admin carried in from the other groups is already where it needs to be.
        val held = ConfederationSigningManager.held(database, confederationId) ?: return
        val seated = held.plan.seats.filter { it.group == groupRoomId }.map { it.admin }.toSet()
        events.filter { it.pubKey in seated || it.pubKey == groupRoomId }.forEach { event ->
            dao.insertCarry(
                ConfederationCarry(
                    eventId = event.id, groupRoomId = groupRoomId, direction = ConfederationCarry.OUT,
                    confederationId = confederationId, eventJson = event.toJson(), dueAt = now + WAIT_PER_PLACE * place,
                )
            )
        }
    }

    /**
     * [events] about [confederationId] came in through [groupRoomId]'s inbox: they have crossed, and
     * nobody of the group need carry them out. Owed into the room, by this device's turn, when the
     * group has a seated member who is not one of its admins.
     */
    suspend fun heardInInbox(database: GizaDatabase, groupRoomId: String, confederationId: HexKey, events: List<Event>, userPublicKey: HexKey, now: Instant = Clock.System.now()) {
        val dao = database.confederationCeremonyDao()
        events.forEach { markCarried(database, it.id, groupRoomId, ConfederationCarry.OUT, now) }
        val place = placeOf(database, groupRoomId, userPublicKey) ?: return
        val held = ConfederationSigningManager.held(database, confederationId) ?: return
        val admins = RoomAdmins.of(database, groupRoomId)?.admins ?: return
        val seated = held.plan.seats.filter { it.group == groupRoomId }.map { it.admin }.toSet()
        if (seated.all { it in admins }) return
        events.forEach { event ->
            dao.insertCarry(
                ConfederationCarry(
                    eventId = event.id, groupRoomId = groupRoomId, direction = ConfederationCarry.IN,
                    confederationId = confederationId, eventJson = event.toJson(), dueAt = now + WAIT_PER_PLACE * place,
                )
            )
        }
    }

    /**
     * [eventId] carried for [groupRoomId] in [direction], whether by this device or by somebody it saw:
     * a done row where there was none, so this device never takes a turn at it later.
     */
    private suspend fun markCarried(database: GizaDatabase, eventId: HexKey, groupRoomId: String, direction: String, at: Instant) {
        val dao = database.confederationCeremonyDao()
        if (dao.finishCarry(eventId, groupRoomId, direction, at) > 0) return
        dao.insertCarry(ConfederationCarry(eventId, groupRoomId, direction, confederationId = "", eventJson = "", dueAt = at, doneAt = at))
    }

    /** This person's place among [groupRoomId]'s current admins, or null when they are not one. */
    private suspend fun placeOf(database: GizaDatabase, groupRoomId: String, userPublicKey: HexKey): Int? =
        RoomAdmins.of(database, groupRoomId)?.admins?.sorted()?.indexOf(userPublicKey)?.takeIf { it >= 0 }

    /** Carries everything due, in one envelope per group, confederation and direction. Returns how many envelopes went. */
    suspend fun sweep(database: GizaDatabase, userPublicKey: HexKey, nostrPrivateKey: ByteArray, now: Instant = Clock.System.now()): Int = mutex.withLock {
        val dao = database.confederationCeremonyDao()
        val due = dao.getDueCarries(now)
        due.groupBy { Triple(it.groupRoomId, it.confederationId, it.direction) }.count { (key, rows) ->
            val (groupRoomId, confederationId, direction) = key
            val events = rows.mapNotNull { Event.fromJsonOrNull(it.eventJson) }.take(ConfederationSigningEvents.MAX_CARRIED)
            val sent = runCatching {
                if (direction == ConfederationCarry.OUT) carryOut(database, groupRoomId, confederationId, events, userPublicKey, nostrPrivateKey)
                else carryIn(database, groupRoomId, confederationId, events, userPublicKey)
            }.onFailure { if (it is CancellationException) throw it; logger.w(throwable = it) { "Could not carry ${events.size} event(s) for ${groupRoomId.take(8)}" } }
                .getOrDefault(false)
            if (sent) events.forEach { markCarried(database, it.id, groupRoomId, direction, now) }
            sent
        }
    }

    /** One envelope from this person to every member group's inbox, owed under [groupRoomId]. */
    private suspend fun carryOut(
        database: GizaDatabase,
        groupRoomId: String,
        confederationId: HexKey,
        events: List<Event>,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
    ): Boolean {
        val held = ConfederationSigningManager.held(database, confederationId) ?: return false
        val createdAt = TimeUtils.now()
        val tags = DisappearingSettingsStore(database).stamp(
            groupRoomId, userPublicKey, ConfederationSigningEvents.CARRIED, createdAt,
            arrayOf(ConfederationSigningEvents.confederationTag(confederationId)),
        )
        val content = ConfederationSigningEvents.encodeCarried(events)
        val id = EventHasher.hashId(userPublicKey, createdAt, ConfederationSigningEvents.CARRIED, tags, content)
        val rumor = Event(id, userPublicKey, createdAt, ConfederationSigningEvents.CARRIED, tags, content, "")
        val rumorExpiry = DisappearingMessages.expirationOf(tags, createdAt)
        val signer = NostrSignerSync(KeyPair(nostrPrivateKey))
        var owed = 0
        held.plan.groups.forEach { group ->
            val key = inboxKeyOf(database, group) ?: run {
                logger.w("${group.take(8)} has announced no inbox here; its admins will not hear this envelope from ${groupRoomId.take(8)}")
                return@forEach
            }
            val seal = signer.sign<SealEvent>(
                TimeUtils.randomWithTwoDays(), InboxSeal.KIND, emptyArray(),
                InboxWire.encrypt(InboxSeal.rumorJson(rumor), InboxWire.conversationKey(nostrPrivateKey, key)),
            )
            val relays = relaysOf(database, group)
            val wrapCreatedAt = TimeUtils.randomWithTwoDays()
            val wrap = InboxWrap.wrap(seal, group, key, relays.firstOrNull(), createdAt = wrapCreatedAt,
                expiration = DisappearingMessages.wrapExpiration(rumorExpiry, createdAt, wrapCreatedAt))
            database.groupInboxDao().upsertPublication(
                GroupInboxPublication(
                    eventId = wrap.id,
                    chatRoomId = groupRoomId,
                    kind = wrap.kind,
                    eventJson = wrap.toJson(),
                    relays = relays.joinToString(",") { it.url },
                    signingSessionId = null,
                    recipientPublicKey = group,
                )
            )
            owed++
        }
        if (owed > 0) logger.i("Carried ${events.size} event(s) for ${confederationId.take(8)} out of ${groupRoomId.take(8)} to $owed inbox(es)")
        return owed > 0
    }

    /** One envelope into [groupRoomId]'s room, from this person, for its seated members who read no inbox. */
    private suspend fun carryIn(database: GizaDatabase, groupRoomId: String, confederationId: HexKey, events: List<Event>, userPublicKey: HexKey): Boolean {
        database.chatRoomDao().findChatRoomById(groupRoomId)?.takeIf { it.chatRoom.mlsGroupState != null } ?: return false
        ConfederationSigningManager.queueEnvelope(database, groupRoomId, confederationId, userPublicKey, events)
        logger.i("Carried ${events.size} event(s) for ${confederationId.take(8)} into ${groupRoomId.take(8)}'s room")
        return true
    }

    /** The key [group]'s inbox reads with: its own announcement, signed by the group, as this device last heard it. */
    private suspend fun inboxKeyOf(database: GizaDatabase, group: HexKey): HexKey? =
        InboxAnnouncements.announcedKey(database, group)
            ?: InboxReplies.recipientOf(database, group).takeIf { it.announcement != null }?.encryptionKey

    /** Where [group] reads its inbox: the relays it announced in its 10050, or the app's defaults. */
    private suspend fun relaysOf(database: GizaDatabase, group: HexKey): List<NormalizedRelayUrl> =
        InboxAnnouncements.relaysOf(database, group).ifEmpty { null }
            ?: database.nostrEventDao().getNostrEventByPublicKeyAndKind(group, InboxAnnouncement.RELAYS_KIND)
                ?.toEvent()?.let { InboxAnnouncement.announcedRelaysOf(it) }?.ifEmpty { null }
            ?: Relays.DefaultDMRelayList
}
