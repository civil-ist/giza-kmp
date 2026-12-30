package mobi.giza.compose.managers

import androidx.room3.withWriteTransaction
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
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
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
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
 *
 * **Two scopes** (docs/confederation-dkg-inboxes.md, Phase 4). A formed confederation's signing,
 * by its id, in 30398 envelopes; and a running key ceremony, by its proposal's id, in 30379
 * envelopes. A ceremony's carriers need not have joined it: the groups and seats come from the
 * statements every admin of every group holds once the proposal is accepted. Every rule after the
 * scope is the same.
 *
 * **Envelopes split by bytes.** One carries what is due up to [ConfederationKinds.MAX_CARRIED_BYTES]
 * of content, or [ConfederationSigningEvents.MAX_CARRIED] events, and the rest go in the next: a
 * round of dealings is far larger than a relay takes in one wrap.
 */
object ConfederationBridge {
    private val logger = Logger.withTag("ConfederationBridge")
    private val mutex = Mutex()

    val WAIT_PER_PLACE: Duration = 20.seconds

    /** What a carry is for: a formed confederation's signing, or a running key ceremony. */
    sealed interface CarryScope {
        /** The confederation's id for [Signing]; the proposal's id for [Ceremony]. */
        val id: HexKey
        val name: String
        /** The kind of envelope it travels in. */
        val envelopeKind: Int

        data class Signing(override val id: HexKey) : CarryScope {
            override val name get() = ConfederationCarry.SIGNING
            override val envelopeKind get() = ConfederationSigningEvents.CARRIED
        }

        data class Ceremony(override val id: HexKey) : CarryScope {
            override val name get() = ConfederationCarry.CEREMONY
            override val envelopeKind get() = ConfederationRitualEvents.CARRIED
        }

        companion object {
            fun of(name: String, id: HexKey): CarryScope = if (name == ConfederationCarry.CEREMONY) Ceremony(id) else Signing(id)
        }
    }

    /** The groups and seats [scope] is carried between, or null when this device cannot tell yet. */
    private suspend fun planOf(database: GizaDatabase, scope: CarryScope): ConfederationRosterBuilder.Plan? = when (scope) {
        is CarryScope.Signing -> ConfederationSigningManager.held(database, scope.id)?.plan
        is CarryScope.Ceremony -> ConfederationRitualManager.carryPlan(database, scope.id)
    }

    /** The tag an envelope of [scope] names it by. */
    private fun scopeTag(scope: CarryScope): Array<String> = when (scope) {
        is CarryScope.Signing -> ConfederationSigningEvents.confederationTag(scope.id)
        is CarryScope.Ceremony -> arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, scope.id)
    }
    private val LOOK_AGAIN: Duration = 5.seconds

    /** Sweeps every [LOOK_AGAIN] for as long as it runs. */
    suspend fun observe(database: GizaDatabase, keyPair: KeyPair, signer: NostrSigner? = null) {
        val activeSigner = signer ?: keyPair.privKey?.let { NostrSignerInternal(KeyPair(privKey = it)) } ?: return
        val me = keyPair.pubKey.toHexKey()
        while (true) {
            runCatching { sweep(database, me, activeSigner) }.onFailure {
                if (it is CancellationException) throw it
                logger.e("Could not carry confederation messages", it)
            }
            delay(LOOK_AGAIN)
        }
    }

    /**
     * [events] of [scope] appeared in the room of [groupRoomId] on this device -- heard from another
     * member, or written by this device's owner. Owed out, by this device's turn, when its owner is one
     * of the group's admins holding its inbox key.
     */
    suspend fun heardInRoom(database: GizaDatabase, groupRoomId: String, scope: CarryScope, events: List<Event>, userPublicKey: HexKey, now: Instant = Clock.System.now()) {
        val dao = database.confederationCeremonyDao()
        events.forEach { markCarried(database, it.id, groupRoomId, scope, ConfederationCarry.IN, now) }
        val place = placeOf(database, groupRoomId, userPublicKey) ?: return
        if (ConfederationManager.announcedInboxKey(database, groupRoomId, userPublicKey) == null) return
        // Only the group's own word goes out from its room: its seated people's messages and its
        // voucher. What an admin carried in from the other groups is already where it needs to be.
        val plan = planOf(database, scope)
        if (plan == null && scope is CarryScope.Signing) return
        val seated = plan?.seats?.filter { it.group == groupRoomId }?.map { it.admin }?.toSet()
        events.filter { seated == null || it.pubKey in seated || it.pubKey == groupRoomId }.forEach { event ->
            dao.insertCarry(
                ConfederationCarry(
                    eventId = event.id, groupRoomId = groupRoomId, direction = ConfederationCarry.OUT,
                    confederationId = scope.id, eventJson = event.toJson(), dueAt = now + WAIT_PER_PLACE * place, scope = scope.name,
                )
            )
        }
    }

    /**
     * [events] of [scope] came in through [groupRoomId]'s inbox: they have crossed, and nobody of the
     * group need carry them out. Owed into the room, by this device's turn, when the group has a seated
     * member who is not one of its admins.
     */
    suspend fun heardInInbox(database: GizaDatabase, groupRoomId: String, scope: CarryScope, events: List<Event>, userPublicKey: HexKey, now: Instant = Clock.System.now()) {
        val dao = database.confederationCeremonyDao()
        events.forEach { markCarried(database, it.id, groupRoomId, scope, ConfederationCarry.OUT, now) }
        val place = placeOf(database, groupRoomId, userPublicKey) ?: return
        val plan = planOf(database, scope) ?: return
        val admins = RoomAdmins.of(database, groupRoomId)?.admins ?: return
        val seated = plan.seats.filter { it.group == groupRoomId }.map { it.admin }.toSet()
        if (seated.all { it in admins }) return
        events.forEach { event ->
            dao.insertCarry(
                ConfederationCarry(
                    eventId = event.id, groupRoomId = groupRoomId, direction = ConfederationCarry.IN,
                    confederationId = scope.id, eventJson = event.toJson(), dueAt = now + WAIT_PER_PLACE * place, scope = scope.name,
                )
            )
        }
    }

    /**
     * [eventId] carried for [groupRoomId] in [direction], whether by this device or by somebody it saw:
     * a done row where there was none, so this device never takes a turn at it later.
     */
    private suspend fun markCarried(database: GizaDatabase, eventId: HexKey, groupRoomId: String, scope: CarryScope, direction: String, at: Instant) {
        val dao = database.confederationCeremonyDao()
        if (dao.finishCarry(eventId, groupRoomId, direction, at) > 0) return
        dao.insertCarry(ConfederationCarry(eventId, groupRoomId, direction, confederationId = scope.id, eventJson = "", dueAt = at, doneAt = at, scope = scope.name))
    }

    /** This person's place among [groupRoomId]'s current admins, or null when they are not one. */
    private suspend fun placeOf(database: GizaDatabase, groupRoomId: String, userPublicKey: HexKey): Int? =
        RoomAdmins.of(database, groupRoomId)?.admins?.sorted()?.indexOf(userPublicKey)?.takeIf { it >= 0 }

    /**
     * Carries everything due, in envelopes per group, scope and direction, each up to the byte budget.
     * Returns how many envelopes went.
     */
    suspend fun sweep(database: GizaDatabase, userPublicKey: HexKey, nostrPrivateKey: ByteArray, now: Instant = Clock.System.now()): Int =
        sweep(database, userPublicKey, NostrSignerInternal(KeyPair(privKey = nostrPrivateKey)), now)

    /** Suspending [NostrSigner] variant supporting both local keys and NIP-46 remote signers. */
    suspend fun sweep(database: GizaDatabase, userPublicKey: HexKey, signer: NostrSigner, now: Instant = Clock.System.now()): Int = mutex.withLock {
        val dao = database.confederationCeremonyDao()
        val due = dao.getDueCarries(now)
        var sent = 0
        due.groupBy { Triple(it.groupRoomId, CarryScope.of(it.scope, it.confederationId), it.direction) }.forEach { (key, rows) ->
            val (groupRoomId, scope, direction) = key
            val parsed = rows.mapNotNull { row -> Event.fromJsonOrNull(row.eventJson)?.let { row to it } }
            val eligible = if (direction == ConfederationCarry.OUT) {
                val plan = planOf(database, scope) ?: return@forEach
                val seated = plan.seats.filter { it.group == groupRoomId }.map { it.admin }.toSet()
                parsed.filter { (_, event) -> event.pubKey in seated || event.pubKey == groupRoomId }.also { allowed ->
                    (parsed - allowed).forEach { (row, _) -> dao.deletePendingCarry(row.eventId, row.groupRoomId, row.direction) }
                }
            } else parsed
            envelopes(eligible.map { it.second }).forEach { events ->
                val carried = runCatching {
                    if (direction == ConfederationCarry.OUT) carryOut(database, groupRoomId, scope, events, userPublicKey, signer, now)
                    else carryIn(database, groupRoomId, scope, events, userPublicKey, now)
                }.onFailure { if (it is CancellationException) throw it; logger.w(throwable = it) { "Could not carry ${events.size} event(s) for ${groupRoomId.take(8)}" } }
                    .getOrDefault(false)
                if (carried) sent++
            }
        }
        sent
    }

    /**
     * [events] in envelopes, in order, each at most [ConfederationKinds.MAX_CARRIED_BYTES] of content and
     * [ConfederationSigningEvents.MAX_CARRIED] events. An event over the budget on its own is not sent:
     * a roster that makes one is refused before anyone deals, and signing never makes one.
     */
    internal fun envelopes(events: List<Event>): List<List<Event>> {
        val out = mutableListOf<List<Event>>()
        var current = mutableListOf<Event>()
        var bytes = 2
        events.forEach { event ->
            val eventBytes = event.toJson().encodeToByteArray().size
            if (eventBytes + 2 > ConfederationKinds.MAX_CARRIED_BYTES) {
                logger.w("A carried event ${event.id.take(8)} is $eventBytes bytes, over the budget on its own; leaving it unsent")
                return@forEach
            }
            val addedBytes = if (current.isEmpty()) eventBytes else eventBytes + 1
            if (current.isNotEmpty() && (bytes + addedBytes > ConfederationKinds.MAX_CARRIED_BYTES || current.size >= ConfederationSigningEvents.MAX_CARRIED)) {
                out += current
                current = mutableListOf()
                bytes = 2
            }
            bytes += if (current.isEmpty()) eventBytes else eventBytes + 1
            current += event
        }
        if (current.isNotEmpty()) out += current
        return out
    }

    /** One envelope from this person to every member group's inbox, owed under [groupRoomId]. */
    private suspend fun carryOut(
        database: GizaDatabase,
        groupRoomId: String,
        scope: CarryScope,
        events: List<Event>,
        userPublicKey: HexKey,
        signer: NostrSigner,
        completedAt: Instant,
    ): Boolean {
        val plan = planOf(database, scope) ?: return false
        val createdAt = TimeUtils.now()
        val tags = DisappearingSettingsStore(database).stamp(groupRoomId, userPublicKey, scope.envelopeKind, createdAt, arrayOf(scopeTag(scope)))
        val content = ConfederationSigningEvents.encodeCarried(events)
        val id = EventHasher.hashId(userPublicKey, createdAt, scope.envelopeKind, tags, content)
        val rumor = Event(id, userPublicKey, createdAt, scope.envelopeKind, tags, content, "")
        val rumorExpiry = DisappearingMessages.expirationOf(tags, createdAt)
        val rumorJson = InboxSeal.rumorJson(rumor)
        val recipients = plan.groups.map { group -> group to inboxKeyOf(database, group) }
        recipients.filter { it.second == null }.forEach { (group, _) ->
            logger.w("${group.take(8)} has announced no inbox here; deferring the envelope from ${groupRoomId.take(8)} to every inbox")
        }
        if (recipients.any { it.second == null }) return false
        val publications = recipients.map { (group, announcedKey) ->
            val key = announcedKey!!
            val encrypted = signer.nip44Encrypt(rumorJson, key)
            val seal = DeviceGroupDelivery.signVerifiedSeal(
                createdAt = TimeUtils.randomWithTwoDays(),
                kind = InboxSeal.KIND,
                tags = emptyArray(),
                content = encrypted,
                signer = signer,
                expectedPubKey = userPublicKey,
            )
            val relays = relaysOf(database, group)
            val wrapCreatedAt = TimeUtils.randomWithTwoDays()
            val wrap = InboxWrap.wrap(seal, group, key, relays.firstOrNull(), createdAt = wrapCreatedAt,
                expiration = DisappearingMessages.wrapExpiration(rumorExpiry, createdAt, wrapCreatedAt))
            GroupInboxPublication(
                eventId = wrap.id,
                chatRoomId = groupRoomId,
                kind = wrap.kind,
                eventJson = wrap.toJson(),
                relays = relays.joinToString(",") { it.url },
                signingSessionId = null,
                recipientPublicKey = group,
            )
        }
        if (publications.isEmpty()) return false
        database.withWriteTransaction {
            publications.forEach { database.groupInboxDao().insertPublication(it) }
            events.forEach { markCarried(database, it.id, groupRoomId, scope, ConfederationCarry.OUT, completedAt) }
        }
        logger.i("Carried ${events.size} event(s) of ${scope.name.lowercase()} ${scope.id.take(8)} out of ${groupRoomId.take(8)} to ${publications.size} inbox(es)")
        return true
    }

    /** One envelope into [groupRoomId]'s room, from this person, for its seated members who read no inbox. */
    private suspend fun carryIn(
        database: GizaDatabase,
        groupRoomId: String,
        scope: CarryScope,
        events: List<Event>,
        userPublicKey: HexKey,
        completedAt: Instant,
    ): Boolean {
        var queued = false
        database.withWriteTransaction {
            val innerQueued = when (scope) {
                is CarryScope.Signing -> ConfederationSigningManager.queueEnvelope(database, groupRoomId, scope.id, userPublicKey, events)
                is CarryScope.Ceremony -> ConfederationRitualManager.queueEnvelope(database, groupRoomId, scope.id, userPublicKey, events)
            }
            if (innerQueued) {
                events.forEach { markCarried(database, it.id, groupRoomId, scope, ConfederationCarry.IN, completedAt) }
                queued = true
            }
        }
        if (queued) logger.i("Carried ${events.size} event(s) of ${scope.name.lowercase()} ${scope.id.take(8)} into ${groupRoomId.take(8)}'s room")
        return queued
    }

    /** The key [group]'s inbox reads with: its own announcement, signed by the group, as this device last heard it. */
    private suspend fun inboxKeyOf(database: GizaDatabase, group: HexKey): HexKey? =
        InboxReplies.recipientOf(database, group).takeIf { it.announcement != null }?.encryptionKey

    /** Where [group] reads its inbox: the relays it announced in its 10050, or the app's defaults. */
    private suspend fun relaysOf(database: GizaDatabase, group: HexKey): List<NormalizedRelayUrl> =
        InboxReplies.announcedRelaysOf(database, group).ifEmpty { Relays.DefaultDMRelayList }
}
